# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Retained-frame ownership through the real Python runtime and worker adapter."""

from dataclasses import FrozenInstanceError
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import GroupCancelled, MacroStopped, Runtime
from macrion_screen import Screen
from test_macrion_capabilities import Bridge, envelope


class ScreenTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.stop_and_join)
        self.owned = {}
        self.current_rgb = 0x123456
        self.bridge = Bridge(self.reply)
        self.screen = Screen(Capabilities(self.runtime, self.bridge))

    def stop_and_join(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def reply(self, operation, payload):
        frame_id = payload["frame"]
        if operation == "capture_frame":
            self.owned[frame_id] = self.current_rgb
            return envelope({"frame": frame_id, "width": 10, "height": 20})
        if operation == "release_frame":
            self.owned.pop(frame_id, None)
            return envelope({"released": True})
        self.assertEqual("frame_pixels", operation)
        return envelope({"colors": [self.owned[frame_id] for _ in payload["points"]]})

    def test_frames_are_independent_fixed_pictures_and_rgb_channels_are_immutable(self):
        with self.screen.capture() as first:
            self.current_rgb = 0xAABBCC
            with self.screen.capture() as second:
                self.assertEqual((10, 20), (first.width, first.height))
                color = first.pixel(0, 0)
                self.assertEqual((0x12, 0x34, 0x56), (color.red, color.green, color.blue))
                self.assertEqual(0x123456, color.rgb)
                self.assertEqual("#123456", str(color))
                with self.assertRaises(FrozenInstanceError):
                    color.red = 0
                self.assertEqual([0xAABBCC, 0xAABBCC], [c.rgb for c in second.pixels([(0, 0), (9, 19)])])
            self.assertTrue(second.closed)
            self.assertFalse(first.closed)
            self.assertEqual(0x123456, first.pixel(9, 19).rgb)
        self.assertTrue(first.closed)
        self.assertEqual({}, self.owned)
        self.assertEqual(2, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))
        self.assertEqual({}, self.bridge._pending)

    def test_closed_or_nested_contexts_never_silently_recapture(self):
        with self.screen.capture() as frame:
            with self.assertRaisesRegex(RuntimeError, "entered twice"):
                with frame:
                    self.fail("Nested entry was allowed")
        count = len(self.bridge.requests)
        frame.close()
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.pixel(0, 0)
        with self.assertRaisesRegex(RuntimeError, "closed"):
            with frame:
                self.fail("Closed frame reopened")
        self.assertEqual(count, len(self.bridge.requests))

    def test_pixel_indices_are_validated_before_any_host_request(self):
        with self.screen.capture() as frame:
            count = len(self.bridge.requests)
            invalid = ([], None, "0,0", [(0,)], [(False, 0)], [(0.0, 1)], [(-1, 0)], [(10, 0)],
                       [(0, 20)], [(float("nan"), 0)], [(0, 0)] * 1025, [(0, 0), (100, 100)])
            for points in invalid:
                with self.subTest(points=repr(points)[:80]), self.assertRaises(ValueError):
                    frame.pixels(points)
            self.assertEqual(count, len(self.bridge.requests))

    def test_authored_error_is_preserved_and_leaving_scope_releases_pixels(self):
        with self.assertRaisesRegex(ValueError, "authored error"):
            with self.screen.capture():
                raise ValueError("authored error")
        self.assertEqual({}, self.owned)

    def test_invalid_capture_metadata_releases_even_an_unpublished_frame(self):
        for metadata in ({}, {"width": True, "height": 20}, {"width": 10, "height": 0},
                         {"width": 1.5, "height": 20}, {"frame": "wrong", "width": 10, "height": 20}):
            def reply(operation, payload):
                if operation == "capture_frame":
                    self.owned[payload["frame"]] = self.current_rgb
                    return envelope({"frame": payload["frame"], **metadata})
                return self.reply(operation, payload)

            self.bridge.reply = reply
            with self.subTest(metadata=metadata), self.assertRaises(CapabilityError):
                self.screen.capture()
            self.assertEqual({}, self.owned)

    def test_invalid_pixel_replies_are_errors_instead_of_invented_colors(self):
        with self.screen.capture() as frame:
            for result in ({}, {"colors": []}, {"colors": [True]}, {"colors": [-1]},
                           {"colors": [0x1000000]}, {"colors": [1.5]}, {"colors": [None]}):
                self.bridge.reply = lambda op, payload, result=result: envelope(result)
                with self.subTest(result=result), self.assertRaises(CapabilityError):
                    frame.pixel(0, 0)
            self.bridge.reply = self.reply

    def test_stop_between_capture_and_reply_still_releases_the_known_frame_id(self):
        original_poll = self.bridge.poll
        stopped = False

        def stop_before_delivery(request_id, wait_ms):
            nonlocal stopped
            result = original_poll(request_id, wait_ms)
            if not stopped:
                stopped = True
                self.runtime.stop_macro()
            return result

        with patch.object(self.bridge, "poll", side_effect=stop_before_delivery):
            with self.assertRaises(MacroStopped):
                self.screen.capture()
        self.assertEqual({}, self.owned)
        self.assertEqual(["capture_frame", "release_frame"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual({}, self.bridge._pending)

    def test_cancelled_read_and_frame_release_finish_before_recovery_gets_the_turn(self):
        reading = threading.Event()
        releasing = threading.Event()
        recovery_started = threading.Event()
        outcomes = []

        def reply(operation, payload):
            if operation == "frame_pixels":
                reading.set()
                return None
            if operation == "release_frame":
                releasing.set()
                return None
            return self.reply(operation, payload)

        # A None reply leaves this controlled request pending until complete().
        self.bridge.reply = None
        original_submit = self.bridge.submit

        def submit(operation, payload):
            import json
            request_id = original_submit(operation, payload)
            result = reply(operation, json.loads(payload))
            if result is not None:
                self.bridge.complete(request_id, result)
            return request_id

        def original():
            try:
                with self.runtime.execution_group("Battle"):
                    with self.screen.capture() as frame:
                        frame.pixel(0, 0)
                outcomes.append("unexpected success")
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            with self.runtime.execution_group("Recovery", policy="cancel"):
                self.assertEqual({}, self.owned)
                recovery_started.set()

        with patch.object(self.bridge, "submit", side_effect=submit):
            original_handle = self.runtime.start_routine("Battle", original)
            self.assertTrue(reading.wait(2))
            self.runtime.start_routine("Recovery", recovery)
            try:
                self.assertTrue(self.bridge.cancel_received.wait(2))
            finally:
                self.bridge.complete(2, envelope(status="cancelled", message="Read drained"))
            self.assertTrue(releasing.wait(2))
            try:
                self.assertFalse(recovery_started.is_set())
                self.assertFalse(original_handle.done.is_set())
            finally:
                self.owned.clear()
                self.bridge.complete(3, envelope({"released": True}))
            result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual(["cancelled"], outcomes)
        self.assertTrue(recovery_started.is_set())
        self.assertEqual([1, 2, 3], self.bridge.forgotten)


if __name__ == "__main__":
    unittest.main()
