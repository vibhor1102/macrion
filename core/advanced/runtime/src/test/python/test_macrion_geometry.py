# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Follow-up geometry preserves actual pixels through observations and ordinary input."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_screen import Bounds, Layout, Point
from test_macrion_authored_program import Bridge, Output


class GeometryTests(unittest.TestCase):
    def test_point_offsets_accept_signed_fractions_and_leave_mapped_points_unchanged(self):
        mapped = Layout(200, 100, 600, 200, anchor="left").point(60, 20)
        shifted = mapped.offset(-.25, 10.5)
        self.assertEqual(Point(120, 40), mapped)
        self.assertEqual(Point(119.75, 50.5), shifted)
        self.assertEqual(Point(121, 40), mapped.offset(1))
        self.assertIsNot(mapped, mapped.offset(0))

    def test_follow_up_bounds_can_resize_shift_and_pad_without_changing_the_match_rectangle(self):
        original = Bounds(120, 40, 160, 60)
        adjacent = original.offset(0, 20, width=30, height=10).pad_pixels(-2, 0, -2)
        self.assertEqual(Bounds(118, 60, 152, 70), adjacent)
        self.assertEqual(Point(135, 65), adjacent.center)
        self.assertEqual((34, 10), (adjacent.width, adjacent.height))
        self.assertEqual(Bounds(122, 43, 156, 55), original.pad_pixels(2, 3, 4, 5))
        self.assertEqual(Bounds(130, 40, 170, 60), original.offset(10))
        self.assertEqual(Bounds(120, 40, 160, 60), original)
        self.assertIsNot(original, original.offset(0))

    def test_invalid_geometry_is_not_clamped_or_rounded_into_an_unintended_destination(self):
        point = Point(5, 5)
        for dx, dy in ((True, 0), ("1", 0), (float("nan"), 0), (0, float("inf")),
                       (-6, 0), (0, -5.1), (2**100, 0), (2_147_483_647, 0)):
            with self.subTest(point=(dx, dy)), self.assertRaises(ValueError):
                point.offset(dx, dy)
        bounds = Bounds(5, 5, 15, 15)
        for dx, options in ((.5, {}), (True, {}), (-6, {}), (0, dict(dy=-6)),
                            (0, dict(width=0)), (0, dict(height=-1)), (0, dict(width=1.5)),
                            (0, dict(height=True)), (2**100, {}), (0, dict(width=2**100))):
            with self.subTest(bounds=(dx, options)), self.assertRaises(ValueError):
                bounds.offset(dx, **options)
        for padding in ((True,), (.5,), (-6,), (5, 0, 5), (0, 5, 0, 5), (0, 0, 0, 2**100)):
            with self.subTest(padding=padding), self.assertRaises(ValueError):
                bounds.pad_pixels(*padding)

    def test_authored_follow_up_searches_keep_one_frame_and_input_uses_the_offset_once(self):
        def reply(operation, args):
            dimensions = dict(width=600, height=200)
            if operation == "capture_frame":
                return dict(dimensions, frame=args["frame"])
            if operation == "release_frame":
                return dict(released=True)
            if operation == "find_images":
                if args["target"] == "ready":
                    return dict(dimensions, matches=[dict(left=120, top=40, right=160, bottom=60, score=.95)])
                self.assertEqual("done", args["target"])
                self.assertEqual(dict(left=118, top=60, right=152, bottom=70), args["region"])
                return dict(dimensions, matches=[])
            if operation == "frame_pixels":
                self.assertEqual([[140, 40]], args["points"])
                return dict(colors=[0x66BB17])
            if operation == "tap":
                self.assertEqual((140, 70), (args["x"], args["y"]))
                return dict(completed=True)
            raise AssertionError(f"Unexpected capability: {operation}")

        bridge, output = Bridge(reply), Output()
        result = run_source('''from macrion import Bounds, Point
def author():
    with macro.screen.capture() as frame:
        found = frame.find("ready")
        assert found is not None
        area = found.bounds.offset(0, found.bounds.height, width=30, height=10).pad_pixels(-2, 0, -2)
        assert isinstance(area, Bounds)
        assert frame.find("done", region=area) is None
        assert frame.pixel(found.center.offset(0, -10)).rgb == 0x66BB17
        destination = found.center.offset(0, found.bounds.height)
    # Geometry remains a local value after Frame release.
    assert frame.closed and isinstance(destination, Point)
    assert found.bounds == Bounds(120, 40, 160, 60)
    macro.tap(destination, delay_after=0)
macro.start_routine("Author", author)
''', json.dumps(dict(id="geometry", name="Geometry", revision=1, targets=["ready", "done"], settings={},
            referenceLayout=dict(width=200, height=100, policy="shorter_edge", anchor="left"))), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["capture_frame", "find_images", "find_images", "frame_pixels", "release_frame", "tap"],
                         [operation for operation, _ in bridge.requests])
        frame_ids = [args["frame"] for operation, args in bridge.requests if "frame" in args]
        self.assertEqual(1, len(set(frame_ids)))
        self.assertEqual({}, bridge.pending)


if __name__ == "__main__":
    unittest.main()
