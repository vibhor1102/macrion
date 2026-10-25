# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Explicit clipboard operations through authored Python and the shared managed action transport."""
import json
from pathlib import Path
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro, run_source
from macrion_capabilities import Capabilities
from macrion_runtime import GroupCancelled, Runtime
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from test_macrion_capabilities import Bridge, envelope


SNAPSHOT = json.dumps(dict(id="clipboard", name="Clipboard", revision=1, targets=[], settings={}))


class ClipboardTests(unittest.TestCase):
    def test_authored_report_copy_clear_and_paste_use_explicit_distinct_payloads(self):
        output = Output()
        bridge = ProgramBridge(lambda operation, payload: dict(completed=operation != "clipboard_paste" or payload["text"] == ""))
        result = run_source('''from macrion import Clipboard
def work():
    assert isinstance(macro.clipboard, Clipboard)
    assert macro.clipboard is macro.clipboard
    assert macro.clipboard.copy("Report\\nمرحبا 😀")
    assert macro.clipboard.paste() is False
    assert macro.clipboard.paste("") is True
    assert macro.clipboard.clear()
macro.start_routine("Report", work)
''', SNAPSHOT, output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([("clipboard_copy", {"text": "Report\nمرحبا 😀"}), ("clipboard_paste", {"text": None}),
            ("clipboard_paste", {"text": ""}), ("clipboard_clear", {})], bridge.requests)

    def test_invalid_text_cannot_cross_the_worker_transport(self):
        for call in ("macro.clipboard.copy(None)", "macro.clipboard.copy(1)", "macro.clipboard.copy('x' * 64001)",
                "macro.clipboard.paste(False)", "macro.clipboard.paste(['text'])"):
            with self.subTest(call=call):
                output, bridge = Output(), ProgramBridge()
                result = run_source("def work():\n    " + call + "\nmacro.start_routine('Input', work)\n", SNAPSHOT, output, bridge)
                self.assertEqual("error", result["status"], output.errors)
                self.assertTrue(output.errors)
                self.assertEqual([], bridge.requests)

    def test_rejection_is_false_and_malformed_outcomes_are_not_success(self):
        for completed, expected in ((False, "completed"), ("false", "error"), (None, "error"), (0, "error")):
            with self.subTest(completed=completed):
                output = Output()
                bridge = ProgramBridge(lambda *_: dict(completed=completed))
                result = run_source('''def work():
    assert macro.clipboard.copy("Report") is False
    macro.report("Caller handles rejection")
macro.start_routine("Report", work)
''', SNAPSHOT, output, bridge)
                self.assertEqual(expected, result["status"], output.errors)
                if expected == "completed":
                    self.assertEqual(["Caller handles rejection"], output.messages)

    def test_cancelling_a_pending_copy_drains_it_before_recovery_can_replace_the_clipboard(self):
        runtime = Runtime()
        bridge = Bridge()
        macro = _Macro(runtime, Capabilities(runtime, bridge), {}, Output())
        recovered = threading.Event()
        outcomes = []

        def original():
            try:
                macro.clipboard.copy("Original report")
                macro.clipboard.clear()
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            with macro.execution_group("Recovery", policy="cancel"):
                self.assertEqual([1], bridge.forgotten)
                recovered.set()

        try:
            runtime.start_routine("Original", original)
            self.assertTrue(bridge.submitted.wait(2))
            runtime.start_routine("Recovery", recovery)
            self.assertTrue(bridge.cancel_received.wait(2))
            self.assertFalse(recovered.is_set())
            bridge.complete(1, envelope(dict(completed=True)))
            result = runtime.run(timeout=3)
            self.assertEqual("completed", result["status"], result)
            self.assertEqual(["cancelled"], outcomes)
            self.assertTrue(recovered.is_set())
            self.assertEqual(["clipboard_copy"], [operation for _, operation, _ in bridge.requests])
        finally:
            try:
                bridge.complete(1, envelope(dict(completed=True)))
            except KeyError:
                pass  # The normal completion path already forgot this request.
            runtime.stop_macro()
            runtime.run(timeout=3)


if __name__ == "__main__":
    unittest.main()
