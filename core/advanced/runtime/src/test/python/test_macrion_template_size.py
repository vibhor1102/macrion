# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Template preflight through the public screen API and real worker transport."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import Runtime
from macrion_screen import Layout, Screen, Template
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from test_macrion_capabilities import Bridge, envelope


class TemplateSizeTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.cleanup)
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.screen = Screen(self.capabilities)
        self.metadata = dict(width=10, height=8, frameWidth=100, frameHeight=80)

    def cleanup(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def reply(self, operation, args):
        if operation == "capture_frame":
            return envelope(dict(frame=args["frame"], width=100, height=80))
        if operation == "release_frame":
            return envelope(dict(released=True))
        if operation == "screen_info":
            return envelope(dict(width=100, height=80))
        self.assertEqual("template_size", operation)
        return envelope(self.metadata)

    def test_preflight_needs_no_capture_and_templates_keep_their_settings(self):
        template = self.screen.template("ready", scale=0.5)
        variant = template.with_options(scale=1.25)
        for image, scale, expected in (("ready", 0.8, 0.8), (template, 0.8, 0.5), (variant, 0.8, 1.25)):
            self.assertEqual((10, 8), self.screen.template_size(image, scale=scale))
            self.assertEqual(dict(target="ready", scale=expected), self.bridge.requests[-1][2])
        self.assertEqual(0.5, template.scale)
        self.assertEqual(["template_size"] * 3, [op for _, op, _ in self.bridge.requests])

    def test_preflight_includes_mask_geometry_without_another_capture(self):
        image = self.screen.template("ready", scale=2, mask=Template("done", scale=2, grayscale=True))
        self.assertEqual((10, 8), self.screen.template_size(image))
        self.assertEqual(dict(target="ready", scale=2.0, mask=dict(target="done", scale=2.0, grayscale=True)),
                         self.bridge.requests[-1][2])
        self.assertEqual(["template_size"], [op for _, op, _ in self.bridge.requests])
        with self.screen.capture() as frame:
            self.assertEqual((10, 8), frame.template_size(image))
            self.assertEqual(dict(target="done", scale=2.0, grayscale=True), self.bridge.requests[-1][2]["mask"])

    def test_preflight_preserves_axis_overrides_and_independent_mask_scaling(self):
        image = self.screen.template("ready", scale=2, scale_x=3, scale_y=0.5,
            mask=Template("done", scale_x=3, scale_y=0.5))
        self.screen.template_size(image, scale=0.25)
        expected = dict(target="ready", scale=2.0, scale_x=3.0, scale_y=0.5,
            mask=dict(target="done", scale=1.0, scale_x=3.0, scale_y=0.5, grayscale=False))
        self.assertEqual(expected, self.bridge.requests[-1][2])
        with self.screen.capture() as frame:
            frame.template_size(image)
            self.assertEqual(expected, {key: value for key, value in self.bridge.requests[-1][2].items() if key != "frame"})

    def test_thresholds_do_not_change_dimensions_and_mask_preprocessing_is_preflighted(self):
        template = self.screen.template("ready", threshold=127.9, mask=Template("done", threshold=0.5))
        self.assertEqual((10, 8), self.screen.template_size(template))
        self.assertEqual(dict(target="ready", scale=1.0, mask=dict(target="done", scale=1.0, grayscale=False, threshold=0.5)),
                         self.bridge.requests[-1][2])
        self.assertEqual(["template_size"], [operation for _, operation, _ in self.bridge.requests])

    def test_rotation_preflight_uses_reported_native_canvas_and_independent_mask_angles(self):
        self.metadata = dict(width=9, height=11, frameWidth=100, frameHeight=80)
        template = self.screen.template("ready", rotation=1.25, mask=Template("done", rotation=-0.75))
        self.assertEqual((9, 11), self.screen.template_size(template))
        payload = self.bridge.requests[-1][2]
        self.assertEqual(1.25, payload["rotation"])
        self.assertEqual(-0.75, payload["mask"]["rotation"])
        self.assertEqual(["template_size"], [operation for _, operation, _ in self.bridge.requests])
        with self.screen.capture() as frame:
            self.assertEqual((9, 11), frame.template_size(template))
            self.assertEqual(1.25, self.bridge.requests[-1][2]["rotation"])

    def test_saved_macro_layout_and_template_layout_follow_the_search_precedence(self):
        saved = Screen(self.capabilities, dict(width=200, height=160, policy="fit", anchor="right"))
        self.assertEqual((10, 8), saved.template_size("ready"))
        mapping = self.bridge.requests[-1][2]["layout"]
        self.assertEqual(("fit", "right", 100, 80), tuple(mapping[key] for key in
            ("policy", "anchor", "deviceWidth", "deviceHeight")))
        own = Layout(200, 160, 100, 80, anchor="left")
        other = own.with_options(anchor="right")
        saved.template_size(Template("ready", layout=own), layout=other)
        self.assertEqual("left", self.bridge.requests[-1][2]["layout"]["anchor"])
        self.assertEqual(1, sum(op == "screen_info" for _, op, _ in self.bridge.requests))

    def test_frame_inspection_uses_retained_identity_and_never_recaptures(self):
        with self.screen.capture() as frame:
            self.assertEqual((10, 8), frame.template_size("ready"))
            self.assertEqual(self.bridge.requests[0][2]["frame"], self.bridge.requests[1][2]["frame"])
            count = len(self.bridge.requests)
            with self.assertRaisesRegex(ValueError, "different Frame dimensions"):
                frame.template_size("ready", layout=Layout(100, 80, 200, 160))
            self.assertEqual(count, len(self.bridge.requests))
        count = len(self.bridge.requests)
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.template_size("ready")
        self.assertEqual(count, len(self.bridge.requests))
        self.assertEqual(["capture_frame", "template_size", "release_frame"], [op for _, op, _ in self.bridge.requests])

    def test_bad_host_dimensions_cannot_look_like_a_successful_preflight(self):
        for metadata in (None, {}, dict(self.metadata, extra=1), dict(self.metadata, width=True),
                dict(self.metadata, height=0), dict(self.metadata, width=1.5),
                dict(self.metadata, width=101), dict(self.metadata, frameWidth=-1),
                dict(width=4096, height=4096, frameWidth=4096, frameHeight=4096)):
            self.metadata = metadata
            with self.subTest(metadata=metadata), self.assertRaises(CapabilityError):
                self.screen.template_size("ready")
        with self.screen.capture() as frame:
            self.metadata = dict(width=10, height=8, frameWidth=200, frameHeight=160)
            with self.assertRaisesRegex(CapabilityError, "inconsistent"):
                frame.template_size("ready")

    def test_invalid_authored_requests_never_cross_the_transport(self):
        for image, options in (("unknown", {}), ("ready", dict(scale=0)), ("ready", dict(scale=True)),
                ("ready", dict(scale=float("nan"))), ("ready", dict(layout="center"))):
            with self.subTest(image=image, options=options), self.assertRaises(ValueError):
                self.screen.template_size(image, **options)
        self.assertEqual([], self.bridge.requests)

    def test_authored_preflight_failure_prevents_input_and_reports_the_error(self):
        source = '''def work():
    button = macro.screen.template("ready")
    width, height = macro.screen.template_size(button)
    if (width, height) != (10, 8):
        raise ValueError("Wrong button crop; no input issued")
    macro.tap(15, 24, delay_after=0)
macro.start_routine("Main", work)
'''
        metadata = json.dumps(dict(id="preflight", name="Preflight", revision=1, targets=["ready"], settings={}))
        for width, expected in ((10, "completed"), (11, "error")):
            bridge = ProgramBridge(lambda operation, payload: dict(completed=True) if operation == "tap" else
                dict(width=width, height=8, frameWidth=100, frameHeight=80))
            output = Output()
            result = run_source(source, metadata, output, bridge)
            self.assertEqual(expected, result["status"], output.errors)
            self.assertEqual(["template_size", "tap"] if width == 10 else ["template_size"],
                [op for op, _ in bridge.requests])
            if width != 10:
                self.assertTrue(any("Wrong button crop" in message for message in output.errors))


if __name__ == "__main__":
    unittest.main()
