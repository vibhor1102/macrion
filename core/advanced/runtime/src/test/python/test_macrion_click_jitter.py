# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Per-click position variation through real Python searches and input turns."""
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro, run_source
from macrion_capabilities import Capabilities
from macrion_ocr import TextMatch
from macrion_runtime import GroupCancelled, Runtime
from macrion_screen import Bounds, Layout, Match, Point, Template
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


class ClickJitterTests(unittest.TestCase):
    def setUp(self):
        self.events = []
        self.runtime = Runtime(on_event=self.events.append)
        self.addCleanup(lambda: (self.runtime.stop_macro(), self.runtime.run(timeout=3)))
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.macro = _Macro(self.runtime, self.capabilities, {}, Output())
        self.taps = []
        self.frames = set()

    def reply(self, operation, payload):
        if operation == "tap":
            self.taps.append(payload)
            return envelope(dict(completed=True))
        if operation == "screen_info":
            return envelope(dict(width=100, height=80))
        if operation == "capture_frame":
            self.frames.add(payload["frame"])
            return envelope(dict(frame=payload["frame"], width=100, height=80))
        if operation == "release_frame":
            self.frames.remove(payload["frame"])
            return envelope(dict(released=True))
        if operation == "read_text":
            return envelope(dict(width=100, height=80, blocks=[
                dict(text="Continue", left=10, top=20, right=20, bottom=30, confidence=.9)],
                alphabet="latin", numberFormat="auto"))
        hit = dict(left=10, top=20, right=20, bottom=30, score=.9)
        if operation == "find_images":
            return envelope(dict(width=100, height=80, matches=[hit]))
        if operation == "find_image_set":
            return envelope(dict(width=100, height=80, matches=[dict(hit) for _ in payload["images"]]))
        self.fail(operation)

    def run_body(self, body, expected="completed"):
        self.runtime.start_routine("Click variation", body)
        result = self.runtime.run(timeout=3)
        self.assertEqual(expected, result["status"], result)

    def families(self, reader):
        return ((reader.click, "ready"), (reader.click_multi, "ready"),
                (reader.click_all, ["ready"]), (reader.click_any, ["ready"]),
                (reader.click_text, "Continue"), (reader.click_multi_text, "Continue"),
                (reader.click_all_text, ["Continue"]), (reader.click_any_text, ["Continue"]))

    def test_each_repeat_uses_fresh_independent_axes_around_the_original_point(self):
        draws = [-1, -2, 3, 4, 0, 1]
        with patch("macrion_capabilities.random.uniform", side_effect=draws) as choose:
            self.run_body(lambda: self.macro.tap(Point(10, 20), duration=.02, repeat=3, jitter=5, delay_after=0))
        self.assertEqual([(9, 18), (13, 24), (10, 21)], [(tap["x"], tap["y"]) for tap in self.taps])
        self.assertEqual([call(-5, 5)] * 6, choose.call_args_list)
        self.assertTrue(all(tap["durationMs"] == 20 for tap in self.taps))
        self.assertEqual(1, sum(op == "screen_info" for _, op, _ in self.bridge.requests))
        self.assertEqual(1, sum(event["type"] == "action_started" for event in self.events))

    def test_live_and_retained_image_and_text_shortcuts_forward_jitter_without_another_capture(self):
        def check(reader):
            for method, value in self.families(reader):
                before = len(self.taps)
                result = method(value, repeat=2, jitter=5, delay_after=0)
                matches = [result] if isinstance(result, Match) else result
                self.assertEqual([Point(15, 25)], [match.click_point for match in matches])
                self.assertEqual([(17, 22)] * 2, [(tap["x"], tap["y"]) for tap in self.taps[before:]])

        def body():
            check(self.macro.screen)
            with self.macro.screen.capture() as frame:
                check(frame)

        with patch("macrion_capabilities.random.uniform", side_effect=[2, -3] * 32):
            self.run_body(body)
        self.assertEqual(set(), self.frames)
        self.assertEqual(1, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))
        self.assertEqual(1, sum(op == "release_frame" for _, op, _ in self.bridge.requests))
        self.assertEqual(16, sum(event["type"] == "action_started" for event in self.events))

    def test_offsets_resolve_before_variation_and_duplicate_results_remain_frozen(self):
        configured = Template("ready", offset=(7, -2), offset_in_pixels=True)
        found = []
        with patch("macrion_capabilities.random.uniform", side_effect=[1, -1, -2, 2] * 2):
            self.run_body(lambda: found.extend(self.macro.screen.click_all(
                [configured, configured], repeat=2, jitter=2, delay_after=0)))
        self.assertEqual([(23, 22), (20, 25)] * 2, [(tap["x"], tap["y"]) for tap in self.taps])
        self.assertEqual([Point(15, 25)] * 2, [match.center for match in found])
        self.assertEqual([Point(22, 23)] * 2, [match.click_point for match in found])

    def test_raw_text_and_search_observation_clicks_use_the_same_variation(self):
        image = Match(.9, Bounds(10, 20, 20, 30), self.capabilities.click_point)
        text = TextMatch("Continue", .9, image.bounds, self.capabilities.click_point)

        def body():
            image.click(jitter=5, delay_after=0)
            text.click(jitter=5, delay_after=0)

        with patch("macrion_capabilities.random.uniform", side_effect=[2, -3] * 2):
            self.run_body(body)
        self.assertEqual([(17, 22)] * 2, [(tap["x"], tap["y"]) for tap in self.taps])
        self.assertEqual(Point(15, 25), image.click_point)
        self.assertEqual(Point(15, 25), text.center)

    def test_layout_maps_the_base_point_but_never_scales_the_jitter_amount(self):
        original = self.bridge.reply
        self.bridge.reply = lambda op, payload: envelope(dict(width=200, height=160)) if op == "screen_info" else original(op, payload)
        layout = Layout(100, 80, 200, 160)
        with patch("macrion_capabilities.random.uniform", side_effect=[3, -3]) as choose:
            self.run_body(lambda: self.macro.tap(layout.point(10, 20), jitter=5, delay_after=0))
        self.assertEqual([dict(x=23, y=37)], self.taps)
        self.assertEqual([call(-5, 5)] * 2, choose.call_args_list)

    def test_screen_edges_bound_all_randomized_destinations_and_fractional_amounts_round_once(self):
        def body():
            self.macro.tap(0, 0, jitter=5, delay_after=0)
            self.macro.tap(99, 79, jitter=5, delay_after=0)
            self.macro.tap(50, 40, jitter=.75, delay_after=0)

        with patch("macrion_capabilities.random.uniform", side_effect=[-5, -5, 5, 5, -.75, .75]):
            self.run_body(body)
        self.assertEqual([(0, 0), (99, 79), (49, 41)], [(tap["x"], tap["y"]) for tap in self.taps])

    def test_invalid_jitter_is_rejected_before_search_geometry_input_or_delays(self):
        for value in (-1, True, None, "1", float("nan"), float("inf"), 2**2000):
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.macro.tap(10, 20, jitter=value)
            for method, argument in self.families(self.macro.screen):
                with self.subTest(method=method.__name__, value=value), self.assertRaises(ValueError):
                    method(argument, jitter=value)
        self.assertEqual([], self.bridge.requests)

    def test_zero_jitter_has_no_geometry_or_random_overhead_and_zero_repeat_never_draws(self):
        with patch("macrion_capabilities.random.uniform", side_effect=AssertionError("Unexpected draw")):
            def body():
                self.macro.tap(10, 20, jitter=0, delay_after=0)
                self.macro.tap(10, 20, repeat=0, jitter=8, delay_after=0)
                self.macro.screen.click("ready", repeat=0, jitter=8)
            self.run_body(body)
        self.assertEqual(["tap", "find_images"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual([(10, 20)], [(tap["x"], tap["y"]) for tap in self.taps])

    def test_a_later_offscreen_base_is_rejected_before_any_tap_in_the_batch(self):
        good = Match(.9, Bounds(10, 20, 20, 30), self.capabilities.click_point)
        offscreen = Match(.9, Bounds(100, 20, 110, 30), self.capabilities.click_point)

        def body():
            with self.assertRaisesRegex(ValueError, "base click"):
                self.capabilities.click_matches([good, offscreen], None, 1, 0, 0, jitter=8)

        with patch("macrion_capabilities.random.uniform", side_effect=AssertionError("Unexpected draw")):
            self.run_body(body)
        self.assertEqual([], self.taps)
        self.assertEqual(["screen_info"], [op for _, op, _ in self.bridge.requests])

    def test_stop_during_a_before_delay_does_not_draw_or_send_a_jittered_tap(self):
        original_sleep = self.runtime.sleep

        def sleep(seconds):
            if seconds == .2:
                self.runtime.stop_macro()
            return original_sleep(seconds)

        with patch.object(self.runtime, "sleep", side_effect=sleep), patch(
                "macrion_capabilities.random.uniform", side_effect=AssertionError("Unexpected draw")):
            self.run_body(lambda: self.macro.tap(10, 20, jitter=8, delay_before=.2), expected="stopped")
        self.assertEqual([], self.taps)

    def test_rejected_gesture_never_draws_or_submits_later_repeats(self):
        original = self.bridge.reply
        self.bridge.reply = lambda op, payload: envelope(dict(completed=False)) if op == "tap" else original(op, payload)
        with patch("macrion_capabilities.random.uniform", return_value=0) as choose:
            self.run_body(lambda: self.macro.tap(10, 20, jitter=8, repeat=3), expected="error")
        self.assertEqual(2, choose.call_count)
        self.assertEqual(1, sum(op == "tap" for _, op, _ in self.bridge.requests))

    def test_cancel_drains_the_submitted_tap_before_recovery_gets_its_turn(self):
        original = self.bridge.reply
        submitted, recovery_waiting = threading.Event(), threading.Event()
        self.runtime._on_event = lambda event: (self.events.append(event),
            recovery_waiting.set() if event["type"] == "group_waiting" and event.get("group") == "Recovery" else None)

        def reply(operation, payload):
            if operation == "tap" and not submitted.is_set():
                submitted.set()
                return None
            return original(operation, payload)

        # A held Android request has no terminal reply until this test supplies it.
        # Hold its automatic completion only for this first tap while retaining
        # the real poll/drain path and normal replies for other operations.
        self.bridge.reply = None
        original_submit = self.bridge.submit

        def submit(operation, payload):
            request = original_submit(operation, payload)
            outcome = reply(operation, json.loads(payload))
            if outcome is not None:
                self.bridge.complete(request, outcome)
            return request

        self.bridge.submit = submit
        outcomes = []

        def battle():
            try:
                with self.runtime.execution_group("Battle"):
                    self.macro.tap(10, 20, repeat=3, jitter=5, delay_after=0)
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            self.assertTrue(submitted.wait(1))
            with self.runtime.execution_group("Recovery", policy="cancel"):
                self.macro.tap(90, 70, jitter=5, delay_after=0)

        with patch("macrion_capabilities.random.uniform", return_value=1) as choose:
            self.runtime.start_routine("Battle", battle)
            self.runtime.start_routine("Recovery", recovery)
            self.assertTrue(recovery_waiting.wait(1))
            self.assertTrue(self.bridge.cancel_received.wait(1))
            first = next(request for request, op, _ in self.bridge.requests if op == "tap")
            self.assertEqual(1, sum(op == "tap" for _, op, _ in self.bridge.requests))
            self.bridge.complete(first, envelope(dict(completed=True)))
            result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual(["cancelled"], outcomes)
        self.assertEqual(4, choose.call_count)
        self.assertEqual([(11, 21), (91, 71)], [(args["x"], args["y"]) for _, op, args in self.bridge.requests if op == "tap"])
        self.assertEqual({}, self.bridge._pending)

    def test_authored_saved_target_clicks_inherit_the_same_jitter_contract(self):
        def reply(operation, payload):
            if operation == "detect_number":
                return dict(match=dict(x=12, y=34, frameWidth=100, frameHeight=80, number=0, confidence=96))
            if operation == "screen_info":
                return dict(width=100, height=80)
            if operation == "tap":
                return dict(completed=True)
            self.fail(operation)

        from test_macrion_authored_program import Bridge as AuthoredBridge
        bridge, output = AuthoredBridge(reply), Output()
        source = '''def play():
    found = macro.detect_number("balance")
    found.click(jitter=5, repeat=2, delay_after=0)
    assert found.center.x == 12 and found.center.y == 34 and found.value == 0
macro.start_routine("Play", play)
'''
        snapshot = dict(id="jitter", name="Jitter", revision=1, targets=["balance"], settings={})
        with patch("macrion_capabilities.random.uniform", side_effect=[2, -3, -1, 4]):
            result = run_source(source, json.dumps(snapshot), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([(14, 31), (11, 38)], [(payload["x"], payload["y"]) for op, payload in bridge.requests if op == "tap"])
        self.assertEqual({}, bridge.pending)
