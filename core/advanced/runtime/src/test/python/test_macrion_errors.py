# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Selective public error handling through the authored runner and capability protocol."""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source, run_project
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


class AuthoredErrorTests(unittest.TestCase):
    def play(self, source, reply, targets=("ready",)):
        output, bridge = Output(), Bridge(reply)
        metadata = dict(id="error-handling", name="Error handling", revision=1, targets=list(targets), settings={})
        result = run_source(source, json.dumps(metadata), output, bridge)
        self.assertEqual({}, bridge._pending)
        return result, output, bridge

    def test_sdk_and_implicit_macro_expose_the_same_exception_without_absorbing_stop(self):
        result, output, bridge = self.play('''from macrion import CapabilityError
import macrion
assert CapabilityError is macro.CapabilityError
assert 'CapabilityError' in macrion.__all__
assert issubclass(CapabilityError, Exception)
assert not issubclass(macro.GroupCancelled, CapabilityError)
def play():
    try:
        macro.stop_macro()
    except CapabilityError:
        macro.report("Stop was incorrectly handled as a failed capability")
macro.start_routine("Play", play)
''', lambda *_: envelope(None))
        self.assertEqual("stopped", result["status"], output.errors)
        self.assertEqual([], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual([], bridge.requests)

    def test_absence_and_local_argument_errors_keep_their_separate_contracts(self):
        def reply(operation, args):
            self.assertEqual("find_images", operation)
            return envelope(dict(width=100, height=200, matches=[]))

        result, output, bridge = self.play('''from macrion import CapabilityError
def play():
    assert macro.screen.find("ready") is None
    assert macro.screen.wait("ready", timeout=0)
    for operation in (lambda: macro.screen.find("foreign"),
                      lambda: macro.screen.read_number(min_confidence=2),
                      lambda: macro.tap(-1, 0)):
        try:
            operation()
        except CapabilityError:
            raise AssertionError("Invalid arguments were mislabeled as a host failure")
        except ValueError:
            pass
        else:
            raise AssertionError("Invalid arguments were accepted")
    macro.report("Absence and local validation stay distinct")
macro.start_routine("Play", play)
''', reply)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["Absence and local validation stay distinct"], output.messages)
        self.assertEqual(["find_images", "find_images"], [operation for _, operation, _ in bridge.requests])

    def test_a_helper_can_propagate_an_ocr_failure_and_recovery_releases_its_frame_and_group(self):
        frames = set()

        def reply(operation, args):
            if operation == "capture_frame":
                frames.add(args["frame"])
                return envelope(dict(frame=args["frame"], width=100, height=200))
            if operation == "read_text":
                return envelope(status="error", message="OCR recognition inference failed")
            if operation == "release_frame":
                frames.remove(args["frame"])
                return envelope(dict(released=True))
            self.assertEqual("tap", operation)
            self.assertFalse(frames, "Recovery input overtook the original Frame cleanup")
            return envelope(dict(completed=True))

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            (root / "observer.py").write_text('''from macrion import CapabilityError
def read_reward():
    with macro.screen.capture() as frame:
        try:
            return frame.read_number()
        except CapabilityError:
            macro.report("OCR failed inside helper")
            raise
''')
            (root / "program.py").write_text('''from observer import read_reward
def play():
    try:
        with macro.execution_group("Reward"):
            read_reward()
    except macro.CapabilityError as error:
        macro.report(str(error))
    with macro.execution_group("Recovery"):
        macro.tap(10, 20, delay_after=0)
macro.start_routine("Play", play)
''')
            bridge, output = Bridge(reply), Output()
            metadata = dict(id="error-project", name="Error project", revision=1, targets=[], settings={})
            result = run_project(str(root), json.dumps(metadata), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["OCR failed inside helper", "OCR recognition inference failed"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual(["capture_frame", "read_text", "release_frame", "tap"],
                         [operation for _, operation, _ in bridge.requests])
        self.assertFalse(frames)
        self.assertEqual({}, bridge._pending)

    def test_rejected_gesture_is_catchable_but_is_never_retried_implicitly(self):
        result, output, bridge = self.play('''from macrion import CapabilityError
def play():
    try:
        macro.tap(10, 20, repeat=3, delay_after=0)
    except CapabilityError:
        macro.report("Input failed; detection can decide what to do next")
macro.start_routine("Play", play)
''', lambda *_: envelope(dict(completed=False)))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["tap"], [operation for _, operation, _ in bridge.requests])
        self.assertEqual(["Input failed; detection can decide what to do next"], output.messages)

    def test_platform_rejection_documented_as_false_does_not_become_a_capability_exception(self):
        result, output, bridge = self.play('''def play():
    assert macro.system_action("back") is False
    assert macro.write_text("hello") is False
macro.start_routine("Play", play)
''', lambda *_: envelope(dict(completed=False)))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["system_action", "write_text"], [operation for _, operation, _ in bridge.requests])

    def test_unhandled_public_capability_error_still_fails_the_run(self):
        result, output, bridge = self.play('''def play():
    macro.screen.find("ready", timeout=5)
    macro.report("An error was treated as an ordinary timeout")
macro.start_routine("Play", play)
''', lambda *_: envelope(status="error", message="Screen capture unavailable"))
        self.assertEqual("error", result["status"])
        self.assertEqual([], output.messages)
        self.assertEqual(1, len(output.errors))
        self.assertIn("CapabilityError: Screen capture unavailable", output.errors[0])
        self.assertEqual(["find_images"], [operation for _, operation, _ in bridge.requests])


if __name__ == "__main__":
    unittest.main()
