@echo off
setlocal
chcp 65001 >nul
set "PYTHONUTF8=1"
set "PYTHONIOENCODING=utf-8"
set "PYTHONDONTWRITEBYTECODE=1"
python -c "import sys; from pathlib import Path; __file__=sys.argv[1]; sys.argv=sys.argv[1:]; exec(compile(Path(__file__).read_text(encoding='utf-8').split('#'+'==PYTHON==',1)[1],__file__,'exec'))" "%~f0" %*
set "release_exit=%errorlevel%"
if not "%HEIMAO_RELEASE_NO_PAUSE%"=="1" pause
exit /b %release_exit%
#==PYTHON==
import argparse
import contextlib
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from datetime import datetime

ROOT = Path(__file__).resolve().parent
DELIVERIES = ROOT.parent / "deliveries"
OFFICIAL_CERT = "a886a7c8dcb54e44df24ba8f79f14dd1325448b0614e329986c558f855bae2c7"
PACKAGE = "me.rerere.rikkahub"


def run(args, env=None, live=False, cwd=None):
    result = subprocess.run([str(x) for x in args], cwd=cwd or ROOT, env=env,
                            stdout=None if live else subprocess.PIPE,
                            stderr=subprocess.STDOUT, encoding="utf-8", errors="replace")
    if result.returncode:
        # 外部工具的输出可能含本地凭据；仅将构建过程直接显示在当前窗口。
        raise RuntimeError(f"{Path(str(args[0])).name} 执行失败，退出码 {result.returncode}")
    return result.stdout or ""


def properties(path):
    result = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if not line.strip() or line.lstrip().startswith(("#", "!")):
            continue
        match = re.match(r"\s*([^=:\s]+)\s*[=:]\s*(.*)", line)
        if match:
            def unescape(m):
                value = m[1]
                if value.startswith("u"):
                    return chr(int(value[1:], 16))
                return {"n": "\n", "r": "\r", "t": "\t", "f": "\f"}.get(value, value)
            result[match[1]] = re.sub(r"\\(u[0-9a-fA-F]{4}|.)", unescape, match[2])
    return result


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def versions(data):
    codes = list(re.finditer(rb"(?m)^(\s*versionCode\s*=\s*)(\d+)(\s*)$", data))
    names = list(re.finditer(rb'(?m)^(\s*versionName\s*=\s*)"(\d+\.\d+\.\d+)"(\s*)$', data))
    if len(codes) != 1 or len(names) != 1:
        raise RuntimeError("版本配置格式已变化，请检查 app/build.gradle.kts")
    code = int(codes[0][2]) + 1
    parts = [int(x) for x in names[0][2].split(b".")]
    parts[-1] += 1
    name = ".".join(map(str, parts))
    if code > 2100000000:
        raise RuntimeError("versionCode 已达到 Android 上限")
    updated = data
    for match, replacement in sorted([(codes[0], str(code).encode()),
                                        (names[0], name.encode())], key=lambda x: x[0].start(2), reverse=True):
        updated = updated[:match.start(2)] + replacement + updated[match.end(2):]
    return code, name, updated


@contextlib.contextmanager
def project_lock():
    from ctypes import wintypes
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
    kernel.CreateMutexW.restype = wintypes.HANDLE
    kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    kernel.ReleaseMutex.argtypes = [wintypes.HANDLE]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    key = hashlib.sha256(str(ROOT).lower().encode()).hexdigest()
    handle = kernel.CreateMutexW(None, False, "Local\\HeimaoRelease-" + key)
    if not handle:
        raise RuntimeError("无法创建打包锁")
    acquired = False
    try:
        acquired = kernel.WaitForSingleObject(handle, 0) in (0, 0x80)
        if not acquired:
            raise RuntimeError("本项目已有一键打包任务在运行")
        yield
    finally:
        if acquired:
            kernel.ReleaseMutex(handle)
        kernel.CloseHandle(handle)


