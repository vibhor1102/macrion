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
from macrion.examples import (  # noqa: E402
    CAPTURE_MATCH_TAP_EXAMPLE,
    MACRION_SETTINGS_SELF_CHECK,
    MIXED_FRAME_PARITY_EXAMPLE,
    MULTI_CHECK_REGION_EXAMPLE,
)


class FakeBridge:
    def __init__(self):
        self.calls = []
        self.released_frames = []
        self.taps = []
        self.swipes = []
        self.global_actions = []
        self.set_texts = []
        self.saved_frames = []
        self.launched_apps = []
        self.find_handler = None
        self.color_handler = None
        self.text_handler = None
        self.number_handler = None
        self.capture_handler = None
        self.tap_handler = None
        self.set_text_handler = None
        self.save_frame_handler = None
        self.launch_app_handler = None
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
                "template": req.get("template", ""),
                "score": 0.94,
                "left": 400,
                "top": 1000,
                "right": 600,
                "bottom": 1100,
                "clickX": 500,
                "clickY": 1050,
            },
        })

    def findImagesJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("find_images", req))
        results = []
        stop_on_first = bool(req.get("stopOnFirst", False))
        for idx, sub_req in enumerate(req.get("requests", [])):
            sub_payload = dict(sub_req)
            if "frameId" in req:
                sub_payload["frameId"] = req["frameId"]
            env = json.loads(self.find_handler(sub_payload) if self.find_handler is not None else self.findImageJson(json.dumps(sub_payload)))
            if not env.get("ok"):
                return json.dumps(env)
            data = dict(env["data"])
            data["index"] = idx
            data.setdefault("template", sub_req.get("template", ""))
            results.append(data)
            if stop_on_first and data.get("found") is True:
                break
        return json.dumps({"ok": True, "data": {"results": results}})

    def readPixelJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("read_pixel", req))
        return json.dumps({"ok": True, "data": {"r": 12, "g": 34, "b": 56}})

    def findColorJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("find_color", req))
        if self.color_handler is not None:
            return self.color_handler(req)
        r = req["region"]
        return json.dumps({
            "ok": True,
            "data": {
                "found": True,
                "score": 0.98,
                "left": r["left"],
                "top": r["top"],
                "right": r["right"],
                "bottom": r["bottom"],
                "clickX": (r["left"] + r["right"]) // 2,
                "clickY": (r["top"] + r["bottom"]) // 2,
            },
        })

    def findTextJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("find_text", req))
        if self.text_handler is not None:
            return self.text_handler(req)
        r = req["region"]
        cx, cy = (r["left"] + r["right"]) // 2, (r["top"] + r["bottom"]) // 2
        return json.dumps({
            "ok": True,
            "data": {
                "found": True,
                "score": 0.96,
                "text": "HEAL",
                "left": r["left"],
                "top": r["top"],
                "right": r["right"],
                "bottom": r["bottom"],
                "clickX": cx,
                "clickY": cy,
                "candidates": [{
                    "text": "HEAL",
                    "confidence": 0.96,
                    "score": 1.0,
                    "left": r["left"],
                    "top": r["top"],
                    "right": r["right"],
                    "bottom": r["bottom"],
                    "clickX": cx,
                    "clickY": cy,
                }],
            },
        })

    def findNumberJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("find_number", req))
        if self.number_handler is not None:
            return self.number_handler(req)
        r = req["region"]
        return json.dumps({
            "ok": True,
            "data": {
                "found": True,
                "value": 35.0,
                "text": "35",
                "confidence": 0.95,
                "left": r["left"],
                "top": r["top"],
                "right": r["right"],
                "bottom": r["bottom"],
                "clickX": (r["left"] + r["right"]) // 2,
                "clickY": (r["top"] + r["bottom"]) // 2,
                "candidates": [{
                    "text": "35",
                    "confidence": 0.95,
                    "score": 0.95,
                    "left": r["left"],
                    "top": r["top"],
                    "right": r["right"],
                    "bottom": r["bottom"],
                }],
            },
        })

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

    def setTextJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("set_text", req))
        if self.set_text_handler is not None:
            return self.set_text_handler(req)
        self.set_texts.append(req)
        return json.dumps({"ok": True, "data": {"completed": True}})

    def saveFrameJson(self, request_json):
        req = json.loads(request_json)
        self.calls.append(("save_frame", req))
        if self.save_frame_handler is not None:
            return self.save_frame_handler(req)
        self.saved_frames.append(req)
        rel = req.get("path") or f"frame-{len(self.saved_frames)}.{'jpg' if req.get('format') == 'jpeg' else 'png'}"
        return json.dumps({
            "ok": True,
            "data": {
                "path": f"/data/user/0/io.github.vibhor1102.macrion/{req['location']}/frames/{rel}",
                "relativePath": f"frames/{rel}",
                "bytes": 1024,
                "width": 1080,
                "height": 2400,
            },
        })

    def launchAppJson(self, package_name):
        self.calls.append(("launch_app", package_name))
        if self.launch_app_handler is not None:
            return self.launch_app_handler(package_name)
        self.launched_apps.append(package_name)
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

    def test_macrion_settings_self_check_saves_timeout_frame_and_resumes_ocr(self):
        bridge = FakeBridge()

        def find_header(req):
            on_settings = bool(bridge.taps) and not bridge.global_actions
            visible_header = "Settings" if on_settings else "Advanced scripts"
            if req["text"] != visible_header:
                return json.dumps({"ok": True, "data": {"found": False}})
            return json.dumps({
                "ok": True,
                "data": {
                    "found": True, "text": visible_header, "score": 1.0,
                    "left": 35, "top": 75, "right": 250, "bottom": 120,
                },
            })

        bridge.text_handler = find_header
        result = json.loads(macrion.run_source(MACRION_SETTINGS_SELF_CHECK, bridge, run_id="settings-self-check"))

        self.assertEqual(result["status"], "completed", msg=result)
        self.assertEqual(len(bridge.taps), 1)
        self.assertEqual(bridge.global_actions, ["back"])
        self.assertEqual(len(bridge.saved_frames), 1)
        self.assertEqual(bridge.saved_frames[0]["location"], "log")
        self.assertEqual(bridge.saved_frames[0]["path"], "verify_timeout.png")
        self.assertNotIn("frameId", bridge.saved_frames[0])
        self.assertNotIn("capture_frame", [name for name, _ in bridge.calls])
        back_index = bridge.calls.index(("global_action", "back"))
        self.assertEqual(
            [req["text"] for name, req in bridge.calls[back_index + 1:] if name == "find_text"],
            ["Advanced scripts", "Advanced scripts"],
        )
        self.assertEqual(result["logs"], [
            "Expected timeout. Screenshot saved in log/frames/verify_timeout.png",
            "Self-check completed: opened=Settings restored=Advanced scripts",
        ])

    def test_wait_text_resets_match_streak_and_returns_latest_match(self):
        bridge = FakeBridge()
        replies = iter([10, None, 30, 40, None])

        def find_text(_req):
            left = next(replies)
            match = {"found": False} if left is None else {
                "found": True, "text": "Ready", "score": 0.9,
                "left": left, "top": 10, "right": left + 10, "bottom": 20,
            }
            return json.dumps({"ok": True, "data": match})

        bridge.text_handler = find_text
        result = json.loads(macrion.run_source("""
from macrion import Bounds

region = Bounds(0, 0, 100, 100)
match = macro.screen.wait_text(
    "Ready", region=region, similarity=0.8, offset=(1, 2),
    interval=0.01, consecutive=2,
)
assert match is not None and match.text == "Ready" and match.bounds.left == 40
assert macro.screen.wait_text("Missing", region=region, timeout=0) is None
""", bridge, run_id="wait-text-streak"))

        self.assertEqual(result["status"], "completed", msg=result)
        requests = [req for name, req in bridge.calls if name == "find_text"]
        self.assertEqual([req["text"] for req in requests], ["Ready"] * 4 + ["Missing"])
        self.assertEqual(requests[0]["similarity"], 0.8)
        self.assertEqual((requests[0]["offsetX"], requests[0]["offsetY"]), (1, 2))
        self.assertNotIn("frameId", requests[0])

    def test_wait_text_propagates_host_stop_without_follow_up_action(self):
        bridge = FakeBridge()
        replies = iter([
            {"ok": True, "data": {"found": False}},
            {"ok": False, "status": "stopped", "message": "projection_revoked"},
        ])
        bridge.text_handler = lambda _req: json.dumps(next(replies))

        result = json.loads(macrion.run_source("""
from macrion import Bounds

macro.screen.wait_text("Ready", region=Bounds(0, 0, 100, 100), interval=0.01)
macro.tap(10, 10)
""", bridge, run_id="wait-text-stop"))

        self.assertEqual(result["status"], "stopped", msg=result)
        self.assertEqual(result["reason"], "projection_revoked")
        self.assertEqual(bridge.taps, [])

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
            self.assertFalse(macrion.program.has_active_workers())

    def test_stop_bounds_execution_group_exit_when_child_ignores_interrupts_and_tracks_live_workers(self):
        bridge = FakeBridge()
        child_entered = threading.Event()
        child_release = threading.Event()
        child_done = threading.Event()

        def on_log(msg):
            if msg == "child_entered":
                child_entered.set()

        source = """
import threading, time
_release = macro.setting("release_ref")
def stubborn_child():
    macro.log("child_entered")
    while not macro.setting("done_flag"):
        try:
            time.sleep(0.05)
        except BaseException:
            if macro.setting("allow_exit_check")():
                break

with macro.execution_group("g_stubborn"):
    macro.start_routine("child", stubborn_child)
    macro.sleep(10.0)
"""
        # Pass coordination cleanly through module globals using a tiny helper script importing a test module.
        import types
        sync_mod = types.ModuleType("_qa_sync_test")
        sync_mod.entered = child_entered
        sync_mod.release = child_release
        sync_mod.done = child_done
        sys.modules["_qa_sync_test"] = sync_mod
        try:
            bounded_source = """
import _qa_sync_test
def stubborn_child():
    while not _qa_sync_test.release.is_set():
        try:
            _qa_sync_test.entered.set()
            _qa_sync_test.release.wait(2.0)
        except BaseException:
            pass
    _qa_sync_test.done.set()

with macro.execution_group("g_stubborn"):
    macro.start_routine("child", stubborn_child)
    macro.sleep(10.0)
"""
            holder = {}
            runner_thread = threading.Thread(
                target=lambda: holder.__setitem__(
                    "result",
                    json.loads(macrion.run_source(bounded_source, bridge, run_id="group-stubborn", on_log=on_log)),
                )
            )
            runner_thread.start()
            self.assertTrue(child_entered.wait(1.0))
            deadline = time.monotonic() + 1.0
            while not macrion.stop_run("group-stubborn", "user_stop"):
                if time.monotonic() > deadline:
                    self.fail("Run did not register in time")
                time.sleep(0.005)
            # ExecutionGroup.__exit__ must unstick and return quickly even while child catches BaseException.
            runner_thread.join(timeout=1.5)
            self.assertFalse(runner_thread.is_alive())
            self.assertEqual(holder["result"]["status"], "stopped")
            self.assertTrue(macrion.program.has_active_workers())
        finally:
            child_release.set()
            child_done.wait(1.0)
            deadline = time.monotonic() + 1.0
            while macrion.program.has_active_workers() and time.monotonic() < deadline:
                time.sleep(0.005)
            sys.modules.pop("_qa_sync_test", None)
        self.assertFalse(macrion.program.has_active_workers())

    def test_repeated_stop_reinterrupts_script_after_swallowed_first_interrupt(self):
        bridge = FakeBridge()
        import types
        sync_mod = types.ModuleType("_qa_reint_test")
        sync_mod.entered_second_wait = threading.Event()
        sync_mod.swallowed_first = threading.Event()
        sys.modules["_qa_reint_test"] = sync_mod
        try:
            source = """
import _qa_reint_test, time
try:
    macro.log("armed")
    while True:
        time.sleep(0.05)
except BaseException:
    _qa_reint_test.swallowed_first.set()
_qa_reint_test.entered_second_wait.set()
while True:
    time.sleep(0.05)
"""
            armed = threading.Event()
            holder = {}

            def on_log(line):
                if line == "armed":
                    armed.set()

            t = threading.Thread(
                target=lambda: holder.__setitem__(
                    "result",
                    json.loads(macrion.run_source(source, bridge, run_id="reint-1", on_log=on_log)),
                )
            )
            t.start()
            self.assertTrue(armed.wait(1.0))
            macrion.stop_run("reint-1", "user_stop", True)
            self.assertTrue(sync_mod.entered_second_wait.wait(1.0))
            self.assertTrue(sync_mod.swallowed_first.is_set())
            # Repeated interrupt call cleanly breaks the second wait.
            deadline = time.monotonic() + 1.5
            while t.is_alive() and time.monotonic() < deadline:
                macrion.stop_run("reint-1", "user_stop", True)
                t.join(timeout=0.05)
            self.assertFalse(t.is_alive())
            self.assertEqual(holder["result"]["status"], "stopped")
        finally:
            sys.modules.pop("_qa_reint_test", None)

    def test_delayed_stop_for_old_run_never_interrupts_subsequent_run(self):
        bridge = FakeBridge()
        import types
        sync_mod = types.ModuleType("_qa_isolation_test")
        sync_mod.entered = threading.Event()
        sync_mod.allow_exit = threading.Event()
        sys.modules["_qa_isolation_test"] = sync_mod
        try:
            # First run exits while leaving no lingering run-2 interference.
            res1 = json.loads(macrion.run_source("macro.log('run1')\n", bridge, run_id="old-run-1"))
            self.assertEqual(res1["status"], "completed")

            holder = {}
            source2 = """
import _qa_isolation_test
_qa_isolation_test.entered.set()
_qa_isolation_test.allow_exit.wait(2.0)
macro.sleep(0.02)
macro.log('run2_ok')
"""
            t2 = threading.Thread(
                target=lambda: holder.__setitem__(
                    "result",
                    json.loads(macrion.run_source(source2, bridge, run_id="new-run-2")),
                )
            )
            t2.start()
            self.assertTrue(sync_mod.entered.wait(1.0))
            # Delayed stop for old-run-1 must never affect new-run-2.
            self.assertFalse(macrion.stop_run("old-run-1", "user_stop", True))
            sync_mod.allow_exit.set()
            t2.join(timeout=1.5)
            self.assertFalse(t2.is_alive())
            self.assertEqual(holder["result"]["status"], "completed")
            self.assertEqual(holder["result"]["logs"], ["run2_ok"])
        finally:
            sys.modules.pop("_qa_isolation_test", None)

    def test_multifile_project_namespace_package_and_successive_runs(self):
        bridge = FakeBridge()
        with tempfile.TemporaryDirectory() as tmp1, tempfile.TemporaryDirectory() as tmp2:
            p1 = Path(tmp1) / "proj1"
            p1_pkg = p1 / "ns_pkg"
            p1_pkg.mkdir(parents=True)
            (p1 / "helpers.py").write_text("LABEL = 'one'\n")
            (p1_pkg / "mod.py").write_text("VAL = 10\n")
            data1 = Path(tmp1) / "data1"
            log1 = Path(tmp1) / "logs1"

            src1 = """
import helpers
from ns_pkg import mod
count_path = macro.data_dir / "counter.txt"
n = int(count_path.read_text()) + 1 if count_path.exists() else 1
count_path.write_text(str(n))
(macro.log_dir / "run.log").write_text(f"{helpers.LABEL}:{mod.VAL}:{n}")
macro.log(f"{helpers.LABEL}:{mod.VAL}:{n}")
"""
            res1a = json.loads(macrion.run_source(
                src1, bridge, run_id="p1-a", project_dir=str(p1), data_dir=str(data1), log_dir=str(log1),
            ))
            self.assertEqual(res1a["status"], "completed")
            self.assertEqual(res1a["logs"], ["one:10:1"])
            self.assertNotIn("helpers", sys.modules)
            self.assertNotIn("ns_pkg", sys.modules)
            self.assertNotIn("ns_pkg.mod", sys.modules)
            self.assertNotIn(str(p1.resolve()), sys.path)

            # Second successive run on the same project picks up updated helper & persisted data_dir.
            (p1 / "helpers.py").write_text("LABEL = 'one-updated'\n")
            res1b = json.loads(macrion.run_source(
                src1, bridge, run_id="p1-b", project_dir=str(p1), data_dir=str(data1), log_dir=str(log1),
            ))
            self.assertEqual(res1b["status"], "completed")
            self.assertEqual(res1b["logs"], ["one-updated:10:2"])
            self.assertEqual((log1 / "run.log").read_text(), "one-updated:10:2")

            # Distinct second project with the same module & namespace package names resolves cleanly.
            p2 = Path(tmp2) / "proj2"
            (p2 / "ns_pkg").mkdir(parents=True)
            (p2 / "helpers.py").write_text("LABEL = 'two'\n")
            (p2 / "ns_pkg" / "mod.py").write_text("VAL = 99\n")
            res2 = json.loads(macrion.run_source(
                "import helpers\nfrom ns_pkg import mod\nmacro.log(f'{helpers.LABEL}:{mod.VAL}')\n",
                bridge,
                run_id="p2-a",
                project_dir=str(p2),
            ))
            self.assertEqual(res2["status"], "completed")
            self.assertEqual(res2["logs"], ["two:99"])
            self.assertNotIn("ns_pkg", sys.modules)

    def test_shared_namespace_package_across_sys_path_does_not_leak_between_projects(self):
        bridge = FakeBridge()
        with tempfile.TemporaryDirectory() as shared_base, \
                tempfile.TemporaryDirectory() as tmp1, \
                tempfile.TemporaryDirectory() as tmp2:
            shared_root = Path(shared_base)
            (shared_root / "shared_ns").mkdir(parents=True)
            sys.path.append(str(shared_root))
            try:
                p1 = Path(tmp1) / "proj1"
                (p1 / "shared_ns").mkdir(parents=True)
                (p1 / "shared_ns" / "helper.py").write_text("VALUE = 'from_p1'\n")

                p2 = Path(tmp2) / "proj2"
                (p2 / "shared_ns").mkdir(parents=True)
                (p2 / "shared_ns" / "helper.py").write_text("VALUE = 'from_p2'\n")

                res1 = json.loads(macrion.run_source(
                    "from shared_ns import helper\nmacro.log(helper.VALUE)\n",
                    bridge,
                    run_id="ns-shared-1",
                    project_dir=str(p1),
                ))
                self.assertEqual(res1["status"], "completed")
                self.assertEqual(res1["logs"], ["from_p1"])
                self.assertNotIn("shared_ns", sys.modules)
                self.assertNotIn("shared_ns.helper", sys.modules)

                res2 = json.loads(macrion.run_source(
                    "from shared_ns import helper\nmacro.log(helper.VALUE)\n",
                    bridge,
                    run_id="ns-shared-2",
                    project_dir=str(p2),
                ))
                self.assertEqual(res2["status"], "completed")
                self.assertEqual(res2["logs"], ["from_p2"])
                self.assertNotIn("shared_ns", sys.modules)
                self.assertNotIn("shared_ns.helper", sys.modules)
            finally:
                try:
                    sys.path.remove(str(shared_root))
                except ValueError:
                    pass
                sys.modules.pop("shared_ns.helper", None)
                sys.modules.pop("shared_ns", None)

    def test_multi_check_region_example_and_batch_query_semantics(self):
        bridge = FakeBridge()

        def handler(req):
            tpl = req.get("template")
            if tpl in ("claim_btn",):
                return json.dumps({
                    "ok": True,
                    "data": {
                        "found": True,
                        "template": tpl,
                        "score": 0.91,
                        "left": 200,
                        "top": 1800,
                        "right": 400,
                        "bottom": 1950,
                        "clickX": 300,
                        "clickY": 1875,
                    },
                })
            return json.dumps({"ok": True, "data": {"found": False, "template": tpl}})

        bridge.find_handler = handler
        res = json.loads(macrion.run_source(MULTI_CHECK_REGION_EXAMPLE, bridge, run_id="multi-example-1"))
        self.assertEqual(res["status"], "completed")
        self.assertEqual(bridge.released_frames, ["frame-1"])
        self.assertEqual(sum(1 for name, _ in bridge.calls if name == "capture_frame"), 1)
        batch_calls = [payload for name, payload in bridge.calls if name == "find_images"]
        self.assertEqual(len(batch_calls), 2)
        self.assertTrue(all(c.get("frameId") == "frame-1" for c in batch_calls))
        # First batch is AND check (`find_all`), second batch is OR check (`find_any`) on same region.
        self.assertFalse(batch_calls[0]["stopOnFirst"])
        self.assertTrue(batch_calls[1]["stopOnFirst"])
        expected_region = {"left": 60, "top": 1700, "right": 1020, "bottom": 2260}
        self.assertEqual(batch_calls[0]["requests"][0]["region"], expected_region)
        self.assertEqual(batch_calls[1]["requests"][0]["region"], expected_region)
        self.assertEqual(len(bridge.taps), 1)
        self.assertEqual((bridge.taps[0]["x"], bridge.taps[0]["y"]), (300, 1875))
        self.assertEqual(res["logs"], ["Handled fallback claim_btn"])

    def test_batch_query_edge_cases_and_wait_any(self):
        bridge = FakeBridge()
        attempt = {"n": 0}

        def handler(req):
            attempt["n"] += 1
            tpl = req.get("template")
            region = req.get("region")
            # Duplicate template distinction via index & region.
            if tpl == "dup_btn" and region and region["left"] == 500:
                return json.dumps({
                    "ok": True,
                    "data": {"found": True, "score": 0.96, "left": 510, "top": 100, "right": 610, "bottom": 160, "clickX": 560, "clickY": 130},
                })
            if tpl == "late_btn" and attempt["n"] >= 3:
                return json.dumps({
                    "ok": True,
                    "data": {"found": True, "score": 0.89, "left": 50, "top": 50, "right": 150, "bottom": 120, "clickX": 100, "clickY": 85},
                })
            return json.dumps({"ok": True, "data": {"found": False}})

        bridge.find_handler = handler
        source = """
import macrion
# Single string targets must be rejected rather than iterated character by character.
try:
    macro.screen.find_any("ok")
    raise AssertionError("expected ValueError")
except ValueError:
    pass

r1 = macrion.Bounds(0, 0, 400, 400)
r2 = macrion.Bounds(500, 0, 900, 400)
with macro.screen.capture() as frame:
    h1, h2 = frame.find_all([
        macrion.Template("dup_btn", region=r1),
        macrion.Template("dup_btn", region=r2),
    ])
    assert h1 is None
    assert h2 is not None and h2.template == "dup_btn"
    assert h2.click_point == macrion.Point(560, 130)

try:
    frame.find_any(["dup_btn"])
    raise AssertionError("expected closed Frame error")
except RuntimeError:
    pass

waited = macro.screen.wait_any(["never_btn", "late_btn"], timeout=1.0, interval=0.01)
assert waited is not None and waited.template == "late_btn"
waited.tap()
"""
        res = json.loads(macrion.run_source(source, bridge, run_id="batch-edge-1"))
        self.assertEqual(res["status"], "completed", msg=res)
        self.assertEqual(len(bridge.taps), 1)
        self.assertEqual((bridge.taps[0]["x"], bridge.taps[0]["y"]), (100, 85))
        self.assertEqual(bridge.released_frames, ["frame-1"])

        # Host stop/revocation inside wait_any stops cleanly without tapping.
        bridge.taps.clear()
        bridge.find_handler = lambda _req: json.dumps({"ok": False, "status": "stopped", "message": "MediaProjection revoked"})
        revoked = json.loads(macrion.run_source(
            "m = macro.screen.wait_any(['a', 'b'], timeout=1.0)\nif m:\n    m.tap()\n",
            bridge,
            run_id="batch-revoke",
        ))
        self.assertEqual(revoked["status"], "stopped")
        self.assertEqual(revoked["reason"], "MediaProjection revoked")
        self.assertEqual(bridge.taps, [])

    def test_mixed_frame_parity_example_and_color_ocr_validation(self):
        bridge = FakeBridge()
        res = json.loads(macrion.run_source(MIXED_FRAME_PARITY_EXAMPLE, bridge, run_id="mixed-parity-1"))
        self.assertEqual(res["status"], "completed", msg=res)
        self.assertEqual(sum(1 for name, _ in bridge.calls if name == "capture_frame"), 1)
        self.assertEqual(bridge.released_frames, ["frame-1"])
        self.assertEqual(res["logs"], ["HP=35 (35); tapping HEAL"])
        self.assertEqual(len(bridge.taps), 1)
        self.assertEqual((bridge.taps[0]["x"], bridge.taps[0]["y"]), (800, 1850))
        color_req = next(payload for name, payload in bridge.calls if name == "find_color")
        self.assertEqual(color_req["color"], 0x2EAF50)
        self.assertEqual(color_req["frameId"], "frame-1")

        # Validate color formats, read_text, candidate tap, number formats, and closed-frame checks.
        bridge2 = FakeBridge()
        source = """
import macrion
roi = macrion.Bounds(100, 200, 400, 300)

# Color accepts PixelColor, hex, and (r, g, b); rejects malformed values.
assert macro.screen.find_color(macrion.PixelColor(46, 175, 80), region=roi, tolerance=0) is not None
assert macro.screen.find_color((1, 2, 3), region=roi) is not None
for bad_color in ("#GGG000", (256, 0, 0), True, 123):
    try:
        macro.screen.find_color(bad_color, region=roi)
        raise AssertionError(f"Expected ValueError for {bad_color!r}")
    except ValueError:
        pass

for bad_fmt in ("scientific", ""):
    try:
        macro.screen.find_number(region=roi, format=bad_fmt)
        raise AssertionError("Expected ValueError for format")
    except ValueError:
        pass

with macro.screen.capture() as frame:
    read_res = frame.read_text(region=roi, alphabet="latin")
    assert read_res.found and read_res.text == "HEAL"
    assert len(read_res.candidates) == 1
    assert read_res.candidates[0].bounds == roi
    macro.touch.tap(read_res.candidates[0])
    num_hit = frame.find_number(region=roi, format="comma")
    assert num_hit is not None and num_hit.value == 35.0

try:
    frame.find_color("#00FF00", region=roi)
    raise AssertionError("Expected closed Frame error")
except RuntimeError:
    pass
"""
        res2 = json.loads(macrion.run_source(source, bridge2, run_id="parity-val-1"))
        self.assertEqual(res2["status"], "completed", msg=res2)
        self.assertEqual(len(bridge2.taps), 1)
        self.assertEqual(bridge2.released_frames, ["frame-1"])

        # Stopped host signal rejects subsequent OCR/color action cleanly with no late taps.
        bridge2.taps.clear()
        bridge2.text_handler = lambda _req: json.dumps({"ok": False, "status": "stopped", "message": "user_stop"})
        stopped = json.loads(macrion.run_source(
            "import macrion\nm = macro.screen.find_text('GO', region=macrion.Bounds(0,0,100,100))\nif m:\n    m.tap()\n",
            bridge2,
            run_id="parity-stop",
        ))
        self.assertEqual(stopped["status"], "stopped")
        self.assertEqual(bridge2.taps, [])

    def test_set_text_unicode_empty_submit_validation_and_stop_safety(self):
        bridge = FakeBridge()
        source = """
assert macro.touch.set_text("Café 日本語 🎉") is True
assert macro.touch.set_text("", submit=True) is True
for bad_text, bad_submit in ((123, False), ("x" * 10001, False), ("secret", "yes")):
    try:
        macro.touch.set_text(bad_text, submit=bad_submit)
        raise AssertionError("Expected ValueError for invalid set_text args")
    except ValueError as err:
        assert "secret" not in str(err)
"""
        res = json.loads(macrion.run_source(source, bridge, run_id="set-text-1"))
        self.assertEqual(res["status"], "completed", msg=res)
        self.assertEqual(
            bridge.set_texts,
            [
                {"text": "Café 日本語 🎉", "submit": False},
                {"text": "", "submit": True},
            ],
        )

        # Unfocused / unsupported IME submit returns False cleanly without throwing.
        bridge_unfocused = FakeBridge()
        bridge_unfocused.set_text_handler = lambda _req: json.dumps({"ok": True, "data": {"completed": False}})
        res_unfocused = json.loads(
            macrion.run_source(
                "assert macro.touch.set_text('alpha', submit=True) is False",
                bridge_unfocused,
                run_id="set-text-false",
            )
        )
        self.assertEqual(res_unfocused["status"], "completed", msg=res_unfocused)

        # Stopped session raises MacroStopped without executing post-stop actions.
        bridge_stopped = FakeBridge()
        bridge_stopped.set_text_handler = lambda _req: json.dumps({"ok": False, "status": "stopped", "message": "user_stop"})
        res_stopped = json.loads(
            macrion.run_source(
                "macro.touch.set_text('never')\nmacro.touch.tap(10, 10)",
                bridge_stopped,
                run_id="set-text-stop",
            )
        )
        self.assertEqual(res_stopped["status"], "stopped")
        self.assertEqual(bridge_stopped.taps, [])

    def test_save_frame_retained_and_capture_validation_and_stop(self):
        bridge = FakeBridge()
        source = """
from pathlib import Path
with macro.screen.capture() as frame:
    saved_retained = frame.save("debug/step_1.png", location="log", format="png")
    assert isinstance(saved_retained, Path)
    assert str(saved_retained).endswith("/log/frames/debug/step_1.png")

saved_live = macro.screen.save_frame(location="data", format="jpeg", quality=75)
assert str(saved_live).endswith("/data/frames/frame-2.jpg")

for bad_kwargs in (
    {"location": "external"},
    {"format": "bmp"},
    {"quality": 0},
    {"quality": True},
    {"path": ""},
    {"path": 123},
):
    try:
        macro.screen.save_frame(**bad_kwargs)
        raise AssertionError(f"Expected ValueError for {bad_kwargs!r}")
    except ValueError:
        pass
"""
        res = json.loads(macrion.run_source(source, bridge, run_id="save-frame-1"))
        self.assertEqual(res["status"], "completed", msg=res)
        # Retained frame.save reuses frame-1 without an extra capture; screen.save_frame has no frameId.
        self.assertEqual(
            bridge.saved_frames,
            [
                {"location": "log", "format": "png", "quality": 85, "path": "debug/step_1.png", "frameId": "frame-1"},
                {"location": "data", "format": "jpeg", "quality": 75},
            ],
        )
        self.assertEqual(bridge.released_frames, ["frame-1"])

        # Stopped host stops immediately before follow-up actions.
        bridge_stop = FakeBridge()
        bridge_stop.save_frame_handler = lambda _req: json.dumps({"ok": False, "status": "stopped", "message": "user_stop"})
        res_stop = json.loads(
            macrion.run_source(
                "macro.screen.save_frame()\nmacro.touch.tap(10, 10)",
                bridge_stop,
                run_id="save-frame-stop",
            )
        )
        self.assertEqual(res_stop["status"], "stopped")
        self.assertEqual(bridge_stop.taps, [])

    def test_launch_app_package_validation_and_stop_safety(self):
        bridge = FakeBridge()
        source = """
assert macro.touch.launch_app("com.example.target") is True
for bad_pkg in ("", "not_a_package", "com.example/Main", "http://example.com", 42):
    try:
        macro.touch.launch_app(bad_pkg)
        raise AssertionError(f"Expected ValueError for {bad_pkg!r}")
    except ValueError:
        pass
"""
        res = json.loads(macrion.run_source(source, bridge, run_id="launch-app-1"))
        self.assertEqual(res["status"], "completed", msg=res)
        self.assertEqual(bridge.launched_apps, ["com.example.target"])

        bridge_stop = FakeBridge()
        bridge_stop.launch_app_handler = lambda _pkg: json.dumps({"ok": False, "status": "stopped", "message": "user_stop"})
        res_stop = json.loads(
            macrion.run_source(
                "macro.touch.launch_app('com.example.target')\nmacro.touch.tap(10, 10)",
                bridge_stop,
                run_id="launch-app-stop",
            )
        )
        self.assertEqual(res_stop["status"], "stopped")
        self.assertEqual(bridge_stop.taps, [])

    def test_author_diagnostics_sanitize_paths_and_report_module_file_and_stop(self):
        bridge = FakeBridge()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            proj = root / "secret_host_root" / "project"
            (proj / "flows").mkdir(parents=True)
            (proj / "sub").mkdir(parents=True)
            data_dir = root / "secret_host_root" / "data"
            log_dir = root / "secret_host_root" / "logs"

            # 1. Syntax error in entry point reports relative file + line and no host wrapper noise.
            syntax_res = json.loads(
                macrion.run_source(
                    "x = 1\nif True print('broken')\n",
                    bridge,
                    run_id="diag-syntax-entry",
                    script_name="flows/main.py",
                    project_dir=str(proj),
                    data_dir=str(data_dir),
                    log_dir=str(log_dir),
                )
            )
            self.assertEqual(syntax_res["status"], "error")
            self.assertEqual(syntax_res["error_type"], "SyntaxError")
            self.assertEqual(syntax_res["error_file"], "flows/main.py")
            self.assertEqual(syntax_res["error_line"], 2)
            self.assertIn('File "flows/main.py", line 2', syntax_res["traceback"])
            self.assertNotIn("<macrion:", syntax_res["traceback"])
            self.assertNotIn("secret_host_root", syntax_res["traceback"])
            self.assertNotIn("runtime.py", syntax_res["traceback"])

            # 2. Syntax error in an imported submodule reports relative module path without host paths.
            (proj / "sub" / "broken.py").write_text("a = 1\ndef oops(:\n    pass\n", encoding="utf-8")
            mod_syntax_res = json.loads(
                macrion.run_source(
                    "import sub.broken\n",
                    bridge,
                    run_id="diag-syntax-sub",
                    script_name="flows/main.py",
                    project_dir=str(proj),
                    data_dir=str(data_dir),
                    log_dir=str(log_dir),
                )
            )
            self.assertEqual(mod_syntax_res["status"], "error")
            self.assertEqual(mod_syntax_res["error_type"], "SyntaxError")
            self.assertEqual(mod_syntax_res["error_file"], "sub/broken.py")
            self.assertEqual(mod_syntax_res["error_line"], 2)
            self.assertIn("sub/broken.py", mod_syntax_res["error_message"])
            self.assertNotIn("secret_host_root", mod_syntax_res["error_message"])
            self.assertNotIn("secret_host_root", mod_syntax_res["traceback"])
            self.assertIn('File "sub/broken.py", line 2', mod_syntax_res["traceback"])

            # 3. Runtime exception in another module surfaces relative path/line, redacts data_dir, and hides text payloads.
            (proj / "sub" / "worker.py").write_text(
                "def run_step(macro):\n"
                "    macro.touch.set_text('SENSITIVE_PIN_9876')\n"
                "    return (macro.data_dir / 'missing_state.txt').read_text()\n",
                encoding="utf-8",
            )
            mod_err_res = json.loads(
                macrion.run_source(
                    "from sub import worker\nworker.run_step(macro)\n",
                    bridge,
                    run_id="diag-runtime-sub",
                    script_name="flows/main.py",
                    project_dir=str(proj),
                    data_dir=str(data_dir),
                    log_dir=str(log_dir),
                )
            )
            self.assertEqual(mod_err_res["status"], "error")
            self.assertEqual(mod_err_res["error_type"], "FileNotFoundError")
            self.assertEqual(mod_err_res["error_file"], "sub/worker.py")
            self.assertEqual(mod_err_res["error_line"], 3)
            self.assertNotIn("secret_host_root", mod_err_res["error_message"])
            self.assertNotIn("secret_host_root", mod_err_res["traceback"])
            self.assertIn("<data_dir>/missing_state.txt", mod_err_res["error_message"])
            self.assertIn('File "flows/main.py", line 2', mod_err_res["traceback"])
            self.assertIn('File "sub/worker.py", line 3, in run_step', mod_err_res["traceback"])
            self.assertEqual(bridge.set_texts, [{"text": "SENSITIVE_PIN_9876", "submit": False}])
            self.assertNotIn("SENSITIVE_PIN_9876", json.dumps(mod_err_res))

            # 4. Cancellation while waiting stops cleanly without error metadata or traceback.
            started = threading.Event()
            holder = {}

            def run_waiting():
                holder["result"] = json.loads(
                    macrion.run_source(
                        "macro.log('waiting')\nmacro.sleep(10.0)\n",
                        bridge,
                        run_id="diag-stop-wait",
                        script_name="flows/main.py",
                        project_dir=str(proj),
                        data_dir=str(data_dir),
                        log_dir=str(log_dir),
                        on_log=lambda line: started.set() if line == "waiting" else None,
                    )
                )

            t = threading.Thread(target=run_waiting)
            t.start()
            self.assertTrue(started.wait(timeout=2.0))
            self.assertTrue(macrion.stop_run("diag-stop-wait", reason="user_stop", interrupt=True))
            t.join(timeout=2.0)
            stop_res = holder["result"]
            self.assertEqual(stop_res["status"], "stopped")
            self.assertEqual(stop_res["reason"], "user_stop")
            self.assertIsNone(stop_res["error_type"])
            self.assertIsNone(stop_res["error_message"])
            self.assertIsNone(stop_res["error_file"])
            self.assertIsNone(stop_res["error_line"])
            self.assertIsNone(stop_res["traceback"])


if __name__ == "__main__":
    unittest.main()
