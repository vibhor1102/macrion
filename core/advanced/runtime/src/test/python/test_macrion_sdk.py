# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for the Macrion Advanced mode Python SDK and cooperative runtime."""

import builtins
import json
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest

PYTHON_SRC = Path(__file__).resolve().parents[2] / "main" / "python"
if str(PYTHON_SRC) not in sys.path:
    sys.path.insert(0, str(PYTHON_SRC))

import macrion  # noqa: E402
from macrion.examples import CAPTURE_MATCH_TAP_EXAMPLE  # noqa: E402


class FakeBridge:
    def __init__(self):
        self.calls = []
        self.released_frames = []
        self.taps = []
        self.swipes = []
        self.global_actions = []
        self.find_handler = None
        self.capture_handler = None
        self.tap_handler = None
        self._frame_seq = 0

    def getScreenInfoJson(self):
        self.calls.append(("screen_info", None))
        return json.dumps({"ok": True, "data": {"width": 1080, "height": 2400, "rotation": 0, "densityDpi": 420}})

    def captureFrameJson(self):
        self.calls.append(("capture_frame", None))
        if self.capture_handler is not None:
            return self.capture_handler()
        self._frame_seq += 1
        return json.dumps({"ok": True, "data": {"frameId": f"frame-{self._frame_seq}", "width": 1080, "height": 2400}})

    def releaseFrame(self, frame_id):
        self.calls.append(("release_frame", frame_id))
        self.released_frames.append(frame_id)
        return True

    def findImageJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("find_image", req))
        if self.find_handler is not None:
            return self.find_handler(req)
        return json.dumps({
            "ok": True,
            "data": {
                "found": True,
                "score": 0.94,
                "left": 400,
                "top": 1000,
                "right": 600,
                "bottom": 1100,
                "clickX": 500,
                "clickY": 1050,
            },
        })

    def readPixelJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("read_pixel", req))
        return json.dumps({"ok": True, "data": {"r": 12, "g": 34, "b": 56}})

    def tapJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("tap", req))
        if self.tap_handler is not None:
            return self.tap_handler(req)
        self.taps.append(req)
        return json.dumps({"ok": True, "data": {"completed": True}})

    def swipeJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("swipe", req))
        self.swipes.append(req)
        return json.dumps({"ok": True, "data": {"completed": True}})

    def multiSwipeJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("multi_swipe", req))
        return json.dumps({"ok": True, "data": {"completed": True}})

    def globalActionJson(self, action):
        self.calls.append(("global_action", action))
        self.global_actions.append(action)
        return json.dumps({"ok": True, "data": {"completed": True}})


