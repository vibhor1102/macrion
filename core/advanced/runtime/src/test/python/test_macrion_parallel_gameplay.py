# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Authored peer recovery through real groups and independently acknowledged input.

The host is simulated. These contracts do not establish Android callback timing
or game behavior; completion of a submitted gesture is explicitly test-driven.
"""
from contextlib import contextmanager
import json
from pathlib import Path
import sys
import threading
from unittest.mock import patch
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
import macrion_authored_program
from macrion_runtime import Runtime
from test_macrion_capabilities import Bridge, envelope
from test_macrion_gameplay_workflow import GameHost, GameplayWorkflowCase


class HeldInputBridge(Bridge):
    """Dispatch the first selection, withholding its terminal Android reply."""
    def __init__(self, host, *, popup=True):
        super().__init__()
        self.host = host
        self.popup = popup
        self.held = threading.Event()
        self.released = False
        self.held_id = None
        self.held_reply = None

    def submit(self, operation, payload):
        request_id = super().submit(operation, payload)
        args = json.loads(payload)
        with self.host.lock:
            result = self.host.execute(operation, args)
            hold = operation == "tap" and self.host.inputs[-1][0] == "select" and not self.held.is_set()
            if hold:
                self.held_id, self.held_reply = request_id, result
                if self.popup:
                    self.host.scene = "popup"
                self.held.set()
        if not hold:
            self.complete(request_id, result)
        return request_id

    def finish_input(self):
        if self.held.is_set() and not self.released:
            self.released = True
            self.complete(self.held_id, self.held_reply)


class ProjectRun:
    def __init__(self):
        self.runtime = None
        self.runtime_ready = threading.Event()
        self.finished = threading.Event()
        self.value = None
        self.error = None

    def result(self):
        if not self.finished.wait(3):
            raise AssertionError("The authored macro has not drained its managed work")
        if self.error is not None:
            raise self.error
        return self.value


class ParallelGameplayTests(GameplayWorkflowCase):
    @contextmanager
    def running_project(self, host, bridge):
        run = ProjectRun()

        def create_runtime(*args, **kwargs):
            run.runtime = Runtime(*args, **kwargs)
            run.runtime_ready.set()
            return run.runtime

        def play():
            try:
                run.value = self.play(host, bridge)
            except BaseException as error:
                run.error = error
            finally:
                run.finished.set()

        with patch.object(macrion_authored_program, "Runtime", side_effect=create_runtime):
            thread = threading.Thread(target=play, name="Gameplay test runner", daemon=True)
            thread.start()
            try:
                self.assertTrue(run.runtime_ready.wait(3), "The authored runner did not start")
                yield run
            finally:
                if run.runtime is not None and not run.finished.is_set():
                    run.runtime.stop_macro()
                bridge.finish_input()
                thread.join(3)
                self.assertFalse(thread.is_alive(), "Test cleanup left authored work running")

    def test_popup_peer_cancels_deployment_but_cannot_overtake_the_submitted_selection(self):
        previous = dict(cycles=7, reward=50)
        (self.data / "state.json").write_text(json.dumps(previous))
        host = GameHost(1600, 720, watch_popups=True)
        bridge = HeldInputBridge(host)
        with self.running_project(host, bridge) as run:
            self.assertTrue(bridge.held.wait(3), "No deployment selection was dispatched")
            self.assertTrue(bridge.cancel_received.wait(3), "The popup watcher did not cancel deployment")
            self.assertEqual(["start", "select"], [action for action, _, _ in host.inputs])
            self.assertEqual([bridge.held_id], bridge.cancelled)
            self.assertFalse(run.finished.is_set(), "The group finished before Android acknowledged its input")
            self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))

            bridge.finish_input()
            result, output, logs, _ = run.result()

        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["start", "select", "close_popup", "start", "select", "deploy", "select", "deploy", "return"],
                         [action for action, _, _ in host.inputs])
        self.assertEqual({"Battle": "completed", "Popup watcher": "completed"},
                         {routine["name"]: routine["status"] for routine in result["routines"]})
        self.assertIn("Deploy cancelled; returning to detection", output.messages)
        self.assertIn("Deploy cancelled; returning to detection", (logs / "console.log").read_text())
        self.assertEqual(dict(cycles=8, reward=1234), json.loads((self.data / "state.json").read_text()))

    def test_whole_run_stop_drains_the_active_input_and_ends_the_watcher_without_committing_progress(self):
        previous = dict(cycles=7, reward=50)
        (self.data / "state.json").write_text(json.dumps(previous))
        host = GameHost(1280, 720, watch_popups=True)
        bridge = HeldInputBridge(host, popup=False)
        with self.running_project(host, bridge) as run:
            self.assertTrue(bridge.held.wait(3))
            run.runtime.stop_macro()
            self.assertTrue(bridge.cancel_received.wait(3))
            self.assertFalse(run.finished.is_set())
            self.assertEqual(["start", "select"], [action for action, _, _ in host.inputs])
            bridge.finish_input()
            result, output, logs, _ = run.result()

        self.assertEqual("stopped", result["status"], output.errors)
        self.assertEqual("stopped", next(routine["status"] for routine in result["routines"] if routine["name"] == "Battle"))
        self.assertTrue(all(routine["status"] in ("completed", "stopped") for routine in result["routines"]))
        self.assertEqual([], output.errors)
        self.assertEqual(["start", "select"], [action for action, _, _ in host.inputs])
        self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))
        self.assertFalse((logs / "summary.txt").exists())
        self.assertIsNone(host.clipboard)

    def test_a_clear_ocr_failure_releases_frames_and_ends_peers_without_discarding_previous_progress(self):
        previous = dict(cycles=7, reward=50)
        (self.data / "state.json").write_text(json.dumps(previous))
        host = GameHost(1280, 720, watch_popups=True)

        def reply(operation, args):
            if operation == "read_text":
                return envelope(status="error", message="OCR model unavailable")
            return host.execute(operation, args)

        result, output, logs, _ = self.play(host, Bridge(reply))
        self.assertEqual("error", result["status"])
        self.assertTrue(any("OCR model unavailable" in error for error in output.errors))
        self.assertEqual("error", next(routine["status"] for routine in result["routines"] if routine["name"] == "Battle"))
        self.assertTrue(all(routine["status"] in ("completed", "stopped", "error") for routine in result["routines"]))
        self.assertEqual(previous, json.loads((self.data / "state.json").read_text()))
        self.assertNotIn("return", [action for action, _, _ in host.inputs])
        self.assertIn("OCR model unavailable", (logs / "console.log").read_text())
        self.assertFalse((logs / "summary.txt").exists())
        self.assertIsNone(host.clipboard)


if __name__ == "__main__":
    unittest.main()
