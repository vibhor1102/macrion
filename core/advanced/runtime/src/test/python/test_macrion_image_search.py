# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Public image objects using the real runtime and transport with controlled screen replies."""
from dataclasses import FrozenInstanceError
import json
from pathlib import Path
import sys
import threading
import unittest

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
        self.assertEqual(dict(target="ready", similarity=0.85, scale=1.2, color_tolerance=8.0, limit=1,
                              region=dict(left=0, top=0, right=100, bottom=80)), payload)
        self.screen.find_multi(variant, limit=12)
        self.assertEqual(dict(target="ready", similarity=0.8, scale=0.5, color_tolerance=8.0, limit=12),
                         self.bridge.requests[-1][2])
        self.screen.find("ready")
        self.assertEqual((0.7, 1.0, None), tuple(self.bridge.requests[-1][2][key] for key in
                                               ("similarity", "scale", "color_tolerance")))

    def test_template_defaults_win_over_call_options_while_resource_keys_use_call_options(self):
        self.screen.find(Template("ready"), similarity=0.99, scale=0.5, color_tolerance=1)
        self.assertEqual(dict(target="ready", similarity=0.7, scale=1.0, color_tolerance=None, limit=1),
                         self.bridge.requests[-1][2])
        self.screen.find("ready", similarity=0.8, scale=0.5, color_tolerance=1)
        self.assertEqual(dict(target="ready", similarity=0.8, scale=0.5, color_tolerance=1.0, limit=1),
                         self.bridge.requests[-1][2])
        changed = self.screen.template("ready").with_options(similarity=0.8, color_tolerance=2)
        self.screen.find(changed, similarity=0.99, scale=0.5, color_tolerance=None)
        self.assertEqual(dict(target="ready", similarity=0.8, scale=1.0, color_tolerance=2.0, limit=1),
                         self.bridge.requests[-1][2])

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
                       dict(similarity=float("nan")), dict(scale=-1), dict(scale=17), dict(scale=2**2000),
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
