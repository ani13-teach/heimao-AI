"""Host checks for adapter semantics; Android libraries/fonts are tested on device."""
import ast
import base64
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "main/python/workspace_runner.py"
sys.path.insert(0, str(SOURCE.parent))
namespace = {"__name__": "workspace_runner"}
exec(compile(SOURCE.read_text(encoding="utf-8"), str(SOURCE), "exec"), namespace)
namespace["_matplotlib"] = lambda: None


class WorkspaceRunnerHostTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.files = self.root / "files"
        self.files.mkdir()
        self.cwd = self.files / "nested"
        self.cwd.mkdir()
        self.original_cwd = os.getcwd()
        self.original_streams = sys.stdin, sys.stdout, sys.stderr
        self.original_argv = sys.argv
        self.original_path = sys.path[:]
        self.original_env = dict(os.environ)

    def execute(self, args, stdin=None):
        result = json.loads(namespace["run"](json.dumps({
            "args": args, "stdin": None if stdin is None else base64.b64encode(stdin).decode(),
            "workspace": str(self.files), "cwd": str(self.cwd),
            "home": str(self.root / "home"), "tmp": str(self.root / "tmp"),
            "packagesRoot": str(self.root / "shared-packages"),
        })))
        self.assertEqual(self.original_cwd, os.getcwd())
        self.assertEqual(self.original_streams, (sys.stdin, sys.stdout, sys.stderr))
        self.assertIs(self.original_argv, sys.argv)
        self.assertEqual(self.original_path, sys.path)
        self.assertEqual(self.original_env, dict(os.environ))
        return result

    def test_program_args_stdin_and_aliases(self):
        result = self.execute(["-c", """
import os, sys, io
assert sys.argv == ['-c', 'argument']
assert sys.stdin.read() == 'input'
with open(file='/workspace/out.txt', mode='w') as f: f.write('ok')
assert io.open('/workspace/out.txt').read() == 'ok'
open('/root/home.txt', 'w').close()
open('/tmp/temp.txt', 'w').close()
assert os.stat('/workspace/out.txt').st_size == 2
assert isinstance(os.listdir(), list)
print('ok')
""", "argument"], b"input")
        self.assertEqual(0, result["exitCode"], result["stderr"])
        self.assertEqual("ok\n", result["stdout"])
        self.assertTrue((self.root / "home/home.txt").exists())
        self.assertTrue((self.root / "tmp/temp.txt").exists())

    def test_script_and_stdin_program(self):
        (self.cwd / "script.py").write_text("import sys; print(sys.argv[1])", encoding="utf-8")
        result = self.execute(["script.py", "value"])
        self.assertEqual(0, result["exitCode"], result["stderr"])
        self.assertEqual("value\n", result["stdout"])
        self.assertEqual("stdin\n", self.execute([], b"print('stdin')")["stdout"])
        self.assertEqual("dash\n", self.execute(["-"], b"print('dash')")["stdout"])

    def test_error_exit_and_bounded_streams(self):
        self.assertIn("ValueError: expected", self.execute(["-c", "raise ValueError('expected')"])["stderr"])
        self.assertEqual(7, self.execute(["-c", "raise SystemExit(7)"])["exitCode"])
        self.assertEqual(1, self.execute(["-c"])["exitCode"])
        result = self.execute(["-c", "import sys; print('x'*300000); sys.stderr.buffer.write(b'e'*300000)"])
        self.assertEqual(128 * 1024, len(result["stdout"]))
        self.assertEqual(128 * 1024, len(result["stderr"]))
        self.assertTrue(result["truncated"])

    def test_errors_include_source_type_and_line(self):
        result = self.execute(["-"], b"value = 1\nraise ValueError('expected')\n")
        self.assertEqual("ValueError", result["exceptionType"])
        self.assertEqual(2, result["exceptionLine"])
        syntax = self.execute(["-"], b"value =\n")
        self.assertEqual("SyntaxError", syntax["exceptionType"])
        self.assertEqual(1, syntax["exceptionLine"])

    def test_truncated_streams_have_complete_readable_copies(self):
        result = self.execute(["-c", "import sys; print('中'*150000); sys.stderr.write('error'*40000)"])
        self.assertTrue(result["truncated"])
        self.assertTrue(result["outputComplete"])
        for key, expected in (("stdoutPath", "中" * 150000 + "\n"), ("stderrPath", "error" * 40000)):
            self.assertTrue(result[key].startswith("/workspace/.tmp/python-"))
            local = self.files / result[key].removeprefix("/workspace/")
            self.assertEqual(expected, local.read_text(encoding="utf-8"))
        second = self.execute(["-c", "print('next')"])
        self.assertNotIn("stdoutPath", second)
        self.assertEqual(expected, local.read_text(encoding="utf-8"))

    def test_disk_limit_is_explicit_and_keeps_valid_utf8(self):
        original = namespace["_FILE_LIMIT"]
        namespace["_FILE_LIMIT"] = 17
        try:
            result = self.execute(["-c", "print('中'*100)"])
            self.assertFalse(result["outputComplete"])
            saved = self.files / result["stdoutPath"].removeprefix("/workspace/")
            self.assertLessEqual(saved.stat().st_size, 17)
            self.assertEqual("中" * 5, saved.read_text(encoding="utf-8"))
        finally:
            namespace["_FILE_LIMIT"] = original

    def test_reports_created_and_modified_files_and_keeps_originals(self):
        original = self.files / "original.csv"
        original.write_text("item,value\na,1\n", encoding="utf-8")
        (self.files / "updated.txt").write_text("before", encoding="utf-8")
        result = self.execute(["-c", """
from pathlib import Path
import tempfile
with open('/workspace/result.csv', 'w', encoding='utf-8') as file: file.write('total\\n1\\n')
with open('/workspace/updated.txt', 'w', encoding='utf-8') as file: file.write('after is longer')
with tempfile.NamedTemporaryFile(delete=False) as file:
    assert '/tmp/python-' in file.name.replace('\\\\', '/')
"""])
        self.assertEqual(0, result["exitCode"], result["stderr"])
        self.assertEqual({"/workspace/result.csv", "/workspace/updated.txt"}, set(result["generatedFiles"]))
        self.assertEqual(["/workspace/result.csv"], result["createdFiles"])
        self.assertEqual(["/workspace/updated.txt"], result["modifiedFiles"])
        self.assertFalse(result["fileListTruncated"])
        self.assertEqual("item,value\na,1\n", original.read_text(encoding="utf-8"))

    def test_simple_program_does_not_load_matplotlib(self):
        calls = []
        original = namespace["_matplotlib"]
        namespace["_matplotlib"] = lambda: calls.append(True)
        try:
            result = self.execute(["-c", "import csv, json; print('ok')"])
            self.assertEqual("", result["stderr"])
            self.assertEqual([], calls)
        finally:
            namespace["_matplotlib"] = original

    def test_csv_preview_counts_quoted_records_and_missing_values(self):
        path = self.files / "data.csv"
        path.write_text('\ufeffname,cached\n"two\nlines",0\nempty,\n', encoding="utf-8", newline="")
        result = json.loads(namespace["preview_csv"](json.dumps({"path": str(path), "rows": 5, "delimiter": ","})))
        self.assertEqual(["name", "cached"], result["header"])
        self.assertEqual(2, result["rowCount"])
        self.assertEqual([["two\nlines", "0"], ["empty", ""]], result["rows"])
        self.assertFalse(result["previewTruncated"])
        path.write_text("a;b\n1;2\n", encoding="utf-8")
        result = json.loads(namespace["preview_csv"](json.dumps({"path": str(path), "rows": 0, "delimiter": ";"})))
        self.assertEqual(1, result["rowCount"])
        self.assertEqual([], result["rows"])

    def test_plotting_setup_is_deferred_until_matplotlib_import(self):
        package = self.cwd / "matplotlib"
        package.mkdir()
        (package / "__init__.py").write_text("ready = True", encoding="utf-8")
        (package / "data.txt").write_text("resource", encoding="utf-8")
        calls = []
        original = namespace["_matplotlib"]
        previous_module = sys.modules.pop("matplotlib", None)
        namespace["_matplotlib"] = lambda: calls.append(True)
        try:
            result = self.execute(["-c", "import matplotlib, pkgutil; assert matplotlib.ready; assert pkgutil.get_data('matplotlib', 'data.txt') == b'resource'"])
            self.assertEqual(0, result["exitCode"], result["stderr"])
            self.assertEqual([True], calls)
        finally:
            namespace["_matplotlib"] = original
            sys.modules.pop("matplotlib", None)
            if previous_module is not None:
                sys.modules["matplotlib"] = previous_module

    def test_two_csv_files_can_be_analyzed_and_result_reopened(self):
        (self.files / "first.csv").write_text("model,tokens,cache_write\na,10,0\nb,20,\n", encoding="utf-8")
        (self.files / "second.csv").write_text("model,tokens\na,30\nb,40\n", encoding="utf-8")
        result = self.execute(["-"], b"""
import csv, json
records, totals, missing, zero = [], {}, 0, 0
for name in ['first.csv', 'second.csv']:
    with open('/workspace/' + name, newline='', encoding='utf-8') as file:
        records.extend(csv.DictReader(file))
for record in records:
    totals[record['model']] = totals.get(record['model'], 0) + int(record['tokens'])
    missing += 'cache_write' not in record
    zero += record.get('cache_write') == '0'
assert sum(totals.values()) == sum(int(row['tokens']) for row in records)
with open('/workspace/result.json', 'w', encoding='utf-8') as file:
    json.dump(dict(rows=len(records), totals=totals, missing=missing, zero=zero), file)
with open('/workspace/result.json', encoding='utf-8') as file:
    print(file.read())
""")
        self.assertEqual(0, result["exitCode"], result["stderr"])
        report = json.loads(result["stdout"])
        self.assertEqual(dict(rows=4, totals={"a": 40, "b": 60}, missing=2, zero=1), report)
        self.assertEqual(["/workspace/result.json"], result["generatedFiles"])
        self.assertEqual(report, json.loads((self.files / "result.json").read_text(encoding="utf-8")))

    def test_success_cleans_scratch_and_does_not_create_workspace_logs(self):
        for _ in range(3):
            result = self.execute(["-c", "import tempfile; tempfile.NamedTemporaryFile(delete=False).write(b'scratch'); print('ok')"])
            self.assertNotIn("stdoutPath", result)
            self.assertNotIn("stderrPath", result)
        self.assertFalse((self.files / ".tmp").exists())
        self.assertEqual([], list((self.root / "tmp").glob("python-*")))

    def test_retained_failure_and_long_output_skip_empty_stream_files(self):
        failed = self.execute(["-c", "raise ValueError('expected')"])
        self.assertNotIn("stdoutPath", failed)
        self.assertTrue((self.files / failed["stderrPath"].removeprefix("/workspace/")).is_file())
        long = self.execute(["-c", "print('x'*200000)"])
        self.assertNotIn("stderrPath", long)
        saved = self.files / long["stdoutPath"].removeprefix("/workspace/")
        self.assertEqual(["stdout.txt"], [path.name for path in saved.parent.iterdir()])

    def test_moves_and_deletions_are_distinguished_from_artifacts(self):
        (self.files / "original.csv").write_text("original", encoding="utf-8")
        (self.files / "deleted.txt").write_text("delete", encoding="utf-8")
        result = self.execute(["-c", """
import os, shutil
os.mkdir('/workspace/archive')
shutil.move('/workspace/original.csv', '/workspace/archive/original.csv')
os.remove('/workspace/deleted.txt')
open('/workspace/new.txt', 'w').write('new')
"""])
        self.assertEqual(0, result["exitCode"], result["stderr"])
        self.assertEqual(["/workspace/new.txt"], result["createdFiles"])
        self.assertEqual([], result["modifiedFiles"])
        self.assertEqual(["/workspace/new.txt"], result["generatedFiles"])
        self.assertEqual([dict(source="/workspace/original.csv", target="/workspace/archive/original.csv")], result["movedFiles"])
        self.assertEqual(["/workspace/deleted.txt"], result["deletedFiles"])

    def preview_json(self, filename, content, rows=5):
        path = self.files / filename
        path.write_text(content, encoding="utf-8")
        return json.loads(namespace["preview_json"](json.dumps(dict(path=str(path), rows=rows))))

    def test_json_preview_preserves_missing_null_zero_and_boolean(self):
        result = self.preview_json("data.json", '[{"值":0,"flag":false},{"值":null},{"flag":true}]')
        self.assertEqual("array", result["topLevelType"])
        self.assertEqual(3, result["recordCount"])
        self.assertEqual(dict(present=2, types=dict(integer=1, null=1)), result["fields"]["值"])
        self.assertEqual(dict(present=2, types=dict(boolean=2)), result["fields"]["flag"])
        self.assertTrue(result["summaryComplete"])
        self.assertEqual(3, len(result["samples"]))

    def test_json_object_scalar_empty_and_jsonl_preview(self):
        obj = self.preview_json("object.json", '{"items":[1,2],"name":"中"}')
        self.assertEqual("object", obj["topLevelType"])
        self.assertEqual(["items", "name"], obj["topLevelKeys"])
        self.assertEqual(1, obj["recordCount"])
        self.assertEqual(0, self.preview_json("empty.json", "[]")["recordCount"])
        self.assertEqual("null", self.preview_json("scalar.json", "null")["topLevelType"])
        lines = self.preview_json("data.JSONL", '\ufeff{"a":1}\n\n{"a":"x"}\nfalse\n', rows=0)
        self.assertEqual("jsonl", lines["topLevelType"])
        self.assertEqual(3, lines["recordCount"])
        self.assertEqual([], lines["samples"])
        self.assertEqual(dict(integer=1, string=1), lines["fields"]["a"]["types"])
        with self.assertRaisesRegex(ValueError, "line 2"):
            self.preview_json("invalid.jsonl", '{}\ninvalid\n')
        with self.assertRaises(ValueError):
            self.preview_json("invalid.json", "{")

    def test_json_summary_and_samples_have_explicit_limits(self):
        result = self.preview_json("many.jsonl", "\n".join(json.dumps(dict(a=i)) for i in range(1002)))
        self.assertEqual(1002, result["recordCount"])
        self.assertEqual(1000, result["inspectedRecords"])
        self.assertFalse(result["summaryComplete"])
        large = self.preview_json("large.json", json.dumps([dict(text="x" * 7000)]))
        self.assertTrue(large["previewTruncated"])
        self.assertEqual([], large["samples"])
        wide = self.preview_json("wide.json", json.dumps({str(i): i for i in range(101)}))
        self.assertTrue(wide["fieldsTruncated"])
        self.assertTrue(wide["keysTruncated"])
        self.assertEqual(100, len(wide["fields"]))

    def test_json_size_limits_are_checked_before_parsing(self):
        original = namespace["_JSON_LIMIT"]
        namespace["_JSON_LIMIT"] = 32
        try:
            with self.assertRaisesRegex(ValueError, "up to 32 MiB"):
                self.preview_json("large.json", json.dumps(["x" * 40]))
            with self.assertRaisesRegex(ValueError, "line 1 exceeds"):
                self.preview_json("large.jsonl", json.dumps(dict(value="x" * 40)))
        finally:
            namespace["_JSON_LIMIT"] = original

    def test_ast(self):
        ast.parse(SOURCE.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
