"""On-demand wheel installation shared by all workspaces in persistent app storage."""
import ctypes
import email.parser
import hashlib
import importlib
import json
import os
import platform
import re
import shutil
import stat
import sys
import tempfile
import urllib.request
import uuid
import zipfile
from pathlib import Path, PurePosixPath
from workspace_package_http import open_url, install_pip_transport

_PIP_VERSION = "25.3"
_INDEX = "https://pypi.tuna.tsinghua.edu.cn/simple"
_ANDROID_INDEX = "https://chaquo.com/pypi-13.1"
_MAX_DOWNLOAD = 256 * 1024 * 1024
_MAX_EXPANDED = 768 * 1024 * 1024
_NAME = re.compile(r"^([A-Za-z0-9][A-Za-z0-9._-]*)(?:\[[A-Za-z0-9_,.-]+\])?(?:\s*(?:===|==|~=|!=|<=|>=|<|>)\s*[A-Za-z0-9.*+!_-]+(?:\s*,\s*(?:===|==|~=|!=|<=|>=|<|>)\s*[A-Za-z0-9.*+!_-]+)*)?$")


def _name(value):
    return re.sub(r"[-_.]+", "-", value).lower()


def _requirement(value):
    match = _NAME.fullmatch(value.strip())
    if not match or len(value) > 200:
        raise ValueError("Use a package name with optional extras/version, for example openpyxl==3.1.5; URLs, paths and pip options are unsupported")
    return _name(match[1])


def _identity(request):
    abi = request.get("pythonAbi") or platform.machine().lower()
    return f"{sys.implementation.cache_tag}-{sys.platform}-{abi}-{request.get('pythonRuntime', 'host')}"


def _root(request):
    return Path(request["packagesRoot"])


def _environment(request):
    return _root(request) / "environments" / _identity(request)


def _read_manifest(directory):
    path = directory / "active.json"
    if not path.exists():
        return None
    if path.stat().st_size > 1024 * 1024:
        raise ValueError("Python dependency record is too large; original files have been preserved")
    data = json.loads(path.read_text(encoding="utf-8"))
    if data.get("format") != 1 or not isinstance(data.get("packages"), dict) or not isinstance(data.get("requirements"), dict):
        raise ValueError("Python dependency record needs repair; original files have been preserved")
    return data


def _atomic_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + "." + uuid.uuid4().hex + ".tmp")
    try:
        with temporary.open("w", encoding="utf-8") as stream:
            json.dump(value, stream, ensure_ascii=False, sort_keys=True)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        if sys.platform != "win32":
            descriptor = os.open(path.parent, os.O_RDONLY)
            try:
                os.fsync(descriptor)
            finally:
                os.close(descriptor)
    finally:
        temporary.unlink(missing_ok=True)


def _package_paths(environment, manifest):
    paths = []
    for package in manifest["packages"].values():
        relative = package["directory"]
        if not isinstance(relative, str) or not re.fullmatch(r"[a-zA-Z0-9_.+-]+", relative):
            raise ValueError("Invalid Python dependency path; original files have been preserved")
        path = environment / "packages" / relative
        marker = path / ".complete.json"
        if not marker.is_file() or path.is_symlink():
            raise RuntimeError("Installed Python dependency needs repair. Run python3 -m pip install --force-reinstall " + package["name"] + "; original files have been preserved")
        paths.append(str(path))
    return paths


def _preload_libraries(paths):
    if sys.platform != "android" and "ANDROID_ROOT" not in os.environ:
        return
    pending = sorted(path for root in paths for path in (Path(root) / "chaquopy" / "lib").glob("*.so*"))
    while pending:
        remaining, failures = [], []
        for path in pending:
            try:
                ctypes.CDLL(str(path), mode=ctypes.RTLD_GLOBAL)
            except OSError as error:
                remaining.append(path)
                failures.append(str(error))
        if len(remaining) == len(pending):
            raise RuntimeError("Python native dependencies need repair or reinstallation; original files have been preserved: " + failures[0])
        pending = remaining


def status(request):
    environment = _environment(request)
    manifest = _read_manifest(environment)
    others = []
    directory = _root(request) / "environments"
    if directory.exists():
        for other in sorted(directory.iterdir()):
            if other.name != environment.name and (other / "active.json").is_file():
                previous = _read_manifest(other)
                others.append(dict(environment=other.name, packages=[dict(name=p["name"], version=p["version"]) for p in previous["packages"].values()],
                                   repair="Reinstall the required packages for the current Python environment; original files are retained."))
    return dict(environment=environment.name,
                packages=[dict(name=p["name"], version=p["version"]) for p in (manifest or {"packages": {}})["packages"].values()],
                retainedEnvironments=others)