class MacrionSdkTests(unittest.TestCase):
    def test_geometry_and_layout_validation(self):
        pt = macrion.Point(10, 20).offset(5, -5)
        self.assertEqual((pt.x, pt.y), (15.0, 15.0))

        rect = macrion.Bounds(100, 200, 300, 400)
        self.assertEqual((rect.width, rect.height), (200, 200))
        self.assertEqual((rect.center.x, rect.center.y), (200.0, 300.0))

        layout = macrion.Layout(1080, 1920, 1080, 2400, policy="shorter_edge", anchor="center")
        mapped = layout.point(540, 960)
        self.assertEqual((mapped.x, mapped.y), (540, 1200))

        with self.assertRaises(ValueError):
            macrion.Bounds(10, 10, 10, 20)
        with self.assertRaises(ValueError):
            macrion.Point(-1, 5)

    def test_first_capture_match_tap_example_completes_and_releases_frame(self):
        bridge = FakeBridge()
        raw = macrion.run_source(CAPTURE_MATCH_TAP_EXAMPLE, bridge, run_id="example-1")
        result = json.loads(raw)

        self.assertEqual(result["status"], "completed")
        self.assertEqual(bridge.released_frames, ["frame-1"])
        self.assertEqual(len(bridge.taps), 1)
        self.assertEqual(bridge.taps[0]["x"], 500)
        self.assertEqual(bridge.taps[0]["y"], 1050)
        self.assertTrue(any("Found target" in line for line in result["logs"]))
        self.assertFalse(hasattr(builtins, "macro"))

    def test_frame_is_released_even_if_script_raises(self):
        bridge = FakeBridge()
        source = """
with macro.screen.capture() as frame:
    px = frame.pixel(10, 20)
    assert px.hex == "#0C2238"
    raise RuntimeError("boom")
"""
        result = json.loads(macrion.run_source(source, bridge, run_id="err-frame"))
        self.assertEqual(result["status"], "error")
        self.assertEqual(result["error_type"], "RuntimeError")
        self.assertEqual(bridge.released_frames, ["frame-1"])

    def test_stop_wakes_sleep_immediately_and_bypasses_except_exception(self):
        bridge = FakeBridge()
        started = threading.Event()
        source = """
started_flag = macro.setting("started")
try:
    macro.log("sleeping")
    macro.sleep(30.0)
    macro.touch.tap(10, 10)
except Exception:
    macro.touch.tap(20, 20)
"""
        holder = {}

        def runner():
            started.set()
            holder["result"] = json.loads(macrion.run_source(source, bridge, run_id="stop-sleep"))

        thread = threading.Thread(target=runner)
        thread.start()
        self.assertTrue(started.wait(1.0))
        deadline = time.monotonic() + 1.0
        while not macrion.stop_run("stop-sleep", "user_stop"):
            if time.monotonic() > deadline:
                self.fail("Run did not register in time")
            time.sleep(0.005)
        thread.join(timeout=1.5)
        self.assertFalse(thread.is_alive())
        self.assertEqual(holder["result"]["status"], "stopped")
        self.assertEqual(holder["result"]["reason"], "user_stop")
        self.assertEqual(bridge.taps, [])

    def test_stop_interrupts_pure_python_loop(self):
        bridge = FakeBridge()
        entered = threading.Event()
        source = """
i = 0
macro.log("looping")
while True:
    i += 1
"""
        logs = []
        holder = {}

        def on_log(msg):
            logs.append(msg)
            if msg == "looping":
                entered.set()

        def runner():
            holder["result"] = json.loads(macrion.run_source(source, bridge, run_id="stop-cpu", on_log=on_log))

        thread = threading.Thread(target=runner)
        thread.start()
        self.assertTrue(entered.wait(1.0))
        self.assertTrue(macrion.stop_run("stop-cpu", "user_stop", True))
        thread.join(timeout=1.5)
        self.assertFalse(thread.is_alive())
        self.assertEqual(holder["result"]["status"], "stopped")

    def test_project_imports_do_not_leak_between_projects(self):
        bridge = FakeBridge()
        with tempfile.TemporaryDirectory() as tmp1, tempfile.TemporaryDirectory() as tmp2:
            (Path(tmp1) / "helpers.py").write_text("VALUE = 'project_one'\n")
            (Path(tmp2) / "helpers.py").write_text("VALUE = 'project_two'\n")
            source = "import helpers\nmacro.log(helpers.VALUE)\n"

            res1 = json.loads(macrion.run_source(source, bridge, run_id="proj-1", project_dir=tmp1))
            res2 = json.loads(macrion.run_source(source, bridge, run_id="proj-2", project_dir=tmp2))

            self.assertEqual(res1["status"], "completed")
            self.assertEqual(res2["status"], "completed")
            self.assertEqual(res1["logs"], ["project_one"])
            self.assertEqual(res2["logs"], ["project_two"])
            self.assertNotIn("helpers", sys.modules)

    def test_host_revocation_prevents_subsequent_actions(self):
        bridge = FakeBridge()
        bridge.find_handler = lambda _req: json.dumps({
            "ok": False,
            "status": "stopped",
            "message": "MediaProjection revoked",
        })
        source = """
try:
    m = macro.screen.find("btn")
    if m:
        m.tap()
except Exception:
    macro.touch.tap(1, 1)
macro.touch.tap(2, 2)
"""
        result = json.loads(macrion.run_source(source, bridge, run_id="revoke-1"))
        self.assertEqual(result["status"], "stopped")
        self.assertEqual(result["reason"], "MediaProjection revoked")
        self.assertEqual(bridge.taps, [])

    def test_capability_error_distinct_from_not_found(self):
        bridge = FakeBridge()
        bridge.find_handler = lambda _req: json.dumps({"ok": True, "data": {"found": False}})
        res_not_found = json.loads(macrion.run_source(
            "m = macro.screen.find('btn')\nassert m is None\n",
            bridge,
            run_id="not-found",
        ))
        self.assertEqual(res_not_found["status"], "completed")

        bridge.find_handler = lambda _req: json.dumps({
            "ok": False,
            "status": "error",
            "message": "Capture unavailable",
        })
        res_err = json.loads(macrion.run_source(
            """
caught = False
try:
    macro.screen.find("btn")
except macro.CapabilityError:
    caught = True
assert caught
""",
            bridge,
            run_id="cap-err",
        ))
        self.assertEqual(res_err["status"], "completed")

    def test_syntax_error_reports_line_and_clean_module_state(self):
        bridge = FakeBridge()
        source = "x = 1\nif True print('broken')\n"
        result = json.loads(macrion.run_source(source, bridge, run_id="syntax-err", script_name="bad.py"))
        self.assertEqual(result["status"], "error")
        self.assertEqual(result["error_type"], "SyntaxError")
        self.assertEqual(result["error_line"], 2)
        self.assertNotIn("macrion_user_syntax-err", sys.modules)

    def test_data_dir_and_execution_groups(self):
        bridge = FakeBridge()
        with tempfile.TemporaryDirectory() as tmp:
            data_dir = Path(tmp) / "data"
            log_dir = Path(tmp) / "logs"
            source = """
(macro.data_dir / "state.txt").write_text("ok")
seen = []
def worker():
    with macro.execution_group("g1", entry_check=lambda: True) as group:
        if group.allowed:
            seen.append("ran")
            macro.touch.tap(100, 200)

h = macro.start_routine("w", worker)
assert h.join(timeout=1.0)
assert seen == ["ran"]
"""
            result = json.loads(macrion.run_source(
                source,
                bridge,
                run_id="group-1",
                data_dir=str(data_dir),
                log_dir=str(log_dir),
            ))
            self.assertEqual(result["status"], "completed")
            self.assertEqual((data_dir / "state.txt").read_text(), "ok")
            self.assertEqual(len(bridge.taps), 1)


if __name__ == "__main__":
    unittest.main()
