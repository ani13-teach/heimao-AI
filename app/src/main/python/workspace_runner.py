import base64
import builtins
import io
import json
import os
import shutil
import sys
import tempfile
import traceback
import types
import importlib.abc
import importlib.machinery
import workspace_packages

_LIMIT = 128 * 1024
_FILE_LIMIT = 8 * 1024 * 1024
_JSON_LIMIT = 32 * 1024 * 1024


class _BinaryOutput(io.RawIOBase):
    def __init__(self, owner):
        self.owner = owner

    def writable(self):
        return True

    def write(self, value):
        self.owner.write(bytes(value).decode("utf-8", errors="replace"))
        return len(value)


class _Output(io.TextIOBase):
    def __init__(self, path=None):
        self.parts = []
        self.path = path
        self.file = None
        self.file_size = 0
        self.complete = True
        self.size = 0
        self.truncated = False
        self._buffer = _BinaryOutput(self)

    @property
    def encoding(self):
        return "utf-8"

    @property
    def errors(self):
        return "replace"

    @property
    def buffer(self):
        return self._buffer

    def writable(self):
        return True

    def write(self, value):
        if not isinstance(value, str):
            raise TypeError("write() requires str")
        if value and self.path:
            if self.file is None:
                self.file = open(self.path, "w", encoding="utf-8")
            encoded = value.encode("utf-8", errors="replace")
            kept = encoded[:max(0, _FILE_LIMIT - self.file_size)]
            # Drop an incomplete final UTF-8 character at the disk limit.
            saved = kept.decode("utf-8", errors="ignore")
            self.file.write(saved)
            self.file.flush()
            self.file_size += len(kept)
            self.complete &= len(kept) == len(encoded)
        keep = min(len(value), _LIMIT - self.size)
        if keep:
            self.parts.append(value[:keep])
            self.size += keep
        self.truncated |= keep != len(value)
        return len(value)

    def flush(self):
        pass

    def text(self):
        return "".join(self.parts)


class _Paths:
    """Python-level compatibility aliases, not a filesystem or security boundary."""
    def __init__(self, workspace, home, tmp):
        self.aliases = {"/workspace": workspace, "/root": home, "/tmp": tmp}
        self.originals = []

    def map(self, value):
        if isinstance(value, int) or value is None:
            return value
        path = os.fspath(value)
        binary = isinstance(path, bytes)
        text = os.fsdecode(path)
        for alias, target in self.aliases.items():
            if text == alias or text.startswith(alias + "/"):
                result = target + text[len(alias):]
                return os.fsencode(result) if binary else result
        return value

    def patch(self, owner, name, two=False):
        if not hasattr(owner, name):
            return
        original = getattr(owner, name)
        self.originals.append((owner, name, original))

        def wrapped(*args, **kwargs):
            if args:
                path, args = args[0], args[1:]
            elif "file" in kwargs:
                path = kwargs.pop("file")
            elif "path" in kwargs:
                path = kwargs.pop("path")
            elif name in ("listdir", "scandir"):
                path = "."
            else:
                return original(**kwargs)
            path = self.map(path)
            if two:
                if args:
                    args = (self.map(args[0]),) + args[1:]
                else:
                    for key in ("dst", "destination"):
                        if key in kwargs:
                            kwargs[key] = self.map(kwargs[key])
            return original(path, *args, **kwargs)
        setattr(owner, name, wrapped)

    def __enter__(self):
        for owner, name in ((builtins, "open"), (io, "open")):
            self.patch(owner, name)
        for name in ("open", "stat", "lstat", "listdir", "scandir", "mkdir", "makedirs",
                     "remove", "unlink", "rmdir", "removedirs", "chdir", "chmod", "access",
                     "readlink", "utime", "truncate", "statvfs"):
            self.patch(os, name)
        for name in ("rename", "replace", "link", "symlink"):
            self.patch(os, name, two=True)
        return self

    def __exit__(self, *exc):
        for owner, name, original in reversed(self.originals):
            setattr(owner, name, original)


