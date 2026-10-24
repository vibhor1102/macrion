# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Reported display geometry through the normal authored API and worker adapter."""
from dataclasses import FrozenInstanceError
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import MacroStopped, Runtime
from macrion_screen import Bounds, Insets, Screen, ScreenInfo
from test_macrion_authored_program import Bridge as ProgramBridge, Output
from test_macrion_capabilities import Bridge, envelope


def details(**changes):
    return dict(dict(width=600, height=200, rotation=90, densityDpi=420,
        cutoutInsets=dict(left=20, top=0, right=0, bottom=0)), **changes)


class ScreenInfoTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(self.cleanup)
        self.current = details()
        self.bridge = Bridge(lambda operation, payload: envelope(self.current))
        self.screen = Screen(Capabilities(self.runtime, self.bridge))

    def cleanup(self):
        self.runtime.stop_macro()
        self.runtime.run(timeout=3)

    def test_metadata_is_immutable_and_refreshes_without_capturing_pixels(self):
        info = self.screen.info()
        self.assertIsInstance(info, ScreenInfo)
        self.assertEqual((600, 200, 90, 420), (info.width, info.height, info.rotation, info.density_dpi))
        self.assertEqual(Bounds(0, 0, 600, 200), info.bounds)
        self.assertEqual(Insets(20, 0, 0, 0), info.cutout_insets)
        with self.assertRaises(FrozenInstanceError):
            info.width = 1
        with self.assertRaises(FrozenInstanceError):
            info.cutout_insets.left = 1

        self.current["cutoutInsets"]["left"] = 0
        self.current["cutoutInsets"]["right"] = 20
        self.current["rotation"] = 270
        fresh = self.screen.info()
        self.assertEqual(Insets(0, 0, 20, 0), fresh.cutout_insets)
        self.assertEqual(270, fresh.rotation)
        self.assertEqual(90, info.rotation)
        self.assertEqual(20, info.cutout_insets.left)
        self.assertEqual([("screen_details", {}), ("screen_details", {})],
            [(operation, payload) for _, operation, payload in self.bridge.requests])

    def test_unknown_fields_remain_distinct_from_reported_zeros(self):
        self.current = details(rotation=None, densityDpi=None, cutoutInsets=None)
        unknown = self.screen.info()
        self.assertIsNone(unknown.rotation)
        self.assertIsNone(unknown.density_dpi)
        self.assertIsNone(unknown.cutout_insets)
        self.assertEqual(Bounds(0, 0, 600, 200), unknown.bounds)
        self.current = details(cutoutInsets=dict(left=0, top=0, right=0, bottom=0))
        self.assertEqual(Insets(0, 0, 0, 0), self.screen.info().cutout_insets)

    def test_malformed_display_observations_do_not_become_plausible_geometry(self):
        for metadata in (None, {}, details(extra=1), details(width=True), details(width=0), details(height=1.5),
                details(rotation=False), details(rotation=1), details(rotation=90.0), details(densityDpi=0),
                details(densityDpi=True), details(densityDpi="420"), details(cutoutInsets=[]),
                details(cutoutInsets=dict(left=0, top=0, right=0)),
                details(cutoutInsets=dict(left=0, top=0, right=0, bottom=0, extra=1)),
                details(cutoutInsets=dict(left=-1, top=0, right=0, bottom=0)),
                details(cutoutInsets=dict(left=False, top=0, right=0, bottom=0)),
                details(cutoutInsets=dict(left=601, top=0, right=0, bottom=0))):
            self.current = metadata
            with self.subTest(metadata=metadata), self.assertRaises(CapabilityError):
                self.screen.info()

    def test_unavailable_session_is_an_error_and_stop_prevents_requests(self):
        self.bridge.reply = lambda *_: envelope(status="error", message="Display geometry changed")
        with self.assertRaisesRegex(CapabilityError, "Display geometry changed"):
            self.screen.info()
        count = len(self.bridge.requests)
        self.runtime.stop_macro()
        with self.assertRaises(MacroStopped):
            self.screen.info()
        self.assertEqual(count, len(self.bridge.requests))

    def test_reported_cutouts_can_be_used_explicitly_without_double_scaling_input(self):
        source = '''from macrion import Bounds, Insets, ScreenInfo
def main():
    info = macro.screen.info()
    assert isinstance(info, ScreenInfo)
    insets = info.cutout_insets
    assert isinstance(insets, Insets)
    viewport = Bounds(insets.left, insets.top, info.width - insets.right, info.height - insets.bottom)
    mapping = macro.screen.layout(200, 100, viewport=viewport)
    macro.tap(mapping.point(10, 20), delay_after=0)
macro.start_routine("Main", main)
'''

        def reply(operation, payload):
            if operation == "screen_details":
                return details()
            if operation == "screen_info":
                return dict(width=600, height=200)
            self.assertEqual("tap", operation)
            self.assertEqual((130.0, 40.0), (payload["x"], payload["y"]))
            return dict(completed=True)

        bridge = ProgramBridge(reply)
        output = Output()
        metadata = json.dumps(dict(id="cutouts", name="Cutouts", revision=1, targets=[], settings={}))
        result = run_source(source, metadata, output, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["screen_details", "screen_info", "tap"], [operation for operation, _ in bridge.requests])


if __name__ == "__main__":
    unittest.main()
