# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Offset destinations through public searches, retained Frames and authored work."""
from copy import deepcopy
from dataclasses import FrozenInstanceError
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_capabilities import Capabilities
from macrion_runtime import Runtime
from macrion_screen import Bounds, Layout, Point, Screen, Template
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from test_macrion_capabilities import Bridge, envelope


def hit(left=10, score=0.9):
    return dict(left=left, top=20, right=left + 10, bottom=28, score=score)


class ClickOffsetTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.cleanup)
        self.width, self.height = 200, 160
        self.hits = dict(ready=[hit()], done=[hit(40)])
        self.frames = {}
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.screen = Screen(self.capabilities, dict(width=100, height=80))

    def cleanup(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def reply(self, operation, args):
        if operation == "screen_info":
            return envelope(dict(width=self.width, height=self.height))
        if operation == "capture_frame":
            self.frames[args["frame"]] = self.width, self.height, deepcopy(self.hits)
            return envelope(dict(frame=args["frame"], width=self.width, height=self.height))
        if operation == "release_frame":
            self.frames.pop(args["frame"], None)
            return envelope(dict(released=True))
        if operation == "tap":
            return envelope(dict(completed=True))
        width, height, hits = self.frames[args["frame"]] if "frame" in args else (self.width, self.height, self.hits)
        if operation == "find_images":
            matches = hits[args["target"]][:args["limit"]]
        else:
            self.assertEqual("find_image_set", operation)
            matches = [next(iter(hits[item["target"]]), None) for item in args["images"]]
        return envelope(dict(width=width, height=height, matches=matches))

    def test_reference_offsets_preserve_observation_and_ignore_image_axis_scaling(self):
        template = self.screen.template("ready", offset=(3, -2))
        for image in (template, template.with_options(scale=4, scale_x=3, scale_y=0.5), template.with_options(rotation=1.1)):
            observed = self.screen.find(image)
            self.assertEqual(0.9, observed.score)
            self.assertEqual(Bounds(10, 20, 20, 28), observed.bounds)
            self.assertEqual(Point(15, 24), observed.center)
            self.assertEqual(Point(21, 20), observed.click_point)
            self.assertNotIn("offset", self.bridge.requests[-1][2])
        self.assertEqual(1, sum(operation == "screen_info" for _, operation, _ in self.bridge.requests))
        self.assertEqual(self.screen.find("ready").center, self.screen.find("ready").click_point)

    def test_pixel_offsets_and_panel_reference_are_explicit_and_no_reference_needs_no_metadata(self):
        image = self.screen.template("ready", offset=(3, -2), offset_in_pixels=True)
        self.assertEqual(Point(18, 22), self.screen.find(image).click_point)
        panel = Layout(100, 80, 200, 160, viewport=Bounds(0, 0, 100, 80))
        self.assertEqual(Point(18, 22), self.screen.find(image.with_options(layout=panel, offset_in_pixels=False)).click_point)
        before = len(self.bridge.requests)
        unreferenced = Screen(self.capabilities)
        self.assertEqual(Point(18, 22), unreferenced.find(Template("ready", offset=(3, -2))).click_point)
        self.assertEqual(["find_images"], [operation for _, operation, _ in self.bridge.requests[before:]])

    def test_rounding_clamps_to_display_and_does_not_clamp_to_search_region(self):
        self.assertEqual(Point(16, 23), self.screen.find(Template("ready", offset=(0.25, -0.75))).click_point)
        self.assertEqual(Point(199, 0), self.screen.find(Template("ready", offset=(1e308, -1e308))).click_point)
        self.assertEqual(Point(0, 159), self.screen.find(Template("ready", offset=(-1e308, 1e308))).click_point)
        observed = self.screen.find(Template("ready", offset=(20, 0)), region=Bounds(10, 20, 20, 28))
        self.assertEqual(Point(55, 24), observed.click_point)
        self.assertEqual(Point(15, 24), observed.center)

    def test_variants_detach_mutable_input_and_mask_offsets_do_not_leak_into_matching(self):
        offset = [3, -2]
        mask = Template("done", offset=(100, 200), offset_in_pixels=True)
        original = self.screen.template("ready", offset=offset, mask=mask)
        offset[:] = [99, 99]
        self.assertEqual((3, -2), original.offset)
        observed = self.screen.find(original)
        self.assertEqual(Point(21, 20), observed.click_point)
        self.assertEqual(dict(target="done", scale=1.0, grayscale=False), self.bridge.requests[-1][2]["mask"])
        cleared = original.with_options(offset=None)
        self.assertEqual(Point(15, 24), self.screen.find(cleared).click_point)
        self.assertEqual((3, -2), original.offset)
        with self.assertRaises(FrozenInstanceError):
            original.offset = None
        with self.assertRaises(FrozenInstanceError):
            observed._click_point = Point(0, 0)

    def test_multi_occurrences_and_image_sets_resolve_each_destination_independently(self):
        self.hits["ready"].append(hit(70, 0.8))
        left = Template("ready", offset=(3, -2))
        right = Template("done", offset=(-3, 2), offset_in_pixels=True)
        self.assertEqual([Point(21, 20), Point(81, 20)], [match.click_point for match in self.screen.find_multi(left)])
        self.assertEqual([Point(21, 20), Point(42, 26)],
                         [match.click_point for match in self.screen.find_all([left, right])])
        self.hits["done"] = []
        partial = self.screen.find_any([right, left])
        self.assertIsNone(partial[0])
        self.assertEqual(Point(21, 20), partial[1].click_point)

    def test_closed_frames_and_later_screen_changes_do_not_change_repeated_clicks(self):
        with self.screen.capture() as frame:
            observations = frame.find_all([Template("ready", offset=(3, -2)),
                Template("done", offset=(-3, 2), offset_in_pixels=True)])
        self.width, self.height = 400, 320
        self.hits = dict(ready=[], done=[])
        before = len(self.bridge.requests)
        def work():
            for observation in observations:
                self.assertTrue(observation.click(repeat=2, delay_after=0))
        self.runtime.start_routine("Click saved observations", work)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        requests = self.bridge.requests[before:]
        self.assertEqual(["tap"] * 4, [operation for _, operation, _ in requests])
        self.assertEqual([(21, 20), (21, 20), (42, 26), (42, 26)], [(args["x"], args["y"]) for _, _, args in requests])
        self.assertEqual({}, self.frames)

    def test_invalid_offsets_do_not_submit_host_work(self):
        for value in (True, 1, "2,3", (), (1,), (1, 2, 3), (False, 0), (float("nan"), 0),
                      (0, float("inf")), (10 ** 1000, 0), object()):
            with self.subTest(offset=repr(value)), self.assertRaises(ValueError):
                self.screen.template("ready", offset=value)
        for value in (1, "true", None):
            with self.subTest(offset_in_pixels=value), self.assertRaises(ValueError):
                self.screen.template("ready", offset_in_pixels=value)
        self.assertEqual([], self.bridge.requests)

    def test_authored_macro_clicks_a_retained_offset_after_releasing_its_frame(self):
        def reply(operation, args):
            if operation == "capture_frame":
                return dict(frame=args["frame"], width=200, height=160)
            if operation == "find_images":
                return dict(width=200, height=160, matches=[hit()])
            if operation == "release_frame":
                return dict(released=True)
            self.assertEqual("tap", operation)
            return dict(completed=True)
        bridge, output = ProgramBridge(reply), Output()
        source = '''def work():
    marker = macro.screen.template("ready", offset=(4, -3))
    with macro.screen.capture() as frame:
        observed = frame.find(marker)
    assert observed.center.x == 15
    assert observed.click_point.x == 23
    assert observed.click(repeat=2, delay_after=0)
    assert macro.tap(observed.click_point, delay_after=0)
macro.start_routine("Main", work)
'''
        metadata = dict(id="offset", name="Offset", revision=1, targets=["ready"], settings={},
            referenceLayout=dict(width=100, height=80, policy="shorter_edge", anchor="center"))
        result = run_source(source, json.dumps(metadata), output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["capture_frame", "find_images", "release_frame", "tap", "tap", "tap"], [op for op, _ in bridge.requests])
        self.assertEqual([(23, 18)] * 3, [(args["x"], args["y"]) for op, args in bridge.requests if op == "tap"])


if __name__ == "__main__":
    unittest.main()