def _matplotlib():
    import matplotlib
    matplotlib.use("Agg", force=True)
    from matplotlib import font_manager
    from matplotlib.ft2font import FT2Font

    sample = "中文图表数据时间数量行列标题"
    preferred = []
    for root, _, names in os.walk("/system/fonts"):
        for name in sorted(names):
            if name.lower().endswith((".ttf", ".otf", ".ttc")):
                preferred.append(os.path.join(root, name))
    preferred.sort(key=lambda path: ("cjk" not in path.lower(), path))
    for path in preferred:
        try:
            glyphs = FT2Font(path).get_charmap()
            if not all(ord(char) in glyphs for char in sample):
                continue
            font_manager.fontManager.addfont(path)
            family = font_manager.FontProperties(fname=path).get_name()
            matplotlib.rcParams["font.family"] = [family, "DejaVu Sans"]
            matplotlib.rcParams["axes.unicode_minus"] = False
            return
        except (OSError, RuntimeError):
            continue
    raise RuntimeError("No system font with Chinese glyphs is available")


class _MatplotlibLoader(importlib.abc.Loader):
    def __init__(self, loader):
        self.loader = loader

    def create_module(self, spec):
        return self.loader.create_module(spec)

    def __getattr__(self, name):
        return getattr(self.loader, name)

    def exec_module(self, module):
        self.loader.exec_module(module)
        _matplotlib()


class _MatplotlibFinder(importlib.abc.MetaPathFinder):
    def find_spec(self, fullname, path, target=None):
        if fullname != "matplotlib":
            return None
        spec = importlib.machinery.PathFinder.find_spec(fullname, path)
        if spec and spec.loader:
            spec.loader = _MatplotlibLoader(spec.loader)
        return spec


def _snapshot(root):
    result = {}
    visited = 0
    for directory, children, names in os.walk(root, followlinks=False):
        children[:] = sorted(name for name in children
                             if not os.path.islink(os.path.join(directory, name))
                             and not (directory == root and name in (".tmp", ".rikkahub")))
        for name in sorted(children + names):
            visited += 1
            if visited > 10000:
                return result, True
            path = os.path.join(directory, name)
            if os.path.islink(path) or not os.path.isfile(path):
                continue
            stat = os.stat(path)
            result[os.path.relpath(path, root).replace(os.sep, "/")] = (
                stat.st_size, stat.st_mtime_ns, stat.st_dev, stat.st_ino)
    return result, False


def preview_csv(config_json):
    import csv
    config = json.loads(config_json)
    with open(config["path"], encoding="utf-8-sig", newline="") as file:
        records = csv.reader(file, delimiter=config["delimiter"], strict=True)
        header = next(records, [])
        preview, count, preview_chars, preview_truncated = [], 0, 0, False
        for record in records:
            count += 1
            if count <= config["rows"]:
                size = len(json.dumps(record, ensure_ascii=False))
                if preview_chars + size <= 6000:
                    preview.append(record)
                    preview_chars += size
                else:
                    preview_truncated = True
    return json.dumps(dict(path=config["path"], header=header, rowCount=count,
                           rows=preview, previewTruncated=preview_truncated), ensure_ascii=False)


def _file_changes(before, after, complete):
    moved = []
    if complete:
        sources, targets = {}, {}
        for path in before.keys() - after.keys():
            identity = before[path][2:]
            if identity[1]:
                sources.setdefault(identity, []).append(path)
        for path in after.keys() - before.keys():
            identity = after[path][2:]
            if identity[1]:
                targets.setdefault(identity, []).append(path)
        for identity in sources.keys() & targets.keys():
            if len(sources[identity]) == len(targets[identity]) == 1:
                moved.append(dict(source=sources[identity][0], target=targets[identity][0]))
    moved.sort(key=lambda item: item["source"])
    moved_sources = {item["source"] for item in moved}
    moved_targets = {item["target"] for item in moved}
    created = sorted(after.keys() - before.keys() - moved_targets)
    modified = sorted(path for path in before.keys() & after.keys() if before[path] != after[path])
    modified += [item["target"] for item in moved if before[item["source"]][:2] != after[item["target"]][:2]]
    deleted = sorted(before.keys() - after.keys() - moved_sources)
    absolute = lambda paths: ["/workspace/" + path for path in paths]
    return dict(createdFiles=absolute(created), modifiedFiles=absolute(modified),
                deletedFiles=absolute(deleted), movedFiles=[
                    dict(source="/workspace/" + item["source"], target="/workspace/" + item["target"])
                    for item in moved])


