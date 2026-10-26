# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Persistent user files and console durability through the actual authored runner."""
import json
import logging
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SOURCE_DIRECTORY = Path(__file__).resolve().parents[2] / "main" / "python"
sys.path.insert(0, str(SOURCE_DIRECTORY))
from macrion_authored_program import run_project, run_source
from macrion_run_files import RuntimePaths
from test_macrion_authored_program import Bridge, Output


class RunFileTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.data = self.root / "data"
        self.data.mkdir()
        self.output = Output()
        self.log = None

    def metadata(self, name="run_1"):
        self.log = self.root / "logs" / name
        self.log.mkdir(parents=True)
        return dict(id="run-files", name="Run files", revision=1, targets=[], settings={},
            runtimeFiles=dict(dataDir=str(self.data), logDir=str(self.log)))

    def run_code(self, source, name="run_1"):
        return run_source(source, json.dumps(self.metadata(name)), self.output, Bridge())

    def test_paths_are_paths_and_user_json_survives_independent_runs(self):
        source = '''import json
from pathlib import Path
assert isinstance(macro.data_dir, Path)
assert isinstance(macro.log_dir, Path)
assert isinstance(macro.log_file, Path)
state = macro.data_dir / "state.json"
count = json.loads(state.read_text()) if state.exists() else 0
state.write_text(json.dumps(count + 1))
macro.report(count + 1)
'''
        self.assertEqual("completed", self.run_code(source)["status"], self.output.errors)
        first_log = self.log
        self.assertEqual("completed", self.run_code(source, "run_2")["status"], self.output.errors)
        self.assertEqual(2, json.loads((self.data / "state.json").read_text()))
        self.assertEqual(["1", "2"], self.output.messages)
        self.assertNotEqual(first_log, self.log)
        self.assertEqual("1\n", (first_log / "console.log").read_text())
        self.assertEqual("2\n", (self.log / "console.log").read_text())

    def test_report_print_stderr_and_standard_logging_reach_console_and_overlay(self):
        result = self.run_code('''import logging, sys
print("printed café 😀")
sys.stderr.write("stderr line\\n")
logging.basicConfig(level=logging.INFO, format="%(levelname)s:%(message)s")
logging.getLogger("macro_test").info("logged")
macro.report("reported")
''')
        self.assertEqual("completed", result["status"], self.output.errors)
        expected = ["printed café 😀", "stderr line", "INFO:logged", "reported"]
        self.assertEqual(expected, self.output.messages)
        self.assertEqual("\n".join(expected) + "\n", (self.log / "console.log").read_text())

    def test_custom_python_file_handler_uses_the_run_log_directory(self):
        result = self.run_code('''import logging
logging.basicConfig(filename=macro.log_dir / "custom.log", level=logging.INFO, format="%(message)s")
logging.info("custom event")
''')
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertEqual("custom event\n", (self.log / "custom.log").read_text())

    def test_partial_stdout_is_visible_on_disk_before_flush_or_return(self):
        result = self.run_code('''import sys
sys.stdout.write("partial")
assert macro.log_file.read_text() == "partial"
''')
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertEqual("partial", (self.log / "console.log").read_text())
        self.assertEqual(["partial"], self.output.messages)

    def test_script_errors_are_saved_before_the_host_is_asked_to_terminate_the_worker(self):
        original_error = self.output.error
        seen = []

        def inspect_error(detail):
            seen.append((self.log / "console.log").read_text())
            original_error(detail)

        self.output.error = inspect_error
        result = self.run_code("print('before error')\nraise ValueError('failure marker')\n")
        self.assertEqual("error", result["status"])
        self.assertEqual(1, len(self.output.errors))
        self.assertIn("before error", seen[0])
        self.assertIn("ValueError: failure marker", seen[0])

    def test_stop_preserves_explicitly_written_data_and_previous_console_entries(self):
        result = self.run_code('''(macro.data_dir / 'state.txt').write_text('saved')
print('before stop')
macro.stop_macro()
(macro.data_dir / 'state.txt').write_text('overwritten after Stop')
print('unexpected output after Stop')
''')
        self.assertEqual("stopped", result["status"], self.output.errors)
        self.assertEqual("saved", (self.data / "state.txt").read_text())
        self.assertEqual("before stop\n", (self.log / "console.log").read_text())

    def test_helpers_share_paths_and_managed_peers_write_complete_reports(self):
        metadata = self.metadata()
        sources = self.root / "sources"
        sources.mkdir()
        (sources / "program.py").write_text('''import helper
def work(name):
    for index in range(10):
        macro.report(f"{name}:{index}")
macro.start_routine("First", work, "first")
macro.start_routine("Second", work, "second")
''')
        (sources / "helper.py").write_text("(macro.data_dir / 'helper.txt').write_text('shared')\n")
        result = run_project(str(sources), json.dumps(metadata), self.output, Bridge())
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertEqual("shared", (self.data / "helper.txt").read_text())
        self.assertCountEqual([f"{name}:{index}" for name in ("first", "second") for index in range(10)],
            (self.log / "console.log").read_text().splitlines())

    def test_log_rotation_is_bounded_and_preserves_utf8_and_recent_output(self):
        with patch("macrion_run_files.MAX_CONSOLE_BYTES", 64):
            result = self.run_code("print('😀' * 80 + 'TAIL')\n")
        self.assertEqual("completed", result["status"], self.output.errors)
        files = [path for path in self.log.iterdir() if path.name.startswith("console.log")]
        self.assertLessEqual(len(files), 3)
        for path in files:
            self.assertLessEqual(path.stat().st_size, 64)
            path.read_text(encoding="utf-8", errors="strict")
        text = "".join(path.read_text() for path in sorted(files, key=lambda p: p.name, reverse=True))
        self.assertTrue(text.endswith("TAIL\n"), text)

    def test_one_huge_print_has_a_bounded_preview_instead_of_flooding_the_host(self):
        result = self.run_code("print('x' * 100_000)\n")
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertLessEqual(len(self.output.messages), 6)
        self.assertTrue(any("preview shortened" in message for message in self.output.messages))
        self.assertEqual(100_001, (self.log / "console.log").stat().st_size)

    def test_log_io_failure_warns_once_without_crashing_or_losing_host_output(self):
        metadata = self.metadata()
        with patch("pathlib.Path.open", side_effect=OSError("No space left")):
            result = run_source("print('still runs')\nmacro.report('done')\n", json.dumps(metadata), self.output, Bridge())
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertEqual(1, sum("logging unavailable" in message for message in self.output.messages))
        self.assertIn("still runs", self.output.messages)
        self.assertIn("done", self.output.messages)

    def test_streams_and_root_logging_configuration_are_restored_after_errors(self):
        root = logging.getLogger()
        before = sys.stdout, sys.stderr, root.handlers[:], root.level, root.filters[:], root.disabled
        result = self.run_code("import logging\nlogging.basicConfig(level=logging.DEBUG)\nraise ValueError('expected')\n")
        self.assertEqual("error", result["status"])
        self.assertEqual(before, (sys.stdout, sys.stderr, root.handlers[:], root.level, root.filters[:], root.disabled))

    def test_malformed_paths_fail_before_any_authored_execution(self):
        metadata = self.metadata()
        valid = metadata["runtimeFiles"]
        for paths in (None, {}, dict(valid, extra=1), dict(valid, dataDir="relative"),
                      dict(valid, dataDir=False), dict(valid, logDir=str(self.data)),
                      dict(valid, logDir=str(self.root / "missing"))):
            metadata["runtimeFiles"] = paths
            with self.subTest(paths=paths):
                self.assertEqual("error", run_source("macro.report('ran')", json.dumps(metadata), self.output, Bridge())["status"])
        self.assertEqual([], self.output.messages)

    def test_abrupt_process_exit_keeps_already_written_console_text(self):
        metadata = self.metadata()
        script = f'''import sys, os
sys.path.insert(0, {str(SOURCE_DIRECTORY)!r})
from macrion_run_files import RunConsole, RuntimePaths
class Output:
    def write(self, text): pass
    def error(self, text): pass
with RunConsole(RuntimePaths.from_metadata({metadata["runtimeFiles"]!r}), Output()):
    sys.stdout.write("written before hard stop")
    os._exit(0)
'''
        process = subprocess.run([sys.executable, "-c", script], capture_output=True, timeout=10)
        self.assertEqual(0, process.returncode, process.stderr.decode())
        self.assertEqual("written before hard stop", (self.log / "console.log").read_text())
