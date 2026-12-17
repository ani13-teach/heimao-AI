import importlib
import io
import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

SOURCE = Path(__file__).resolve().parents[2] / "main/python"
sys.path.insert(0, str(SOURCE))
import workspace_packages as packages


class WorkspacePackagesTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.request = dict(home=str(self.root / "home-a"), tmp=str(self.root / "scratch"),
                            packagesRoot=str(self.root / "shared"), pythonRuntime="test-v1")
        self.original_path = sys.path[:]
        self.addCleanup(lambda: sys.path.__setitem__(slice(None), self.original_path))
        self.addCleanup(lambda: sys.modules.pop("shared_fixture", None))

    def wheel(self, version="1.0", unsafe=None):
        path = self.root / f"shared_fixture-{version}-py3-none-any.whl"
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("shared_fixture/__init__.py", f"VALUE = '{version}'\n")
            archive.writestr(f"shared_fixture-{version}.dist-info/METADATA",
                             f"Metadata-Version: 2.1\nName: shared-fixture\nVersion: {version}\n")
            if unsafe:
                archive.writestr(unsafe, "invalid")
        return path

    def install(self, version="1.0", **options):
        with patch.object(packages, "_resolve", return_value=[self.wheel(version)]):
            return packages.install(self.request, [f"shared-fixture=={version}"], **options)

    def test_default_has_no_download_or_dependency_directory(self):
        with patch.object(packages, "_download", side_effect=AssertionError("unexpected network")):
            packages.activate(self.request)
            self.assertEqual([], packages.status(self.request)["packages"])
            self.assertFalse(Path(self.request["packagesRoot"]).exists())

    def test_install_once_is_shared_across_workspaces_and_execution_cleanup(self):
        self.install()
        original = (packages._environment(self.request) / "active.json").read_bytes()
        second = dict(self.request, home=str(self.root / "home-b"), tmp=str(self.root / "other-scratch"))
        shutil.rmtree(self.request["tmp"])
        with patch.object(packages, "_resolve", side_effect=AssertionError("dependency was downloaded twice")):
            result = packages.install(second, ["shared-fixture==1.0"])
        self.assertEqual([dict(name="shared-fixture", version="1.0")], result["packages"])
        self.assertEqual(original, (packages._environment(self.request) / "active.json").read_bytes())
        packages.activate(second)
        self.assertEqual("1.0", importlib.import_module("shared_fixture").VALUE)
        self.assertEqual([], list((self.root / "other-scratch").glob("packages-*")))

    def test_new_dependency_reuses_downloaded_wheels_and_pins_existing_versions(self):
        self.install()
        cache = packages._environment(self.request) / "wheels"
        self.assertEqual(["shared_fixture-1.0-py3-none-any.whl"], [path.name for path in cache.iterdir()])
        original = next(cache.iterdir()).read_bytes()
        with patch.object(packages, "_resolve", return_value=[self.wheel()]) as resolver:
            packages.install(self.request, ["another-package"])
        self.assertIn("shared-fixture==1.0", list(resolver.call_args.args[1]))
        self.assertEqual(original, next(cache.iterdir()).read_bytes())

    def test_interrupted_or_failed_install_preserves_active_and_original_files(self):
        self.install()
        active = packages._environment(self.request) / "active.json"
        original = active.read_bytes()
        with patch.object(packages, "_resolve", side_effect=RuntimeError("network failed")):
            with self.assertRaisesRegex(RuntimeError, "network failed"):
                packages.install(self.request, ["shared-fixture==2.0"])
        self.assertEqual(original, active.read_bytes())
        with patch.object(packages, "_resolve", return_value=[self.wheel("2.0", "../escape.py")]):
            with self.assertRaisesRegex(ValueError, "Unsafe"):
                packages.install(self.request, ["shared-fixture==2.0"])
        self.assertEqual(original, active.read_bytes())
        self.assertFalse((self.root / "escape.py").exists())
        packages.activate(self.request)
        self.assertEqual("1.0", importlib.import_module("shared_fixture").VALUE)

    def test_incompatible_runtime_retains_old_packages_and_reports_repair(self):
        self.install()
        old = packages._environment(self.request)
        old_files = {str(p.relative_to(old)): p.read_bytes() for p in old.rglob("*") if p.is_file()}
        upgraded = dict(self.request, pythonRuntime="test-v2")
        with patch("sys.stderr", new_callable=io.StringIO) as stderr:
            packages.activate(upgraded)
        self.assertIn("重新安装", stderr.getvalue())
        report = packages.status(upgraded)
        self.assertEqual([], report["packages"])
        self.assertEqual("1.0", report["retainedEnvironments"][0]["packages"][0]["version"])
        self.assertEqual(old_files, {str(p.relative_to(old)): p.read_bytes() for p in old.rglob("*") if p.is_file()})

    def test_failed_commit_keeps_previous_environment_and_force_repair_retains_old(self):
        self.install()
        environment = packages._environment(self.request)
        active = environment / "active.json"
        original = active.read_bytes()
        write = packages._atomic_json
        def fail_commit(path, value):
            if path.name == "active.json":
                raise OSError("disk full")
            return write(path, value)
        with patch.object(packages, "_resolve", return_value=[self.wheel("2.0")]), patch.object(packages, "_atomic_json", side_effect=fail_commit):
            with self.assertRaisesRegex(OSError, "disk full"):
                packages.install(self.request, ["shared-fixture==2.0"])
        self.assertEqual(original, active.read_bytes())
        previous = packages._package_paths(environment, json.loads(original))[0]
        self.install(force=True)
        current = packages._package_paths(environment, json.loads(active.read_bytes()))[0]
        self.assertNotEqual(previous, current)
        self.assertTrue(Path(previous).is_dir())
        self.assertTrue(Path(current).is_dir())

    def test_rejects_urls_paths_options_and_unsafe_manifest(self):
        for requirement in ["https://example.com/a.whl", "/tmp/a.whl", "--index-url", "name @ https://example.com", "name; python_version>'3'"]:
            with self.subTest(requirement=requirement), self.assertRaises(ValueError):
                packages.install(self.request, [requirement])
        self.install()
        environment = packages._environment(self.request)
        active = environment / "active.json"
        manifest = json.loads(active.read_text())
        manifest["packages"]["shared-fixture"]["directory"] = "../../outside"
        packages._atomic_json(active, manifest)
        with self.assertRaisesRegex(ValueError, "Invalid Python dependency path"):
            packages.activate(self.request)

    def test_pip_checksum_mismatch_never_publishes_bootstrap(self):
        class Response(io.BytesIO):
            url = "https://pypi.org/test"
        target = self.root / "download.whl"
        with patch("urllib.request.urlopen", return_value=Response(b"bad wheel")):
            with self.assertRaisesRegex(ValueError, "checksum mismatch"):
                packages._download("https://pypi.org/test", target, "0" * 64)
        self.assertFalse((Path(self.request["packagesRoot"]) / "bootstrap").exists())


if __name__ == "__main__":
    unittest.main()
