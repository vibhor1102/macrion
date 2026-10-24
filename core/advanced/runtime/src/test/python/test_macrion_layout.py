# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Coordinate portability, actual-pixel identity and normal input/search paths."""
from dataclasses import FrozenInstanceError
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro, run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import Runtime
from macrion_screen import Bounds, Layout, Point, Screen
from test_macrion_authored_program import Output, Bridge as ProgramBridge
from test_macrion_capabilities import Bridge, envelope


class LayoutTests(unittest.TestCase):
    def test_same_aspect_scales_uniformly_and_outputs_actual_pixel_types(self):
        layout = Layout(100, 200, 200, 400)
        self.assertEqual(2, layout.scale)
        self.assertEqual(Point(50, 100), layout.point(25, 50))
        self.assertEqual(Bounds(0, 0, 200, 400), layout.bounds(0, 0, 100, 200))
        self.assertEqual(Bounds(0, 0, 200, 400), layout.area)

    def test_center_and_all_edges_and_corners_preserve_the_chosen_screen_anchor(self):
        anchors = {
            "top_left": (0, 0), "top": (100, 0), "top_right": (200, 0),
            "left": (0, 100), "center": (100, 100), "right": (200, 100),
            "bottom_left": (0, 200), "bottom": (100, 200), "bottom_right": (200, 200),
        }
        for anchor, (dx, dy) in anchors.items():
            with self.subTest(anchor=anchor):
                wide = Layout(200, 100, 600, 200, anchor=anchor)
                tall = Layout(100, 200, 200, 600, anchor=anchor)
                self.assertEqual(Point(20 + dx, 40), wide.point(10, 20))
                self.assertEqual(Point(20, 40 + dy), tall.point(10, 20))

    def test_fit_preserves_whole_reference_while_shorter_edge_can_crop(self):
        cropped = Layout(100, 200, 300, 400)
        fit = cropped.with_options(policy="fit")
        self.assertEqual(3, cropped.scale)
        self.assertEqual(2, fit.scale)
        with self.assertRaisesRegex(ValueError, "outside the viewport"):
            cropped.point(0, 0)
        self.assertEqual(Point(50, 0), fit.point(0, 0))
        self.assertEqual(Point(248, 398), fit.point(99, 199))
        self.assertEqual(Point(150, 370), cropped.with_options(anchor="bottom").point(50, 190))
        self.assertEqual(Bounds(0, 0, 300, 400), cropped.bounds(0, 0, 100, 200))
        with self.assertRaisesRegex(ValueError, "entirely outside"):
            cropped.bounds(0, 0, 10, 20)

    def test_viewport_excludes_bars_and_supports_mapping_inside_a_panel(self):
        area = Bounds(100, 50, 300, 450)
        layout = Layout(100, 200, 600, 500, viewport=area)
        self.assertEqual(2, layout.scale)
        self.assertEqual(Point(120, 90), layout.point(10, 20))
        self.assertEqual(area, layout.bounds(0, 0, 100, 200))
        self.assertEqual(area, layout.area)

    def test_round_points_once_and_regions_outward_without_rounding_off_the_display(self):
        layout = Layout(10, 10, 15, 15)
        self.assertEqual(Point(2, 2), layout.point(1, 1))
        self.assertEqual(Bounds(1, 1, 3, 3), layout.bounds(1, 1, 2, 2))
        self.assertEqual(Point(14, 14), layout.point(9.999, 9.999))
        self.assertEqual(Point(0, 0), layout.point(0, 0))

    def test_variants_do_not_mutate_the_original_mapping_or_viewport(self):
        original = Layout(100, 200, 200, 600)
        variant = original.with_options(anchor="bottom")
        self.assertEqual(Point(20, 140), original.point(10, 20))
        self.assertEqual(Point(20, 240), variant.point(10, 20))
        with self.assertRaises(FrozenInstanceError):
            original.anchor = "bottom"
        with_viewport = original.with_options(viewport=Bounds(0, 100, 200, 500))
        self.assertEqual(original, with_viewport.with_options(viewport=None))

    def test_invalid_layout_dimensions_and_policies_fail_clearly(self):
        for value in (0, -1, True, 1.5, "100", None, 2**31):
            for index in range(4):
                values = [100, 200, 200, 400]
                values[index] = value
                with self.subTest(index=index, value=value), self.assertRaises(ValueError):
                    Layout(*values)
        for options in (dict(policy="stretch"), dict(anchor="middle"), dict(anchor=[]), dict(viewport={}),
                        dict(viewport=Bounds(0, 0, 500, 500))):
            with self.subTest(options=options), self.assertRaises(ValueError):
                Layout(100, 200, 200, 400, **options)
        with self.assertRaisesRegex(ValueError, "orientations"):
            Layout(100, 200, 400, 200)

    def test_invalid_reference_points_and_regions_never_become_silent_edge_taps(self):
        layout = Layout(100, 200, 200, 400)
        for x, y in ((-1, 1), (100, 1), (1, 200), (True, 1), (float("nan"), 1), (2**2000, 1)):
            with self.subTest(x=x, y=y), self.assertRaises(ValueError):
                layout.point(x, y)
        for bounds in ((0, 0, 0, 1), (2, 0, 1, 1), (0, 0, 101, 200), (0, -1, 100, 200),
                       (0, 0, True, 1), (0, 0, float("inf"), 1)):
            with self.subTest(bounds=bounds), self.assertRaises(ValueError):
                layout.bounds(*bounds)


class LayoutIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.cleanup)
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.macro = _Macro(self.runtime, self.capabilities, {}, Output())

    def cleanup(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def reply(self, operation, payload):
        if operation == "screen_info":
            self.assertEqual({}, payload)
            return envelope(dict(width=600, height=200))
        if operation == "capture_frame":
            return envelope(dict(frame=payload["frame"], width=600, height=200))
        if operation == "release_frame":
            return envelope(dict(released=True))
        if operation == "frame_pixels":
            return envelope(dict(colors=[0x123456] * len(payload["points"])))
        if operation == "find_images":
            return envelope(dict(width=600, height=200, matches=[dict(left=120, top=40, right=130, bottom=50, score=0.9)]))
        self.assertIn(operation, ("tap", "swipe"))
        return envelope(dict(completed=True))

    def finish(self):
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)

    def test_live_layout_reads_only_metadata_and_points_reach_input_without_scaling_twice(self):
        layout = self.macro.screen.layout(200, 100)
        region = layout.bounds(0, 0, 50, 50)
        found = self.macro.screen.find("ready", region=region)

        def body():
            self.macro.tap(layout.point(10, 20), delay_after=0)
            self.macro.tap(found.center, delay_after=0)
            self.macro.swipe(layout.point(10, 20), layout.point(30, 40), duration=0.3, delay_after=0)
            self.macro.tap(10, 20, delay_after=0)

        self.runtime.start_routine("Mapped input", body)
        self.finish()
        operations = [op for _, op, _ in self.bridge.requests]
        self.assertEqual(["screen_info", "find_images", "tap", "tap", "swipe", "tap"], operations)
        self.assertEqual(dict(left=100, top=0, right=200, bottom=100), self.bridge.requests[1][2]["region"])
        self.assertEqual([120.0, 125.0, 10.0], [payload["x"] for _, op, payload in self.bridge.requests if op == "tap"])
        self.assertEqual(dict(startX=120.0, startY=40.0, endX=160.0, endY=80.0, durationMs=300),
                         self.bridge.requests[4][2])

    def test_frame_mapping_and_pixel_read_share_fixed_dimensions_without_recapturing(self):
        with self.macro.screen.capture() as frame:
            layout = frame.layout(200, 100)
            self.assertEqual(0x123456, frame.pixel(layout.point(10, 20)).rgb)
        self.assertEqual(Point(120, 40), layout.point(10, 20))
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.layout(200, 100)
        self.assertEqual(["capture_frame", "frame_pixels", "release_frame"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual([[120, 40]], self.bridge.requests[1][2]["points"])

    def test_malformed_or_failed_screen_metadata_is_not_reinterpreted_as_a_valid_layout(self):
        for value in ({}, dict(width=600, height=0), dict(width=True, height=200),
                      dict(width=600.5, height=200), dict(width=600, height=200, extra=1)):
            self.bridge.reply = lambda *_: envelope(value)
            with self.subTest(value=value), self.assertRaises(CapabilityError):
                self.macro.screen.layout(200, 100)
        self.bridge.reply = lambda *_: envelope(status="error", message="Display changed")
        with self.assertRaisesRegex(CapabilityError, "Display changed"):
            self.macro.screen.layout(200, 100)

    def test_ambiguous_point_and_numeric_argument_mixes_never_dispatch(self):
        point = Point(10, 20)
        for call in (
            lambda: self.macro.tap(point, 2),
            lambda: self.macro.swipe(point, 2),
            lambda: self.macro.swipe(point, point, 30, 40),
            lambda: self.macro.swipe(10, 20, point, 40),
        ):
            with self.assertRaises(ValueError):
                call()
        self.assertEqual([], self.bridge.requests)

    def test_authored_code_can_import_layout_and_use_mapped_points_with_no_hidden_globals(self):
        def reply(operation, payload):
            if operation == "screen_info":
                return dict(width=600, height=200)
            return dict(completed=True)

        bridge, output = ProgramBridge(reply), Output()
        result = run_source('''from macrion import Layout, Point
layout = macro.screen.layout(200, 100)
assert isinstance(layout, Layout)
def play():
    p = layout.point(10, 20)
    assert isinstance(p, Point)
    macro.tap(p, delay_after=0)
macro.start_routine("Play", play)
''', json.dumps(dict(id="mapped", revision=1, name="Mapped", targets=[], settings={})), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["screen_info", "tap"], [op for op, _ in bridge.requests])
        self.assertEqual(dict(x=120.0, y=40.0), bridge.requests[1][1])

    def test_saved_defaults_support_no_argument_layout_and_apply_to_simple_live_searches(self):
        reference = dict(width=200, height=100, policy="fit", anchor="right")
        macro = _Macro(self.runtime, self.capabilities, {}, Output(), reference)
        reference["width"] = 1  # The saved revision is detached from external mutation.
        layout = macro.screen.layout()
        self.assertEqual(Point(220, 40), layout.point(10, 20))
        macro.screen.find("ready")
        macro.screen.find("ready")
        searches = [payload for _, op, payload in self.bridge.requests if op == "find_images"]
        self.assertEqual(["fit", "fit"], [payload["layout"]["policy"] for payload in searches])
        self.assertEqual(["right", "right"], [payload["layout"]["anchor"] for payload in searches])
        self.assertEqual(2, sum(op == "screen_info" for _, op, _ in self.bridge.requests),
                         "Default searches share one loaded-display mapping; explicit layout() reads once separately")
        self.assertFalse(any(op == "capture_frame" for _, op, _ in self.bridge.requests))

    def test_custom_template_layout_wins_and_none_restores_saved_macro_defaults(self):
        macro = _Macro(self.runtime, self.capabilities, {}, Output(), dict(width=200, height=100, policy="fit", anchor="right"))
        panel = Layout(200, 100, 600, 200, anchor="left")
        other = panel.with_options(anchor="right")
        template = macro.screen.template("ready", layout=panel)
        macro.screen.find(template, layout=other)
        macro.screen.find("ready", layout=other)
        macro.screen.find(template.with_options(layout=None))
        searches = [payload["layout"] for _, op, payload in self.bridge.requests if op == "find_images"]
        self.assertEqual(["left", "right", "right"], [value["anchor"] for value in searches])
        self.assertEqual(["shorter_edge", "shorter_edge", "fit"], [value["policy"] for value in searches])
        self.assertEqual("left", template.layout.anchor)

    def test_retained_frame_search_uses_saved_defaults_without_querying_or_recapturing(self):
        macro = _Macro(self.runtime, self.capabilities, {}, Output(), dict(width=200, height=100, policy="fit", anchor="right"))
        with macro.screen.capture() as frame:
            self.assertEqual(Point(220, 40), frame.layout().point(10, 20))
            frame.find("ready")
            before = len(self.bridge.requests)
            with self.assertRaisesRegex(ValueError, "different Frame"):
                frame.find("ready", layout=Layout(100, 50, 200, 100))
            self.assertEqual(before, len(self.bridge.requests))
        self.assertEqual(["capture_frame", "find_images", "release_frame"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual("fit", self.bridge.requests[1][2]["layout"]["policy"])

    def test_no_saved_reference_uses_current_display_for_no_argument_layout(self):
        layout = self.macro.screen.layout()
        self.assertEqual((600, 200), (layout.reference_width, layout.reference_height))
        self.assertEqual(Point(10, 20), layout.point(10, 20))
        with self.assertRaisesRegex(ValueError, "both reference"):
            self.macro.screen.layout(200)

    def test_invalid_saved_reference_is_reported_before_any_host_work(self):
        valid = dict(width=200, height=100, policy="fit", anchor="right")
        for reference in (None, {}, dict(valid, width=True), dict(valid, height=0),
                          dict(valid, policy="stretch"), dict(valid, extra=1)):
            output, bridge = Output(), ProgramBridge()
            snapshot = dict(id="mapped", revision=1, name="Mapped", targets=[], settings={}, referenceLayout=reference)
            result = run_source("pass\n", json.dumps(snapshot), output, bridge)
            with self.subTest(reference=reference):
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertTrue(output.errors)

    def test_authored_source_receives_saved_reference_and_automatic_template_mapping(self):
        def reply(operation, payload):
            if operation == "screen_info":
                return dict(width=600, height=200)
            self.assertEqual("find_images", operation)
            return dict(width=600, height=200, matches=[])

        output, bridge = Output(), ProgramBridge(reply)
        snapshot = dict(id="mapped", revision=1, name="Mapped", targets=["ready"], settings={},
                        referenceLayout=dict(width=200, height=100, policy="fit", anchor="right"))
        source = 'layout = macro.screen.layout()\nassert layout.reference_width == 200\nassert macro.screen.find("ready") is None\n'
        result = run_source(source, json.dumps(snapshot), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual("fit", bridge.requests[-1][1]["layout"]["policy"])

    def test_all_saved_check_calls_accept_actual_bounds_and_layout_overrides(self):
        def reply(operation, payload):
            match = dict(x=120, y=40, frameWidth=600, frameHeight=200)
            if operation == "detect_text":
                match.update(minSimilarity=90, similarity=95.0)
            if operation == "detect_number":
                match.update(number=0.0, confidence=90.0)
            return envelope(dict(match=match))

        self.bridge.reply = reply
        layout = Layout(200, 100, 600, 200, anchor="left")
        area = layout.bounds(10, 20, 80, 90)
        for call in (self.macro.detect_image, self.macro.detect_color, self.macro.detect_text, self.macro.detect_number):
            found = call("ready", region=area, layout=layout)
            self.assertEqual(120, found["x"])
            payload = self.bridge.requests[-1][2]
            self.assertEqual(dict(left=20, top=40, right=160, bottom=180), payload["region"])
            self.assertEqual("left", payload["layout"]["anchor"])
        self.assertEqual(0, sum(op == "screen_info" for _, op, _ in self.bridge.requests))
        self.assertEqual(0.0, found["number"])

    def test_mixed_and_image_batches_detach_layouts_and_regions_before_one_request(self):
        def reply(operation, payload):
            definitions = payload["checks"] if operation == "detect_screen" else payload["images"]
            return envelope(dict(matches={alias: None for alias in definitions}))

        self.bridge.reply = reply
        layout = Layout(200, 100, 600, 200, anchor="left")
        region = Bounds(10, 20, 30, 40)
        definitions = {kind: dict(kind=kind, target="ready", region=region, layout=layout)
                       for kind in ("image", "color", "text", "number")}
        self.capabilities.detect_screen(definitions)
        self.capabilities.detect_images(dict(ready=dict(target="ready", region=region, layout=layout)))
        self.assertEqual(["detect_screen", "detect_images"], [op for _, op, _ in self.bridge.requests])
        for value in self.bridge.requests[0][2]["checks"].values():
            self.assertEqual("left", value["layout"]["anchor"])
            self.assertEqual(dict(left=10, top=20, right=30, bottom=40), value["region"])
        definitions["number"]["layout"] = {}
        before = len(self.bridge.requests)
        with self.assertRaises(ValueError):
            self.capabilities.detect_screen(definitions)
        self.assertEqual(before, len(self.bridge.requests))

    def test_invalid_layout_options_never_submit_standalone_or_combined_checks(self):
        for invalid in ({}, "layout", True, 1):
            for call in (self.macro.detect_image, self.macro.detect_color, self.macro.detect_text, self.macro.detect_number):
                with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                    call("ready", layout=invalid)
            with self.assertRaises(ValueError):
                self.capabilities.detect_images(dict(ready=dict(target="ready", layout=invalid)))
        self.assertEqual([], self.bridge.requests)


if __name__ == "__main__":
    unittest.main()
