# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Run-local image names through the real Python API and a simulated host."""
from copy import deepcopy
import json
from pathlib import Path
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro, run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import Runtime
from macrion_screen import Bounds, Template
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


class CaptureTemplateTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(lambda: (self.runtime.stop_macro(), self.runtime.run(timeout=3)))
        self.current = [[row * 8 + column for column in range(8)] for row in range(6)]
        self.saved = {"ready": [[999]]}
        self.learned = {}
        self.frames = {}
        self.observed = []
        self.host_lock = threading.RLock()
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge, targets=self.saved)
        self.macro = _Macro(self.runtime, self.capabilities, {}, Output())
        self.screen = self.macro.screen

    def reply(self, operation, payload):
        with self.host_lock:
            if operation == "capture_frame":
                self.frames[payload["frame"]] = deepcopy(self.current)
                return envelope(dict(frame=payload["frame"], width=8, height=6))
            if operation == "release_frame":
                self.frames.pop(payload["frame"], None)
                return envelope(dict(released=True))
            if operation == "capture_template":
                frame = self.frames[payload["frame"]] if "frame" in payload else self.current
                area = payload.get("region", dict(left=0, top=0, right=8, bottom=6))
                if area["right"] > 8 or area["bottom"] > 6:
                    return envelope(status="error", message="Region outside the screen")
                self.learned[payload["target"]] = [row[area["left"]:area["right"]]
                    for row in frame[area["top"]:area["bottom"]]]
                return envelope(dict(target=payload["target"], width=area["right"] - area["left"],
                    height=area["bottom"] - area["top"], frameWidth=8, frameHeight=6))
            if operation == "find_image_set":
                return envelope(dict(width=8, height=6, matches=[self.hit(query) for query in payload["images"]]))
            if operation == "find_images":
                return envelope(dict(width=8, height=6, matches=[self.hit(payload)]))
            if operation == "template_size":
                pixels = self.pixels(payload["target"])
                return envelope(dict(width=len(pixels[0]), height=len(pixels), frameWidth=8, frameHeight=6))
            if operation in ("detect_image", "detect_images", "detect_screen"):
                def check(query):
                    hit = self.hit(query)
                    return dict(x=hit["right"] // 2, y=hit["bottom"] // 2, frameWidth=8, frameHeight=6, threshold=5)
                result = dict(match=check(payload)) if operation == "detect_image" else dict(matches={
                    name: check(query) for name, query in payload.get("images", payload.get("checks")).items()})
                return envelope(result)
            if operation == "tap":
                return envelope(dict(completed=True))
            self.fail(operation)

    def pixels(self, name):
        return self.learned[name] if name in self.learned else self.saved[name]

    def hit(self, query):
        pixels = self.pixels(query["target"])
        mask = query.get("mask")
        if mask is not None:
            self.assertEqual((len(pixels[0]), len(pixels)),
                             (len(self.pixels(mask["target"])[0]), len(self.pixels(mask["target"]))))
        self.observed.append((query["target"], deepcopy(pixels)))
        return dict(left=0, top=0, right=len(pixels[0]), bottom=len(pixels), score=.95)

    def test_live_capture_returns_normal_template_and_names_and_variants_resolve_the_latest_image(self):
        earlier_settings = Template("portrait", similarity=.8)
        captured = self.screen.capture_template("portrait", region=Bounds(1, 1, 3, 3))
        self.assertIsInstance(captured, Template)
        self.assertEqual("portrait", captured.resource)
        old_match = self.screen.find(earlier_settings)
        self.assertEqual((2, 2), self.screen.template_size(captured))
        self.current = [[200] * 8 for _ in range(6)]
        self.screen.capture_template("portrait", region=Bounds(0, 0, 3, 2))
        current = self.screen.find(captured)
        self.assertEqual(Bounds(0, 0, 3, 2), current.bounds)
        self.assertEqual(Bounds(0, 0, 2, 2), old_match.bounds)
        self.assertEqual(current.bounds, self.screen.find(earlier_settings.with_options(similarity=.9)).bounds)
        self.assertEqual(current.bounds, self.screen.find("portrait").bounds)
        self.assertEqual([("portrait", [[9, 10], [17, 18]])], self.observed[:1])
        self.assertEqual([[200] * 3] * 2, self.observed[-1][1])
        self.assertFalse(any(op == "capture_frame" for _, op, _ in self.bridge.requests))

    def test_full_and_partial_captures_from_a_retained_frame_remain_usable_after_its_release(self):
        with self.screen.capture() as frame:
            self.current = [[200] * 8 for _ in range(6)]
            captured = frame.capture_template("whole")
            piece = frame.capture_template("piece", region=Bounds(1, 1, 3, 3))
        self.assertEqual({}, self.frames)
        self.assertEqual((8, 6), self.screen.template_size(captured))
        self.assertEqual((2, 2), self.screen.template_size(piece))
        self.assertEqual([[9, 10], [17, 18]], self.learned["piece"])
        self.assertEqual(0, self.learned["whole"][0][0])
        self.screen.find(piece)
        before = len(self.bridge.requests)
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.capture_template("closed")
        self.assertEqual(before, len(self.bridge.requests))
        self.assertEqual(1, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))
        self.assertEqual(1, sum(op == "release_frame" for _, op, _ in self.bridge.requests))

    def test_runtime_names_join_single_combined_mask_and_search_click_paths(self):
        self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.screen.capture_template("selection", region=Bounds(0, 0, 2, 2))
        configured = self.screen.template("portrait", mask="selection")

        def play():
            self.assertEqual(2, len(self.screen.find_all([configured, "portrait"])))
            self.assertIsNotNone(self.macro.detect_image("portrait"))
            self.assertIsNotNone(self.macro.check_images({"learned": dict(target="portrait")}, lambda found: found["learned"]))
            self.assertIsNotNone(self.macro.check_screen({"learned": dict(kind="image", target="portrait")}, lambda found: found["learned"]))
            self.assertIsNotNone(self.screen.click(configured, repeat=2, delay_after=0))

        self.runtime.start_routine("Use learned image", play)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual([dict(x=1, y=1)] * 2, [payload for _, op, payload in self.bridge.requests if op == "tap"])

    def test_shadowing_a_saved_name_does_not_change_saved_pixels_or_a_new_run(self):
        original = self.screen.find("ready")
        self.screen.capture_template("ready", region=Bounds(1, 1, 3, 3))
        self.assertEqual((2, 2), self.screen.template_size("ready"))
        self.assertEqual(Bounds(0, 0, 1, 1), original.bounds)
        self.assertEqual([[999]], self.saved["ready"])
        next_runtime = Runtime()
        next_capabilities = Capabilities(next_runtime, Bridge(lambda *_: envelope(dict(width=8, height=6,
            matches=[dict(left=0, top=0, right=1, bottom=1, score=.95)]))), targets=self.saved)
        from macrion_screen import Screen
        self.assertEqual(original.bounds, Screen(next_capabilities).find("ready").bounds)
        with self.assertRaises(ValueError):
            Screen(next_capabilities).find("portrait")
        next_runtime.run()

    def test_bad_names_and_regions_are_rejected_before_any_host_request(self):
        for name in (None, 1, "", "  ", "x" * 161, "bad\0name", "bad\ud800name"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.screen.capture_template(name)
        with self.assertRaises(ValueError):
            self.screen.capture_template("portrait", region=dict(left=0, top=0, right=1, bottom=1))
        with self.assertRaises(ValueError):
            self.screen.capture_template("portrait", region=Bounds(0, 0, 4096, 4096))
        self.assertEqual([], self.bridge.requests)
        with self.screen.capture() as frame:
            before = len(self.bridge.requests)
            with self.assertRaises(ValueError):
                frame.capture_template("portrait", region=Bounds(0, 0, 9, 6))
            self.assertEqual(before, len(self.bridge.requests))

    def test_failed_host_capture_does_not_promote_a_new_name_and_preserves_prior_settings(self):
        original_reply = self.bridge.reply
        old = self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.bridge.reply = lambda op, payload: envelope(status="error", message="Capture unavailable") if op == "capture_template" else original_reply(op, payload)
        for name in ("portrait", "unknown"):
            with self.assertRaisesRegex(CapabilityError, "Capture unavailable"):
                self.screen.capture_template(name)
        self.assertEqual((2, 2), self.screen.template_size(old))
        with self.assertRaisesRegex(ValueError, "Unknown owned"):
            self.screen.find("unknown")

    def test_malformed_host_metadata_cannot_publish_a_new_resource_name(self):
        valid = dict(target="portrait", width=2, height=2, frameWidth=8, frameHeight=6)
        for reply in (None, True, {}, dict(valid, target="foreign"), dict(valid, width=True), dict(valid, width=3),
                      dict(valid, frameWidth=1), dict(valid, height=0), dict(valid, extra=1)):
            self.bridge.reply = lambda *_: envelope(reply)
            with self.subTest(reply=reply), self.assertRaises(CapabilityError):
                self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
            with self.assertRaises(ValueError):
                self.capabilities.require_owned_target("portrait")

    def test_capture_metadata_must_preserve_the_retained_frames_actual_dimensions(self):
        original_reply = self.bridge.reply
        with self.screen.capture() as frame:
            self.bridge.reply = lambda op, payload: envelope(dict(target="portrait", width=2, height=2,
                frameWidth=9, frameHeight=6)) if op == "capture_template" else original_reply(op, payload)
            with self.assertRaisesRegex(CapabilityError, "inconsistent"):
                frame.capture_template("portrait", region=Bounds(0, 0, 2, 2))
            with self.assertRaises(ValueError):
                self.capabilities.require_owned_target("portrait")
        self.assertEqual({}, self.frames)

    def test_parallel_routines_share_successful_names_and_old_template_objects_follow_replacement(self):
        first_captured, replaced = threading.Event(), threading.Event()
        old_settings = Template("portrait")

        def first():
            self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
            first_captured.set()
            self.assertTrue(replaced.wait(1))
            self.assertEqual((3, 2), self.screen.template_size(old_settings))
            self.screen.find("other")

        def second():
            self.assertTrue(first_captured.wait(1))
            self.screen.capture_template("other", region=Bounds(1, 1, 2, 2))
            self.screen.capture_template("portrait", region=Bounds(0, 0, 3, 2))
            replaced.set()

        self.runtime.start_routine("Original", first)
        self.runtime.start_routine("Replacement", second)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual({"portrait", "other"}, set(self.learned))

    def test_authored_code_receives_normal_templates_through_the_builtin_macro(self):
        output = Output()
        source = '''from macrion import Bounds, Template
learned = macro.screen.capture_template("portrait", region=Bounds(1, 1, 3, 3))
assert isinstance(learned, Template)
def play():
    with macro.screen.capture() as frame:
        frame.capture_template("portrait", region=Bounds(0, 0, 3, 2))
    assert macro.screen.template_size(learned) == (3, 2)
    assert macro.screen.find(learned) is not None
macro.start_routine("Use learned template", play)
'''
        result = run_source(source, json.dumps(dict(id="learned", name="Learned", revision=1, targets=["ready"], settings={})), output, self.bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual({}, self.frames)
        self.assertEqual({}, self.bridge._pending)
