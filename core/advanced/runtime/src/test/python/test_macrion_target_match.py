# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Public saved-target results remain fixed values through checks, groups and clicks."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from test_macrion_authored_program import Bridge, Output


def observation(kind, x=12):
    result = dict(x=x, y=34, frameWidth=100, frameHeight=200)
    if kind in ("image", "color"):
        result["threshold"] = 8
    elif kind == "text":
        result.update(minSimilarity=90, similarity=97.5)
    elif kind == "number":
        result.update(number=0.0, confidence=96.5)
    return result


class TargetMatchTests(unittest.TestCase):
    def play(self, source, reply):
        bridge, output = Bridge(reply), Output()
        snapshot = dict(id="target-results", name="Target results", revision=1,
                        targets=["present", "missing"], settings={})
        result = run_source(source, json.dumps(snapshot), output, bridge)
        self.assertEqual({}, bridge.pending)
        return result, output, bridge

    def reply(self, operation, args):
        if operation == "tap":
            return dict(completed=True)
        if operation in ("detect_images", "detect_screen"):
            specs = args.get("images", args.get("checks"))
            return dict(matches={alias: None if spec["target"] == "missing" else observation(spec.get("kind", "image"))
                                 for alias, spec in specs.items()})
        return dict(match=None if args["target"] == "missing" else observation(operation.removeprefix("detect_")))

    def test_authored_sdk_exposes_typed_fixed_results_without_changing_saved_check_semantics(self):
        result, output, bridge = self.play('''from macrion import TargetMatch, TextTargetMatch, NumberTargetMatch, Point
from dataclasses import FrozenInstanceError
def play():
    image = macro.detect_image("present")
    color = macro.detect_color("present")
    text = macro.detect_text("present")
    number = macro.detect_number("present")
    assert isinstance(image, TargetMatch) and image.kind == "image"
    assert isinstance(color, TargetMatch) and color.kind == "color" and color.threshold == 8
    assert isinstance(text, TextTargetMatch) and text.score == 0.975 and text.minimum_score == 0.9
    assert isinstance(number, NumberTargetMatch) and number.value == 0 and number.confidence == 0.965
    assert number and number.kind == "number" and number.center == Point(12, 34)
    assert (number.frame_width, number.frame_height) == (100, 200)
    assert number["number"] == 0 and number.get("confidence") == 96.5
    assert "value=0.0" in repr(number) and "confidence=0.965" in repr(number)
    assert dict(number) == {"x": 12, "y": 34, "frameWidth": 100, "frameHeight": 200, "number": 0, "confidence": 96.5}
    for found in (image, color, text, number):
        try:
            found["x"] = 90
        except TypeError:
            pass
        else:
            raise AssertionError("Saved observations must be read-only")
        try:
            found._kind = "changed"
        except FrozenInstanceError:
            pass
        else:
            raise AssertionError("Result fields must be immutable")
        assert not hasattr(found, "bounds")
    editable = dict(number)
    editable["number"] = 42
    assert number.value == 0
    assert macro.detect_number("missing") is None
    with macro.execution_group("Use number", entry_check=lambda: number) as turn:
        assert turn.entry_result is number and turn.allowed
        number.click(duration=.02, repeat=2, delay_after=0)
macro.start_routine("Play", play)
''', self.reply)
        self.assertEqual("completed", result["status"], output.errors)
        taps = [args for operation, args in bridge.requests if operation == "tap"]
        self.assertEqual([dict(x=12, y=34, durationMs=20)] * 2, taps)
        self.assertEqual(5, sum(operation.startswith("detect_") for operation, _ in bridge.requests))
        self.assertTrue(all("_rich" not in args for _, args in bridge.requests))

    def test_combined_checks_keep_typed_values_alias_slots_and_one_shared_observation(self):
        result, output, bridge = self.play('''from macrion import TargetMatch, TextTargetMatch, NumberTargetMatch
def play():
    found = macro.check_screen({
        "image": {"kind": "image", "target": "present"},
        "color": {"kind": "color", "target": "present"},
        "text": {"kind": "text", "target": "present"},
        "balance": {"kind": "number", "target": "present"},
        "absent": {"kind": "number", "target": "missing"},
    }, lambda items: isinstance(items["balance"], NumberTargetMatch) and items["balance"].value == 0)
    assert isinstance(found["text"], TextTargetMatch) and found["text"].score == 0.975
    assert found["image"].kind == "image" and found["color"].kind == "color"
    assert found["absent"] is None and found["balance"].confidence == 0.965
    images = macro.check_images({"first": {"target": "present"}, "absent": {"target": "missing"}},
                                lambda items: items["first"] is not None and items["absent"] is None)
    assert isinstance(images["first"], TargetMatch) and images["first"].kind == "image"
    assert images["absent"] is None
macro.start_routine("Play", play)
''', self.reply)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["detect_screen", "detect_images"], [operation for operation, _ in bridge.requests])

    def test_later_detections_do_not_move_an_earlier_click_or_expose_mutable_transport_extras(self):
        detections = 0

        def reply(operation, args):
            nonlocal detections
            if operation == "tap":
                self.assertEqual((12, 34), (args["x"], args["y"]))
                return dict(completed=True)
            detections += 1
            return dict(match=dict(observation("image", x=12 if detections == 1 else 62),
                                   transportDebug={"samples": [1, 2]}))

        result, output, bridge = self.play('''def play():
    earlier = macro.detect_image("present")
    latest = macro.detect_image("present")
    assert (earlier.center.x, latest.center.x) == (12, 62)
    assert "transportDebug" not in earlier
    earlier.click(delay_after=0)
macro.start_routine("Play", play)
''', reply)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["detect_image", "detect_image", "tap"], [operation for operation, _ in bridge.requests])

    def test_rich_results_reject_nonintegral_or_oversized_geometry_instead_of_guessing(self):
        for override in (dict(frameWidth=100.5), dict(frameWidth=2_147_483_648), dict(x=12.5)):
            with self.subTest(override=override):
                result, output, bridge = self.play('''def play():
    found = macro.detect_image("present")
    found.click()
macro.start_routine("Play", play)
''', lambda *_: dict(match=dict(observation("image"), **override)))
                self.assertEqual("error", result["status"])
                self.assertTrue(any("invalid saved-target" in error for error in output.errors))
                self.assertEqual(["detect_image"], [operation for operation, _ in bridge.requests])


if __name__ == "__main__":
    unittest.main()