def activate(request):
    environment = _environment(request)
    manifest = _read_manifest(environment)
    if manifest:
        paths = _package_paths(environment, manifest)
        _preload_libraries(paths)
        sys.path[:0] = paths
        importlib.invalidate_caches()
    else:
        previous = status(request)["retainedEnvironments"]
        if previous:
            print("已保留旧 Python 环境的第三方依赖。请运行 python3 -m pip list 查看，并用 python3 -m pip install 包名 为当前环境重新安装。", file=sys.stderr)


def _download(url, target, expected_hash=None, limit=_MAX_DOWNLOAD):
    digest, size = hashlib.sha256(), 0
    request = urllib.request.Request(url, headers={"User-Agent": "heimao-python-packages/1"})
    with open_url(request, timeout=45) as response, open(target, "wb") as output:
        if not response.url.startswith("https://"):
            raise ValueError("Python package downloads require HTTPS")
        while True:
            block = response.read(128 * 1024)
            if not block:
                break
            size += len(block)
            if size > limit:
                raise ValueError("Python package download exceeds its size limit")
            digest.update(block)
            output.write(block)
        output.flush()
        os.fsync(output.fileno())
    if expected_hash and digest.hexdigest() != expected_hash:
        raise ValueError("Python package checksum mismatch")


def _bootstrap(request, temporary):
    destination = _root(request) / "bootstrap" / f"pip-{_PIP_VERSION}-py3-none-any.whl"
    if not destination.is_file():
        metadata_path = temporary / "pip.json"
        _download(f"https://pypi.org/pypi/pip/{_PIP_VERSION}/json", metadata_path, limit=2 * 1024 * 1024)
        metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
        wheel = next(item for item in metadata["urls"] if item["filename"] == destination.name)
        wheel_path = temporary / destination.name
        _download(wheel["url"], wheel_path, wheel["digests"]["sha256"])
        with zipfile.ZipFile(wheel_path) as archive:
            if archive.testzip() is not None:
                raise ValueError("Downloaded pip wheel is damaged")
        destination.parent.mkdir(parents=True, exist_ok=True)
        os.replace(wheel_path, destination)
    sys.path.insert(0, str(destination))
    importlib.invalidate_caches()


def _resolve(request, requirements, temporary):
    _bootstrap(request, temporary)
    from pip._internal.cli.main import main
    install_pip_transport()
    output = temporary / "downloads"
    output.mkdir()
    wheels_cache = _environment(request) / "wheels"
    wheels_cache.mkdir(parents=True, exist_ok=True)
    args = ["--isolated", "--disable-pip-version-check", "download", "--dest", str(output),
            "--find-links", str(wheels_cache),
            "--only-binary", ":all:", "--no-cache-dir", "--progress-bar", "off", "--retries", "0", "--timeout", "45",
            "--index-url", _INDEX, "--extra-index-url", _ANDROID_INDEX]
    abi = request.get("pythonAbi")
    if abi:
        api = min(int(request["androidApi"]), 100)
        for level in range(api, 20, -1):
            args += ["--platform", f"android_{level}_{abi.replace('-', '_')}"]
        args += ["--python-version", f"{sys.version_info.major}.{sys.version_info.minor}", "--implementation", "cp", "--abi", f"cp{sys.version_info.major}{sys.version_info.minor}"]
    result = main(args + list(requirements))
    if result:
        raise RuntimeError("Dependency download failed. Existing packages are unchanged. Use a compatible Android wheel/version, or --upgrade when dependency versions must change, and retry.")
    wheels = sorted(output.glob("*.whl"))
    if not wheels or len(wheels) > 200:
        raise ValueError("Expected between 1 and 200 compatible wheels")
    return wheels


def _extract(wheel, destination):
    size = 0
    with zipfile.ZipFile(wheel) as archive:
        if len(archive.infolist()) > 30000:
            raise ValueError("Python wheel has too many entries")
        seen = set()
        for entry in archive.infolist():
            path = PurePosixPath(entry.filename)
            if path.is_absolute() or ".." in path.parts or "\\" in entry.filename or ":" in entry.filename or stat.S_ISLNK(entry.external_attr >> 16):
                raise ValueError("Unsafe Python wheel path")
            if entry.is_dir():
                continue
            parts = path.parts
            if parts and parts[0].endswith(".data"):
                if len(parts) < 3 or parts[1] not in ("purelib", "platlib", "data", "scripts", "headers"):
                    raise ValueError("Unsupported wheel data layout")
                # CLI launchers cannot run in the portable command runner.
                parts = parts[2:] if parts[1] in ("purelib", "platlib", "data") else (".wheel-data",) + parts[1:]
            target = destination.joinpath(*parts)
            if target in seen:
                raise ValueError("Duplicate Python wheel path")
            seen.add(target)
            size += entry.file_size
            if size > _MAX_EXPANDED:
                raise ValueError("Expanded Python wheel exceeds its size limit")
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(entry) as source, target.open("wb") as output:
                shutil.copyfileobj(source, output, 128 * 1024)
                output.flush()
                os.fsync(output.fileno())
    metadata_files = list(destination.glob("*.dist-info/METADATA"))
    if len(metadata_files) != 1:
        raise ValueError("Python wheel must contain one distribution record")
    metadata = email.parser.Parser().parsestr(metadata_files[0].read_text(encoding="utf-8"))
    if not metadata["Name"] or not metadata["Version"]:
        raise ValueError("Python wheel has incomplete metadata")
    return dict(name=metadata["Name"], version=metadata["Version"])


