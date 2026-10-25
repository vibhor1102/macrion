# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Detection-to-click contracts through real searches, coordination and transport."""
from copy import deepcopy
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_capabilities import Capabilities
from macrion_runtime import GroupCancelled, Runtime
from macrion_screen import Bounds, Match, Screen, Template
from test_macrion_capabilities import Bridge, envelope
from test_macrion_authored_program import Output


def hit(left, score=.9):
    return dict(left=left, top=20, right=left + 10, bottom=30, score=score)


def text(value, left):
    return dict(text=value, left=left, top=20, right=left + 10, bottom=30, confidence=.9)


class SearchClickTests(unittest.TestCase):
    def setUp(self):
        self.events = []
        self.on_event = lambda event: None
        self.runtime = Runtime(on_event=lambda event: (self.events.append(event), self.on_event(event)))
        self.addCleanup(lambda: (self.runtime.stop_macro(), self.runtime.run(timeout=3)))
        self.images = dict(ready=[hit(10), hit(40, .8)], done=[hit(70)])
        self.texts = [text("Continue", 10), text("Continue", 40), text("Ready", 70)]
        self.frames = {}
        self.taps = []
        self.tap_reply = lambda payload: envelope(dict(completed=True))
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.screen = Screen(self.capabilities)

    def reply(self, operation, payload):
        if operation == "capture_frame":
            self.frames[payload["frame"]] = deepcopy((self.images, self.texts))
            return envelope(dict(frame=payload["frame"], width=100, height=80))
        if operation == "release_frame":
            self.frames.pop(payload["frame"], None)
            return envelope(dict(released=True))
        if operation == "screen_info":
            return envelope(dict(width=100, height=80))
        if operation == "tap":
            self.taps.append(payload)
            return self.tap_reply(payload)
        images, texts = self.frames[payload["frame"]] if "frame" in payload else (self.images, self.texts)
        if operation == "find_images":
            return envelope(dict(width=100, height=80, matches=images[payload["target"]][:payload["limit"]]))
        if operation == "find_image_set":
            return envelope(dict(width=100, height=80, matches=[
                next(iter(images[query["target"]]), None) for query in payload["images"]]))
        if operation == "read_text":
            return envelope(dict(width=100, height=80, blocks=texts, numberFormat="auto", alphabet="latin"))
        self.fail(operation)

    def run_body(self, body, expected="completed"):
        self.runtime.start_routine("Search and click", body)
        result = self.runtime.run(timeout=3)
        self.assertEqual(expected, result["status"], result)

    def families(self, reader):
        return ((reader.click, "ready", [15]), (reader.click_multi, "ready", [15, 45]),
                (reader.click_all, ["done", "ready"], [75, 15]),
                (reader.click_any, ["done", "ready"], [75, 15]),
                (reader.click_text, "Continue", [15]), (reader.click_multi_text, "Continue", [15, 45]),
                (reader.click_all_text, ["Ready", "Continue"], [75, 15]),
                (reader.click_any_text, ["Ready", "Continue"], [75, 15]))

    def assert_families(self, reader):
        for method, value, points in self.families(reader):
            before = len(self.taps)
            before_requests = len(self.bridge.requests)
            result = method(value, duration=.02, repeat=2, delay_after=0)
            self.assertEqual([x for x in points for _ in range(2)], [tap["x"] for tap in self.taps[before:]])
            self.assertTrue(all(tap["durationMs"] == 20 for tap in self.taps[before:]))
            results = [result] if isinstance(result, Match) else result
            self.assertEqual(points, [match.center.x for match in results])
            operations = [operation for _, operation, _ in self.bridge.requests[before_requests:]]
            self.assertEqual(1, sum(op in ("find_images", "find_image_set", "read_text") for op in operations))

    def test_live_shortcuts_return_matches_and_search_once_before_clicking_in_result_repeat_order(self):
        self.run_body(lambda: self.assert_families(self.screen))
        self.assertEqual(8, sum(event["type"] == "action_started" for event in self.events))

    def test_frame_shortcuts_use_the_owned_picture_and_do_not_allow_waiting_or_closed_reads(self):
        def body():
            with self.screen.capture() as frame:
                self.images = dict(ready=[], done=[])
                self.texts = []
                self.assert_families(frame)
                count = len(self.bridge.requests)
                with self.assertRaises(TypeError):
                    frame.click("ready", timeout=1)
                with self.assertRaises(TypeError):
                    frame.click_text("Continue", scan_rate=3)
                self.assertEqual(count, len(self.bridge.requests))
            count = len(self.bridge.requests)
            for method, value, _ in self.families(frame):
                with self.assertRaisesRegex(RuntimeError, "closed"):
                    method(value)
            self.assertEqual(count, len(self.bridge.requests))

        self.run_body(body)
        self.assertEqual({}, self.frames)
        self.assertEqual(1, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))
        self.assertEqual(1, sum(op == "release_frame" for _, op, _ in self.bridge.requests))

    def test_missing_slots_are_preserved_and_all_requires_every_query_before_any_tap(self):
        self.images["done"] = []

        def body():
            for method, values in ((self.screen.click_any, ["done", "ready"]),
                                   (self.screen.click_any_text, ["Missing", "Continue"])):
                result = method(values, delay_after=0)
                self.assertIsNone(result[0])
                self.assertEqual(15, result[1].center.x)
            count = len(self.taps)
            self.assertIsNone(self.screen.click_all(["ready", "done"]))
            self.assertIsNone(self.screen.click_all_text(["Continue", "Missing"]))
            self.assertEqual(count, len(self.taps))
            self.images["ready"] = []
            self.texts = []
            for method, value, _ in self.families(self.screen):
                result = method(value)
                self.assertEqual([] if "multi" in method.__name__ else None, result)
            self.assertEqual(count, len(self.taps))

        self.run_body(body)
        self.assertEqual([15, 15], [tap["x"] for tap in self.taps])

    def test_zero_repeat_searches_and_returns_matches_without_acquiring_an_input_turn(self):
        for method, value, points in self.families(self.screen):
            result = method(value, repeat=0)
            matches = [result] if isinstance(result, Match) else result
            self.assertEqual(points, [match.center.x for match in matches])
        self.assertEqual([], self.taps)
        self.assertFalse(any(event["type"] == "action_started" for event in self.events))

    def test_duplicate_slots_and_template_offsets_keep_the_same_destinations_as_explicit_matches(self):
        configured = Template("ready", offset=(7, -2), offset_in_pixels=True)

        def body():
            matches = self.screen.click_all([configured, configured], repeat=2, delay_after=0)
            self.assertEqual([15, 15], [match.center.x for match in matches])
            self.assertEqual([22, 22], [match.click_point.x for match in matches])
            self.screen.click_all_text(["Continue", "CONTINUE"], delay_after=0)

        self.run_body(body)
        self.assertEqual([(22, 23)] * 4 + [(15, 25)] * 2, [(tap["x"], tap["y"]) for tap in self.taps])

    def test_search_and_click_options_validate_before_any_capture_or_input(self):
        invalid = (dict(duration=0), dict(duration=True), dict(repeat=-1), dict(repeat=True), dict(repeat=2**31),
                   dict(delay_before=-1), dict(delay_after=float("inf")), dict(delay_before="1"))
        for method, value, _ in self.families(self.screen):
            for options in invalid:
                with self.subTest(method=method.__name__, options=options), self.assertRaises(ValueError):
                    method(value, **options)
            with self.assertRaises(TypeError):
                method(value, unknown=True)
        self.assertEqual([], self.bridge.requests)

    def test_timed_retry_and_text_filters_use_the_same_search_options_without_extra_captures(self):
        original_reply = self.bridge.reply
        attempts = 0

        def reply(operation, payload):
            nonlocal attempts
            if operation == "find_images":
                attempts += 1
                if attempts == 1:
                    return envelope(dict(width=100, height=80, matches=[]))
            return original_reply(operation, payload)

        self.bridge.reply = reply

        def body():
            result = self.screen.click("ready", timeout=2, scan_rate=1000, delay_after=0)
            self.assertIsInstance(result, Match)
            self.texts = [text("C0ntinue!", 10)]
            self.assertEqual(1, self.screen.click_text(r"C\dntinue", segment="regex", blacklist="!", scale=2,
                                                     delay_after=0).score)

        self.run_body(body)
        self.assertEqual(2, attempts)
        self.assertEqual([15, 15], [tap["x"] for tap in self.taps])
        reading = next(payload for _, op, payload in self.bridge.requests if op == "read_text")
        self.assertEqual(2, reading["scale"])

    def test_rejected_tap_aborts_the_batch_instead_of_returning_successful_matches(self):
        self.tap_reply = lambda payload: envelope(dict(completed=len(self.taps) != 2))
        self.run_body(lambda: self.screen.click_multi("ready", repeat=2, delay_after=0), expected="error")
        self.assertEqual([15, 15], [tap["x"] for tap in self.taps])
        self.assertEqual({}, self.bridge._pending)

    def test_stop_between_taps_prevents_remaining_repeats_and_results(self):
        returned = []
        original_sleep = self.runtime.sleep

        def stop_after_first_tap(seconds):
            if seconds == .2 and self.taps:
                self.runtime.stop_macro()
            original_sleep(seconds)

        with patch.object(self.runtime, "sleep", side_effect=stop_after_first_tap):
            self.run_body(lambda: returned.append(self.screen.click_multi("ready", repeat=3, delay_after=.2)), expected="stopped")
        self.assertEqual([], returned)
        self.assertEqual([15], [tap["x"] for tap in self.taps])
        self.assertEqual({}, self.bridge._pending)

    def test_other_routine_cannot_interleave_taps_inside_one_batch(self):
        first_tap, competing = threading.Event(), threading.Event()

        def event(value):
            if value["type"] == "group_waiting" and value.get("group") == "Tap":
                competing.set()

        def tap(payload):
            if payload["x"] == 15 and not first_tap.is_set():
                first_tap.set()
                self.assertTrue(competing.wait(1))
            return envelope(dict(completed=True))

        def other():
            self.assertTrue(first_tap.wait(1))
            self.capabilities.perform_tap(99, 70, delay_after=0)

        self.on_event = event
        self.tap_reply = tap
        self.runtime.start_routine("Other routine", other)
        self.run_body(lambda: self.screen.click_multi("ready", repeat=2, delay_after=0))
        self.assertEqual([15, 15, 45, 45, 99], [tap["x"] for tap in self.taps])

    def test_recovery_cancels_remaining_batch_taps_and_can_take_its_input_turn(self):
        first_tap = threading.Event()
        outcomes = []

        def tap(payload):
            first_tap.set()
            return envelope(dict(completed=True))

        def recover():
            self.assertTrue(first_tap.wait(1))
            with self.runtime.execution_group("Recovery", policy="cancel"):
                self.capabilities.perform_tap(95, 70, delay_after=0)

        def battle():
            try:
                with self.runtime.execution_group("Battle"):
                    self.screen.click_multi("ready", repeat=3, delay_after=.5)
                outcomes.append("unexpected completion")
            except GroupCancelled:
                outcomes.append("cancelled")

        self.tap_reply = tap
        self.runtime.start_routine("Recovery", recover)
        self.run_body(battle)
        self.assertEqual(["cancelled"], outcomes)
        self.assertEqual([15, 95], [tap["x"] for tap in self.taps])

    def test_authored_program_uses_shortcuts_through_the_implicit_macro_sdk(self):
        from macrion_authored_program import run_source

        source = '''from macrion import Match
def play():
    found = macro.screen.click("ready", repeat=2, delay_after=0)
    assert isinstance(found, Match)
    with macro.screen.capture() as frame:
        words = frame.click_all_text(["Continue", "Ready"], delay_after=0)
        assert words is not None and len(words) == 2
    macro.report("Shortcuts complete")
macro.start_routine("Main", play)
'''
        output = Output()
        snapshot = dict(id="clicks", name="Clicks", revision=1, targets=["ready", "done"], settings={})
        result = run_source(source, json.dumps(snapshot), output, self.bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([], output.errors)
        self.assertIn("Shortcuts complete", output.messages)
        self.assertEqual([15, 15, 15, 75], [tap["x"] for tap in self.taps])
        self.assertEqual({}, self.frames)


if __name__ == "__main__":
    unittest.main()
