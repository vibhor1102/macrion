# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Same-picture image sets through the public Python API and worker transport."""
from contextlib import contextmanager
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import GroupCancelled, Runtime
from macrion_screen import Bounds, Layout, Match, Screen, Template
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from test_macrion_capabilities import Bridge, envelope


def hit(left=10, score=0.9):
    return dict(left=left, top=20, right=left + 10, bottom=28, score=score)


class MultiTemplateTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.stop_and_join)
        self.current = dict(ready=hit(), done=None)
        self.frames = {}
        self.bridge = Bridge(self.reply)
        self.screen = Screen(Capabilities(self.runtime, self.bridge))

    def stop_and_join(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def reply(self, operation, args):
        if operation == "capture_frame":
            self.frames[args["frame"]] = dict(self.current)
            return envelope(dict(frame=args["frame"], width=100, height=80))
        if operation == "release_frame":
            self.frames.pop(args["frame"], None)
            return envelope(dict(released=True))
        self.assertEqual("find_image_set", operation)
        picture = self.frames[args["frame"]] if "frame" in args else self.current
        return envelope(dict(width=100, height=80, matches=[picture[item["target"]] for item in args["images"]]))

    @contextmanager
    def scan_clock(self):
        clock = [0.0]

        def sleep(seconds):
            self.runtime.checkpoint()
            clock[0] += seconds

        with patch("macrion_runtime.time.monotonic", side_effect=lambda: clock[0]), \
                patch.object(self.runtime, "sleep", side_effect=sleep):
            yield clock

    def test_any_keeps_missing_slots_and_all_requires_every_input(self):
        matches = self.screen.find_any(["done", "ready"])
        self.assertIsNone(matches[0])
        self.assertIsInstance(matches[1], Match)
        self.assertEqual(15, matches[1].center.x)
        self.assertIsNone(self.screen.find_all(["done", "ready"]))
        self.current["done"] = hit(left=40, score=0.8)
        self.assertEqual([45, 15], [m.center.x for m in self.screen.find_all(("done", "ready"))])
        self.current = dict(ready=None, done=None)
        self.assertIsNone(self.screen.find_any(["ready", "done"]))
        self.assertTrue(self.screen.wait_all(["ready", "done"]))
        self.assertEqual(["find_image_set"] * 5, [op for _, op, _ in self.bridge.requests])

    def test_templates_keep_own_matching_settings_and_duplicate_inputs_may_overlap(self):
        template = self.screen.template("ready", similarity=0.8, scale=0.5, color_tolerance=8)
        matches = self.screen.find_all([template, "ready", template.with_options(scale=0.75)],
            similarity=0.85, scale=1.2, color_tolerance=3, region=Bounds(0, 0, 100, 80))
        self.assertEqual([15, 15, 15], [m.center.x for m in matches])
        specs = self.bridge.requests[-1][2]["images"]
        self.assertEqual([(0.8, 0.5, 8.0), (0.85, 1.2, 3.0), (0.8, 0.75, 8.0)],
            [(s["similarity"], s["scale"], s["color_tolerance"]) for s in specs])
        self.assertTrue(all(s["limit"] == 1 and s["region"] == dict(left=0, top=0, right=100, bottom=80) for s in specs))
        self.assertEqual(0.5, template.scale)

    def test_each_template_uses_its_layout_while_plain_keys_use_call_layout(self):
        top = Layout(100, 80, 100, 80, anchor="top")
        bottom = top.with_options(anchor="bottom")
        self.screen.find_all([Template("ready", layout=top), "ready"], layout=bottom)
        self.assertEqual(["top", "bottom"], [s["layout"]["anchor"] for s in self.bridge.requests[-1][2]["images"]])

    def test_methods_and_color_mode_are_per_input_and_work_on_retained_frames_and_waits(self):
        configured = Template("done", method="ccorr")
        inputs = ["ready", configured]
        self.screen.find_any(inputs, method="sqdiff", grayscale=True)
        specs = self.bridge.requests[-1][2]["images"]
        self.assertEqual([("sqdiff", True), ("ccorr", False)], [(s["method"], s["grayscale"]) for s in specs])
        with self.screen.capture() as frame:
            before = len(self.bridge.requests)
            frame.find_all(inputs, method="ccoeff", grayscale=True)
            payload = self.bridge.requests[-1][2]
            self.assertIn("frame", payload)
            self.assertEqual([("ccoeff", True), ("ccorr", False)],
                             [(s["method"], s["grayscale"]) for s in payload["images"]])
            self.assertEqual(before + 1, len(self.bridge.requests))
        self.current = dict(ready=None, done=None)
        self.assertTrue(self.screen.wait_all(inputs, method="sqdiff", grayscale=True))
        self.assertEqual([("sqdiff", True), ("ccorr", False)],
                         [(s["method"], s["grayscale"]) for s in self.bridge.requests[-1][2]["images"]])

    def test_masks_are_frozen_per_template_in_live_and_retained_queries(self):
        inputs = [Template("ready", mask="done"), Template("done", mask=Template("ready", scale=0.5))]
        self.screen.find_all(inputs)
        specs = self.bridge.requests[-1][2]["images"]
        self.assertEqual([dict(target="done", scale=1.0, grayscale=False), dict(target="ready", scale=0.5, grayscale=False)],
                         [s["mask"] for s in specs])
        with self.screen.capture() as frame:
            frame.find_any(inputs)
            self.assertEqual([s["mask"] for s in specs], [s["mask"] for s in self.bridge.requests[-1][2]["images"]])
        before = len(self.bridge.requests)
        with self.assertRaises(ValueError):
            self.screen.find_all([inputs[0], Template("done", mask="missing")])
        self.assertEqual(before, len(self.bridge.requests))

    def test_axis_overrides_are_per_input_and_retained_queries_keep_the_same_dimensions(self):
        inputs = [Template("ready", scale=2, scale_x=3), Template("done", scale_y=0.5)]
        self.screen.find_any(inputs)
        expected = [(2.0, 3.0, None), (1.0, None, 0.5)]
        def scales():
            return [(item["scale"], item.get("scale_x"), item.get("scale_y"))
                    for item in self.bridge.requests[-1][2]["images"]]
        self.assertEqual(expected, scales())
        with self.screen.capture() as frame:
            frame.find_any(inputs, scale=0.25)
            self.assertEqual(expected, scales())
        self.current = dict(ready=None, done=None)
        self.assertTrue(self.screen.wait_all(inputs))
        self.assertEqual(expected, scales())

    def test_thresholds_remain_per_template_across_live_retained_and_disappearance_checks(self):
        inputs = [Template("ready", threshold=0.5), Template("done", threshold=127.9)]
        self.screen.find_any(inputs)
        self.assertEqual([0.5, 127.9], [item["threshold"] for item in self.bridge.requests[-1][2]["images"]])
        with self.screen.capture() as frame:
            frame.find_all(inputs)
            self.assertEqual([0.5, 127.9], [item["threshold"] for item in self.bridge.requests[-1][2]["images"]])
        self.current = dict(ready=None, done=None)
        self.assertTrue(self.screen.wait_all(inputs))
        self.assertEqual([0.5, 127.9], [item["threshold"] for item in self.bridge.requests[-1][2]["images"]])

    def test_rotation_is_per_input_and_survives_retained_and_disappearance_queries(self):
        inputs = [Template("ready", rotation=1.25), Template("done", rotation=-0.75)]
        self.screen.find_any(inputs)
        self.assertEqual([1.25, -0.75], [item["rotation"] for item in self.bridge.requests[-1][2]["images"]])
        with self.screen.capture() as frame:
            frame.find_all(inputs)
            self.assertEqual([1.25, -0.75], [item["rotation"] for item in self.bridge.requests[-1][2]["images"]])
        self.current = dict(ready=None, done=None)
        self.assertTrue(self.screen.wait_all(inputs))
        self.assertEqual([1.25, -0.75], [item["rotation"] for item in self.bridge.requests[-1][2]["images"]])

    def test_all_and_disappearance_never_accumulate_different_pictures(self):
        for name in ("find_all", "wait_all"):
            attempts = []
            with self.scan_clock() as clock:
                def reply(operation, args):
                    attempts.append(clock[0])
                    self.current = dict(ready=hit() if len(attempts) % 2 else None,
                                        done=hit(40) if len(attempts) % 2 == 0 else None)
                    return self.reply(operation, args)

                self.bridge.reply = reply
                result = getattr(self.screen, name)(["ready", "done"], timeout=0.5, scan_rate=4)
            self.assertEqual([0, 0.25, 0.5], attempts)
            if name == "find_all":
                self.assertIsNone(result)
            else:
                self.assertFalse(result)

    def test_timed_queries_share_one_scan_cadence_and_allow_the_admitted_final_retry(self):
        attempts = []
        with self.scan_clock() as clock:
            def reply(operation, args):
                attempts.append(clock[0])
                clock[0] += 0.05
                self.current["done"] = hit(40) if len(attempts) == 2 else None
                return self.reply(operation, args)

            self.bridge.reply = reply
            matches = self.screen.find_all(["ready", "done"], timeout=0.1)
        self.assertEqual([15, 45], [m.center.x for m in matches])
        self.assertEqual(2, len(attempts))
        self.assertAlmostEqual(1 / 3, attempts[1])

    def test_query_is_frozen_before_retries_and_unlimited_any_returns_one_current_picture(self):
        inputs = ["ready", "done"]
        with self.scan_clock():
            attempts = []

            def reply(operation, args):
                attempts.append(args)
                inputs.clear()
                self.current = dict(ready=None, done=hit(40) if len(attempts) == 2 else None)
                return self.reply(operation, args)

            self.bridge.reply = reply
            matches = self.screen.find_any(inputs, timeout=-1)
        self.assertEqual([None, 45], [m.center.x if m is not None else None for m in matches])
        self.assertEqual(["ready", "done"], [s["target"] for s in attempts[1]["images"]])

    def test_wait_all_succeeds_only_when_every_image_disappears_from_the_same_scan(self):
        attempts = []
        with self.scan_clock():
            def reply(operation, args):
                attempts.append(None)
                self.current = dict(ready=None, done=None if len(attempts) == 3 else hit(40))
                return self.reply(operation, args)

            self.bridge.reply = reply
            self.assertTrue(self.screen.wait_all(["ready", "done"], timeout=1, scan_rate=4))
        self.assertEqual(3, len(attempts))

    def test_frame_queries_use_only_retained_pixels_and_closed_frame_never_recaptures(self):
        with self.screen.capture() as frame:
            self.current = dict(ready=None, done=hit(40))
            self.assertIsNone(frame.find_all(["ready", "done"]))
            self.assertEqual(15, frame.find_any(["ready", "done"])[0].center.x)
            self.assertIsNone(self.screen.find_any(["ready"]))
            count = len(self.bridge.requests)
            with self.assertRaises(TypeError):
                frame.find_all(["ready"], timeout=1)
            self.assertEqual(count, len(self.bridge.requests))
        count = len(self.bridge.requests)
        for name in ("find_any", "find_all"):
            with self.assertRaisesRegex(RuntimeError, "closed"):
                getattr(frame, name)(["ready"])
        self.assertEqual(count, len(self.bridge.requests))
        self.assertEqual(1, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))

    def test_whole_input_and_timing_are_validated_before_any_scan(self):
        for inputs in (None, [], "ready", iter(["ready"]), ["ready"] * 65, ["ready", "missing"],
                       ["ready", None], ["ready", {}]):
            with self.subTest(inputs=repr(inputs)), self.assertRaises(ValueError):
                self.screen.find_all(inputs)
        for options in (dict(timeout=True), dict(timeout=float("inf")), dict(scan_rate=0),
                        dict(scan_rate=False), dict(scan_rate=float("nan")), dict(region={})):
            with self.subTest(options=options), self.assertRaises(ValueError):
                self.screen.find_any(["ready", "done"], **options)
        self.assertEqual([], self.bridge.requests)

    def test_malformed_result_slots_bounds_scores_and_dimensions_are_not_absence(self):
        for result in (None, {}, dict(width=100, height=80, matches=[]), dict(width=100, height=80, matches=[None]),
                       dict(width=100, height=80, matches=[None, None, None]),
                       dict(width=True, height=80, matches=[None, None]),
                       dict(width=100, height=80, matches=[None, {}]),
                       dict(width=100, height=80, matches=[None, dict(hit(), score=0.5)]),
                       dict(width=100, height=80, matches=[None, dict(hit(), right=101)]),
                       dict(width=100, height=80, matches=[None, [hit()]])):
            self.bridge.reply = lambda *_, result=result: envelope(result)
            with self.subTest(result=result), self.assertRaises(CapabilityError):
                self.screen.find_any(["ready", "done"])
        self.bridge.reply = self.reply
        with self.screen.capture() as frame:
            self.bridge.reply = lambda *_: envelope(dict(width=101, height=80, matches=[None, None]))
            with self.assertRaises(CapabilityError):
                frame.find_any(["ready", "done"])
            self.bridge.reply = self.reply
        with self.assertRaises(CapabilityError):
            self.screen.find_any(["ready"], region=Bounds(40, 0, 100, 80))

    def test_host_errors_propagate_once_instead_of_retrying_until_timeout(self):
        self.bridge.reply = lambda *_: envelope(status="error", message="Capture revoked")
        with self.assertRaisesRegex(CapabilityError, "Capture revoked"):
            self.screen.wait_all(["ready", "done"], timeout=10)
        self.assertEqual(1, len(self.bridge.requests))

    def test_cancellation_drains_the_whole_set_then_releases_frame_before_recovery(self):
        reading, recovered = threading.Event(), threading.Event()
        outcomes = []
        self.bridge.reply = None
        original_submit = self.bridge.submit

        def submit(operation, payload):
            request_id = original_submit(operation, payload)
            if operation == "find_image_set":
                reading.set()
            else:
                self.bridge.complete(request_id, self.reply(operation, json.loads(payload)))
            return request_id

        def observe():
            try:
                with self.runtime.execution_group("Battle"):
                    with self.screen.capture() as frame:
                        frame.find_all(["ready", "done"])
            except GroupCancelled:
                outcomes.append("cancelled")

        def recover():
            with self.runtime.execution_group("Recover", policy="cancel"):
                self.assertEqual({}, self.frames)
                recovered.set()

        with patch.object(self.bridge, "submit", side_effect=submit):
            self.runtime.start_routine("Observe", observe)
            self.assertTrue(reading.wait(2))
            self.runtime.start_routine("Recover", recover)
            try:
                self.assertTrue(self.bridge.cancel_received.wait(2))
                self.assertFalse(recovered.is_set())
            finally:
                self.bridge.complete(2, envelope(dict(width=100, height=80, matches=[hit(), None])))
            result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual(["cancelled"], outcomes)
        self.assertTrue(recovered.is_set())

    def test_authored_python_can_unpack_an_aligned_query_and_click_the_match(self):
        bridge = ProgramBridge(lambda operation, payload: dict(completed=True) if operation == "tap" else
            dict(width=100, height=80, matches=[None, hit(40)]))
        output = Output()
        result = run_source('''def work():
    matches = macro.screen.find_any(["ready", "done"])
    if matches is not None:
        ready, done = matches
        assert ready is None
        assert done is not None and done.click()
macro.start_routine("Main", work)
''', json.dumps(dict(id="image_sets", name="Images", revision=1, targets=["ready", "done"], settings={})), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["find_image_set", "tap"], [op for op, _ in bridge.requests])