def preflight():
    for item in ("gradlew.bat", "local.properties", "app/google-services.json", ".python-version"):
        if not (ROOT / item).is_file():
            raise RuntimeError(f"缺少文件：{item}")
    env = os.environ.copy()
    props = properties(ROOT / "local.properties")
    for key in ("sdk.dir", "storeFile", "storePassword", "keyAlias", "keyPassword"):
        if not props.get(key):
            raise RuntimeError(f"local.properties 缺少配置：{key}")
    java = shutil.which("java")
    candidates = [Path(env["JAVA_HOME"])] if env.get("JAVA_HOME") else []
    if java:
        candidates.append(Path(java).resolve().parent.parent)
    for home in candidates:
        if (home / "bin/javac.exe").is_file() and re.search(
                r'version "21[.\"]', run([home / "bin/java.exe", "-version"])):
            env["JAVA_HOME"] = str(home)
            break
    else:
        raise RuntimeError("未找到 JDK 21，请检查 JAVA_HOME")
    sdk = Path(props["sdk.dir"])
    env["ANDROID_HOME"] = env["ANDROID_SDK_ROOT"] = str(sdk)
    env["PATH"] = str(Path(env["JAVA_HOME"]) / "bin") + os.pathsep + env.get("PATH", "")
    tools = sorted((p for p in (sdk / "build-tools").glob("*")
                    if re.fullmatch(r"\d+(\.\d+)+", p.name)),
                   key=lambda p: tuple(map(int, p.name.split("."))), reverse=True)
    build_tools = next((p for p in tools if all((p / n).is_file() for n in
                       ("aapt.exe", "apksigner.bat", "zipalign.exe"))), None)
    if not build_tools:
        raise RuntimeError("Android SDK 缺少 aapt、apksigner 或 zipalign")
    python = env.get("HEIMAO_BUILD_PYTHON") or props.get("python.executable", "python")
    expected = (ROOT / ".python-version").read_text().strip()
    if run([python, "-c", "import platform; print(platform.python_version())"]).strip() != expected:
        raise RuntimeError(f"构建 Python 必须为 {expected}，请检查 python.executable")
    store = Path(props["storeFile"])
    if not store.is_absolute():
        store = ROOT / "app" / store
    if not store.is_file():
        raise RuntimeError("正式签名文件不存在，请检查 storeFile")
    cert_env = env.copy()
    cert_env["HEIMAO_STORE_PASSWORD"] = props["storePassword"]
    certificate = run([Path(env["JAVA_HOME"]) / "bin/keytool.exe", "-exportcert", "-rfc",
                       "-keystore", store, "-alias", props["keyAlias"],
                       "-storepass:env", "HEIMAO_STORE_PASSWORD"], env=cert_env)
    import base64
    match = re.search(r"-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", certificate, re.S)
    if not match or hashlib.sha256(base64.b64decode(match[1])).hexdigest() != OFFICIAL_CERT:
        raise RuntimeError("签名证书与现有正式版不一致，已停止打包")
    processes = run(["powershell.exe", "-NoProfile", "-Command",
                     "$ErrorActionPreference='Stop'; @(Get-CimInstance Win32_Process | "
                     "Where-Object { $_.Name -match '^java(w)?\\.exe$' -and "
                     "$_.CommandLine -match 'GradleWrapperMain|GradleMain' }).Count"])
    if processes.strip() != "0":
        raise RuntimeError("已有 Gradle 编译任务在运行，请等它结束后再试")
    status = run([ROOT / "gradlew.bat", "--status", "--console=plain"], env=env)
    if re.search(r"\b(BUSY|CANCELED|STOPPING)\b", status):
        raise RuntimeError("Gradle 后台进程正在处理任务，请等它结束后再试")
    return env, build_tools, python, store