def preview_json(config_json):
    config = json.loads(config_json)
    path, rows = config["path"], config["rows"]
    fields, samples, record_types = {}, [], {}
    count = inspected = sample_chars = 0
    preview_truncated = fields_truncated = keys_truncated = False

    def kind(value):
        if value is None:
            return "null"
        if isinstance(value, bool):
            return "boolean"
        if isinstance(value, int):
            return "integer"
        if isinstance(value, float):
            return "number"
        if isinstance(value, str):
            return "string"
        return "object" if isinstance(value, dict) else "array"

    def inspect(record):
        nonlocal count, inspected, sample_chars, preview_truncated, fields_truncated
        count += 1
        if count <= rows:
            size = len(json.dumps(record, ensure_ascii=False))
            if sample_chars + size <= 6000:
                samples.append(record)
                sample_chars += size
            else:
                preview_truncated = True
        if inspected >= 1000:
            return
        inspected += 1
        record_type = kind(record)
        record_types[record_type] = record_types.get(record_type, 0) + 1
        if isinstance(record, dict):
            for name, value in record.items():
                if len(name) > 256 or (name not in fields and len(fields) >= 100):
                    fields_truncated = True
                    continue
                summary = fields.setdefault(name, dict(present=0, types={}))
                summary["present"] += 1
                value_type = kind(value)
                summary["types"][value_type] = summary["types"].get(value_type, 0) + 1

    keys = []
    if path.lower().endswith(".jsonl"):
        top_type = "jsonl"
        with open(path, "rb") as file:
            for line_number, line in enumerate(iter(lambda: file.readline(_JSON_LIMIT + 1), b""), 1):
                if len(line) > _JSON_LIMIT:
                    raise ValueError(f"JSONL line {line_number} exceeds 32 MiB")
                if line.strip():
                    try:
                        record = json.loads(line.decode("utf-8-sig"))
                    except ValueError as exc:
                        raise ValueError(f"Invalid JSONL at line {line_number}: {exc}") from exc
                    inspect(record)
    else:
        with open(path, "rb") as file:
            source = file.read(_JSON_LIMIT + 1)
        if len(source) > _JSON_LIMIT:
            raise ValueError("JSON preview supports files up to 32 MiB; use workspace_python for larger files")
        value = json.loads(source)
        top_type = kind(value)
        if isinstance(value, dict):
            keys = [key for key in value if len(key) <= 256][:100]
            keys_truncated = len(keys) < len(value)
        for record in value if isinstance(value, list) else [value]:
            inspect(record)
    return json.dumps(dict(path=path, topLevelType=top_type, recordCount=count,
                           topLevelKeys=keys, keysTruncated=keys_truncated,
                           fields=fields, inspectedRecords=inspected, recordTypes=record_types,
                           summaryComplete=inspected == count and not fields_truncated,
                           fieldsTruncated=fields_truncated, samples=samples,
                           previewTruncated=preview_truncated), ensure_ascii=False)


