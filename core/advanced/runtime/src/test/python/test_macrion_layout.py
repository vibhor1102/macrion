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


if __name__ == "__main__":
    unittest.main()
