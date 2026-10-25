# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Authored waypoint gestures through the real runtime and capability adapter."""
from dataclasses import FrozenInstanceError
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro, run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import Runtime
from macrion_screen import Point
from macrion_touch import SwipePoint
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from test_macrion_capabilities import Bridge, envelope


class TouchTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.cleanup)
        self.bridge = Bridge(lambda *_: envelope(dict(completed=True)))
        self.macro = _Macro(self.runtime, Capabilities(self.runtime, self.bridge), {}, Output())

    def cleanup(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def path(self):
        return [SwipePoint(Point(10, 20), hold=.0805), SwipePoint(Point(30, 40), hold=.07, speed=10)]

    def run_action(self, function):
        results = []
        self.runtime.start_routine("Input", lambda: results.append(function()))
        outcome = self.runtime.run(timeout=3)
        self.assertEqual("completed", outcome["status"], outcome)
        return results[0]

    def test_holds_use_seconds_and_round_once_while_points_and_speed_remain_explicit(self):
        path = self.path()
        self.assertTrue(self.run_action(lambda: self.macro.swipe_path(path, delay_after=0)))
        operation, payload = self.bridge.requests[-1][1:]
        self.assertEqual("timed_swipe", operation)
        self.assertEqual(dict(paths=[[dict(x=10.0, y=20.0, holdMs=81, speed=20.0),
            dict(x=30.0, y=40.0, holdMs=70, speed=10.0)]]), payload)
        with self.assertRaises(FrozenInstanceError):
            path[0].hold = 1

    def test_all_fingers_repeat_as_one_action_with_the_existing_delay_contract(self):
        with patch.object(self.runtime, "sleep") as sleep:
            self.assertTrue(self.run_action(lambda: self.macro.multi_swipe([self.path(), [Point(50, 20), Point(30, 20)]],
                repeat=2, delay_before=.15, delay_after=.04)))
        self.assertEqual([.15, .04, .15, .04], [call.args[0] for call in sleep.call_args_list if call.args[0] != 0])
        self.assertEqual(["timed_swipe", "timed_swipe"], [operation for _, operation, _ in self.bridge.requests])
        for _, _, payload in self.bridge.requests:
            self.assertEqual(2, len(payload["paths"]))
            self.assertEqual(0, payload["paths"][1][0]["holdMs"])

    def test_invalid_authored_shapes_and_values_never_issue_partial_input(self):
        for path in ([], [Point(1, 2)], [(1, 2), (3, 4)], [Point(1, 2)] * 257):
            with self.subTest(path=repr(path)[:80]), self.assertRaises(ValueError):
                self.macro.swipe_path(path)
        for paths in ([self.path()], [self.path()] * 11, [[Point(1, 2)] * 256] * 5):
            with self.assertRaises(ValueError):
                self.macro.multi_swipe(paths)
        for hold, speed in ((True, 20), (-1, 20), (float("nan"), 20), (0, 0), (0, False), (0, float("inf"))):
            with self.subTest(hold=hold, speed=speed), self.assertRaises(ValueError):
                SwipePoint(Point(1, 2), hold=hold, speed=speed)
        self.assertEqual([], self.bridge.requests)

    def test_waypoints_are_detached_before_waiting_and_repeating(self):
        first, second = self.path(), [Point(50, 20), Point(30, 20)]
        paths = [first, second]

        def sleep(seconds):
            self.runtime.checkpoint()
            if seconds == .2:
                first[:] = [Point(999, 999)]
                second.clear()
                paths.clear()

        with patch.object(self.runtime, "sleep", side_effect=sleep):
            self.run_action(lambda: self.macro.multi_swipe(paths, repeat=2, delay_before=.2, delay_after=0))
        self.assertEqual(2, len(self.bridge.requests))
        self.assertEqual(self.bridge.requests[0][2], self.bridge.requests[1][2])
        self.assertEqual([10.0, 50.0], [path[0]["x"] for path in self.bridge.requests[0][2]["paths"]])

    def test_zero_repetitions_do_not_submit_and_a_failed_gesture_cannot_repeat(self):
        def body():
            self.assertTrue(self.macro.swipe_path(self.path(), repeat=0))
            self.assertEqual([], self.bridge.requests)
            self.bridge.reply = lambda *_: envelope(status="error", message="Android rejected the waypoint gesture")
            with self.assertRaisesRegex(CapabilityError, "Android rejected"):
                self.macro.swipe_path(self.path(), repeat=2, delay_after=0)

        self.run_action(body)
        self.assertEqual(1, len(self.bridge.requests))

    def test_authored_synchronized_pinch_uses_mapped_actual_points_without_scaling_twice(self):
        source = '''from macrion import SwipePoint
def zoom():
    layout = macro.screen.layout(1280, 720)
    macro.multi_swipe([
        [SwipePoint(layout.point(400, 360), hold=.08), SwipePoint(layout.point(440, 360), hold=.10)],
        [SwipePoint(layout.point(880, 360), hold=.08), SwipePoint(layout.point(840, 360), hold=.10)],
    ], delay_before=.15, delay_after=0)
macro.start_routine("Zoom", zoom)
'''

        def reply(operation, payload):
            if operation == "screen_info":
                return dict(width=2560, height=1440)
            self.assertEqual("timed_swipe", operation)
            self.assertEqual([[800.0, 880.0], [1760.0, 1680.0]],
                [[point["x"] for point in path] for path in payload["paths"]])
            self.assertEqual([[80, 100], [80, 100]], [[point["holdMs"] for point in path] for path in payload["paths"]])
            return dict(completed=True)

        bridge, output = ProgramBridge(reply), Output()
        metadata = json.dumps(dict(id="pinch", name="Pinch", revision=1, targets=[], settings={}))
        result = run_source(source, metadata, output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["screen_info", "timed_swipe"], [operation for operation, _ in bridge.requests])


if __name__ == "__main__":
    unittest.main()
