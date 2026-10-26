# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Brief authored status messages through the real facade and a controlled host."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


SNAPSHOT = json.dumps(dict(id="status", name="Status", revision=1, targets=[], settings={}))


class ToastTests(unittest.TestCase):
    def play(self, source, reply):
        output, bridge = Output(), Bridge(reply)
        result = run_source(source, SNAPSHOT, output, bridge)
        self.assertEqual({}, bridge._pending)
        return result, output, bridge

    def test_standalone_and_grouped_toasts_preserve_text_and_submission_results(self):
        replies = iter((True, False))
        result, output, bridge = self.play('''def play():
    assert macro.toast("Battle complete ✓") is True
    with macro.execution_group("Status"):
        assert macro.toast("Starting next round") is False
    macro.report("Both requests returned without waiting for toast dismissal")
macro.start_routine("Battle", play)
''', lambda *_: envelope(dict(completed=next(replies))))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([("toast", dict(message="Battle complete ✓")),
                          ("toast", dict(message="Starting next round"))],
                         [(op, args) for _, op, args in bridge.requests])
        self.assertEqual(["Both requests returned without waiting for toast dismissal"], output.messages)

    def test_invalid_messages_fail_locally_before_any_host_request(self):
        for value in ("None", "5", "{}", "'x' * 64001"):
            with self.subTest(value=value):
                source = "def play():\n    macro.toast(" + value + ")\nmacro.start_routine('Status', play)\n"
                result, output, bridge = self.play(source, lambda *_: envelope(dict(completed=True)))
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertTrue(any("ValueError" in error for error in output.errors))

    def test_malformed_submission_results_remain_explicit_capability_errors(self):
        result, output, bridge = self.play('''def play():
    try:
        macro.toast("Status")
    except macro.CapabilityError:
        macro.report("The host did not acknowledge the request")
macro.start_routine("Status", play)
''', lambda *_: envelope(dict(completed="true")))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["The host did not acknowledge the request"], output.messages)
        self.assertEqual(1, len(bridge.requests))


if __name__ == "__main__":
    unittest.main()
