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
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_project
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


FIXTURE = Path(__file__).parent / "fixtures" / "gameplay_workflow"


class GameHost:
    def __init__(self, width, height, *, popup=False, crop_error=False, reward="1234", capture_error=False,
                 interrupt_battle=False, ignore_exit=False, copy_report=True, clipboard_success=True,
                 ready_after=0, ready_color=0x00CC00, results_title="Round Battle complete",
                 change_results_after_observation=False, change_results_during_observation=False, watch_popups=False):
        self.width, self.height = width, height
        self.scale = min(width, height) / 720
        self.dx, self.dy = (width - 1280 * self.scale) / 2, (height - 720 * self.scale) / 2
        self.scene = "home"
        self.frames = {}
        self.frame_owners = {}
        self.lock = threading.RLock()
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
        self.ready_after, self.battle_captures = ready_after, 0
        self.ready_color = ready_color
        self.results_title = results_title
        self.change_results_after_observation = change_results_after_observation
        self.change_results_during_observation = change_results_during_observation
        self.readings = []
        self.input_observations = []
        self.watch_popups = watch_popups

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

    def picture(self, args):
        frame = args.get("frame")
        picture = self.current_picture() if frame is None else self.frames[frame]
        self.frame_reads.append((frame, picture["scene"]))
        return picture

    def current_picture(self):
        return dict(scene=self.scene, color=0 if self.battle_captures <= self.ready_after else self.ready_color,
                    title=self.results_title, reward=self.reward)

    def observe(self, args):
        return self.picture(args)["scene"]

    def text_blocks(self, picture, region):
        if picture["scene"] != "results":
            return []
        blocks = []
        if picture["title"] is not None:
            line = dict(self.match(500, 300, 200, 30), text=picture["title"], confidence=.95)
            line.pop("score")
            values = picture["title"].split()
            words = []
            for index, value in enumerate(values):
                word = dict(self.match(500 + index * 200 / len(values), 300, 200 / len(values), 30),
                            text=value, confidence=.95)
                word.pop("score")
                word["right"] = min(word["right"], line["right"])
                words.append(word)
            line["words"] = words
            blocks.append(line)
        if picture["reward"] is not None:
            reward = dict(self.match(950, 50, 100, 30), text="Reward:" + picture["reward"] + "!", confidence=.95)
            reward.pop("score")
            blocks.append(reward)
        return [block for block in blocks if region["left"] <= block["left"] < block["right"] <= region["right"] and
                region["top"] <= block["top"] < block["bottom"] <= region["bottom"]]

    def execute(self, operation, args):
        with self.lock:
            return self._execute(operation, args)

    def _execute(self, operation, args):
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
            if self.scene == "battle":
                self.battle_captures += 1
            self.frames[args["frame"]] = self.current_picture()
            self.frame_owners[args["frame"]] = threading.get_ident()
            return envelope(dict(dimensions, frame=args["frame"]))
        if operation == "release_frame":
            old = self.frames.pop(args["frame"], None)
            self.frame_owners.pop(args["frame"], None)
            if old is not None and old["scene"] == "home" and self.pending_popup:
                self.pending_popup = False
                self.scene = "popup"
            if old is not None and old["scene"] == "results" and self.change_results_after_observation:
                self.results_title = "Round incomplete"
                self.change_results_after_observation = False
            return envelope(dict(released=True))
        if operation == "find_image_set":
            scene = self.observe(args)
            hits = [self.matches(image["target"], scene) for image in args["images"]]
            if scene == "battle" and self.interrupt_battle:
                self.interrupt_battle = False
                self.scene = "popup"
            if scene == "results" and self.change_results_during_observation:
                self.results_title = "Round incomplete"
                self.change_results_during_observation = False
            return envelope(dict(dimensions, matches=[items[0] if items else None for items in hits]))
        if operation == "find_images":
            return envelope(dict(dimensions, matches=self.matches(args["target"], self.observe(args))))
        if operation == "frame_pixels":
            picture = self.picture(args)
            assert args["points"] == [list(self.point(110, 640))], "Readiness must be sampled relative to the observed unit"
            return envelope(dict(colors=[picture["color"]] * len(args["points"])))
        if operation == "read_text":
            picture = self.picture(args)
            blocks = self.text_blocks(picture, args["region"])
            self.readings.append((args["frame"], args["scale"], [block["text"] for block in blocks]))
            return envelope(dict(dimensions, blocks=blocks, alphabet="latin", numberFormat="auto"))
        if operation == "tap":
            x, y = args["x"], args["y"]
            if threading.get_ident() in self.frame_owners.values():
                raise AssertionError("This routine used a retained screen instead of releasing its observation first")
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
            self.input_observations.append((action, self.battle_captures))
            return envelope(dict(completed=True))
        if operation == "read_setting":
            if args["key"] == "watch_popups":
                return envelope(dict(value=self.watch_popups))
            assert args["key"] == "copy_report", "Unknown authored setting"
            return envelope(dict(value=self.copy_report))
        if operation == "clipboard_copy":
            if self.clipboard_success:
                self.clipboard = args["text"]
            return envelope(dict(completed=self.clipboard_success))
        raise AssertionError(f"Unexpected capability: {operation}")


