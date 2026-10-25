# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Multiple authored files through the real runner; only Android observations/input are simulated.

This verifies protocol integration and authoring semantics, not native matching,
OCR accuracy, real Android callbacks or behavior in an actual game.
"""
import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_project
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


FIXTURE = Path(__file__).parent / "fixtures" / "gameplay_workflow"


class GameHost:
    def __init__(self, width, height, *, popup=False, crop_error=False, reward="1234", capture_error=False,
                 interrupt_battle=False, ignore_exit=False, copy_report=True, clipboard_success=True):
        self.width, self.height = width, height
        self.scale = min(width, height) / 720
        self.dx, self.dy = (width - 1280 * self.scale) / 2, (height - 720 * self.scale) / 2
        self.scene = "home"
        self.frames = {}
        self.captures = 0
        self.pending_popup = popup
        self.crop_error, self.reward, self.capture_error = crop_error, reward, capture_error
        self.interrupt_battle, self.ignore_exit = interrupt_battle, ignore_exit
        self.copy_report, self.clipboard_success = copy_report, clipboard_success
        self.inputs = []
        self.frame_reads = []
        self.clipboard = None
        self.deployed = 0
        self.selected = False

    def point(self, x, y):
        return int(self.dx + x * self.scale + .5), int(self.dy + y * self.scale + .5)

    def match(self, x, y, width, height):
        left, top = self.point(x, y)
        return dict(left=left, top=top, right=left + int(width * self.scale + .5),
            bottom=top + int(height * self.scale + .5), score=.9)

    def matches(self, key, scene):
        if key == "home" and scene in ("home", "popup"):
            return [self.match(600, 350, 100, 40)]
        if key == "popup" and scene == "popup":
            return [self.match(500, 300, 100, 40)]
        if key == "unit" and scene == "battle":
            return [self.match(100, 620, 20, 20), self.match(200, 620, 20, 20)]
        if key == "results" and scene == "results":
            return [self.match(500, 300, 200, 60)]
        if key == "return_home" and scene == "results":
            return [self.match(600, 600, 100, 40)]
        return []

    def observe(self, args):
        frame = args.get("frame")
        scene = self.scene if frame is None else self.frames[frame]
        self.frame_reads.append((frame, scene))
        return scene

    def execute(self, operation, args):
        dimensions = dict(width=self.width, height=self.height)
        if operation == "screen_info":
            return envelope(dimensions)
        if operation == "template_size":
            size = int(20 * self.scale + .5) + int(self.crop_error)
            return envelope(dict(width=size, height=size, frameWidth=self.width, frameHeight=self.height))
        if operation == "capture_frame":
            if self.capture_error:
                return envelope(status="error", message="No screenshot frame available")
            self.captures += 1
            self.frames[args["frame"]] = self.scene
            return envelope(dict(dimensions, frame=args["frame"]))
        if operation == "release_frame":
            old = self.frames.pop(args["frame"], None)
            if old == "home" and self.pending_popup:
                self.pending_popup = False
                self.scene = "popup"
            return envelope(dict(released=True))
        if operation == "find_image_set":
            scene = self.observe(args)
            hits = [self.matches(image["target"], scene) for image in args["images"]]
            if scene == "battle" and self.interrupt_battle:
                self.interrupt_battle = False
                self.scene = "popup"
            return envelope(dict(dimensions, matches=[items[0] if items else None for items in hits]))
        if operation == "find_images":
            return envelope(dict(dimensions, matches=self.matches(args["target"], self.observe(args))))
        if operation == "frame_pixels":
            self.observe(args)
            return envelope(dict(colors=[0x00CC00] * len(args["points"])))
        if operation == "read_text":
            self.observe(args)
            block = dict(self.match(950, 50, 100, 30), text=self.reward, confidence=.95)
            block.pop("score")
            return envelope(dict(dimensions, blocks=[block], alphabet="latin", numberFormat="auto"))
        if operation == "tap":
            x, y = args["x"], args["y"]
            if self.frames:
                raise AssertionError("An action used a retained screen instead of releasing its observation first")
            if self.scene == "popup":
                assert (x, y) == self.point(550, 320), "Stale Home match was clicked through a popup"
                self.scene = "home"
                action = "close_popup"
            elif self.scene == "home":
                assert (x, y) == self.point(650, 370)
                self.scene = "battle"
                action = "start"
            elif self.scene == "battle":
                if (x, y) == self.point(640, 300):
                    assert self.selected, "A unit must be selected before placement"
                    self.selected = False
                    self.deployed += 1
                    self.scene = "results" if self.deployed == 2 else "battle"
                    action = "deploy"
                else:
                    assert not self.selected
                    assert (x, y) == self.point((110, 210)[self.deployed], 630)
                    self.selected = True
                    action = "select"
            elif self.scene == "results":
                assert (x, y) == self.point(650, 620)
                self.scene = "results" if self.ignore_exit else "home"
                action = "return"
            else:
                raise AssertionError("Input on an unknown scene")
            self.inputs.append((action, x, y))
            return envelope(dict(completed=True))
        if operation == "read_setting":
            return envelope(dict(value=self.copy_report))
        if operation == "clipboard_copy":
            if self.clipboard_success:
                self.clipboard = args["text"]
            return envelope(dict(completed=self.clipboard_success))
        raise AssertionError(f"Unexpected capability: {operation}")


class GameplayWorkflowTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.sources = self.root / "sources"
        shutil.copytree(FIXTURE, self.sources)
        self.data = self.root / "data"
        self.data.mkdir()
        self.runs = 0

    def play(self, host):
        self.runs += 1
        logs = self.root / "logs" / str(self.runs)
        logs.mkdir(parents=True)
        metadata = dict(id="gameplay", name="Gameplay workflow", revision=self.runs,
            targets=["home", "popup", "results", "return_home", "unit"], settings=dict(copy_report=True),
            referenceLayout=dict(width=1280, height=720, policy="shorter_edge", anchor="center"),
            runtimeFiles=dict(dataDir=str(self.data), logDir=str(logs)))
        bridge, output = Bridge(host.execute), Output()
        result = run_project(str(self.sources), json.dumps(metadata), output, bridge)
        self.assertEqual({}, bridge._pending)
        self.assertEqual({}, host.frames)
        return result, output, logs, bridge

    def test_a_complete_cycle_composes_portable_matches_pixels_ocr_helpers_and_durable_reporting(self):
        for width, height in ((1280, 720), (2560, 1440), (1600, 720)):
            with self.subTest(display=(width, height)):
                host = GameHost(width, height)
                result, output, logs, bridge = self.play(host)
                self.assertEqual("completed", result["status"], output.errors)
                self.assertEqual(["start", "select", "deploy", "select", "deploy", "return"], [row[0] for row in host.inputs])
                state = json.loads((self.data / "state.json").read_text())
                self.assertEqual(self.runs, state["cycles"])
                self.assertEqual(1234, state["reward"])
                report = (logs / "summary.txt").read_text()
                self.assertEqual(host.clipboard, report)
                self.assertIn("home confirmed", report)
                self.assertIn(report, (logs / "console.log").read_text())
                self.assertIn("Deploying 2 units", output.messages)
                self.assertEqual(["results", "home"], [scene for frame, scene in host.frame_reads if frame is None])
                retained = {}
                for frame, scene in host.frame_reads:
                    if frame is not None:
                        self.assertEqual(scene, retained.setdefault(frame, scene))
                self.assertEqual(1, sum(operation == "template_size" for _, operation, _ in bridge.requests))
                self.assertEqual("completed", next(routine for routine in result["routines"] if routine["name"] == "Battle")["status"])

    def test_a_popup_invalidates_the_earlier_home_observation_before_any_start_click(self):
        host = GameHost(1280, 720, popup=True)
        result, output, _, _ = self.play(host)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["close_popup", "start"], [row[0] for row in host.inputs[:2]])
        self.assertIn("Start skipped: the earlier observation is stale", output.messages)

    def test_a_frame_keeps_its_pixels_when_a_popup_appears_during_observation_and_entry_rechecks_skip_deployment(self):
        host = GameHost(1280, 720, interrupt_battle=True)
        result, output, _, _ = self.play(host)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["start", "close_popup", "start", "select", "deploy", "select", "deploy", "return"],
            [row[0] for row in host.inputs])
        self.assertEqual(2, host.deployed)

    def test_a_return_click_is_not_mistaken_for_a_confirmed_exit(self):
        previous = {"cycles": 7, "reward": 50}
        (self.data / "state.json").write_text(json.dumps(previous))
        host = GameHost(1280, 720, ignore_exit=True)
        result, output, logs, _ = self.play(host)
        self.assertEqual("error", result["status"])
        self.assertTrue(any("exit was not confirmed" in message for message in output.errors))
        self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))
        self.assertFalse((logs / "summary.txt").exists())
        self.assertIsNone(host.clipboard)

    def test_report_settings_are_read_live_and_clipboard_rejection_does_not_discard_saved_results(self):
        for options in (dict(copy_report=False), dict(clipboard_success=False)):
            with self.subTest(options=options):
                host = GameHost(1280, 720, **options)
                result, output, logs, bridge = self.play(host)
                self.assertEqual("completed", result["status"], output.errors)
                self.assertIsNone(host.clipboard)
                self.assertTrue((logs / "summary.txt").is_file())
                copies = [operation for _, operation, _ in bridge.requests if operation == "clipboard_copy"]
                self.assertEqual(0 if "copy_report" in options else 1, len(copies))
                if "clipboard_success" in options:
                    self.assertIn("Report is saved; clipboard request was rejected", output.messages)

    def test_preflight_and_capture_failures_issue_no_input_and_save_the_error(self):
        for options, expected in ((dict(crop_error=True), "Wrong unit crop"),
                                  (dict(capture_error=True), "No screenshot frame available")):
            with self.subTest(options=options):
                host = GameHost(1280, 720, **options)
                result, output, logs, _ = self.play(host)
                self.assertEqual("error", result["status"])
                self.assertTrue(any(expected in error for error in output.errors))
                self.assertIn(expected, (logs / "console.log").read_text())
                self.assertEqual([], host.inputs)
                self.assertFalse((self.data / "state.json").exists())

    def test_an_ambiguous_reward_preserves_saved_progress_and_does_not_claim_a_completed_exit(self):
        state = {"cycles": 7, "reward": 50}
        (self.data / "state.json").write_text(json.dumps(state))
        host = GameHost(1280, 720, reward="1,234")
        result, output, logs, _ = self.play(host)
        self.assertEqual("error", result["status"])
        self.assertTrue(any("ambiguous" in error for error in output.errors))
        self.assertEqual(state, json.loads((self.data / "state.json").read_text()))
        self.assertNotIn("return", [row[0] for row in host.inputs])
        self.assertIsNone(host.clipboard)
        self.assertFalse((logs / "summary.txt").exists())


if __name__ == "__main__":
    unittest.main()
