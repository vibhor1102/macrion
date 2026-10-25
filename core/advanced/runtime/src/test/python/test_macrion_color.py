# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Color-value contracts and comparisons through real live/retained observations."""
from dataclasses import FrozenInstanceError
import json
import math
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_capabilities import Capabilities
from macrion_color import PixelColor
from macrion_runtime import Runtime
from macrion_screen import PixelColor as ScreenPixelColor, Screen
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


class ColorTests(unittest.TestCase):
    def test_color_forms_preserve_channels_alpha_and_existing_rgb_representation(self):
        self.assertIs(PixelColor, ScreenPixelColor)
        color = PixelColor(0x12, 0xAB, 0xEF)
        self.assertEqual((0x12, 0xAB, 0xEF, 255), (color.red, color.green, color.blue, color.alpha))
        self.assertEqual(0x12ABEF, color.rgb)
        self.assertEqual(0xFF12ABEF, color.argb)
        self.assertEqual("#12ABEF", str(color))
        self.assertEqual(color, PixelColor.from_value("#12abef"))
        self.assertEqual(color, PixelColor.from_value(0xFF12ABEF))
        self.assertEqual(color, PixelColor.from_value(0xFF12ABEF - 2**32))
        self.assertIs(color, PixelColor.from_value(color))
        translucent = PixelColor.from_value("#8012abef")
        self.assertEqual(128, translucent.alpha)
        self.assertEqual("#8012ABEF", str(translucent))
        self.assertEqual(translucent, PixelColor.from_value(str(translucent)))
        self.assertEqual(PixelColor(0x12, 0xAB, 0xEF, 0), PixelColor.from_value(0x12ABEF))
        self.assertEqual(PixelColor(255, 255, 255), PixelColor.from_value(-1))
        self.assertEqual(PixelColor(0, 0, 0, 0), PixelColor.from_value(0))
        with self.assertRaises(FrozenInstanceError):
            color.alpha = 0

    def test_invalid_colors_and_channels_are_rejected_instead_of_wrapping_or_saturating(self):
        for value in (None, True, False, -0x80000001, 0x100000000, 1.0, float("nan"), float("inf"),
                      [], {}, "red", "123456", "#123", "#1234567", "#GG0000", "#１２３４５６", " #123456"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                PixelColor.from_value(value)
        for channel in (True, False, -1, 256, 1.5, "2", None):
            for index in range(4):
                channels = [0, 0, 0, 255]
                channels[index] = channel
                with self.subTest(channel=channel, index=index), self.assertRaises(ValueError):
                    PixelColor(*channels)

    def test_cie76_reference_distances_and_symmetry_have_unbounded_distance_units(self):
        # Standard sRGB primaries / neutral colors under D65. The tolerance
        # allows the published AndroidX matrix's decimal precision.
        vectors = (("#000000", "#FFFFFF", 100), ("#FF0000", "#00FF00", 170.58),
                   ("#FF0000", "#0000FF", 176.33), ("#808080", "#FFFFFF", 46.41))
        for left, right, expected in vectors:
            one, two = PixelColor.from_value(left), PixelColor.from_value(right)
            with self.subTest(left=left, right=right):
                self.assertAlmostEqual(expected, one.delta_e(two), delta=.05)
                self.assertEqual(one.delta_e(two), two.delta_e(one))
                self.assertEqual(0, one.delta_e(one))
                self.assertEqual(1, one.compare(one))
        self.assertGreater(PixelColor.from_value("#FF0000").delta_e("#00FF00"), 100)
        # Exercise the dark linear branch of sRGB and low-XYZ Lab conversion.
        self.assertGreater(PixelColor(0, 0, 0).delta_e(PixelColor(1, 1, 1)), 0)
        self.assertTrue(PixelColor(0, 0, 0).is_same(PixelColor(1, 1, 1)))

    def test_rgba_distances_include_alpha_and_same_threshold_is_inclusive(self):
        black = PixelColor(0, 0, 0)
        self.assertAlmostEqual(255 * math.sqrt(3), black.delta_e("#FFFFFF", method="rgba"))
        self.assertEqual(510, PixelColor(0, 0, 0, 0).delta_e("#FFFFFFFF", method="rgba"))
        self.assertTrue(black.is_same(PixelColor(6, 8, 0), method="rgba"))
        self.assertFalse(black.is_same(PixelColor(6, 8, 1), method="rgba"))
        same_rgb = PixelColor(0, 0, 0, 0)
        self.assertEqual(0, black.delta_e(same_rgb))
        self.assertEqual(255, black.delta_e(same_rgb, method="rgba"))
        self.assertTrue(black.is_same(same_rgb))
        self.assertTrue(black.is_exact(same_rgb))
        self.assertFalse(black.is_exact(same_rgb, method="rgba"))

    def test_similarities_follow_macrorify_scales_and_rgb_name_still_includes_alpha(self):
        base = PixelColor(0, 0, 0)
        self.assertEqual(.5, base.compare_rgb(PixelColor(1, 0, 0)))
        self.assertEqual(1 / 11, base.compare_rgb(PixelColor(6, 8, 0)))
        self.assertEqual(1, base.compare("#00000000"))
        self.assertEqual(1 / 256, base.compare_rgb("#00000000"))
        self.assertAlmostEqual(.009901, base.compare("#FFFFFF"), places=6)
        self.assertAlmostEqual(.002259, base.compare_rgb("#FFFFFF"), places=6)
        for value in ("#123456", "#FF0000", "#ABCDEF", "#FFFFFFFF"):
            self.assertTrue(0 < base.compare(value) <= 1)
            self.assertTrue(0 < base.compare_rgb(value) <= 1)
        for method in ("cie94", "cie2000", "unknown", None, True, 0, []):
            for operation in (base.delta_e, base.is_same, base.is_exact):
                with self.subTest(method=method), self.assertRaises(ValueError):
                    operation("#000000", method=method)

    def test_comparisons_remain_local_after_frame_close_and_runtime_stop(self):
        runtime = Runtime()
        self.addCleanup(lambda: (runtime.stop_macro(), runtime.run(timeout=3)))
        sample = [0x66BB17]

        def reply(operation, payload):
            if operation == "capture_frame":
                return envelope(dict(frame=payload["frame"], width=100, height=80))
            if operation == "release_frame":
                return envelope(dict(released=True))
            if operation == "frame_pixels":
                return envelope(dict(colors=sample))
            if operation == "screen_pixels":
                return envelope(dict(width=100, height=80, colors=sample))
            self.fail(operation)

        bridge = Bridge(reply)
        screen = Screen(Capabilities(runtime, bridge))
        current = screen.pixel(10, 20)
        with screen.capture() as frame:
            fixed = frame.pixel(10, 20)
        count = len(bridge.requests)
        runtime.stop_macro()
        self.assertTrue(current.is_exact(fixed))
        self.assertTrue(fixed.is_same("#66BB17"))
        self.assertEqual(1, fixed.compare(current))
        self.assertEqual(255, fixed.alpha)
        self.assertEqual(count, len(bridge.requests))

    def test_authored_sdk_exposes_comparisons_for_sampled_and_authored_colors(self):
        output = Output()
        source = '''from macrion import PixelColor
def observe():
    sample = macro.screen.pixel(0, 0)
    expected = PixelColor.from_value("#66BB17")
    assert sample.is_same(expected) and sample.is_exact(expected)
    assert sample.compare(expected) == 1
    assert sample.compare_rgb(expected) == 1
    assert sample.delta_e(expected) == 0
    macro.report("Color comparison complete")
macro.start_routine("Observer", observe)
'''
        bridge = Bridge(lambda operation, payload: envelope(dict(width=100, height=80, colors=[0x66BB17])))
        result = run_source(source, json.dumps(dict(id="colors", name="Colors", revision=1, targets=[], settings={})), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([], output.errors)
        self.assertIn("Color comparison complete", output.messages)
        self.assertEqual(["screen_pixels"], [op for _, op, _ in bridge.requests])


if __name__ == "__main__":
    unittest.main()