def source_digest(store):
    result = subprocess.run(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                            cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    paths = {ROOT / os.fsdecode(p) for p in result.stdout.split(b"\0") if p}
    paths.update([ROOT / "local.properties", ROOT / "app/google-services.json", store])
    digest = hashlib.sha256()
    for path in sorted(paths, key=str):
        digest.update(str(path).encode("utf-8"))
        digest.update((sha256(path) if path.is_file() else "<deleted>").encode())
    return digest.hexdigest()


def verify_apk(apk, code, name, tools, env):
    if not apk.is_file() or apk.stat().st_size == 0:
        raise RuntimeError("没有生成有效的 APK")
    badging = run([tools / "aapt.exe", "dump", "badging", apk], env=env)
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if not package or package.groups() != (PACKAGE, str(code), name):
        raise RuntimeError("APK 包名或版本与本次构建不符")
    native = re.search(r"^native-code:\s*(.*)$", badging, re.M)
    if not native or re.findall(r"'([^']+)'", native[1]) != ["arm64-v8a"]:
        raise RuntimeError("APK 架构校验失败，必须只包含 ARM64")
    if re.search(r"^application-debuggable", badging, re.M):
        raise RuntimeError("APK 为可调试版本，已停止交付")
    signature = run([tools / "apksigner.bat", "verify", "--verbose", "--print-certs", apk], env=env)
    certs = re.findall(r"certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", signature)
    if {c.lower() for c in certs} != {OFFICIAL_CERT}:
        raise RuntimeError("APK 正式签名校验失败")
    run([tools / "zipalign.exe", "-c", "-P", "16", "-v", "4", apk], env=env)
    with zipfile.ZipFile(apk) as archive:
        if archive.testzip() is not None:
            raise RuntimeError("APK 文件完整性校验失败")
    return sha256(apk)


def publish(apk, name, code, digest, source):
    DELIVERIES.mkdir(exist_ok=True)
    filename = f"HeimaoAI-{name}-release-arm64.apk"
    names = [filename + ".sha256", filename.removesuffix(".apk") + ".build.txt", filename]
    if any((DELIVERIES / n).exists() for n in names):
        raise RuntimeError("交付目录已存在同版本文件，已停止；旧包未覆盖")
    published = []
    try:
        with tempfile.TemporaryDirectory(prefix=".heimao-release-", dir=DELIVERIES) as staging:
            stage = Path(staging)
            shutil.copyfile(apk, stage / filename)
            if sha256(stage / filename) != digest:
                raise RuntimeError("复制后的 APK 校验失败")
            (stage / names[0]).write_text(f"{digest}  {filename}\n", encoding="utf-8")
            branch = run(["git", "branch", "--show-current"]).strip()
            commit = run(["git", "rev-parse", "HEAD"]).strip()
            dirty = bool(run(["git", "status", "--porcelain"]).strip())
            record = [f"源码：{ROOT}", f"分支：{branch}", f"提交：{commit}",
                      "工作树：" + ("包含未提交修改" if dirty else "干净"),
                      f"版本：{name} ({code})", f"文件：{filename}",
                      f"大小：{apk.stat().st_size} 字节", f"包名：{PACKAGE}", "架构：arm64-v8a",
                      f"SHA-256：{digest}", f"签名 SHA-256：{OFFICIAL_CERT}",
                      f"源码指纹：{source}", "构建结果：成功", "签名连续性：通过",
                      "构建期间源码一致性：通过", "APK 完整性：通过", "16KB 对齐：通过",
                      f"校验时间：{datetime.now().astimezone().isoformat(timespec='seconds')}"]
            (stage / names[1]).write_text("\n".join(record) + "\n", encoding="utf-8")
            # 先写校验与记录，APK 最后出现；失败时清理本次已写出的文件。
            for n in names:
                os.rename(stage / n, DELIVERIES / n)
                published.append(DELIVERIES / n)
    except BaseException:
        for path in reversed(published):
            path.unlink()
        raise
    return DELIVERIES / filename


def cleanup_old_packages(current):
    pattern = re.compile(r"HeimaoAI-(\d+\.\d+\.\d+)-release-arm64(\.apk(?:\.sha256|\.build\.txt)?|\.build\.txt)\Z")
    current_match = pattern.fullmatch(current.name)
    current_version = tuple(map(int, current_match[1].split(".")))
    obsolete = []
    for path in DELIVERIES.iterdir():
        match = pattern.fullmatch(path.name)
        if not match or not path.is_file() or match[1] == current_match[1]:
            continue
        if tuple(map(int, match[1].split("."))) > current_version:
            raise RuntimeError(f"新包已保存：{current}；交付目录出现更高版本，已停止清理")
        obsolete.append(path)
    removed = 0
    size = 0
    for path in obsolete:
        try:
            length = path.stat().st_size
            path.unlink()
        except OSError as error:
            raise RuntimeError(f"新包已保存：{current}；旧文件清理失败：{path.name}") from error
        removed += 1
        size += length
    return removed, size


def main():
    parser = argparse.ArgumentParser(description="编译并交付黑猫 AI 正式安装包")
    parser.add_argument("--check", action="store_true", help="仅检查环境，不改版本、不编译")
    args = parser.parse_args()
    with project_lock():
        print("检查编译环境和正式签名……", flush=True)
        env, tools, python, store = preflight()
        config = ROOT / "app/build.gradle.kts"
        before = config.read_bytes()
        code, name, updated = versions(before)
        if args.check:
            print(f"检查通过。下次打包版本：{name} ({code})；本次未改版本、未编译。")
            return
        print(f"开始编译正式版 {name} ({code})，单任务运行；请勿同时修改源码。", flush=True)
        if config.read_bytes() != before:
            raise RuntimeError("版本配置已被其他任务修改，请重新运行")
        config.write_bytes(updated)
        # 开始打包后保留已递增的版本，失败重试也使用新版本号。
        source = source_digest(store)
        env["CMAKE_BUILD_PARALLEL_LEVEL"] = "1"
        env["OMP_NUM_THREADS"] = "1"
        with tempfile.TemporaryDirectory(prefix="heimao-build-") as temp:
            init = Path(temp) / "native-jobs.gradle"
            init.write_text("""allprojects { p ->
    ['com.android.library', 'com.android.application'].each { id ->
        p.plugins.withId(id) {
            p.extensions.getByName('android').defaultConfig.externalNativeBuild.cmake.arguments.addAll([
                '-DCMAKE_JOB_POOLS=heimao=1', '-DCMAKE_JOB_POOL_COMPILE=heimao', '-DCMAKE_JOB_POOL_LINK=heimao'])
        }
    }
}
""", encoding="utf-8")
            run([ROOT / "gradlew.bat", ":app:assembleRelease", "--console=plain", "--no-daemon",
                 "--max-workers=1", "--no-parallel", "--no-configuration-cache", "--init-script", init,
                 "-PtargetAbis=arm64-v8a", f"-PbuildPython={python}",
                 "-Pkotlin.compiler.execution.strategy=in-process",
                 "-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8 -XX:ActiveProcessorCount=1"],
                env=env, live=True)
        if source_digest(store) != source:
            raise RuntimeError("编译期间源码或配置发生变化，本次 APK 未放入交付目录")
        output = ROOT / "app/build/outputs/apk/release"
        metadata = json.loads((output / "output-metadata.json").read_text(encoding="utf-8"))
        elements = metadata.get("elements", [])
        if metadata.get("variantName") != "release" or metadata.get("applicationId") != PACKAGE or len(elements) != 1:
            raise RuntimeError("Release 输出信息不符合预期")
        element = elements[0]
        if element.get("versionCode") != code or element.get("versionName") != name:
            raise RuntimeError("构建输出仍是旧版本，本次未交付")
        apk = (output / element["outputFile"]).resolve()
        if apk.parent != output.resolve():
            raise RuntimeError("APK 输出路径超出 Release 目录")
        print("编译完成，校验版本、架构、签名、完整性和对齐……", flush=True)
        digest = verify_apk(apk, code, name, tools, env)
        if source_digest(store) != source:
            raise RuntimeError("校验期间源码或配置发生变化，本次未交付")
        result = publish(apk, name, code, digest, source)
        removed, size = cleanup_old_packages(result)
        print(f"完成：{result}\nSHA-256：{digest}\n已清理旧文件：{removed} 个，{size} 字节。", flush=True)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\n打包已取消。", file=sys.stderr)
        sys.exit(130)
    except Exception as error:
        print(f"\n失败：{error}", file=sys.stderr)
        sys.exit(1)