class GameplayWorkflowCase(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.sources = self.root / "sources"
        shutil.copytree(FIXTURE, self.sources)
        self.data = self.root / "data"
        self.data.mkdir()
        self.runs = 0

    def play(self, host, bridge=None):
        self.runs += 1
        logs = self.root / "logs" / str(self.runs)
        logs.mkdir(parents=True)
        metadata = dict(id="gameplay", name="Gameplay workflow", revision=self.runs,
            targets=["home", "popup", "results", "return_home", "unit"], settings=dict(copy_report=True, watch_popups=False),
            referenceLayout=dict(width=1280, height=720, policy="shorter_edge", anchor="center"),
            runtimeFiles=dict(dataDir=str(self.data), logDir=str(logs)))
        bridge = Bridge(host.execute) if bridge is None else bridge
        output = Output()
        result = run_project(str(self.sources), json.dumps(metadata), output, bridge)
        self.assertEqual({}, bridge._pending)
        self.assertEqual({}, host.frames)
        self.assertEqual({}, host.frame_owners)
        return result, output, logs, bridge


class GameplayWorkflowTests(GameplayWorkflowCase):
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
                readings = {}
                for frame, scale, texts in host.readings:
                    readings.setdefault(frame, {})[scale] = texts
                self.assertTrue(readings)
                for observed in readings.values():
                    self.assertEqual({1.5: ["Round Battle complete"], 2.0: ["Reward:1234!"]}, observed)
                self.assertTrue(all("frame" in payload for _, operation, payload in bridge.requests if operation == "read_text"))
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

    def test_army_readiness_can_arrive_on_a_later_frame_without_premature_input(self):
        host = GameHost(1600, 720, ready_after=2)
        result, output, _, _ = self.play(host)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertGreater(host.battle_captures, 2)
        self.assertTrue(all(captures > 2 for action, captures in host.input_observations if action in ("select", "deploy")))
        self.assertEqual(["start", "select", "deploy", "select", "deploy", "return"], [row[0] for row in host.inputs])
        self.assertEqual(2, host.deployed)

    def test_bright_unready_color_does_not_pass_only_because_its_green_channel_is_high(self):
        host = GameHost(1280, 720, ready_color=0xFFFFFF)
        result, output, logs, _ = self.play(host)
        self.assertEqual("error", result["status"])
        self.assertTrue(any("no progress" in message for message in output.errors))
        self.assertEqual(["start"], [row[0] for row in host.inputs])
        self.assertFalse((self.data / "state.json").exists())
        self.assertFalse((logs / "summary.txt").exists())

    def test_missing_results_text_and_stale_results_rechecks_preserve_saved_progress(self):
        previous = {"cycles": 7, "reward": 50}
        for options, message in ((dict(results_title=None), "Results text was not confirmed"),
                                 (dict(results_title="Round incomplete"), "Results text was not confirmed"),
                                 (dict(change_results_after_observation=True), "exit was not confirmed")):
            with self.subTest(options=options):
                (self.data / "state.json").write_text(json.dumps(previous))
                host = GameHost(1280, 720, **options)
                result, output, logs, _ = self.play(host)
                self.assertEqual("error", result["status"])
                self.assertTrue(any(message in error for error in output.errors))
                self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))
                self.assertNotIn("return", [row[0] for row in host.inputs])
                self.assertFalse((logs / "summary.txt").exists())
                self.assertIsNone(host.clipboard)

    def test_missing_and_filtered_empty_rewards_do_not_commit_progress(self):
        previous = {"cycles": 7, "reward": 50}
        for reward in (None, "", "unknown"):
            with self.subTest(reward=reward):
                (self.data / "state.json").write_text(json.dumps(previous))
                host = GameHost(1280, 720, reward=reward)
                result, output, logs, _ = self.play(host)
                self.assertEqual("error", result["status"])
                self.assertTrue(any("unreadable or ambiguous" in message for message in output.errors))
                self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))
                self.assertNotIn("return", [row[0] for row in host.inputs])
                self.assertFalse((logs / "summary.txt").exists())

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

    def test_results_text_stays_on_the_frame_when_the_live_title_changes_mid_observation(self):
        previous = {"cycles": 7, "reward": 50}
        (self.data / "state.json").write_text(json.dumps(previous))
        host = GameHost(1600, 720, change_results_during_observation=True)
        result, output, logs, _ = self.play(host)
        self.assertEqual("error", result["status"])
        self.assertTrue(any("exit was not confirmed" in message for message in output.errors))
        labels = [(frame, texts) for frame, scale, texts in host.readings if scale == 1.5]
        self.assertEqual([["Round Battle complete"], ["Round incomplete"]], [texts for frame, texts in labels])
        self.assertNotEqual(labels[0][0], labels[1][0])
        self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))
        self.assertNotIn("return", [row[0] for row in host.inputs])
        self.assertFalse((logs / "summary.txt").exists())


if __name__ == "__main__":
    unittest.main()
