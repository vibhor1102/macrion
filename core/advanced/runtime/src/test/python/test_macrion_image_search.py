# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Public image objects using the real runtime and transport with controlled screen replies."""
from dataclasses import FrozenInstanceError
from contextlib import contextmanager
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import Runtime, GroupCancelled
from macrion_screen import Bounds, Match, Point, Screen, Template
from test_macrion_capabilities import Bridge, envelope
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from macrion_authored_program import run_source


def hit(left=10, top=20, score=0.9):
    return dict(left=left, top=top, right=left + 10, bottom=top + 8, score=score)


class ImageSearchTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.stop_and_join)
        self.current = [hit()]
        self.frames = {}
        self.bridge = Bridge(self.reply)
        self.screen = Screen(Capabilities(self.runtime, self.bridge))

    def stop_and_join(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def reply(self, operation, args):
        if operation == "capture_frame":
            self.frames[args["frame"]] = list(self.current)
            return envelope(dict(frame=args["frame"], width=100, height=80))
        if operation == "release_frame":
            self.frames.pop(args["frame"], None)
            return envelope(dict(released=True))
        if operation == "frame_pixels":
            return envelope(dict(colors=[0x123456] * len(args["points"])))
        if operation == "tap":
            return envelope(dict(completed=True))
        self.assertEqual("find_images", operation)
        entries = self.frames[args["frame"]] if "frame" in args else self.current
        return envelope(dict(width=100, height=80, matches=entries[:args["limit"]]))

    @contextmanager
    def scan_clock(self):
        clock = [0.0]

        def sleep(seconds):
            self.runtime.checkpoint()
            clock[0] += seconds

        with patch("macrion_runtime.time.monotonic", side_effect=lambda: clock[0]), \
                patch.object(self.runtime, "sleep", side_effect=sleep):
            yield clock

    def test_live_best_match_and_multiple_results_are_rich_fixed_observations(self):
        self.current = [hit(score=1.0), hit(left=40, score=0.8)]
        best = self.screen.find("ready")
        self.assertIsInstance(best, Match)
        self.assertEqual(1.0, best.score)
        self.assertEqual(Bounds(10, 20, 20, 28), best.bounds)
        self.assertEqual((10, 8), (best.bounds.width, best.bounds.height))
        self.assertEqual(Point(15, 24), best.center)
        self.assertEqual([1.0, 0.8], [m.score for m in self.screen.find_multi("ready")])
        self.current = []
        self.assertIsNone(self.screen.find("ready"))
        self.assertEqual([], self.screen.find_multi("ready"))
        self.assertEqual(Point(15, 24), best.center)
        with self.assertRaises(FrozenInstanceError):
            best.score = 0
        self.assertEqual(["find_images"] * 4, [op for _, op, _ in self.bridge.requests])

    def test_template_variants_and_call_options_preserve_independent_defaults(self):
        template = self.screen.template("ready", similarity=0.85, scale=1.2, color_tolerance=8)
        variant = template.with_options(scale=0.5, similarity=0.8)
        self.assertEqual((0.85, 1.2, 8), (template.similarity, template.scale, template.color_tolerance))
        self.assertEqual((0.8, 0.5, 8), (variant.similarity, variant.scale, variant.color_tolerance))
        self.screen.find(template, similarity=0.9, color_tolerance=None, region=Bounds(0, 0, 100, 80))
        payload = self.bridge.requests[-1][2]
        self.assertEqual(dict(target="ready", similarity=0.85, scale=1.2, color_tolerance=8.0, limit=1, method="ccoeff", grayscale=False,
                              region=dict(left=0, top=0, right=100, bottom=80)), payload)
        self.screen.find_multi(variant, limit=12)
        self.assertEqual(dict(target="ready", similarity=0.8, scale=0.5, color_tolerance=8.0, limit=12, method="ccoeff", grayscale=False),
                         self.bridge.requests[-1][2])
        self.screen.find("ready")
        self.assertEqual((0.7, 1.0, None), tuple(self.bridge.requests[-1][2][key] for key in
                                               ("similarity", "scale", "color_tolerance")))

    def test_template_defaults_win_over_call_options_while_resource_keys_use_call_options(self):
        self.screen.find(Template("ready"), similarity=0.99, scale=0.5, color_tolerance=1)
        self.assertEqual(dict(target="ready", similarity=0.7, scale=1.0, color_tolerance=None, limit=1, method="ccoeff", grayscale=False),
                         self.bridge.requests[-1][2])
        self.screen.find("ready", similarity=0.8, scale=0.5, color_tolerance=1)
        self.assertEqual(dict(target="ready", similarity=0.8, scale=0.5, color_tolerance=1.0, limit=1, method="ccoeff", grayscale=False),
                         self.bridge.requests[-1][2])
        changed = self.screen.template("ready").with_options(similarity=0.8, color_tolerance=2)
        self.screen.find(changed, similarity=0.99, scale=0.5, color_tolerance=None)
        self.assertEqual(dict(target="ready", similarity=0.8, scale=1.0, color_tolerance=2.0, limit=1, method="ccoeff", grayscale=False),
                         self.bridge.requests[-1][2])

    def test_matching_methods_and_color_mode_preserve_template_precedence_and_fixed_frames(self):
        template = self.screen.template("ready", method="ccorr", grayscale=True)
        variant = template.with_options(method="sqdiff", grayscale=False)
        self.assertEqual(("ccorr", True), (template.method, template.grayscale))
        self.assertEqual(("sqdiff", False), (variant.method, variant.grayscale))
        self.screen.find(template, method="sqdiff", grayscale=False)
        self.assertEqual(("ccorr", True), tuple(self.bridge.requests[-1][2][key] for key in ("method", "grayscale")))
        self.screen.find("ready", method="sqdiff", grayscale=True)
        self.assertEqual(("sqdiff", True), tuple(self.bridge.requests[-1][2][key] for key in ("method", "grayscale")))
        with self.screen.capture() as frame:
            self.current = []
            self.assertIsInstance(frame.find(variant, method="ccoeff", grayscale=True), Match)
            payload = self.bridge.requests[-1][2]
            self.assertEqual(("sqdiff", False), (payload["method"], payload["grayscale"]))
            self.assertIn("frame", payload)
        self.assertTrue(self.screen.wait("ready", method="ccorr", grayscale=True))
        self.assertEqual(("ccorr", True), tuple(self.bridge.requests[-1][2][key] for key in ("method", "grayscale")))
        self.screen.find(Template("ready"), method="sqdiff", grayscale=True)
        self.assertEqual(("ccoeff", False), tuple(self.bridge.requests[-1][2][key] for key in ("method", "grayscale")))

    def test_invalid_matching_controls_fail_before_capture_or_host_work(self):
        for options in (dict(method="unknown"), dict(method=0), dict(method=None), dict(method=False),
                        dict(grayscale=1), dict(grayscale="false"), dict(grayscale=None)):
            with self.subTest(options=options):
                before = len(self.bridge.requests)
                with self.assertRaises(ValueError):
                    self.screen.find("ready", **options)
                with self.assertRaises(ValueError):
                    self.screen.template("ready", **options)
                self.assertEqual(before, len(self.bridge.requests))

    def test_masks_use_independent_geometry_and_variants_can_remove_them(self):
        mask = Template("done", scale=2, grayscale=True, similarity=0.99, mask="missing")
        template = self.screen.template("ready", scale=2, mask=mask)
        self.screen.find(template)
        self.assertEqual(dict(target="done", scale=2.0, grayscale=True), self.bridge.requests[-1][2]["mask"])
        self.assertEqual(0.7, self.bridge.requests[-1][2]["similarity"])
        plain = template.with_options(mask="done")
        self.screen.find(plain)
        self.assertEqual(2.0, self.bridge.requests[-1][2]["scale"])
        self.assertEqual(dict(target="done", scale=1.0, grayscale=False), self.bridge.requests[-1][2]["mask"])
        with self.screen.capture() as frame:
            before = len(self.bridge.requests)
            self.assertIsInstance(frame.find(template), Match)
            self.assertEqual(before + 1, len(self.bridge.requests))
            self.assertIn("frame", self.bridge.requests[-1][2])
            self.assertEqual(dict(target="done", scale=2.0, grayscale=True), self.bridge.requests[-1][2]["mask"])
        removed = template.with_options(mask=None)
        self.screen.find(removed)
        self.assertNotIn("mask", self.bridge.requests[-1][2])
        self.assertIs(mask, template.mask)
        self.assertIsNone(removed.mask)

    def test_axis_overrides_replace_uniform_scale_and_uniform_variants_reset_both_axes(self):
        template = self.screen.template("ready", scale=2, scale_x=3, scale_y=0.5)
        variants = [(template, 2, 3, 0.5),
                    (template.with_options(scale=4), 4, None, None),
                    (template.with_options(scale=4, scale_y=0.75), 4, None, 0.75),
                    (template.with_options(scale_x=None), 2, None, 0.5)]
        for variant, scale, x, y in variants:
            self.screen.find(variant, scale=0.25)
            payload = self.bridge.requests[-1][2]
            self.assertEqual(scale, payload["scale"])
            self.assertEqual(x, payload.get("scale_x"))
            self.assertEqual(y, payload.get("scale_y"))
        self.assertEqual((2, 3, 0.5), (template.scale, template.scale_x, template.scale_y))
        self.screen.find("ready", scale=32)
        self.assertEqual(32.0, self.bridge.requests[-1][2]["scale"])
        with self.screen.capture() as frame:
            count = len(self.bridge.requests)
            frame.find(template)
            self.assertEqual(count + 1, len(self.bridge.requests))
            self.assertEqual((3, 0.5), tuple(self.bridge.requests[-1][2][key] for key in ("scale_x", "scale_y")))

    def test_invalid_axis_overrides_fail_before_capture_or_matching(self):
        for key in ("scale_x", "scale_y"):
            for value in (False, "2", 0, -1, float("nan"), float("inf"), 10 ** 1000):
                with self.subTest(key=key, value=repr(value)), self.assertRaises(ValueError):
                    self.screen.template("ready", **{key: value})
        self.assertEqual([], self.bridge.requests)

    def test_threshold_variants_are_independent_template_only_controls(self):
        template = self.screen.template("ready", threshold=127.9, mask=Template("done", grayscale=True, threshold=0.5))
        self.screen.find(template)
        self.assertEqual(127.9, self.bridge.requests[-1][2]["threshold"])
        self.assertEqual(dict(target="done", scale=1.0, grayscale=True, threshold=0.5), self.bridge.requests[-1][2]["mask"])
        with self.screen.capture() as frame:
            count = len(self.bridge.requests)
            frame.find(template)
            self.assertEqual(count + 1, len(self.bridge.requests))
            self.assertEqual(127.9, self.bridge.requests[-1][2]["threshold"])
        self.screen.find(template.with_options(threshold=0))
        self.assertNotIn("threshold", self.bridge.requests[-1][2])
        self.assertEqual(0.5, self.bridge.requests[-1][2]["mask"]["threshold"])
        self.assertEqual(127.9, template.threshold)
        self.assertFalse(template.grayscale)

    def test_invalid_thresholds_fail_before_capture_or_matching(self):
        for value in (True, "127", None, -1, 256, float("nan"), float("inf"), 10 ** 1000):
            with self.subTest(threshold=repr(value)), self.assertRaises(ValueError):
                self.screen.template("ready", threshold=value)
        self.assertEqual([], self.bridge.requests)

    def test_rotation_variants_preserve_radians_and_do_not_transform_a_plain_mask(self):
        template = self.screen.template("ready", rotation=1.25, mask=Template("done", rotation=-0.75))
        self.screen.find(template)
        self.assertEqual(1.25, self.bridge.requests[-1][2]["rotation"])
        self.assertEqual(-0.75, self.bridge.requests[-1][2]["mask"]["rotation"])
        with self.screen.capture() as frame:
            frame.find(template)
            self.assertEqual(1.25, self.bridge.requests[-1][2]["rotation"])
        self.screen.find(template.with_options(mask="done"))
        self.assertNotIn("rotation", self.bridge.requests[-1][2]["mask"])
        self.screen.find(template.with_options(rotation=0))
        self.assertNotIn("rotation", self.bridge.requests[-1][2])
        self.assertEqual(-0.75, self.bridge.requests[-1][2]["mask"]["rotation"])
        self.assertEqual(1.25, template.rotation)

    def test_invalid_rotations_fail_before_capture_or_matching(self):
        for value in (True, "90", None, float("nan"), float("inf"), 10 ** 1000):
            with self.subTest(rotation=repr(value)), self.assertRaises(ValueError):
                self.screen.template("ready", rotation=value)
        self.assertEqual([], self.bridge.requests)

    def test_invalid_or_unknown_masks_never_reach_host_matching(self):
        for value in ("", False, 1, [], {}, object()):
            with self.subTest(mask=repr(value)), self.assertRaises(ValueError):
                self.screen.template("ready", mask=value)
        for mask in ("missing", Template("missing")):
            before = len(self.bridge.requests)
            with self.subTest(mask=mask), self.assertRaisesRegex(ValueError, "Unknown owned"):
                self.screen.find(Template("ready", mask=mask))
            self.assertEqual(before, len(self.bridge.requests))

    def test_retained_searches_and_follow_up_pixels_do_not_observe_a_later_screen(self):
        with self.screen.capture() as frame:
            before = frame.find("ready")
            self.current = []
            self.assertIsNone(self.screen.find("ready"))
            self.assertEqual(before, frame.find("ready"))
            self.assertEqual(0x123456, frame.pixel(before.center).rgb)
            self.assertEqual([before], frame.find_multi("ready"))
        count = len(self.bridge.requests)
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.find("ready")
        self.assertEqual(count, len(self.bridge.requests))
        self.assertEqual(1, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))

    def test_match_click_after_frame_close_uses_recorded_actual_center_and_standalone_turn(self):
        with self.screen.capture() as frame:
            observed = frame.find("ready")
        self.current = []
        handle = self.runtime.start_routine("Click saved observation", lambda: self.assertTrue(observed.click(duration=0.2)))
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual("completed", handle.status)
        self.assertEqual(("tap", dict(x=15.0, y=24.0, durationMs=200)), self.bridge.requests[-1][1:])

    def test_invalid_options_and_unknown_resources_never_request_host_work(self):
        for kwargs in (dict(similarity=0), dict(similarity=1.01), dict(similarity=True), dict(similarity=None),
                       dict(similarity=float("nan")), dict(scale=-1), dict(scale=float("inf")), dict(scale=2**2000),
                       dict(color_tolerance=-1), dict(color_tolerance=101), dict(color_tolerance=False)):
            with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                self.screen.find("ready", **kwargs)
        for kwargs in (dict(region={}), dict(limit=0), dict(limit=257), dict(limit=True), dict(limit=1.0)):
            with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                self.screen.find_multi("ready", **kwargs)
        for value in (None, [], "missing"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.screen.find(value)
        with self.assertRaises(ValueError):
            self.screen.template("missing")
        self.assertEqual([], self.bridge.requests)

    def test_malformed_matches_order_and_overlap_are_errors_not_success(self):
        malformed = [None, {}, dict(width=True, height=80, matches=[]), dict(width=100, height=0, matches=[]),
                     dict(width=100, height=80, matches=None)]
        for entry in (dict(hit(), score=True), dict(hit(), score=0.69), dict(hit(), score=float("nan")),
                      dict(hit(), right=101), dict(hit(), top=-1), dict(hit(), left=10.5), {}, None):
            malformed.append(dict(width=100, height=80, matches=[entry]))
        malformed.extend([dict(width=100, height=80, matches=[hit(score=0.8), hit(left=40, score=0.9)]),
                          dict(width=100, height=80, matches=[hit(), hit(left=11, score=0.8)])])
        for result in malformed:
            self.bridge.reply = lambda *_, result=result: envelope(result)
            with self.subTest(result=result), self.assertRaises(CapabilityError):
                self.screen.find_multi("ready")

    def test_frame_dimension_mismatch_and_out_of_region_hits_are_rejected(self):
        with self.screen.capture() as frame:
            self.bridge.reply = lambda *_: envelope(dict(width=101, height=80, matches=[]))
            with self.assertRaises(CapabilityError):
                frame.find("ready")
            self.bridge.reply = self.reply
        with self.assertRaises(CapabilityError):
            self.screen.find("ready", region=Bounds(40, 0, 100, 80))

    def test_live_bounded_wait_reobserves_and_fixed_frame_remains_fixed(self):
        with self.screen.capture() as frame:
            self.current = []
            self.assertIsNotNone(frame.find("ready"))
            self.assertIsNone(self.runtime.wait_for(lambda: self.screen.find("ready"), timeout=0))
            self.current = [hit(left=30)]
            latest = self.runtime.wait_for(lambda: self.screen.find("ready"), timeout=0.1)
            self.assertEqual(35, latest.center.x)
            self.assertEqual(15, frame.find("ready").center.x)

    def test_timed_find_uses_new_observations_at_three_scans_per_second(self):
        self.current = []
        attempts = []
        with self.scan_clock() as clock:
            def reply(operation, args):
                attempts.append(clock[0])
                clock[0] += 0.05
                if len(attempts) == 3:
                    self.current = [hit(left=30)]
                return self.reply(operation, args)

            self.bridge.reply = reply
            found = self.screen.find("ready", timeout=1)
        self.assertEqual(35, found.center.x)
        self.assertEqual(3, len(attempts))
        for actual, expected in zip(attempts, (0, 1 / 3, 2 / 3)):
            self.assertAlmostEqual(expected, actual)
        self.assertEqual(["find_images"] * 3, [op for _, op, _ in self.bridge.requests])

    def test_timed_multi_returns_one_successful_picture_instead_of_accumulated_hits(self):
        self.current = []
        attempts = []
        with self.scan_clock():
            def reply(operation, args):
                attempts.append(None)
                if len(attempts) == 2:
                    self.current = [hit(), hit(left=40, score=0.8)]
                return self.reply(operation, args)

            self.bridge.reply = reply
            matches = self.screen.find_multi("ready", timeout=1, scan_rate=4)
        self.assertEqual([15, 45], [match.center.x for match in matches])
        self.assertEqual(2, len(attempts))

    def test_wait_means_disappearance_and_already_absent_succeeds_immediately(self):
        attempts = []
        with self.scan_clock():
            def reply(operation, args):
                attempts.append(None)
                if len(attempts) == 3:
                    self.current = []
                return self.reply(operation, args)

            self.bridge.reply = reply
            self.assertTrue(self.screen.wait("ready", timeout=1, scan_rate=4))
        self.assertEqual(3, len(attempts))
        self.bridge.reply = self.reply
        count = len(self.bridge.requests)
        self.assertTrue(self.screen.wait("ready", timeout=5))
        self.assertEqual(count + 1, len(self.bridge.requests))

    def test_timed_absence_returns_none_empty_list_or_false_and_errors_are_not_timeouts(self):
        with self.scan_clock():
            self.current = []
            self.assertIsNone(self.screen.find("ready", timeout=0.5, scan_rate=4))
            self.assertEqual([], self.screen.find_multi("ready", timeout=0.5, scan_rate=4))
            self.current = [hit()]
            self.assertFalse(self.screen.wait("ready", timeout=0.5, scan_rate=4))
            self.assertFalse(self.screen.wait("ready"))
        self.bridge.reply = lambda *_: envelope(status="error", message="Capture revoked")
        count = len(self.bridge.requests)
        with self.assertRaisesRegex(CapabilityError, "Capture revoked"):
            self.screen.find("ready", timeout=10)
        self.assertEqual(count + 1, len(self.bridge.requests))

    def test_frame_searches_cannot_accidentally_poll_an_unchanging_picture(self):
        with self.screen.capture() as frame:
            count = len(self.bridge.requests)
            with self.assertRaises(TypeError):
                frame.find("ready", timeout=10)
            with self.assertRaises(TypeError):
                frame.find_multi("ready", scan_rate=3)
            self.assertEqual(count, len(self.bridge.requests))

    def test_search_timing_does_not_override_template_matching_settings(self):
        self.current = []
        target = self.screen.template("ready", similarity=0.8)
        with self.scan_clock():
            self.assertIsNone(self.screen.find(target, similarity=0.99, timeout=0.25, scan_rate=4))
        self.assertEqual(2, len(self.bridge.requests))
        self.assertTrue(all(payload["similarity"] == 0.8 for _, _, payload in self.bridge.requests))

    def test_explicit_unlimited_find_still_returns_normally_when_a_match_appears(self):
        self.current = []
        attempts = []
        with self.scan_clock():
            def reply(operation, args):
                attempts.append(None)
                if len(attempts) == 5:
                    self.current = [hit()]
                return self.reply(operation, args)

            self.bridge.reply = reply
            found = self.screen.find("ready", timeout=-1, scan_rate=4)
        self.assertEqual(15, found.center.x)
        self.assertEqual(5, len(attempts))

    def test_cancellation_drains_image_search_before_recovery_and_frame_release(self):
        reading = threading.Event()
        recovered = threading.Event()
        outcomes = []
        self.bridge.reply = None
        original_submit = self.bridge.submit

        def submit(operation, text):
            request_id = original_submit(operation, text)
            if operation == "find_images":
                reading.set()
            else:
                self.bridge.complete(request_id, self.reply(operation, json.loads(text)))
            return request_id

        def observe():
            try:
                with self.runtime.execution_group("Observe"):
                    with self.screen.capture() as frame:
                        frame.find("ready")
                outcomes.append("success")
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            with self.runtime.execution_group("Recovery", policy="cancel"):
                self.assertEqual({}, self.frames)
                recovered.set()

        from unittest.mock import patch
        with patch.object(self.bridge, "submit", side_effect=submit):
            self.runtime.start_routine("Observe", observe)
            self.assertTrue(reading.wait(2))
            self.runtime.start_routine("Recovery", recovery)
            try:
                self.assertTrue(self.bridge.cancel_received.wait(2))
                self.assertFalse(recovered.is_set())
            finally:
                self.bridge.complete(2, envelope(dict(width=100, height=80, matches=[hit()])))
            result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual(["cancelled"], outcomes)
        self.assertTrue(recovered.is_set())

    def test_public_objects_are_importable_and_implicit_macro_search_click_executes(self):
        bridge = ProgramBridge(lambda operation, payload: dict(completed=True) if operation == "tap" else
                               dict(width=100, height=80, matches=[hit()]))
        output = Output()
        result = run_source('''from macrion import Template, Match, Bounds, Point
def work():
    target = macro.screen.template("ready", similarity=0.8)
    assert isinstance(target, Template)
    observed = macro.screen.find(target)
    assert isinstance(observed, Match) and isinstance(observed.bounds, Bounds)
    assert isinstance(observed.center, Point)
    assert observed.click()
macro.start_routine("Main", work)
''', json.dumps(dict(id="images", name="Images", revision=1, targets=["ready"], settings={})), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["find_images", "tap"], [op for op, _ in bridge.requests])