def install(request, requirements, upgrade=False, force=False):
    if not 1 <= len(requirements) <= 50:
        raise ValueError("Install between 1 and 50 Python packages at a time")
    incoming = {_requirement(value): value.strip() for value in requirements}
    environment = _environment(request)
    current = _read_manifest(environment)
    if current and not upgrade and not force and all(current["requirements"].get(name) == value for name, value in incoming.items()):
        _package_paths(environment, current)
        print("Dependencies already installed; reusing the current environment.")
        return status(request)
    roots = dict((current or {}).get("requirements", {}))
    roots.update(incoming)
    if current and not upgrade and not force:
        bootstrap = _root(request) / "bootstrap" / f"pip-{_PIP_VERSION}-py3-none-any.whl"
        if bootstrap.is_file():
            sys.path.insert(0, str(bootstrap))
            from pip._vendor.packaging.requirements import Requirement
            requested = [Requirement(value) for value in incoming.values()]
            if all(not requirement.extras and _name(requirement.name) in current["packages"] and
                   requirement.specifier.contains(current["packages"][_name(requirement.name)]["version"], prereleases=True)
                   for requirement in requested):
                _package_paths(environment, current)
                _atomic_json(environment / "active.json", dict(current, requirements=roots))
                print("Dependencies already installed; reusing the current environment.")
                return status(request)
    temporary_root = request.get("executionTmp", request["tmp"])
    os.makedirs(temporary_root, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="packages-", dir=temporary_root) as temporary_name:
        temporary = Path(temporary_name)
        constraints = list(roots.values())
        if current and not upgrade and not force:
            constraints += [f"{package['name']}=={package['version']}" for name, package in current["packages"].items() if name not in incoming]
        wheels = _resolve(request, constraints, temporary)
        packages = {}
        for wheel in wheels:
            cache = environment / "wheels" / wheel.name
            if not cache.is_file():
                cache.parent.mkdir(parents=True, exist_ok=True)
                pending_cache = cache.with_name(cache.name + "." + uuid.uuid4().hex + ".tmp")
                with wheel.open("rb") as source, pending_cache.open("wb") as output:
                    shutil.copyfileobj(source, output, 128 * 1024)
                    output.flush()
                    os.fsync(output.fileno())
                os.replace(pending_cache, cache)
            with wheel.open("rb") as stream:
                digest = hashlib.file_digest(stream, "sha256").hexdigest()
            directory_name = digest
            target = environment / "packages" / directory_name
            if not force and (target / ".complete.json").is_file():
                package = json.loads((target / ".complete.json").read_text(encoding="utf-8"))
            else:
                staging = temporary / ("extract-" + uuid.uuid4().hex)
                staging.mkdir()
                package = _extract(wheel, staging)
                _atomic_json(staging / ".complete.json", package)
                target.parent.mkdir(parents=True, exist_ok=True)
                if target.exists():
                    directory_name += "." + uuid.uuid4().hex
                    target = target.with_name(directory_name)
                os.replace(staging, target)
            package = dict(package, directory=directory_name)
            packages[_name(package["name"])] = package
        candidate = dict(format=1, requirements=roots, packages=packages)
        paths = _package_paths(environment, candidate)
        _preload_libraries(paths)
        _atomic_json(environment / "active.json", candidate)
    return status(request)


def command(request, args):
    if not args or args == ["--help"]:
        print("python3 -m pip list\npython3 -m pip install [--upgrade] [--force-reinstall] PACKAGE[==VERSION] ...")
        return
    if args == ["list"]:
        print(json.dumps(status(request), ensure_ascii=False))
        return
    if args[0] != "install":
        raise ValueError("Supported package commands: list, install")
    options = {value for value in args[1:] if value.startswith("-")}
    if options - {"--upgrade", "-U", "--force-reinstall"}:
        raise ValueError("Supported installation options: --upgrade, -U, --force-reinstall")
    packages = [value for value in args[1:] if not value.startswith("-")]
    result = install(request, packages, bool(options & {"--upgrade", "-U"}), "--force-reinstall" in options)
    print(json.dumps(result, ensure_ascii=False))
