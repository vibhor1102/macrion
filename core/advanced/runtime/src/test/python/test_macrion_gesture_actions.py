# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Gesture repetition/timing through the real facade, runtime and host adapter."""
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro
from macrion_capabilities import Capabilities
from macrion_runtime import GroupCancelled, Runtime
from macrion_screen import Bounds, Layout, Match
from test_macrion_capabilities import Bridge, envelope
from test_macrion_authored_program import Output


STROKES = [{"path": {"nodes": [{"position": {"x": 10, "y": 20}}]}, "duration": 0.02, "start": 0}]


class GestureActionTests(unittest.TestCase):
    def fixture(self, reply=None, runtime=None):
        runtime = runtime or Runtime()
        self.addCleanup(lambda: (runtime.stop_macro(), runtime.run(timeout=3)))
        bridge = Bridge(reply or (lambda *_: envelope({"completed": True})))
        capabilities = Capabilities(runtime, bridge)
        macro = _Macro(runtime, capabilities, {}, Output())
        return runtime, bridge, macro, capabilities

    def calls(self, macro, capabilities):
        found = Match(0.9, Bounds(10, 20, 20, 28), capabilities.click_point)
        return {
            "tap": lambda **kw: macro.tap(10, 20, duration=0.02, **kw),
            "swipe": lambda **kw: macro.swipe(10, 20, 30, 40, duration=0.02, **kw),
            "recorded": lambda **kw: macro.gesture(STROKES, **kw),
            "named": lambda **kw: macro.gesture("collect_reward", **kw),
            "match": lambda **kw: found.click(duration=0.02, **kw),
        }

    def finish(self, runtime, expected="completed"):
        result = runtime.run(timeout=3)
        self.assertEqual(expected, result["status"], result)
        return result

    def test_defaults_wait_after_the_final_gesture_separately_from_contact_duration(self):
        for kind in ("tap", "swipe", "recorded", "named", "match"):
            with self.subTest(kind=kind):
                order = []
                runtime, bridge, macro, capabilities = self.fixture(
                    lambda op, _: order.append(op) or envelope({"completed": True}))

                def sleep(seconds):
                    runtime.checkpoint()
                    if seconds:
                        order.append(seconds)

                def body():
                    self.assertTrue(self.calls(macro, capabilities)[kind]())
                    order.append("returned")

                with patch.object(runtime, "sleep", side_effect=sleep):
                    runtime.start_routine(kind, body)
                    self.finish(runtime)
                operation = "tap" if kind == "match" else "gesture" if kind in ("named", "recorded") else kind
                self.assertEqual([operation, 0.1, "returned"], order)
                payload = bridge.requests[0][2]
                if kind in ("tap", "swipe", "match"):
                    self.assertEqual(20, payload["durationMs"])
                elif kind == "recorded":
                    self.assertEqual(20, payload["strokes"][0]["durationMs"])

    def test_before_and_after_delays_apply_to_every_repeat_without_changing_paths(self):
        for kind in ("tap", "swipe", "recorded", "named", "match"):
            with self.subTest(kind=kind):
                order = []
                runtime, bridge, macro, capabilities = self.fixture(
                    lambda op, _: order.append(op) or envelope({"completed": True}))

                def sleep(seconds):
                    runtime.checkpoint()
                    if seconds:
                        order.append(seconds)

                with patch.object(runtime, "sleep", side_effect=sleep):
                    runtime.start_routine(kind, lambda: self.calls(macro, capabilities)[kind](
                        repeat=3, delay_before=0.2, delay_after=0.3))
                    self.finish(runtime)
                operation = bridge.requests[0][1]
                self.assertEqual([0.2, operation, 0.3] * 3, order)
                self.assertEqual(3, len(bridge.requests))
                self.assertTrue(all(payload == bridge.requests[0][2] for _, _, payload in bridge.requests))

    def test_zero_repeat_is_a_no_op_and_zero_delay_disables_settling(self):
        runtime, bridge, macro, _ = self.fixture()
        delays = []

        def sleep(seconds):
            runtime.checkpoint()
            if seconds:
                delays.append(seconds)

        def body():
            self.assertTrue(macro.tap(10, 20, repeat=0, delay_before=100, delay_after=100))
            self.assertTrue(macro.swipe(10, 20, 30, 40, repeat=0))
            self.assertTrue(macro.gesture(STROKES, repeat=0))
            self.assertTrue(macro.tap(10, 20, delay_after=0))

        with patch.object(runtime, "sleep", side_effect=sleep):
            runtime.start_routine("No unnecessary waits", body)
            self.finish(runtime)
        self.assertEqual([], delays)
        self.assertEqual(["tap"], [op for _, op, _ in bridge.requests])

    def test_invalid_options_fail_before_any_host_work_or_delay(self):
        runtime, bridge, macro, capabilities = self.fixture()
        for value in (-1, True, 1.5, "2", None, 2**31):
            for call in self.calls(macro, capabilities).values():
                with self.subTest(repeat=value), self.assertRaises(ValueError):
                    call(repeat=value)
        for parameter in ("delay_before", "delay_after"):
            for value in (-0.1, True, None, "1", float("inf"), float("nan"), 2**2000):
                for call in self.calls(macro, capabilities).values():
                    with self.subTest(parameter=parameter, value=value), self.assertRaises(ValueError):
                        call(**{parameter: value})
        self.assertEqual([], bridge.requests)

    def test_invalid_later_stroke_is_rejected_before_the_first_repetition(self):
        runtime, bridge, macro, _ = self.fixture()
        invalid = STROKES + [{"path": {"nodes": []}, "duration": 0.02, "start": 0}]
        with self.assertRaises(ValueError):
            macro.gesture(invalid, repeat=3)
        self.assertEqual([], bridge.requests)

    def test_layout_reference_is_sent_for_inline_paths_and_named_resource_overrides(self):
        runtime, bridge, macro, _ = self.fixture()
        panel = Layout(100, 100, 400, 200, anchor="right", viewport=Bounds(20, 10, 380, 190))

        def body():
            macro.gesture(STROKES, layout=panel, repeat=2, delay_after=0)
            macro.gesture("collect_reward", layout=panel, delay_after=0)

        runtime.start_routine("Portable paths", body)
        self.finish(runtime)
        self.assertEqual(3, len(bridge.requests))
        for _, operation, payload in bridge.requests:
            self.assertEqual("gesture", operation)
            self.assertEqual((100, 100), (payload["referenceWidth"], payload["referenceHeight"]))
            self.assertEqual(panel._screen_options(), payload["layout"])
        # Mapping is performed once in the host, with the recording's own
        # reference for named resources. Never eagerly scale inline coordinates.
        self.assertEqual(10, bridge.requests[0][2]["strokes"][0]["path"]["nodes"][0]["position"]["x"])
        self.assertEqual("collect_reward", bridge.requests[2][2]["resource"])
        self.assertEqual(bridge.requests[0][2], bridge.requests[1][2])

    def test_invalid_gesture_layout_is_rejected_without_any_host_work(self):
        _, bridge, macro, _ = self.fixture()
        for layout in (True, "fit", {}, 1):
            for strokes in (STROKES, "collect_reward"):
                with self.subTest(layout=layout, strokes=strokes), self.assertRaises(ValueError):
                    macro.gesture(strokes, layout=layout)
        self.assertEqual([], bridge.requests)

    def test_default_recordings_do_not_invent_inline_reference_geometry(self):
        runtime, bridge, macro, _ = self.fixture()
        runtime.start_routine("Actual or owned reference", lambda: (
            macro.gesture(STROKES, delay_after=0), macro.gesture("collect_reward", delay_after=0)))
        self.finish(runtime)
        for _, _, payload in bridge.requests:
            self.assertNotIn("referenceWidth", payload)
            self.assertNotIn("layout", payload)

    def test_strokes_are_detached_before_waiting_for_the_first_gesture(self):
        runtime, bridge, macro, _ = self.fixture()
        strokes = [{"path": {"nodes": [{"position": {"x": 10, "y": 20}}]}, "duration": 0.02, "start": 0}]

        def sleep(seconds):
            runtime.checkpoint()
            if seconds == 0.2:
                strokes[0]["path"]["nodes"][0]["position"]["x"] = 999

        with patch.object(runtime, "sleep", side_effect=sleep):
            runtime.start_routine("Fixed gesture arguments", lambda: macro.gesture(strokes, repeat=2, delay_before=0.2))
            self.finish(runtime)
        self.assertEqual([10, 10], [payload["strokes"][0]["path"]["nodes"][0]["position"]["x"]
                                   for _, _, payload in bridge.requests])

    def test_host_failure_does_not_repeat_or_sleep_after_a_failed_gesture(self):
        order = []

        def reply(op, payload):
            order.append(op)
            return envelope({"completed": len([step for step in order if step == op]) == 1})

        runtime, bridge, macro, _ = self.fixture(reply)

        def sleep(seconds):
            runtime.checkpoint()
            if seconds:
                order.append(seconds)

        with patch.object(runtime, "sleep", side_effect=sleep):
            runtime.start_routine("Failed repeat", lambda: macro.tap(10, 20, repeat=3, delay_before=0.2, delay_after=0.3))
            self.finish(runtime, "error")
        self.assertEqual([0.2, "tap", 0.3, 0.2, "tap"], order)
        self.assertEqual(2, len(bridge.requests))

    def test_stop_interrupts_before_and_after_delays_and_prevents_further_repeats(self):
        for parameter, expected_requests in (("delay_before", 0), ("delay_after", 1)):
            with self.subTest(parameter=parameter):
                waiting = threading.Event()

                class ObservedRuntime(Runtime):
                    def sleep(self, seconds):
                        if seconds == 30:
                            waiting.set()
                        return super().sleep(seconds)

                runtime, bridge, macro, _ = self.fixture(runtime=ObservedRuntime())
                runtime.start_routine("Interrupt settling", lambda: macro.tap(10, 20, repeat=3, **{parameter: 30}))
                self.assertTrue(waiting.wait(2))
                runtime.stop_macro()
                self.finish(runtime, "stopped")
                self.assertEqual(expected_requests, len(bridge.requests))

    def test_cancel_during_delay_runs_recovery_without_another_old_repetition(self):
        waiting = threading.Event()
        recovered = []

        class ObservedRuntime(Runtime):
            def sleep(self, seconds):
                if seconds == 30:
                    waiting.set()
                return super().sleep(seconds)

        runtime, bridge, macro, _ = self.fixture(runtime=ObservedRuntime())

        def original():
            try:
                with macro.execution_group("Battle"):
                    macro.tap(10, 20, repeat=3, delay_after=30)
            except GroupCancelled:
                recovered.append("cancelled")

        def recovery():
            with macro.execution_group("Recovery", policy="cancel"):
                macro.tap(50, 60, delay_after=0)

        runtime.start_routine("Original", original)
        self.assertTrue(waiting.wait(2))
        runtime.start_routine("Recovery", recovery)
        self.finish(runtime)
        self.assertEqual(["cancelled"], recovered)
        self.assertEqual([10, 50], [payload["x"] for _, _, payload in bridge.requests])

    def test_cancellation_drains_submitted_repeat_before_recovery(self):
        runtime, _, _, _ = self.fixture()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        macro = _Macro(runtime, capabilities, {}, Output())
        recovered = threading.Event()
        outcomes = []

        def original():
            try:
                macro.tap(10, 20, repeat=3)
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            with macro.execution_group("Recover", policy="cancel"):
                self.assertEqual([1], bridge.forgotten)
                recovered.set()

        runtime.start_routine("Original", original)
        self.assertTrue(bridge.submitted.wait(2))
        runtime.start_routine("Recovery", recovery)
        try:
            self.assertTrue(bridge.cancel_received.wait(2))
            self.assertFalse(recovered.is_set())
        finally:
            bridge.complete(1, envelope({"completed": True}))
        self.finish(runtime)
        self.assertEqual(["cancelled"], outcomes)
        self.assertEqual(1, len(bridge.requests))
        self.assertTrue(recovered.is_set())

    def test_concurrent_group_cannot_interleave_the_repeats_or_settling_delay(self):
        waiting = threading.Event()
        release = threading.Event()
        competing = threading.Event()

        class ObservedRuntime(Runtime):
            def sleep(self, seconds):
                if seconds == 10:
                    waiting.set()
                    if not release.wait(2):
                        raise RuntimeError("Test did not release the settling delay")
                return super().sleep(0)

        runtime, bridge, macro, _ = self.fixture(runtime=ObservedRuntime())
        self.addCleanup(release.set)

        def other():
            with macro.execution_group("Concurrent", policy="concurrent"):
                competing.set()
                macro.tap(50, 60, delay_after=0)

        runtime.start_routine("Repeat", lambda: macro.tap(10, 20, repeat=3, delay_after=10))
        self.assertTrue(waiting.wait(2))
        runtime.start_routine("Other", other)
        self.assertTrue(competing.wait(2))
        self.assertEqual([10], [payload["x"] for _, _, payload in bridge.requests])
        release.set()
        self.finish(runtime)
        self.assertEqual([10, 10, 10, 50], [payload["x"] for _, _, payload in bridge.requests])


if __name__ == "__main__":
    unittest.main()
