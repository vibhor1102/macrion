# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Macro-owned projects through the real authored runner and Python import machinery."""
import builtins
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_project
from macrion_project import MAX_FILE_BYTES, MAX_FILES, MAX_PROJECT_BYTES, read_project
from test_macrion_authored_program import Bridge, Output


class PythonProjectTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.snapshot = json.dumps(dict(id="project", name="Project", revision=1, targets=[], settings={}))
        self.output = Output()

    def write(self, files):
        for path, source in files.items():
            file = self.root / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(source, encoding="utf-8")

    def run_project(self):
        return run_project(str(self.root), self.snapshot, self.output, Bridge())

    def test_normal_imports_packages_relative_imports_and_dataclasses_share_the_builtin_macro(self):
        self.write({"program.py": '''import army
from recovery import recover
if __name__ == "__main__":
    macro.start_routine("Main", army.work)
    macro.start_routine("Recovery", recover)
''', "army.py": '''from dataclasses import dataclass
@dataclass
class Army:
    count: int
def work():
    macro.report(Army(5).count)
''', "recovery/__init__.py": "from .logic import recover\n",
            "recovery/logic.py": "def recover():\n    macro.report('recovered')\n"})
        result = self.run_project()
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertCountEqual(["5", "recovered"], self.output.messages)
        self.assertNotIn("army", sys.modules)
        self.assertNotIn("recovery", sys.modules)
        self.assertNotIn("recovery.logic", sys.modules)
        self.assertEqual([], list(self.root.rglob("*.pyc")))

    def test_lazy_imports_remain_available_until_managed_peers_finish(self):
        self.write({"program.py": '''def work():
    import actions
    actions.finish()
macro.start_routine("Main", work)
''', "actions.py": "def finish():\n    macro.report('lazy import')\n"})
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.assertEqual(["lazy import"], self.output.messages)

    def test_program_and_imported_helper_initialization_share_the_managed_action_context(self):
        self.write({"program.py": '''import actions
actions.touch()
''', "actions.py": '''macro.tap(1, 2, delay_after=0)
def touch():
    macro.tap(3, 4, delay_after=0)
'''})
        bridge = Bridge(lambda *_: {"completed": True})
        result = run_project(str(self.root), self.snapshot, self.output, bridge)
        self.assertEqual("completed", result["status"], self.output.errors)
        self.assertEqual(dict(status="completed"), result["program"])
        self.assertEqual([("tap", {"x": 1, "y": 2}), ("tap", {"x": 3, "y": 4})], bridge.requests)
        self.assertNotIn("actions", sys.modules)

    def test_namespace_packages_and_importlib_work_without_custom_import_syntax(self):
        self.write({"program.py": '''from importlib import import_module
helper = import_module("army_logic.helpers")
helper.report()
''', "army_logic/helpers.py": "def report():\n    macro.report('namespace')\n"})
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.assertEqual(["namespace"], self.output.messages)
        self.assertNotIn("army_logic", sys.modules)
        self.assertNotIn("army_logic.helpers", sys.modules)

    def test_helpers_see_the_current_run_and_do_not_leak_between_runs(self):
        self.write({"program.py": "import army\nmacro.report(army.VALUE)\n", "army.py": "VALUE = 1\n"})
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.write({"army.py": "VALUE = 2\n"})
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.assertEqual(["1", "2"], self.output.messages)

    def test_entry_file_is_real_and_scripts_receive_ordinary_main_metadata(self):
        self.write({"program.py": "import sys\nmacro.report(__name__)\nmacro.report(__file__)\nmacro.report(sys.argv[0])\n"})
        old_main, old_path, old_argv = sys.modules["__main__"], sys.path[:], sys.argv[:]
        sentinel = object()
        previous_macro = getattr(builtins, "macro", sentinel)
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.assertEqual(["__main__", str(self.root / "program.py"), str(self.root / "program.py")], self.output.messages)
        self.assertIs(old_main, sys.modules["__main__"])
        self.assertEqual(old_path, sys.path)
        self.assertEqual(old_argv, sys.argv)
        self.assertIs(previous_macro, getattr(builtins, "macro", sentinel))

    def test_invalid_unused_helper_is_preserved_and_does_not_run_at_startup(self):
        self.write({"program.py": "macro.report('ready')\n", "unused.py": "if unfinished(\n"})
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.assertEqual(["ready"], self.output.messages)
        self.assertEqual("if unfinished(\n", (self.root / "unused.py").read_text())

    def test_import_errors_report_the_helper_filename_and_restore_python_state(self):
        self.write({"program.py": "import army\n", "army.py": "raise ValueError('bad army')\n"})
        old_path, old_argv, old_bytecode = sys.path[:], sys.argv[:], sys.dont_write_bytecode
        self.assertEqual("error", self.run_project()["status"])
        self.assertEqual(1, len(self.output.errors))
        self.assertIn(str(self.root / "army.py"), self.output.errors[0])
        self.assertIn("bad army", self.output.errors[0])
        self.assertEqual(old_path, sys.path)
        self.assertEqual(old_argv, sys.argv)
        self.assertEqual(old_bytecode, sys.dont_write_bytecode)
        self.assertNotIn("army", sys.modules)

    def test_imported_syntax_errors_point_to_the_saved_helper(self):
        self.write({"program.py": "import army\n", "army.py": "if unfinished(\n"})
        self.assertEqual("error", self.run_project()["status"])
        self.assertIn(str(self.root / "army.py"), self.output.errors[0])
        self.assertIn("SyntaxError", self.output.errors[0])

    def test_stop_from_imported_startup_unwinds_ordinary_handlers_and_retains_finally_cleanup(self):
        after = self.root.parent / (self.root.name + "-after-stop")
        cleanup = self.root.parent / (self.root.name + "-stop-cleanup")
        self.addCleanup(lambda: after.unlink(missing_ok=True))
        self.addCleanup(lambda: cleanup.unlink(missing_ok=True))
        old_path, old_argv = sys.path[:], sys.argv[:]
        old_main = sys.modules["__main__"]
        sentinel = object()
        old_macro = getattr(builtins, "macro", sentinel)
        self.write({"program.py": f'''from pathlib import Path
try:
    import recovery
except Exception:
    Path({str(after)!r}).write_text("Stop was incorrectly caught as an error")
else:
    Path({str(after)!r}).write_text("Stop returned from its helper")
finally:
    Path({str(cleanup)!r}).write_text("Startup cleanup")
''', "recovery/__init__.py": '''from .logic import stop_now
stop_now()
raise AssertionError("Stop returned to the imported package")
''', "recovery/logic.py": '''def stop_now():
    macro.stop_macro()
    raise AssertionError("Stop returned inside an imported function")
'''})
        result = self.run_project()
        self.assertEqual("stopped", result["status"], self.output.errors)
        self.assertEqual([], self.output.errors)
        self.assertFalse(after.exists())
        self.assertEqual("Startup cleanup", cleanup.read_text())
        self.assertNotIn("recovery", sys.modules)
        self.assertNotIn("recovery.logic", sys.modules)
        self.assertIs(old_macro, getattr(builtins, "macro", sentinel))
        self.assertIs(old_main, sys.modules["__main__"])
        self.assertEqual(old_path, sys.path)
        self.assertEqual(old_argv, sys.argv)

    def test_startup_stop_drains_previously_started_peers_before_returning(self):
        cleanup = self.root.parent / (self.root.name + "-peer-cleanup")
        self.addCleanup(lambda: cleanup.unlink(missing_ok=True))
        self.write({"program.py": f'''import threading
from pathlib import Path
ready = threading.Event()
def watcher():
    try:
        ready.set()
        while True:
            macro.sleep(.001)
    finally:
        Path({str(cleanup)!r}).write_text("Watcher drained")
macro.start_routine("Watcher", watcher)
assert ready.wait(1)
macro.stop_macro()
raise AssertionError("Startup continued after Stop")
'''})
        result = self.run_project()
        self.assertEqual("stopped", result["status"], self.output.errors)
        self.assertEqual([dict(name="Watcher", status="stopped")], result["routines"])
        self.assertEqual("Watcher drained", cleanup.read_text())
        self.assertEqual([], self.output.errors)

    def test_joining_a_stopped_peer_from_an_imported_startup_helper_unwinds_the_program(self):
        after = self.root.parent / (self.root.name + "-after-join")
        cleanup = self.root.parent / (self.root.name + "-join-cleanup")
        self.addCleanup(lambda: after.unlink(missing_ok=True))
        self.addCleanup(lambda: cleanup.unlink(missing_ok=True))
        self.write({"program.py": f'''from pathlib import Path
from startup import wait_for_worker
def stop_now():
    macro.stop_macro()
worker = macro.start_routine("Stopper", stop_now)
# A raw event wait is used only to establish the controlled stopped state.
assert worker.done.wait(1)
try:
    wait_for_worker(worker)
    Path({str(after)!r}).write_text("Join ignored Stop")
except Exception:
    Path({str(after)!r}).write_text("Stop became an ordinary error")
finally:
    Path({str(cleanup)!r}).write_text("Join cleanup")
''', "startup.py": '''def wait_for_worker(worker):
    return worker.join(timeout=0)
'''})
        result = self.run_project()
        self.assertEqual("stopped", result["status"], self.output.errors)
        self.assertFalse(after.exists())
        self.assertEqual("Join cleanup", cleanup.read_text())
        self.assertEqual([], self.output.errors)
        self.assertNotIn("startup", sys.modules)

    def test_source_directory_handles_larger_programs_than_the_old_inline_message_limit(self):
        self.write({"program.py": "#" + "x" * 140_000 + "\nmacro.report('large source')\n"})
        self.assertEqual("completed", self.run_project()["status"], self.output.errors)
        self.assertEqual(["large source"], self.output.messages)

    def test_complete_project_validation_precedes_any_authored_code(self):
        for path in ("data.txt", "macrion.py", "macrion_runtime.py", "bad-name.py", "Program.py"):
            self.write({"program.py": "macro.report('should not run')\n", path: "pass\n"})
            with self.subTest(path=path):
                self.assertEqual("error", self.run_project()["status"])
            (self.root / path).unlink()
        self.assertEqual([], self.output.messages)

    def test_symlinked_files_and_directories_are_rejected_without_running_code(self):
        self.write({"program.py": "macro.report('should not run')\n", "army.py": "pass\n"})
        link = self.root / "alias.py"
        link.symlink_to(self.root / "army.py")
        self.assertEqual("error", self.run_project()["status"])
        link.unlink()
        link = self.root / "alias"
        link.symlink_to(self.root, target_is_directory=True)
        self.assertEqual("error", self.run_project()["status"])
        self.assertEqual([], self.output.messages)

    def test_missing_entry_ambiguous_packages_and_source_budgets_fail_before_execution(self):
        self.write({"army.py": "pass\n"})
        with self.assertRaises(ValueError):
            read_project(str(self.root))
        self.write({"program.py": "pass\n", "army/__init__.py": "pass\n"})
        with self.assertRaises(ValueError):
            read_project(str(self.root))
        (self.root / "army.py").unlink()
        self.write({"army/large.py": "#" * (MAX_FILE_BYTES + 1)})
        with self.assertRaises(ValueError):
            read_project(str(self.root))
        (self.root / "army/large.py").unlink()
        for index in range(5):
            self.write({f"file_{index}.py": "#" * (MAX_PROJECT_BYTES // 4)})
        with self.assertRaises(ValueError):
            read_project(str(self.root))

    def test_file_count_is_bounded_independently_of_source_size(self):
        self.write({"program.py": "pass\n", **{f"file_{index}.py": "" for index in range(MAX_FILES)}})
        with self.assertRaises(ValueError):
            read_project(str(self.root))