def run(request_json):
    request = json.loads(request_json)
    root = os.path.realpath(request["workspace"])
    temporary = request.get("executionTmp", request["tmp"])
    os.makedirs(temporary, exist_ok=True)
    run_dir = tempfile.mkdtemp(prefix="python-", dir=temporary)
    output_path, error_path = (os.path.join(run_dir, name) for name in ("stdout.txt", "stderr.txt"))
    output, error = _Output(output_path), _Output(error_path)
    before, before_truncated = _snapshot(root)
    exception_type, exception_line = None, None
    finder = _MatplotlibFinder()
    old_streams = sys.stdin, sys.stdout, sys.stderr
    old_argv, old_path = sys.argv, sys.path[:]
    old_cwd, old_env = os.getcwd(), dict(os.environ)
    old_main = sys.modules.get("__main__")
    old_temp = tempfile.tempdir
    code = 0
    try:
        for key in ("home", "tmp"):
            os.makedirs(request[key], exist_ok=True)
        os.environ.update(HOME=request["home"], TMPDIR=run_dir,
                          MPLCONFIGDIR=os.path.join(request["tmp"], "matplotlib"),
                          MPLBACKEND="Agg")
        tempfile.tempdir = run_dir
        os.chdir(request["cwd"])
        stdin = base64.b64decode(request["stdin"]) if request["stdin"] is not None else b""
        sys.stdin = io.TextIOWrapper(io.BytesIO(stdin), encoding="utf-8", errors="replace")
        sys.stdout, sys.stderr = output, error
        sys.meta_path.insert(0, finder)
        args = list(request["args"])
        if args and args[0] == "--":
            args.pop(0)
        if args[:2] == ["-m", "pip"]:
            workspace_packages.command(request, args[2:])
        else:
            workspace_packages.activate(request)
            with _Paths(request["workspace"], request["home"], request["tmp"]) as paths:
                if args and args[0] == "-c":
                    if len(args) < 2:
                        raise ValueError("-c requires a program")
                    source, filename, argv, search = args[1], "<string>", ["-c"] + args[2:], request["cwd"]
                elif not args or args[0] == "-":
                    source, filename = sys.stdin.read(), "<stdin>"
                    argv, search = ["-"] + args[1:], request["cwd"]
                else:
                    if args[0].startswith("-"):
                        raise ValueError("Supported Python arguments: -c PROGRAM, SCRIPT, -, or -m pip")
                    filename = os.path.abspath(paths.map(args[0]))
                    with open(filename, "rb") as script:
                        source = script.read()
                    argv, search = args, os.path.dirname(filename)
                sys.argv = argv
                sys.path.insert(0, search)
                main = types.ModuleType("__main__")
                main.__dict__.update(__builtins__=builtins, __file__=filename, __package__=None,
                                     __spec__=None, __cached__=None)
                sys.modules["__main__"] = main
                exec(compile(source, filename, "exec"), main.__dict__)
    except SystemExit as exc:
        if exc.code is None:
            code = 0
        elif isinstance(exc.code, int):
            code = exc.code
        else:
            code = 1
            error.write(str(exc.code) + "\n")
    except BaseException as exc:
        code = 1
        exception_type = type(exc).__name__
        if isinstance(exc, SyntaxError):
            exception_line = exc.lineno
        else:
            frames = traceback.extract_tb(exc.__traceback__)
            script_filename = locals().get("filename")
            source_frames = [frame for frame in frames if frame.filename == script_filename]
            if source_frames:
                exception_line = source_frames[-1].lineno
        traceback.print_exc(file=error)
        if isinstance(exc, ModuleNotFoundError):
            error.write("缺少第三方依赖时，可运行 python3 -m pip install 包名 在线安装；所有工作区共享已安装依赖。\n")
    finally:
        if finder in sys.meta_path:
            sys.meta_path.remove(finder)
        if output.file:
            output.file.close()
        if error.file:
            error.file.close()
        sys.stdin, sys.stdout, sys.stderr = old_streams
        sys.argv = old_argv
        sys.path[:] = old_path
        if old_main is None:
            sys.modules.pop("__main__", None)
        else:
            sys.modules["__main__"] = old_main
        os.chdir(old_cwd)
        os.environ.clear()
        os.environ.update(old_env)
        tempfile.tempdir = old_temp
    try:
        after, after_truncated = _snapshot(root)
        changes = _file_changes(before, after, not (before_truncated or after_truncated))
        generated = changes["createdFiles"] + changes["modifiedFiles"]
        saved_paths = {}
        if code != 0 or output.truncated or error.truncated or not (output.complete and error.complete):
            saved_root = os.path.join(root, ".tmp")
            if os.path.commonpath((root, os.path.realpath(saved_root))) != root:
                raise ValueError("/workspace/.tmp must remain inside /workspace")
            nonempty = [(name, stream) for name, stream in (("stdout", output), ("stderr", error)) if stream.file_size]
            if nonempty:
                os.makedirs(saved_root, exist_ok=True)
                saved_dir = tempfile.mkdtemp(prefix="python-", dir=saved_root)
                for name, stream in nonempty:
                    target = os.path.join(saved_dir, name + ".txt")
                    shutil.copyfile(stream.path, target)
                    saved_paths[name + "Path"] = "/workspace/" + os.path.relpath(target, root).replace(os.sep, "/")
    finally:
        shutil.rmtree(run_dir)
    return json.dumps({"exitCode": code, "stdout": output.text(), "stderr": error.text(),
                       "truncated": output.truncated or error.truncated,
                       **saved_paths,
                       "outputComplete": output.complete and error.complete,
                       "exceptionType": exception_type, "exceptionLine": exception_line,
                       "generatedFiles": generated[:500],
                       **{name: entries[:500] for name, entries in changes.items()},
                       "fileListTruncated": before_truncated or after_truncated or
                           sum(map(len, changes.values())) > 500},
                      ensure_ascii=False)
