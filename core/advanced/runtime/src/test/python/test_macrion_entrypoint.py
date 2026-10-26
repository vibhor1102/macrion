# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""The authored entry point is managed work; explicit peers remain independent."""
from contextlib import contextmanager
import json
from pathlib import Path
import sys
import tempfile
import threading
from types import SimpleNamespace
from unittest.mock import patch
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
import macrion_authored_program as authored
from macrion_runtime import Runtime
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


SNAPSHOT = json.dumps(dict(id="entry", name="Entry", revision=1, targets=["ready"], settings={}))


class EntrypointTests(unittest.TestCase):
    def play(self, source, reply):
        output, bridge = Output(), Bridge(reply)
        result = authored.run_source(source, SNAPSHOT, output, bridge)
        self.assertEqual({}, bridge._pending)
        return result, output, bridge

    @contextmanager
    def running(self, source, bridge):
        run = SimpleNamespace(runtime=None, ready=threading.Event(), program_done=threading.Event(),
                              finished=threading.Event(), result=None, failure=None, output=Output())

        def create_runtime(*args, **kwargs):
            callback = kwargs.pop("on_event", None)

            def event(item):
                if callback is not None:
                    callback(item)
                if item["type"] == "program_finished":
                    run.program_done.set()

            run.runtime = Runtime(*args, on_event=event, **kwargs)
            run.ready.set()
            return run.runtime

        def execute():
            try:
                run.result = authored.run_source(source, SNAPSHOT, run.output, bridge)
            except BaseException as error:
                run.failure = error
            finally:
                run.finished.set()

        with patch.object(authored, "Runtime", side_effect=create_runtime):
            thread = threading.Thread(target=execute, daemon=True)
            thread.start()
            try:
                self.assertTrue(run.ready.wait(3))
                yield run
            finally:
                if run.runtime is not None:
                    run.runtime.stop_macro()
                with bridge._lock:
                    pending = list(bridge._pending)
                for request in pending:
                    try:
                        bridge.complete(request, envelope(status="cancelled"))
                    except KeyError:
                        pass  # A terminal reply was already forgotten while cleanup took its snapshot.
                thread.join(3)
                self.assertFalse(thread.is_alive(), "The authored entry point did not drain")

    def result(self, run):
        self.assertTrue(run.finished.wait(3), "The authored program did not finish")
        if run.failure is not None:
            raise run.failure
        return run.result

    def test_one_direct_action_needs_no_function_or_start_routine_wrapper(self):
        result, output, bridge = self.play("macro.tap(10, 20, delay_after=0)\n",
                                          lambda *_: envelope(dict(completed=True)))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(dict(status="completed"), result["program"])
        self.assertEqual([], result["routines"])
        self.assertEqual([("tap", dict(x=10, y=20))], [(op, args) for _, op, args in bridge.requests])

    def test_direct_search_and_click_use_the_same_rich_result_and_action_path(self):
        def reply(op, args):
            if op == "find_images":
                return envelope(dict(width=100, height=200, matches=[
                    dict(left=10, top=20, right=20, bottom=30, score=.9)]))
            self.assertEqual("tap", op)
            self.assertEqual(dict(x=15, y=25), args)
            return envelope(dict(completed=True))

        result, output, bridge = self.play('''button = macro.screen.click("ready", timeout=0, delay_after=0)
assert button.score == .9
assert button.center.x == 15
''', reply)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["find_images", "tap"], [op for _, op, _ in bridge.requests])

    def test_program_completion_does_not_end_a_peer_or_release_the_sdk_while_it_is_running(self):
        bridge = Bridge()
        with self.running('''def watcher():
    macro.tap(10, 20, delay_after=0)
    macro.report("Watcher completed after program")
macro.start_routine("program.py", watcher)
''', bridge) as run:
            self.assertTrue(bridge.submitted.wait(3))
            self.assertTrue(run.program_done.wait(3))
            self.assertFalse(run.finished.is_set())
            self.assertIn("macrion", sys.modules)
            bridge.complete(bridge.requests[0][0], envelope(dict(completed=True)))
            result = self.result(run)
        self.assertEqual("completed", result["status"], run.output.errors)
        self.assertEqual(dict(status="completed"), result["program"])
        self.assertEqual([dict(name="program.py", status="completed")], result["routines"])
        self.assertEqual(["Watcher completed after program"], run.output.messages)

    def test_group_owned_work_drains_before_the_program_continues(self):
        result, output, bridge = self.play('''finished = []
def tap_once():
    macro.tap(10, 20, delay_after=0)
    finished.append(True)
with macro.execution_group("Sequence"):
    child = macro.parallel("Touch", tap_once)
assert finished == [True]
assert child.done.is_set() and child.status == "completed"
macro.report("Program joined its child")
''', lambda *_: envelope(dict(completed=True)))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["Program joined its child"], output.messages)
        self.assertEqual(1, len(bridge.requests))

    def test_cancelling_a_program_group_drains_input_and_uses_the_normal_handled_or_unhandled_path(self):
        for handled in (False, True):
            with self.subTest(handled=handled):
                body = 'with macro.execution_group("Program actions"):\n    macro.tap(10, 20, delay_after=0)\n'
                source = ('try:\n' + '\n'.join('    ' + line for line in body.splitlines()) +
                          '\nexcept macro.GroupCancelled:\n    macro.report("Program recovered")\n') if handled else body
                bridge = Bridge()
                recovered = threading.Event()
                with self.running(source, bridge) as run:
                    self.assertTrue(bridge.submitted.wait(3))

                    def recovery():
                        with run.runtime.execution_group("Recovery", policy="cancel"):
                            recovered.set()

                    run.runtime.start_routine("Recovery", recovery)
                    self.assertTrue(bridge.cancel_received.wait(3))
                    self.assertFalse(recovered.is_set())
                    self.assertFalse(run.program_done.is_set())
                    bridge.complete(bridge.requests[0][0], envelope(dict(completed=True)))
                    result = self.result(run)
                self.assertEqual("completed", result["status"], run.output.errors)
                self.assertEqual("completed" if handled else "cancelled", result["program"]["status"])
                self.assertEqual(["Program recovered"] if handled else [], run.output.messages)
                self.assertTrue(recovered.is_set())

    def test_stop_unwinds_direct_program_actions_and_runs_ordinary_finally_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "cleanup.txt"
            result, output, bridge = self.play(f'''from pathlib import Path
try:
    macro.stop_macro()
except Exception:
    raise AssertionError("Stop became an ordinary exception")
finally:
    Path({str(marker)!r}).write_text("cleaned")
raise AssertionError("Stop returned to the program")
''', lambda *_: envelope(None))
            self.assertEqual("stopped", result["status"], output.errors)
            self.assertEqual(dict(status="stopped"), result["program"])
            self.assertEqual("cleaned", marker.read_text())
            self.assertEqual([], bridge.requests)

    def test_stop_during_direct_input_keeps_the_program_alive_until_the_host_drains(self):
        bridge = Bridge()
        with self.running('''macro.tap(10, 20, delay_after=0)
raise AssertionError("Stop returned to the program")
''', bridge) as run:
            self.assertTrue(bridge.submitted.wait(3))
            run.runtime.stop_macro()
            self.assertTrue(bridge.cancel_received.wait(3))
            self.assertFalse(run.finished.is_set())
            self.assertFalse(run.program_done.is_set())
            bridge.complete(bridge.requests[0][0], envelope(dict(completed=True)))
            result = self.result(run)
        self.assertEqual("stopped", result["status"], run.output.errors)
        self.assertEqual(dict(status="stopped"), result["program"])
        self.assertEqual({}, bridge._pending)

    def test_an_unhandled_program_error_stops_an_existing_watcher_and_reports_one_failure(self):
        result, output, bridge = self.play('''import threading
started = threading.Event()
def watcher():
    started.set()
    macro.sleep(60)
macro.start_routine("Watcher", watcher)
assert started.wait(3)
raise ValueError("Program failed")
''', lambda *_: envelope(None))
        self.assertEqual("error", result["status"])
        self.assertEqual("error", result["program"]["status"])
        self.assertEqual([dict(name="Watcher", status="stopped")], result["routines"])
        self.assertEqual(1, len(output.errors))
        self.assertIn("ValueError: Program failed", output.errors[0])
        self.assertEqual([], bridge.requests)


if __name__ == "__main__":
    unittest.main()
