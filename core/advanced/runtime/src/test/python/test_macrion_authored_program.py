# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Execute trusted authored samples against a simulated Android boundary."""

import json
from pathlib import Path
import sys
import textwrap
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
import macrion_authored_program
from macrion_authored_program import run_source
from macrion_source_analysis import analyze_source, apply_structure


FRESH_MATCH_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/fresh-match.py"
).read_text(encoding="utf-8")
RECOVERY_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/cancellation-recovery.py"
).read_text(encoding="utf-8")
WAIT_RESULT_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/wait-results.py"
).read_text(encoding="utf-8")
LIVE_SETTINGS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/live-settings.py"
).read_text(encoding="utf-8")
TARGET_DEFAULTS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/target-defaults.py"
).read_text(encoding="utf-8")
COMBINED_CONDITIONS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/combined-conditions.py"
).read_text(encoding="utf-8")
FUNCTION_REUSE_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/function-reuse.py"
).read_text(encoding="utf-8")
MOVING_TARGET_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/moving-target.py"
).read_text(encoding="utf-8")
GENERAL_GESTURES_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/general-gestures.py"
).read_text(encoding="utf-8")
MIXED_COLORS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/mixed-colors.py"
).read_text(encoding="utf-8")
MIXED_TEXT_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/mixed-text.py"
).read_text(encoding="utf-8")
PROGRESS_LOOPS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/progress-loops.py"
).read_text(encoding="utf-8")
COLLECTIONS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/collections.py"
).read_text(encoding="utf-8")
OPERATION_VALUES_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/operation-values.py"
).read_text(encoding="utf-8")
MUTABLE_STATE_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/mutable-state.py"
).read_text(encoding="utf-8")
FUNCTION_PARAMETERS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/function-parameters.py"
).read_text(encoding="utf-8")
METHOD_CALLS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/method-calls.py"
).read_text(encoding="utf-8")
CONDITION_HELPERS_SOURCE = (
    Path(__file__).resolve().parents[6]
    / "smartautoclicker/src/debug/assets/advanced-proofs/condition-helpers.py"
).read_text(encoding="utf-8")


class Output:
    def __init__(self):
        self.messages = []
        self.errors = []
        self.error_seen = threading.Event()

    def write(self, message):
        self.messages.append(message)

    def error(self, message):
        self.errors.append(message)
        self.error_seen.set()


class Bridge:
    def __init__(self, reply=None):
        self.reply = reply or (lambda operation, payload: {"match": None})
        self.requests = []
        self.pending = {}

    def submit(self, operation, payload):
        payload = json.loads(payload)
        request_id = len(self.requests) + 1
        self.requests.append((operation, payload))
        self.pending[request_id] = json.dumps({"status": "ok", "message": json.dumps(self.reply(operation, payload))})
        return request_id

    def poll(self, request_id, wait_ms):
        return self.pending[request_id]

    def cancel(self, request_id):
        raise AssertionError("No simulated host work remains pending")

    def forget(self, request_id):
        del self.pending[request_id]


class AuthoredProgramTests(unittest.TestCase):
    def test_exported_work_types_preserve_entry_values_and_owned_child_lifetime(self):
        result, output, bridge = self.run_program('''
            import threading
            from macrion import ExecutionGroup, WorkHandle

            assert "ExecutionGroup" in __import__("macrion").__all__
            assert "WorkHandle" in __import__("macrion").__all__
            assert ExecutionGroup[dict[str, int]].__origin__ is ExecutionGroup
            assert not issubclass(macro.GroupCancelled, Exception)
            ready = threading.Event()
            observed = {"value": 42}

            def child(*, name: str, function: int):
                assert name == "payload name" and function == 42
                while not ready.is_set():
                    macro.sleep(0.001)
                return "return values are deliberately not collected"

            def play():
                assert macro.check(lambda: observed) is observed
                assert macro.check(lambda: 0) == 0
                assert macro.wait_for(lambda: observed, timeout=0) is observed
                assert macro.wait_for(lambda: 0, timeout=0) is None
                with macro.execution_group("Act", entry_check=lambda: observed) as group:
                    assert isinstance(group, ExecutionGroup)
                    assert group.allowed and group.entry_result is observed
                    worker = macro.parallel("Owned", child, name="payload name", function=42)
                    assert isinstance(worker, WorkHandle) and worker.name == "Owned"
                    assert not worker.join(timeout=0)
                    ready.set()
                # The group cannot finish before its owned child drains.
                assert worker.done.is_set() and worker.join(timeout=0)
                assert worker.status == "completed" and worker.error is None
                assert not hasattr(worker, "result")
                with macro.execution_group("No condition") as group:
                    assert group.allowed and group.entry_result is None
                with macro.execution_group("False condition", "wait", lambda: 0) as group:
                    assert not group.allowed and group.entry_result == 0
                annotated: ExecutionGroup[dict[str, int]] = macro.execution_group(
                    "Annotated", entry_check=lambda: observed)
                assert isinstance(annotated, ExecutionGroup)
                macro.report("Typed work retains runtime behavior")

            routine = macro.start_routine("Main", play)
            assert isinstance(routine, WorkHandle)
            assert routine.join(timeout=2) and routine.done.is_set()
            assert routine.status == "completed" and routine.error is None
        ''')
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([], output.errors)
        self.assertEqual(["Typed work retains runtime behavior"], output.messages)
        self.assertEqual([], bridge.requests)

    def test_screen_frame_and_pixel_types_work_from_the_implicit_macro_and_sdk_imports(self):
        def reply(operation, payload):
            if operation == "capture_frame":
                return {"frame": payload["frame"], "width": 10, "height": 20}
            if operation == "frame_pixels":
                return {"colors": [0x123456]}
            self.assertEqual("release_frame", operation)
            return {"released": True}

        result, output, bridge = self.run_program('''
            from macrion import Screen, Frame, PixelColor
            def inspect():
                assert isinstance(macro.screen, Screen)
                with macro.screen.capture() as frame:
                    assert isinstance(frame, Frame)
                    color = frame.pixel(1, 2)
                    assert isinstance(color, PixelColor)
                    assert color.red == 18 and color.green == 52 and color.blue == 86
                    macro.report(str(color))
                assert frame.closed
            macro.start_routine("Inspect", inspect)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["#123456"], output.messages)
        self.assertEqual(["capture_frame", "frame_pixels", "release_frame"], [op for op, _ in bridge.requests])
        self.assertEqual({}, bridge.pending)

    def test_real_import_works_in_peers_and_sdk_module_is_restored_after_drain(self):
        previous = object()
        with patch.dict(sys.modules, {"macrion": previous}):
            result, output, _ = self.run_program("""
                from macrion import macro
                def worker():
                    from macrion import macro as imported
                    assert imported is macro
                    macro.report("Imported SDK")
                macro.start_routine("Main", worker)
            """)
            self.assertEqual("completed", result["status"])
            self.assertIn("Imported SDK", output.messages)
            self.assertIs(previous, sys.modules["macrion"])


    def test_number_facade_wait_and_execution_entry_preserve_zero_and_plain_numeric_values(self):
        observation = {"x": 20, "y": 30, "frameWidth": 100, "frameHeight": 200, "number": 0.0, "confidence": 90.0}
        def reply(operation, payload):
            self.assertEqual("detect_number", operation)
            return {"match": None if payload["target"] == "absent" else dict(observation)}
        result, output, bridge = self.run_program("""
            def observe():
                detected = macro.wait_for(lambda: macro.detect_number("balance"), timeout=0)
                assert detected and detected["number"] == 0.0
                assert macro.wait_for(lambda: macro.detect_number("absent"), timeout=0) is None
                with macro.execution_group("Number", entry_check=lambda: macro.detect_number("balance")) as turn:
                    assert turn.allowed and turn.entry_result["number"] == 0.0
                macro.report("Numeric zero retained")
            macro.start_routine("Observe", observe)
        """, Bridge(reply), {"id": "numbers", "revision": 1, "name": "Numbers", "targets": ["balance", "absent"], "settings": {}})
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Numeric zero retained"], output.messages)
        self.assertEqual(3, len(bridge.requests))

    def test_prepared_condition_helpers_composes_fresh_screen_recovery_progress_and_owned_cancellation(self):
        output = Output()
        events = []
        results = []
        failures = []
        runtimes = []
        children = []
        captures = []
        phase = "ready"
        ready_checks = 0
        frame = 0
        ready_specs = {
            "image": {"kind": "image", "target": "ready"},
            "red": {"kind": "color", "target": "red"},
            "start": {"kind": "text", "target": "start"},
            "finish": {"kind": "text", "target": "finish"},
        }
        done_specs = {
            "image": {"kind": "image", "target": "done"},
            "green": {"kind": "color", "target": "green"},
            "finish": {"kind": "text", "target": "finish"},
            "start": {"kind": "text", "target": "start"},
        }

        class ObservedRuntime(macrion_authored_program.Runtime):
            def __init__(self, on_event=None):
                def observe(event):
                    events.append(event)
                    if on_event is not None:
                        on_event(event)
                super().__init__(on_event=observe)
                runtimes.append(self)

            def parallel(self, name, function, /, *args, **kwargs):
                handle = super().parallel(name, function, *args, **kwargs)
                children.append(handle)
                return handle

        def observed(x, **metrics):
            return {"x": x, "y": 67, "frameWidth": 100, "frameHeight": 200,
                    "capture": frame, **metrics}

        def reply(operation, payload):
            nonlocal phase, ready_checks, frame
            if operation == "detect_screen":
                frame += 1
                self.assertEqual({"checks": ready_specs if phase == "ready" else done_specs}, payload)
                if phase == "ready":
                    ready_checks += 1
                    self.assertLessEqual(ready_checks, 3, "Ready is searched once, then freshly admitted twice")
                    matches = {
                        "image": observed(12, threshold=5),
                        "red": observed(20, threshold=5),
                        "start": observed((32, 42, 61)[ready_checks - 1], minSimilarity=90, similarity=99),
                        "finish": None,
                    }
                else:
                    matches = {
                        "image": observed(70, threshold=5),
                        "green": observed(20, threshold=5),
                        "finish": observed(80, minSimilarity=90, similarity=99),
                        "start": None,
                    }
                captures.append((frame, matches))
                return {"matches": matches}
            self.assertEqual("tap", operation, "All screen leaves should use their shared observation")
            self.assertEqual("ready", phase)
            self.assertEqual(3, ready_checks)
            self.assertEqual({"x": 61.0, "y": 67.0}, payload,
                             "Recovery must tap its fresh OCR entry result rather than the earlier Ready position")
            phase = "done"
            return {"completed": True}

        bridge = Bridge(reply)
        snapshot = {
            "id": "condition-helpers-proof", "revision": 1, "name": "Condition helpers proof",
            "targets": ["ready", "done", "red", "green", "start", "finish"], "settings": {},
        }

        def execute():
            try:
                results.append(run_source(CONDITION_HELPERS_SOURCE, json.dumps(snapshot), output, bridge))
            except BaseException as error:
                failures.append(error)

        thread = threading.Thread(target=execute, daemon=True)
        with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
            thread.start()
            try:
                thread.join(3)
                self.assertFalse(thread.is_alive(), f"The condition helpers proof did not finish: {output.errors}")
            finally:
                if thread.is_alive() and runtimes:
                    runtimes[0].stop_macro()
                thread.join(1)
                if runtimes:
                    for handle in runtimes[0]._routines + children:
                        handle.thread.join(1)
                        self.assertFalse(handle.thread.is_alive(), f"The test must drain {handle.name}")

        self.assertFalse(thread.is_alive(), "The test must drain every managed peer after failure too")
        self.assertEqual([], failures)
        self.assertEqual([], output.errors)
        self.assertEqual("stopped", results[0]["status"])
        self.assertEqual({"Independent watcher": "stopped", "Battle": "completed", "Recovery": "stopped"},
                         {item["name"]: item["status"] for item in results[0]["routines"]})
        self.assertEqual("done", phase)
        self.assertEqual(["detect_screen"] * 3 + ["tap", "detect_screen"],
                         [operation for operation, _ in bridge.requests])
        self.assertEqual(4, len(captures))
        for captured_frame, matches in captures:
            self.assertEqual({captured_frame}, {match["capture"] for match in matches.values() if match is not None})
        self.assertCountEqual([
            "Completed rounds: 1; waiting for Ready",
            "Cancellation handled; completed rounds retained: 1",
            "Owned attack loop drained before recovery",
            "Completed rounds: 2; recovered Ready -> Done",
            "Condition helpers proof passed: progress 1 -> 2; owned child drained; image + color + text; fresh recovery tap; stopping watcher",
        ], output.messages)
        self.assertEqual("Completed rounds: 1; waiting for Ready", output.messages[0])
        self.assertTrue(output.messages[-1].startswith("Condition helpers proof passed:"))
        child = next(event for event in events if event["type"] == "child_finished")
        self.assertEqual("Owned attack loop", child["name"])
        self.assertEqual("cancelled", child["status"])
        cancelled = next(event for event in events if event["type"] == "group_cancelled")
        self.assertEqual("Interrupted round", cancelled["group"])
        recovery = next(event for event in events if event["type"] == "group_started"
                        and event["group"] == "Screen recovery")
        battle = next(event for event in events if event["type"] == "routine_finished"
                      and event["name"] == "Battle")
        stopped = next(event for event in events if event["type"] == "macro_stopped")
        watcher = next(event for event in events if event["type"] == "routine_finished"
                       and event["name"] == "Independent watcher")
        self.assertLess(child["seq"], cancelled["seq"])
        self.assertLess(cancelled["seq"], recovery["seq"])
        self.assertLess(battle["seq"], stopped["seq"])
        self.assertEqual("stopped", watcher["status"])
        analysis = json.loads(analyze_source(CONDITION_HELPERS_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_prepared_method_calls_mutates_shared_list_and_chains_native_methods_with_chosen_settings(self):
        for chosen, expected_total in ((3, 9), (5, 13)):
            with self.subTest(reward_points=chosen):
                output = Output()
                results = []
                failures = []
                runtimes = []

                class ObservedRuntime(macrion_authored_program.Runtime):
                    def __init__(self, on_event=None):
                        super().__init__(on_event=on_event)
                        runtimes.append(self)

                def reply(operation, payload):
                    self.assertEqual("read_setting", operation,
                                     "This local method proof must not capture or inject screen input")
                    self.assertEqual({"key": "reward_points"}, payload)
                    return {"value": chosen}

                bridge = Bridge(reply)
                snapshot = {
                    "id": "method-calls-proof", "revision": 1, "name": "Method calls proof",
                    "targets": [], "settings": {"reward_points": 3},
                }

                def execute():
                    try:
                        results.append(run_source(METHOD_CALLS_SOURCE, json.dumps(snapshot), output, bridge))
                    except BaseException as error:
                        failures.append(error)

                thread = threading.Thread(target=execute, daemon=True)
                with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
                    thread.start()
                    try:
                        thread.join(3)
                        self.assertFalse(thread.is_alive(), f"The method calls proof did not finish: {output.errors}")
                    finally:
                        if thread.is_alive() and runtimes:
                            runtimes[0].stop_macro()
                        thread.join(1)

                self.assertFalse(thread.is_alive(), "The test must drain its managed peer even after failure")
                self.assertEqual([], failures)
                self.assertEqual([], output.errors)
                self.assertEqual("completed", results[0]["status"])
                self.assertEqual([{"name": "Native method calls", "status": "completed"}], results[0]["routines"])
                self.assertEqual([("read_setting", {"key": "reward_points"})], bridge.requests)
                self.assertEqual([
                    f"Chosen reward points: {chosen}",
                    f"Method calls proof passed: total {expected_total}; rewards [{chosen}, {chosen + 1}]; count 2; alias retained True; label ready",
                ], output.messages)

    def test_prepared_function_parameters_evaluates_defaults_once_and_preserves_explicit_overrides(self):
        for chosen, expected_default in ((3, 7), (5, 9)):
            with self.subTest(reward_points=chosen):
                output = Output()
                results = []
                failures = []
                runtimes = []

                class ObservedRuntime(macrion_authored_program.Runtime):
                    def __init__(self, on_event=None):
                        super().__init__(on_event=on_event)
                        runtimes.append(self)

                def reply(operation, payload):
                    self.assertEqual("read_setting", operation,
                                     "This local defaults proof must not capture or inject screen input")
                    self.assertEqual({"key": "reward_points"}, payload)
                    return {"value": chosen}

                bridge = Bridge(reply)
                snapshot = {
                    "id": "function-parameters-proof", "revision": 1, "name": "Function parameters proof",
                    "targets": [], "settings": {"reward_points": 3},
                }

                def execute():
                    try:
                        results.append(run_source(FUNCTION_PARAMETERS_SOURCE, json.dumps(snapshot), output, bridge))
                    except BaseException as error:
                        failures.append(error)

                thread = threading.Thread(target=execute, daemon=True)
                with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
                    thread.start()
                    try:
                        thread.join(3)
                        self.assertFalse(thread.is_alive(), f"The function parameters proof did not finish: {output.errors}")
                    finally:
                        if thread.is_alive() and runtimes:
                            runtimes[0].stop_macro()
                        thread.join(1)

                self.assertFalse(thread.is_alive(), "The test must drain its managed peer even after failure")
                self.assertEqual([], failures)
                self.assertEqual([], output.errors)
                self.assertEqual("completed", results[0]["status"])
                self.assertEqual([{"name": "Function defaults", "status": "completed"}], results[0]["routines"])
                self.assertEqual([("read_setting", {"key": "reward_points"})], bridge.requests)
                self.assertEqual([
                    f"Chosen reward points: {chosen}",
                    f"Function parameters proof passed: defaults {expected_default} / {expected_default}; explicit override 3; default evaluations 1",
                ], output.messages)

    def test_prepared_mutable_state_updates_nested_items_counter_and_list_alias_with_chosen_settings(self):
        for chosen, expected_total in ((3, 10), (5, 12)):
            with self.subTest(reward_points=chosen):
                output = Output()
                results = []
                failures = []
                runtimes = []

                class ObservedRuntime(macrion_authored_program.Runtime):
                    def __init__(self, on_event=None):
                        super().__init__(on_event=on_event)
                        runtimes.append(self)

                def reply(operation, payload):
                    self.assertEqual("read_setting", operation,
                                     "This local mutation proof must not capture or inject screen input")
                    self.assertEqual({"key": "reward_points"}, payload)
                    return {"value": chosen}

                bridge = Bridge(reply)
                snapshot = {
                    "id": "mutable-state-proof", "revision": 1, "name": "Mutable state proof",
                    "targets": [], "settings": {"reward_points": 3},
                }

                def execute():
                    try:
                        results.append(run_source(MUTABLE_STATE_SOURCE, json.dumps(snapshot), output, bridge))
                    except BaseException as error:
                        failures.append(error)

                thread = threading.Thread(target=execute, daemon=True)
                with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
                    thread.start()
                    try:
                        thread.join(3)
                        self.assertFalse(thread.is_alive(), f"The mutable state proof did not finish: {output.errors}")
                    finally:
                        if thread.is_alive() and runtimes:
                            runtimes[0].stop_macro()
                        thread.join(1)

                self.assertFalse(thread.is_alive(), "The test must drain its managed peer even after failure")
                self.assertEqual([], failures)
                self.assertEqual([], output.errors)
                self.assertEqual("completed", results[0]["status"])
                self.assertEqual([{"name": "Mutable rewards", "status": "completed"}], results[0]["routines"])
                self.assertEqual([("read_setting", {"key": "reward_points"})], bridge.requests)
                self.assertEqual([
                    f"Nested reward state: {{'rounds': [{{'points': 4}}, {{'points': {2 + chosen}}}], 'bonus': 1}}",
                    f"In-place list alias retained: True; values: [2, {chosen}]",
                    f"Mutable state proof passed: 2 rounds; total points: {expected_total}; shared list last: {chosen}",
                ], output.messages)

    def test_prepared_operation_values_uses_selected_bounds_and_fresh_arithmetic_gesture_arguments(self):
        phase = "ready"
        checks = {"ready": 0, "held": 0, "done": 0}
        selected = {
            "settle_seconds": 0.2, "search_seconds": 5.0,
            "hold_seconds": 1.0, "swipe_seconds": 0.6, "tap_offset": 8,
        }
        waits = []
        positive_sleeps = []
        runtimes = []
        results = []
        failures = []
        output = Output()

        class ObservedRuntime(macrion_authored_program.Runtime):
            def __init__(self, on_event=None):
                super().__init__(on_event=on_event)
                runtimes.append(self)

            def wait_for(self, predicate, timeout, poll_interval=0.02):
                waits.append(timeout)
                return super().wait_for(predicate, timeout, poll_interval)

            def sleep(self, seconds):
                if seconds > 0:
                    positive_sleeps.append(seconds)
                return super().sleep(seconds)

        def observed(x):
            return {"x": x, "y": 67, "frameWidth": 400, "frameHeight": 800}

        def reply(operation, payload):
            nonlocal phase
            if operation == "read_setting":
                self.assertEqual({"key": payload["key"]}, payload)
                return {"value": selected[payload["key"]]}
            if operation == "detect_image":
                target = payload["target"]
                self.assertEqual({"target": target}, payload)
                self.assertEqual(phase, target, "Next detection must follow the completed gesture")
                checks[target] += 1
                if target == "ready":
                    return {"match": observed(12 if checks[target] == 1 else 40)}
                if target == "held":
                    return {"match": observed(65 if checks[target] == 1 else 100)}
                return {"match": observed(200)}
            if operation == "tap":
                self.assertEqual("ready", phase)
                self.assertEqual(2, checks["ready"])
                self.assertEqual({"x": 48.0, "y": 67.0, "durationMs": 1000}, payload,
                                 "Offset arithmetic must use fresh admission x=40, not earlier x=12")
                phase = "held"
            else:
                self.assertEqual("swipe", operation)
                self.assertEqual("held", phase)
                self.assertEqual(2, checks["held"])
                self.assertEqual({
                    "startX": 100.0, "startY": 67.0,
                    "endX": 200.0, "endY": 67.0, "durationMs": 600,
                }, payload, "Computed swipe must use fresh x=100 plus one quarter of the current frame")
                phase = "done"
            return {"completed": True}

        bridge = Bridge(reply)
        snapshot = {
            "id": "operation-values-proof", "revision": 1, "name": "Operation values proof",
            "targets": ["ready", "held", "done"], "settings": selected,
        }

        def execute():
            try:
                results.append(run_source(OPERATION_VALUES_SOURCE, json.dumps(snapshot), output, bridge))
            except BaseException as error:
                failures.append(error)

        thread = threading.Thread(target=execute, daemon=True)
        with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
            thread.start()
            try:
                thread.join(3)
                self.assertFalse(thread.is_alive(), f"The operation values proof did not finish: {output.errors}")
            finally:
                if thread.is_alive() and runtimes:
                    runtimes[0].stop_macro()
                thread.join(1)

        self.assertFalse(thread.is_alive(), "The test must drain its managed peer even after failure")
        self.assertEqual([], failures)
        self.assertEqual([], output.errors)
        self.assertEqual("done", phase)
        self.assertEqual("completed", results[0]["status"])
        self.assertEqual([{"name": "Operation values roundtrip", "status": "completed"}], results[0]["routines"])
        self.assertEqual([5.0, 5.0, 5.0], waits)
        self.assertEqual([0.2, 0.1, 0.1], positive_sleeps)
        self.assertEqual([
            "tap_offset", "search_seconds", "settle_seconds", "hold_seconds",
            "search_seconds", "swipe_seconds", "search_seconds",
        ], [payload["key"] for operation, payload in bridge.requests if operation == "read_setting"])
        self.assertEqual([
            "detect_image", "detect_image", "tap", "detect_image", "detect_image", "swipe", "detect_image",
        ], [operation for operation, _ in bridge.requests if operation != "read_setting"])
        self.assertEqual([
            "Operation values: tap offset 8 pixels",
            "Fresh Ready long press completed",
            "Fresh Held swipe completed",
            "Operation values proof passed: offset 8; bounded waits; derived delay; fresh long press and swipe",
        ], output.messages)

    def test_prepared_collections_iterates_in_order_and_completes_its_only_peer_without_screen_work(self):
        outputs = Output()
        results = []
        failures = []
        runtimes = []

        class ObservedRuntime(macrion_authored_program.Runtime):
            def __init__(self, on_event=None):
                super().__init__(on_event=on_event)
                runtimes.append(self)

        def reply(operation, payload):
            raise AssertionError(f"This local collection proof must not request host work: {operation}")

        bridge = Bridge(reply)
        snapshot = {
            "id": "collections-proof", "revision": 1, "name": "Collections proof",
            "targets": [], "settings": {},
        }

        def execute():
            try:
                results.append(run_source(COLLECTIONS_SOURCE, json.dumps(snapshot), outputs, bridge))
            except BaseException as error:
                failures.append(error)

        thread = threading.Thread(target=execute, daemon=True)
        with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
            thread.start()
            try:
                thread.join(3)
                self.assertFalse(thread.is_alive(), f"The collection proof did not finish: {outputs.errors}")
            finally:
                if thread.is_alive() and runtimes:
                    runtimes[0].stop_macro()
                thread.join(1)

        self.assertFalse(thread.is_alive(), "The test must drain its managed peer even after failure")
        self.assertEqual([], failures)
        self.assertEqual([], outputs.errors)
        self.assertEqual([], bridge.requests)
        self.assertEqual("completed", results[0]["status"])
        self.assertEqual({"Collection routes": "completed"},
                         {item["name"]: item["status"] for item in results[0]["routines"]})
        self.assertEqual([
            "Named position First: 10, 20",
            "Named position Second: 30, 40",
            "Named position Third: 50, 60",
            "Route First: 2 points at 10, 20",
            "Route Second: 3 points at 30, 40",
            "Route Third: 4 points at 50, 60",
            "Collections proof passed: 3 routes; total points: 9",
        ], outputs.messages)

    def run_progress_proof(self, selected, after_report=None):
        """Bound the real managed run and stop cooperative peers on failure."""
        events = []
        round_sleeps = []
        runtimes = []
        results = []
        failures = []

        class ObservedRuntime(macrion_authored_program.Runtime):
            def __init__(self, on_event=None):
                def observe(event):
                    events.append(event)
                    if on_event is not None:
                        on_event(event)
                super().__init__(on_event=observe)
                runtimes.append(self)

            def sleep(self, seconds):
                # Observe the ordinary local passed to sleep without replacing
                # cancellation, waiting or the passage of real time.
                if threading.current_thread().name == "Macrion-Counted battle" and seconds < 0.01:
                    round_sleeps.append(seconds)
                return super().sleep(seconds)

        class ObservedOutput(Output):
            def write(self, message):
                super().write(message)
                if after_report is not None:
                    after_report(message)

        def reply(operation, payload):
            self.assertEqual("read_setting", operation, "This proof must not capture or inject screen input")
            self.assertEqual({"key": payload["key"]}, payload)
            self.assertIn(payload["key"], ("round_limit", "round_delay"))
            return {"value": selected[payload["key"]]}

        output = ObservedOutput()
        bridge = Bridge(reply)
        snapshot = {
            "id": "progress-loops-proof", "revision": 1, "name": "Progress and loops proof",
            "targets": [], "settings": {"round_limit": 3, "round_delay": 2.0},
        }

        def execute():
            try:
                results.append(run_source(PROGRESS_LOOPS_SOURCE, json.dumps(snapshot), output, bridge))
            except BaseException as error:
                failures.append(error)

        thread = threading.Thread(target=execute, daemon=True)
        with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
            thread.start()
            try:
                thread.join(3)
                self.assertFalse(thread.is_alive(), f"The progress proof did not finish: {output.errors}")
            finally:
                if thread.is_alive() and runtimes:
                    runtimes[0].stop_macro()
                thread.join(1)

        self.assertFalse(thread.is_alive(), "The test must drain its managed peers even after failure")
        self.assertEqual([], failures)
        self.assertEqual([], output.errors)
        self.assertEqual("stopped", results[0]["status"])
        self.assertEqual({"Counted battle": "completed", "Planned recovery": "stopped"},
                         {item["name"]: item["status"] for item in results[0]["routines"]})
        self.assertEqual("Progress and loops proof passed; stopping the macro", output.messages[-1])
        battle_finished = next(event for event in events if event["type"] == "routine_finished"
                               and event["name"] == "Counted battle")
        stopped = next(event for event in events if event["type"] == "macro_stopped")
        self.assertLess(battle_finished["seq"], stopped["seq"], "Stop must follow the completed battle join")
        return output, bridge, events, round_sleeps

    def test_prepared_progress_counts_only_completed_rounds_and_drains_cancelled_child_before_recovery(self):
        output, bridge, events, sleeps = self.run_progress_proof({"round_limit": 3, "round_delay": 0.001})
        self.assertEqual([
            "Completed rounds: 1; helper points: 8",
            "Completed rounds: 2; helper points: 8",
            "Completed rounds: 3; helper points: 8",
        ], [message for message in output.messages if message.startswith("Completed rounds:")])
        self.assertEqual(1, output.messages.count("Cancellation handled; completed rounds retained: 1"))
        self.assertIn("Battle complete: 3 rounds", output.messages)
        self.assertEqual([0.001] * 3, sleeps)
        cancelled = [event for event in events if event["type"] == "group_cancelled"]
        self.assertEqual(["One round"], [event["group"] for event in cancelled])
        child = next(event for event in events if event["type"] == "child_finished")
        self.assertEqual("Interrupted round child", child["name"])
        self.assertEqual("cancelled", child["status"])
        recovery = next(event for event in events if event["type"] == "group_started"
                        and event["group"] == "One planned recovery")
        self.assertLess(child["seq"], cancelled[0]["seq"])
        self.assertLess(cancelled[0]["seq"], recovery["seq"])
        self.assertEqual(3, sum(payload["key"] == "round_delay" for _, payload in bridge.requests))

    def test_prepared_progress_live_limit_extends_next_conditions_without_changing_a_copied_delay(self):
        selected = {"round_limit": 3, "round_delay": 0.001}

        def edit_settings(message):
            if message == "Round 1: captured delay 0.001 seconds":
                selected["round_delay"] = 0.002
            if message == "Completed rounds: 1; helper points: 8":
                selected["round_limit"] = 5

        output, bridge, events, sleeps = self.run_progress_proof(selected, after_report=edit_settings)
        self.assertEqual([
            f"Completed rounds: {count}; helper points: 8" for count in range(1, 6)
        ], [message for message in output.messages if message.startswith("Completed rounds:")])
        self.assertEqual([0.001] + [0.002] * 4, sleeps,
                         "The current round keeps its copied delay; later rounds read the saved edit")
        self.assertEqual(["Round 1: captured delay 0.001 seconds"] + [
            f"Round {count}: captured delay 0.002 seconds" for count in range(2, 6)
        ], [message for message in output.messages if message.startswith("Round ")])
        self.assertIn("Battle complete: 5 rounds", output.messages)
        self.assertEqual(5, sum(payload["key"] == "round_delay" for _, payload in bridge.requests))
        self.assertEqual(1, sum(event["type"] == "group_cancelled" for event in events))

    def test_prepared_progress_low_limits_end_both_peers_without_waiting_for_an_unreachable_interruption(self):
        for limit in (0, 1):
            with self.subTest(limit=limit):
                output, bridge, events, sleeps = self.run_progress_proof({
                    "round_limit": limit, "round_delay": 0.001,
                })
                self.assertIn(f"Battle complete: {limit} rounds", output.messages)
                self.assertIn("Recovery skipped: the chosen limit ended the battle before round 2", output.messages)
                self.assertEqual([0.001] * limit, sleeps)
                self.assertEqual(limit, sum(message.startswith("Completed rounds:") for message in output.messages))
                self.assertFalse(any(event["type"] in ("child_started", "group_cancelled") for event in events))
                self.assertEqual(limit, sum(payload["key"] == "round_delay" for _, payload in bridge.requests))

    def test_prepared_mixed_text_shares_frames_skips_stale_entry_and_taps_fresh_text(self):
        phase = "ready"
        ready_checks = 0
        frame = 0
        text_calls = 0
        captured_batches = []
        ready_specs = {
            "image": {"kind": "image", "target": "ready"},
            "red": {"kind": "color", "target": "red"},
            "start": {"kind": "text", "target": "start"},
            "finish": {"kind": "text", "target": "finish"},
        }
        done_specs = {
            "image": {"kind": "image", "target": "done"},
            "green": {"kind": "color", "target": "green"},
            "finish": {"kind": "text", "target": "finish"},
            "start": {"kind": "text", "target": "start"},
        }

        def observed(x, **metrics):
            return {"x": x, "y": 67, "frameWidth": 100, "frameHeight": 200, "capture": frame, **metrics}

        def reply(operation, payload):
            nonlocal phase, ready_checks, frame, text_calls
            if operation == "detect_screen":
                frame += 1
                self.assertEqual({"checks": ready_specs if phase == "ready" else done_specs}, payload)
                if phase == "ready":
                    ready_checks += 1
                    # Split positives cannot make an AND. A later text match
                    # disappears at admission, then returns at a fresh position.
                    self.assertLessEqual(ready_checks, 6)
                    matches = {
                        "image": observed(42 if ready_checks == 6 else 12, threshold=5) if ready_checks != 2 else None,
                        "red": observed(20, threshold=5) if ready_checks != 2 else None,
                        "start": observed(61 if ready_checks == 6 else 32, minSimilarity=90, similarity=99)
                                 if ready_checks not in (1, 4) else None,
                        "finish": None,
                    }
                else:
                    matches = {"image": observed(70, threshold=5), "green": observed(20, threshold=5),
                               "finish": observed(80, minSimilarity=90, similarity=99), "start": None}
                captured_batches.append((phase, frame, matches))
                return {"matches": matches}
            if operation == "detect_text":
                self.assertEqual("ready", phase)
                text_calls += 1
                if text_calls == 1:
                    self.assertEqual({"target": "start"}, payload)
                    return {"match": observed(75, minSimilarity=90, similarity=99)}
                if text_calls == 2:
                    self.assertEqual({"target": "finish"}, payload)
                    return {"match": None}
                if text_calls == 3:
                    self.assertEqual({"target": "start", "min_similarity": 80}, payload)
                    return {"match": observed(75, minSimilarity=80, similarity=99)}
                self.assertEqual(4, text_calls)
                self.assertEqual({"target": "start", "region": {"left": 0, "top": 0, "right": 64, "bottom": 64}}, payload)
                return {"match": None}
            self.assertEqual("tap", operation)
            self.assertEqual("ready", phase)
            self.assertEqual(6, ready_checks, "The stale text admission must retry without input")
            self.assertEqual({"x": 61.0, "y": 67.0}, payload,
                             "Tap the admitted text, not the initial image or a later standalone text check")
            phase = "done"
            return {"completed": True}

        result, output, bridge = self.run_program(MIXED_TEXT_SOURCE, Bridge(reply), {
            "id": "mixed-text-proof", "revision": 1, "name": "Mixed text proof",
            "targets": ["ready", "done", "red", "green", "start", "finish"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Image, color and text roundtrip", "status": "completed"}], result["routines"])
        self.assertEqual([], output.errors)
        self.assertEqual([
            "Waiting for the OCR playground image, red band and START ROUND",
            "Mixed text proof passed: image AND color AND text; NOT text; text tap; stored defaults; overrides; fresh group result",
        ], output.messages)
        self.assertEqual("done", phase)
        self.assertEqual(4, text_calls)
        self.assertEqual(7, len(captured_batches))
        for _, capture, matches in captured_batches:
            self.assertEqual({capture}, {match["capture"] for match in matches.values() if match is not None})
        self.assertEqual(["detect_screen"] * 6 + ["detect_text"] * 4 + ["tap", "detect_screen"],
                         [operation for operation, _ in bridge.requests])
        analysis = json.loads(analyze_source(MIXED_TEXT_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_authored_text_defaults_and_region_override_return_plain_values_and_bounded_absence(self):
        calls = 0
        status = {"x": 52, "y": 80, "frameWidth": 100, "frameHeight": 200,
                  "minSimilarity": 90, "similarity": 97.5}
        region = {"left": 10, "top": 20, "right": 90, "bottom": 160}

        def reply(operation, payload):
            nonlocal calls
            calls += 1
            self.assertEqual("detect_text", operation)
            if calls in (1, 2):
                self.assertEqual({"target": "status"}, payload)
                return {"match": dict(status)}
            if calls == 3:
                self.assertEqual({"target": "status", "min_similarity": 95, "region": region}, payload)
                return {"match": dict(status, minSimilarity=95)}
            self.assertEqual({"target": "absent"}, payload)
            return {"match": None}

        result, output, bridge = self.run_program('''
            def observe():
                earlier = macro.detect_text("status")
                latest = macro.detect_text("status", min_similarity=None, region=None)
                region = {"left": 10, "top": 20, "right": 90, "bottom": 160}
                strict = macro.detect_text("status", min_similarity=95, region=region)
                assert strict["minSimilarity"] == 95 and strict["similarity"] == 97.5
                assert "text" not in strict and "recognizedText" not in strict
                latest = dict(latest)
                latest["x"] = 90
                assert earlier["x"] == 52
                missing = macro.wait_for(lambda: macro.detect_text("absent"), timeout=0)
                assert missing is None
                macro.report("Text defaults; explicit minimum; independent values; bounded absence")
            macro.start_routine("Observe", observe)
        ''', Bridge(reply), {
            "id": "text-facade", "revision": 1, "name": "Text facade",
            "targets": ["status", "absent"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Text defaults; explicit minimum; independent values; bounded absence"], output.messages)
        self.assertEqual(4, len(bridge.requests))

    def test_authored_three_kind_condition_waits_for_one_frame_then_taps_a_fresh_text_entry(self):
        frame = 0
        tapped = False
        specs = {
            "image": {"kind": "image", "target": "image"},
            "color": {"kind": "color", "target": "color", "threshold": 3},
            "status": {"kind": "text", "target": "status", "min_similarity": 95},
        }

        def observed(x):
            return {"x": x, "y": 67, "frameWidth": 100, "frameHeight": 200, "capture": frame}

        def reply(operation, payload):
            nonlocal frame, tapped
            if operation == "detect_screen":
                frame += 1
                self.assertEqual({"checks": specs}, payload)
                self.assertLessEqual(frame, 4)
                return {"matches": {
                    "image": observed(10) if frame != 2 else None,
                    "color": dict(observed(20), threshold=3) if frame != 2 else None,
                    "status": dict(observed(30 if frame != 4 else 60), minSimilarity=95, similarity=99)
                              if frame != 1 else None,
                }}
            self.assertEqual("tap", operation)
            self.assertEqual(4, frame)
            self.assertEqual({"x": 60.0, "y": 67.0}, payload, "Use text coordinates from the admitted frame")
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program('''
            def visible_now():
                return macro.check_screen({
                    "image": {"kind": "image", "target": "image"},
                    "color": {"kind": "color", "target": "color", "threshold": 3},
                    "status": {"kind": "text", "target": "status", "min_similarity": 95},
                }, lambda found: found["image"] and found["color"] and found["status"])
            def play():
                earlier = macro.wait_for(visible_now, timeout=1, poll_interval=0.001)
                with macro.execution_group("Text entry", entry_check=visible_now) as group:
                    assert group.allowed
                    assert {value["capture"] for value in group.entry_result.values()} == {4}
                    fresh = group.entry_result["status"]
                    macro.tap(fresh["x"], fresh["y"])
                macro.report(f"Earlier text x={earlier['status']['x']}; fresh text x={fresh['x']}")
            macro.start_routine("Play", play)
        ''', Bridge(reply), {
            "id": "mixed-text-facade", "revision": 1, "name": "Mixed text facade",
            "targets": ["image", "color", "status"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Earlier text x=30; fresh text x=60"], output.messages)
        self.assertTrue(tapped)
        self.assertEqual(["detect_screen"] * 4 + ["tap"], [operation for operation, _ in bridge.requests])

    def test_authored_invalid_text_minimum_and_image_threshold_keyword_fail_before_dispatch(self):
        for keyword in ("min_similarity=79", "min_similarity=96", "min_similarity=100",
                        "min_similarity=True", "min_similarity=90.0", "threshold=5"):
            with self.subTest(keyword=keyword):
                result, output, bridge = self.run_program(f'''
                    def observe():
                        macro.detect_text("owned-ready", {keyword})
                    macro.start_routine("Observe", observe)
                ''')
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertEqual(1, len(output.errors))
                self.assertIn("threshold" if keyword.startswith("threshold") else "integer from 80 to 95", output.errors[0])

    def test_authored_text_model_host_error_is_not_an_ordinary_detection_timeout(self):
        class MissingModelBridge(Bridge):
            def submit(self, operation, payload):
                self.requests.append((operation, json.loads(payload)))
                self.pending[1] = json.dumps({"status": "error", "message": "Text recognition model is unavailable"})
                return 1

        expressions = (
            'macro.detect_text("owned-ready")',
            'macro.check_screen({"status": {"kind": "text", "target": "owned-ready"}}, lambda found: found["status"])',
        )
        for expression in expressions:
            with self.subTest(expression=expression):
                result, output, bridge = self.run_program(f'''
                    def observe():
                        missing = macro.wait_for(lambda: {expression}, timeout=0)
                        if missing is None:
                            macro.report("Ordinary timeout")
                    macro.start_routine("Observe", observe)
                ''', MissingModelBridge())
                self.assertEqual("error", result["status"])
                self.assertEqual([], output.messages)
                self.assertEqual(1, len(output.errors))
                self.assertIn("Text recognition model is unavailable", output.errors[0])
                self.assertEqual(1, len(bridge.requests))

    def test_prepared_mixed_colors_waits_for_one_frame_skips_stale_entry_and_uses_fresh_image(self):
        phase = "ready"
        ready_checks = 0
        frame = 0
        color_calls = 0
        captured_batches = []
        red_center = {"x": 72, "y": 120, "frameWidth": 100, "frameHeight": 200, "threshold": 5}
        ready_specs = {
            "image": {"kind": "image", "target": "ready"},
            "red": {"kind": "color", "target": "red"},
            "green": {"kind": "color", "target": "green"},
        }
        done_specs = {
            "image": {"kind": "image", "target": "done"},
            "green": {"kind": "color", "target": "green"},
            "red": {"kind": "color", "target": "red"},
        }

        def observed(x, capture):
            return {"x": x, "y": 67, "frameWidth": 100, "frameHeight": 200, "threshold": 5, "capture": capture}

        def reply(operation, payload):
            nonlocal phase, ready_checks, frame, color_calls
            if operation == "detect_screen":
                frame += 1
                self.assertEqual({"checks": ready_specs if phase == "ready" else done_specs}, payload)
                if phase == "ready":
                    ready_checks += 1
                    # The first two captures have only one positive leaf each.
                    # Then Ready disappears just as its execution turn arrives.
                    image_x = {1: 11, 2: None, 3: 12, 4: None, 5: 13, 6: 42}[ready_checks]
                    matches = {
                        "image": observed(image_x, frame) if image_x is not None else None,
                        "red": dict(red_center, capture=frame) if ready_checks != 1 else None,
                        "green": None,
                    }
                else:
                    matches = {"image": observed(67, frame), "green": observed(72, frame), "red": None}
                captured_batches.append((phase, frame, matches))
                return {"matches": matches}
            if operation == "detect_color":
                self.assertEqual("ready", phase)
                color_calls += 1
                if color_calls == 1:
                    self.assertEqual({"target": "red"}, payload, "Stored defaults must remain omitted on the wire")
                    return {"match": dict(red_center)}
                if color_calls == 2:
                    self.assertEqual({"target": "green"}, payload)
                    return {"match": None}
                if color_calls == 3:
                    self.assertEqual({"target": "red", "threshold": 5,
                                      "region": {"left": 72, "top": 120, "right": 73, "bottom": 121}}, payload)
                    return {"match": dict(red_center)}
                self.assertEqual(4, color_calls)
                self.assertEqual({"target": "red", "region": {"left": 0, "top": 0, "right": 1, "bottom": 1}}, payload)
                return {"match": None}
            self.assertEqual("tap", operation)
            self.assertEqual("ready", phase)
            self.assertEqual(6, ready_checks, "The stale admission must retry without input")
            self.assertEqual({"x": 42.0, "y": 67.0}, payload, "Tap must use the current group's fresh image position")
            phase = "done"
            return {"completed": True}

        result, output, bridge = self.run_program(MIXED_COLORS_SOURCE, Bridge(reply), {
            "id": "mixed-colors-proof", "revision": 1, "name": "Mixed colors proof",
            "targets": ["ready", "done", "red", "green"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Image and color roundtrip", "status": "completed"}], result["routines"])
        self.assertEqual([], output.errors)
        self.assertEqual([
            "Waiting for the color playground Ready image and red band",
            "Mixed screen proof passed: image AND color; NOT color; stored defaults; one-pixel override; fresh group result",
        ], output.messages)
        self.assertEqual("done", phase)
        self.assertEqual(4, color_calls)
        self.assertEqual(7, len(captured_batches))
        for _, capture, matches in captured_batches:
            self.assertEqual({capture}, {match["capture"] for match in matches.values() if match is not None})
        self.assertEqual(["detect_screen"] * 6 + ["detect_color"] * 4 + ["tap", "detect_screen"],
                         [operation for operation, _ in bridge.requests])
        analysis = json.loads(analyze_source(MIXED_COLORS_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_authored_color_defaults_and_one_pixel_override_keep_absence_as_bounded_control_flow(self):
        calls = 0
        red = {"x": 72, "y": 120, "frameWidth": 100, "frameHeight": 200, "threshold": 5}
        pixel = {"left": 72, "top": 120, "right": 73, "bottom": 121}

        def reply(operation, payload):
            nonlocal calls
            self.assertEqual("detect_color", operation)
            calls += 1
            if calls in (1, 2):
                self.assertEqual({"target": "red"}, payload)
                return {"match": dict(red)}
            if calls == 3:
                self.assertEqual({"target": "red", "threshold": 1, "region": pixel}, payload)
                return {"match": dict(red, threshold=1)}
            self.assertEqual({"target": "green"}, payload)
            return {"match": None}

        result, output, bridge = self.run_program('''
            def observe():
                earlier = macro.detect_color("red")
                latest = macro.detect_color("red", threshold=None, region=None)
                pixel = {"left": 72, "top": 120, "right": 73, "bottom": 121}
                assert macro.detect_color("red", threshold=1, region=pixel)["threshold"] == 1
                latest = dict(latest)
                latest["x"] = 90
                assert earlier["x"] == 72
                missing = macro.wait_for(lambda: macro.detect_color("green"), timeout=0)
                assert missing is None
                macro.report("Stored defaults; one pixel; independent values; bounded absence")
            macro.start_routine("Observe", observe)
        ''', Bridge(reply), {
            "id": "color-facade", "revision": 1, "name": "Color facade",
            "targets": ["red", "green"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Stored defaults; one pixel; independent values; bounded absence"], output.messages)
        self.assertEqual(4, len(bridge.requests))

    def test_authored_mixed_wait_cannot_accumulate_image_color_and_text_from_different_frames(self):
        captures = 0
        clock = [0.0]
        match = {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200, "threshold": 5}

        class ClockedRuntime(macrion_authored_program.Runtime):
            def sleep(self, seconds):
                self.checkpoint()
                clock[0] += seconds

        def reply(operation, payload):
            nonlocal captures
            captures += 1
            self.assertEqual("detect_screen", operation)
            self.assertEqual({"checks": {
                "image": {"kind": "image", "target": "owned-ready"},
                "color": {"kind": "color", "target": "owned-done"},
                "text": {"kind": "text", "target": "owned-ready"},
            }}, payload)
            return {"matches": {"image": match if captures % 3 == 1 else None,
                                "color": match if captures % 3 == 2 else None,
                                "text": dict(match, minSimilarity=90, similarity=97) if captures % 3 == 0 else None}}

        source = '''
            def both_now():
                return macro.check_screen({
                    "image": {"kind": "image", "target": "owned-ready"},
                    "color": {"kind": "color", "target": "owned-done"},
                    "text": {"kind": "text", "target": "owned-ready"},
                }, lambda found: found["image"] and found["color"] and found["text"])
            def observe():
                assert macro.wait_for(both_now, timeout=0.04, poll_interval=0.001) is None
                macro.report("One shared timeout; no mixed remembered matches")
            macro.start_routine("Observe", observe)
        '''
        # Only the passage of polling time is simulated. Real wait_for/check
        # still evaluates every fresh batch; device/laptop scheduling cannot
        # consume the test's whole budget after its first observation.
        with patch("macrion_runtime.time.monotonic", side_effect=lambda: clock[0]), \
                patch.object(macrion_authored_program, "Runtime", ClockedRuntime):
            result, output, bridge = self.run_program(source, Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["One shared timeout; no mixed remembered matches"], output.messages)
        self.assertGreaterEqual(len(bridge.requests), 3)

    def test_authored_mixed_predicates_reject_deferred_work_without_running_it(self):
        definitions = (
            ('async def condition(found):\n    return True', 0),
            ('def condition(found):\n    yield True', 0),
            ('async def condition(found):\n    yield True', 0),
            ('class Deferred:\n    def __await__(self):\n        yield True\n'
             'def condition(found):\n    return Deferred()', 1),
        )
        for definition, expected_requests in definitions:
            with self.subTest(definition=definition):
                result, output, bridge = self.run_program(definition + '''
def observe():
    macro.check_screen({"status": {"kind": "text", "target": "owned-ready"}}, condition)
    macro.report("Deferred work was accepted")
macro.start_routine("Observe", observe)
''', Bridge(lambda operation, payload: {"matches": {"status": None}}))
                self.assertEqual("error", result["status"])
                self.assertEqual([], output.messages)
                self.assertEqual(1, len(output.errors))
                self.assertIn("synchronously", output.errors[0])
                self.assertEqual(expected_requests, len(bridge.requests))

    def test_prepared_general_overlay_uses_fresh_gesture_matches_and_keeps_its_peer_until_stop(self):
        for held_x, end_x in ((91, 191), (390, 399)):
            with self.subTest(held_x=held_x):
                gesture_finished = threading.Event()
                later_heartbeat = threading.Event()
                runtime_created = threading.Event()
                runtimes = []
                result = []
                thread_errors = []
                events = []

                class ObservedRuntime(macrion_authored_program.Runtime):
                    def __init__(self, on_event=None):
                        def observe(event):
                            events.append(event)
                            if (event["type"] == "routine_finished"
                                    and event.get("name") == "Gesture roundtrip"
                                    and event["status"] == "completed"):
                                gesture_finished.set()
                            if on_event is not None:
                                on_event(event)
                        super().__init__(on_event=observe)
                        runtimes.append(self)
                        runtime_created.set()

                class ObservedOutput(Output):
                    def write(self, message):
                        super().write(message)
                        if message == "General overlay watcher is still running" and gesture_finished.is_set():
                            later_heartbeat.set()

                output = ObservedOutput()
                phase = "ready"
                checks = {"ready": 0, "held": 0, "done": 0}

                def match(x):
                    return {"x": x, "y": 67, "frameWidth": 400, "frameHeight": 800}

                def reply(operation, payload):
                    nonlocal phase
                    if operation == "detect_image":
                        target = payload["target"]
                        self.assertEqual({"target": target}, payload)
                        self.assertEqual(phase, target, "Each next target must follow its completed gesture")
                        checks[target] += 1
                        if target == "ready":
                            # Initial absent frames are ordinary observations, not failures.
                            # The first detected position disappears at admission: no tap.
                            return {"match": {
                                1: None, 2: None, 3: match(12), 4: None,
                                5: match(13), 6: match(47),
                            }[checks[target]]}
                        if target == "held":
                            return {"match": match(65 if checks[target] == 1 else held_x)}
                        return {"match": match(200)}
                    if operation == "tap":
                        self.assertEqual("ready", phase)
                        self.assertEqual({"x": 47.0, "y": 67.0, "durationMs": 1000}, payload,
                                         "Long press must use the newly admitted Ready position")
                        self.assertEqual(6, checks["ready"], "A stale entry must retry without injecting input")
                        phase = "held"
                    else:
                        self.assertEqual("swipe", operation)
                        self.assertEqual("held", phase)
                        self.assertEqual({
                            "startX": float(held_x), "startY": 67.0,
                            "endX": float(end_x), "endY": 67.0, "durationMs": 600,
                        }, payload, "Swipe must use its fresh Held position and remain within the frame")
                        self.assertEqual(2, checks["held"])
                        phase = "done"
                    return {"completed": True}

                bridge = Bridge(reply)
                snapshot = {
                    "id": "general-gesture-proof", "revision": 1, "name": "General gesture proof",
                    "targets": ["ready", "held", "done"], "settings": {},
                }

                def execute():
                    try:
                        result.append(run_source(GENERAL_GESTURES_SOURCE, json.dumps(snapshot), output, bridge))
                    except BaseException as error:
                        thread_errors.append(error)

                thread = threading.Thread(target=execute, daemon=True)
                with patch.object(macrion_authored_program, "Runtime", ObservedRuntime):
                    thread.start()
                    try:
                        self.assertTrue(runtime_created.wait(3), "The authored runner did not initialize")
                        self.assertTrue(gesture_finished.wait(3), f"The gesture proof did not finish: {output.errors}")
                        self.assertTrue(thread.is_alive(), "Finishing one peer must not end the whole macro")
                        self.assertTrue(later_heartbeat.wait(3), "The independent watcher did not remain active")
                        self.assertTrue(thread.is_alive(), "The watcher must retain the loaded macro run until Stop")
                    finally:
                        if runtimes:
                            runtimes[0].stop_macro()
                        thread.join(3)

                self.assertFalse(thread.is_alive(), "Stop must drain the watcher and runner")
                self.assertEqual([], thread_errors)
                self.assertEqual([], output.errors)
                self.assertEqual("stopped", result[0]["status"])
                self.assertEqual({"Overlay watcher": "stopped", "Gesture roundtrip": "completed"},
                                 {item["name"]: item["status"] for item in result[0]["routines"]})
                self.assertEqual("done", phase)
                self.assertIn(
                    "General overlay gesture proof passed: long press; swipe; fresh results; independent watcher",
                    output.messages,
                )
                self.assertEqual(["Hold Ready"],
                                 [event["group"] for event in events if event["type"] == "group_skipped"])
                self.assertEqual(["Hold Ready", "Swipe Held"],
                                 [event["group"] for event in events if event["type"] == "group_started"])
                self.assertEqual(["Tap", "Swipe"],
                                 [event["action"] for event in events if event["type"] == "action_started"])
                self.assertEqual(["detect_image"] * 6 + ["tap", "detect_image", "detect_image", "swipe", "detect_image"],
                                 [operation for operation, _ in bridge.requests])

        analysis = json.loads(analyze_source(GENERAL_GESTURES_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_prepared_moving_proof_retains_defaults_batches_one_frame_and_taps_fresh_entries(self):
        left = {"left": 0, "top": 0, "right": 50, "bottom": 200}
        right = {"left": 50, "top": 0, "right": 100, "bottom": 200}
        whole = {"left": 0, "top": 0, "right": 100, "bottom": 200}
        phase = 0  # Left Ready, right Ready, then right Done.
        frame = 0
        captured_entry = None
        batch_frames = []
        tapped_entries = []

        def observe(spec, observed_phase, captured_frame):
            target = spec["target"]
            self.assertIn(target, ("ready", "captured", "done"))
            # Simulate independently owned target defaults at the host boundary.
            search = spec.get("region", left if target == "ready" else whole)
            x = 12 + captured_frame if observed_phase == 0 else 60 + 2 * captured_frame
            visible = (target == "done") == (observed_phase == 2)
            inside = search["left"] <= x < search["right"] and search["top"] <= 67 < search["bottom"]
            return {
                "x": x, "y": 67, "frameWidth": 100, "frameHeight": 200,
                "capture": captured_frame,
            } if visible and inside else None

        def reply(operation, payload):
            nonlocal phase, frame, captured_entry
            if operation in ("detect_image", "detect_images"):
                frame += 1
                observed_phase = phase
                if operation == "detect_image":
                    target = payload["target"]
                    expected_region = left if phase == 0 else right
                    if target == "ready" and frame == 1:
                        self.assertEqual({"target": "ready"}, payload,
                                         "A None override must inherit the stored target search area")
                    elif target == "ready":
                        self.assertEqual({"target": "ready", "region": right}, payload)
                    else:
                        self.assertEqual({"target": target, "region": expected_region}, payload)
                    match = observe(payload, observed_phase, frame)
                    if target == "captured":
                        captured_entry = match
                    return {"match": match}
                self.assertEqual(1, phase, "The batch must observe the moved Ready phase")
                self.assertEqual({"images": {
                    "old": {"target": "ready"},
                    "new": {"target": "ready", "region": right},
                    "crop": {"target": "captured", "region": right},
                }}, payload)
                matches = {alias: observe(spec, observed_phase, frame)
                           for alias, spec in payload["images"].items()}
                batch_frames.append((observed_phase, frame, matches))
                return {"matches": matches}
            self.assertEqual("tap", operation)
            self.assertIn(phase, (0, 1), "The proof must tap exactly once in each Ready phase")
            self.assertIsNotNone(captured_entry)
            self.assertEqual({"x": float(captured_entry["x"]), "y": 67.0}, payload,
                             "Execution must use its freshly admitted capture, not an earlier observation")
            tapped_entries.append((phase, captured_entry["capture"], payload))
            phase += 1
            captured_entry = None
            return {"completed": True}

        result, output, bridge = self.run_program(MOVING_TARGET_SOURCE, Bridge(reply), {
            "id": "moving-image-proof", "revision": 1, "name": "Moving image proof",
            "targets": ["ready", "done", "captured"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Moving image roundtrip", "status": "completed"}], result["routines"])
        self.assertEqual([], output.errors)
        self.assertEqual([
            "Stored default and per-use region override passed",
            "Moving crop and same-frame region checks passed",
            "Moving image proof passed: natural crop; defaults; overrides; shared frame; fresh taps",
        ], output.messages)
        self.assertEqual(2, phase)
        self.assertEqual([
            (0, 4, {"x": 16.0, "y": 67.0}),
            (1, 7, {"x": 74.0, "y": 67.0}),
        ], tapped_entries)
        self.assertEqual(1, len(batch_frames), "The combined condition submits one whole-frame observation")
        observed_phase, batch_frame, matches = batch_frames[0]
        self.assertEqual((1, 6), (observed_phase, batch_frame))
        self.assertIsNone(matches["old"])
        self.assertEqual(matches["new"], matches["crop"])
        self.assertEqual(batch_frame, matches["new"]["capture"])
        self.assertEqual([
            "detect_image", "detect_image", "detect_image", "detect_image", "tap",
            "detect_image", "detect_images", "detect_image", "tap", "detect_image",
        ], [operation for operation, _ in bridge.requests])
        analysis = json.loads(analyze_source(MOVING_TARGET_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_authored_region_none_and_omission_inherit_each_owned_targets_search_area(self):
        right = {"left": 50, "top": 0, "right": 100, "bottom": 200}
        match = {"x": 75, "y": 67, "frameWidth": 100, "frameHeight": 200}

        def observe(spec):
            # Ready's saved default is left; the captured target's is whole screen.
            visible = spec.get("region") == right or spec["target"] == "captured"
            return dict(match) if visible else None

        def reply(operation, payload):
            if operation == "detect_image":
                return {"match": observe(payload)}
            self.assertEqual("detect_images", operation)
            return {"matches": {alias: observe(spec) for alias, spec in payload["images"].items()}}

        result, output, bridge = self.run_program('''
            def observe():
                right = {"left": 50, "top": 0, "right": 100, "bottom": 200}
                assert macro.detect_image("ready") is None
                assert macro.detect_image("ready", region=None) is None
                assert macro.detect_image("captured")["x"] == 75
                assert macro.detect_image("captured", region=None)["x"] == 75
                assert macro.detect_image("ready", region=right)["x"] == 75
                found = macro.check_images({
                    "default": {"target": "ready"},
                    "none": {"target": "ready", "region": None},
                    "full": {"target": "captured", "region": None},
                    "override": {"target": "ready", "region": right},
                }, lambda found: found["default"] is None and found["none"] is None
                    and found["full"] is not None and found["override"] is not None)
                assert found["full"] == found["override"]
                macro.report("Stored search areas and per-use override retained")
            macro.start_routine("Observe", observe)
        ''', Bridge(reply), {
            "id": "owned-region-proof", "revision": 1, "name": "Owned regions",
            "targets": ["ready", "captured"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Stored search areas and per-use override retained"], output.messages)
        self.assertEqual([
            ("detect_image", {"target": "ready"}),
            ("detect_image", {"target": "ready"}),
            ("detect_image", {"target": "captured"}),
            ("detect_image", {"target": "captured"}),
            ("detect_image", {"target": "ready", "region": right}),
            ("detect_images", {"images": {
                "default": {"target": "ready"}, "none": {"target": "ready"},
                "full": {"target": "captured"}, "override": {"target": "ready", "region": right},
            }}),
        ], bridge.requests)

    def test_authored_malformed_later_region_rejects_the_whole_batch_before_host_work(self):
        for region in (
            '{"left": 0, "top": 0, "right": 50}',
            '{"left": True, "top": 0, "right": 50, "bottom": 200}',
            '{"left": 0, "top": 0, "right": 50.0, "bottom": 200}',
            '{"left": 50, "top": 0, "right": 50, "bottom": 200}',
            '{"left": -1, "top": 0, "right": 50, "bottom": 200}',
            '{"left": 0, "top": 0, "right": 2147483648, "bottom": 200}',
        ):
            with self.subTest(region=region):
                result, output, bridge = self.run_program(f'''
                    def observe():
                        macro.check_images({{
                            "first": {{"target": "owned-ready"}},
                            "later": {{"target": "owned-done", "region": {region}}},
                        }}, lambda found: True)
                    macro.start_routine("Observe", observe)
                ''')
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertEqual(1, len(output.errors))
                self.assertNotIn("completed", [routine["status"] for routine in result["routines"]])

    def test_prepared_functions_proof_reuses_helpers_across_peers_and_owned_screen_work(self):
        tapped = False

        def reply(operation, payload):
            nonlocal tapped
            if operation == "detect_image":
                self.assertEqual({"target": "done" if tapped else "ready"}, payload)
                return {"match": {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertFalse(tapped, "The helper must tap its one admitted observation")
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program(FUNCTION_REUSE_SOURCE, Bridge(reply), {
            "id": "function-reuse-proof", "revision": 1, "name": "Reusable functions proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([
            {"name": "First function caller", "status": "completed"},
            {"name": "Second function caller", "status": "completed"},
            {"name": "Function-based screen roundtrip", "status": "completed"},
        ], result["routines"])
        self.assertCountEqual([
            "Default argument and bare Return passed",
            "First caller retained: Alpha",
            "Second caller retained: Beta",
            "Owned caller retained: Gamma",
            "Reusable functions proof passed: arguments; returns; independent callers; Ready -> Done",
        ], output.messages)
        self.assertEqual(
            "Reusable functions proof passed: arguments; returns; independent callers; Ready -> Done",
            output.messages[-1],
        )
        self.assertEqual([], output.errors)
        self.assertTrue(tapped)
        self.assertEqual(["detect_image", "tap", "detect_image"],
                         [operation for operation, _ in bridge.requests])
        analysis = json.loads(analyze_source(FUNCTION_REUSE_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_prepared_combined_proof_uses_batches_shared_timeout_and_fresh_named_entry(self):
        checks = 0
        tapped = False

        def reply(operation, payload):
            nonlocal checks, tapped
            if operation == "detect_images":
                checks += 1
                images = payload["images"]
                self.assertIn(set(images), ({"ready", "done"}, {"ready", "override", "done"}, {"ready"}))
                matches = {}
                for alias, spec in images.items():
                    target = spec["target"]
                    self.assertIn(target, ("ready", "done"))
                    if alias == "override":
                        self.assertEqual({"target": "ready", "threshold": 3}, spec)
                    else:
                        self.assertEqual({"target": target}, spec)
                    visible = (target == "done") == tapped
                    matches[alias] = {
                        "x": 10 if checks == 1 else 42, "y": 67,
                        "frameWidth": 100, "frameHeight": 200,
                        "threshold": spec.get("threshold", 5),
                    } if visible else None
                return {"matches": matches}
            self.assertEqual("tap", operation)
            self.assertFalse(tapped, "The proof must tap only its fresh positive named result")
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program(COMBINED_CONDITIONS_SOURCE, Bridge(reply), {
            "id": "combined-conditions-proof", "revision": 1, "name": "Combined conditions proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual([
            "All + Not passed: Ready present, Done absent",
            "Any passed: individual matches retained",
            "Nested All / Any / Not passed; explicit override retained",
            "All timeout followed its ordinary unfulfilled path",
            "Combined conditions proof passed: one-frame checks; one timeout; fresh Ready -> Done",
        ], output.messages)
        operations = [operation for operation, _ in bridge.requests]
        self.assertTrue(tapped)
        self.assertEqual(1, operations.count("tap"))
        self.assertTrue(all(operation in ("detect_images", "tap") for operation in operations))
        self.assertGreaterEqual(checks, 7)
        self.assertEqual(["tap", "detect_images", "detect_images"], operations[-3:])

    def test_prepared_target_defaults_proof_retains_inherited_values_and_fresh_overrides(self):
        for target_default in (5, 10):
            with self.subTest(target_default=target_default):
                ready_checks = 0
                tapped = False

                def reply(operation, payload):
                    nonlocal ready_checks, tapped
                    if operation == "detect_image":
                        if payload["target"] == "ready":
                            ready_checks += 1
                            expected = ({"target": "ready"} if ready_checks == 1 else
                                        {"target": "ready", "threshold": 3})
                            self.assertEqual(expected, payload)
                            x = 15 if ready_checks == 1 else (25 if ready_checks == 2 else 42)
                            threshold = payload.get("threshold", target_default)
                        else:
                            self.assertEqual({"target": "done"}, payload)
                            self.assertTrue(tapped)
                            x, threshold = 42, 5
                        return {"match": {"x": x, "y": 67, "frameWidth": 100,
                                          "frameHeight": 200, "threshold": threshold}}
                    self.assertEqual("tap", operation)
                    self.assertEqual({"x": 42.0, "y": 67.0}, payload)
                    tapped = True
                    return {"completed": True}

                result, output, bridge = self.run_program(TARGET_DEFAULTS_SOURCE, Bridge(reply), {
                    "id": "target-defaults-proof", "revision": 1, "name": "Target defaults proof",
                    "targets": ["ready", "done"], "settings": {},
                })
                self.assertEqual("completed", result["status"])
                self.assertEqual([], output.errors)
                self.assertEqual([
                    f"Ready used target default: {target_default}%",
                    "Ready used fixed override: 3%",
                    "Group entry used fixed override: 3%",
                    "Done used target default: 5%",
                    "Target defaults proof passed: inherited options; fixed overrides; Ready -> Done",
                ], output.messages)
                self.assertEqual(3, ready_checks)
                self.assertEqual(["detect_image"] * 3 + ["tap", "detect_image"],
                                 [operation for operation, _ in bridge.requests])
        analysis = json.loads(analyze_source(TARGET_DEFAULTS_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])
        routine = analysis["statements"][0]["blocks"][0]
        group = next(statement for statement in routine["statements"] if statement["kind"] == "With")
        allowed = group["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual("_macrion_group_1", allowed["image_results"][0]["binding"])

    def run_program(self, source, bridge=None, snapshot=None):
        output = Output()
        bridge = bridge or Bridge()
        snapshot = snapshot or {
            "id": "test-owned-macro", "revision": 7, "name": "Controlled macro",
            "targets": ["owned-ready", "owned-done"], "settings": {"count": 1, "enabled": True},
        }
        result = run_source(textwrap.dedent(source), json.dumps(snapshot), output, bridge)
        return result, output, bridge

    def test_standalone_device_actions_share_worker_dispatch_and_preserve_screenshot_outcome(self):
        bridge = Bridge(lambda operation, payload: {"completed": operation != "capture_screenshot"})
        result, output, bridge = self.run_program("""
            def work():
                macro.write_text("Hello", validate=True)
                macro.system_action("back")
                macro.external_action("Collect")
                macro.notify("Finished", "Round complete", importance=4)
                macro.play_sound("content://settings/system/notification_sound")
                macro.report(macro.capture_screenshot())
                macro.send_intent("example.ACTION", broadcast=True, extras={"round": 3, "ready": True})
            macro.start_routine("Work", work)
        """, bridge)
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["False"], output.messages)
        self.assertEqual(["write_text", "system_action", "external_action", "notify", "play_sound",
                          "capture_screenshot", "send_intent"], [op for op, _ in bridge.requests])
        self.assertEqual({"text": "Hello", "validate": True}, bridge.requests[0][1])
        self.assertEqual({"round": 3, "ready": True}, bridge.requests[-1][1]["extras"])
        self.assertIsNone(bridge.requests[5][1]["folder_uri"])
        self.assertEqual({}, bridge.pending)

    def test_invalid_device_configuration_never_reaches_android(self):
        calls = ("macro.system_action('restart')", "macro.write_text('hello', validate=1)",
                 "macro.notify('title', 'body', importance=5)", "macro.play_sound('')",
                 "macro.external_action('')", "macro.send_intent('event', extras={'items': []})",
                 "macro.send_intent('event', extras={'large': 2 ** 80})")
        for call in calls:
            with self.subTest(call=call):
                result, output, bridge = self.run_program(
                    "def work():\n    with macro.execution_group('Work'):\n        " + call +
                    "\nmacro.start_routine('Work', work)\n")
                self.assertEqual("error", result["status"])
                self.assertTrue(output.errors)
                self.assertEqual([], bridge.requests)

    def test_system_requests_and_text_rejection_remain_explicit_results_for_authored_recovery(self):
        bridge = Bridge(lambda operation, payload: {"completed": False if operation == "write_text" else
            payload["action"] not in ("lock_screen", "screenshot")})
        result, output, bridge = self.run_program("""
            def work():
                if not macro.write_text("Hello", validate=True):
                    macro.report("Text input was not accepted")
                for action in ("back", "home", "recent_apps", "notifications", "quick_settings",
                               "power_dialog", "lock_screen", "screenshot"):
                    macro.report((action, macro.system_action(action)))
            macro.start_routine("Work", work)
        """, bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual("Text input was not accepted", output.messages[0])
        self.assertEqual(["('lock_screen', False)", "('screenshot', False)"], output.messages[-2:])
        self.assertEqual(9, len(bridge.requests))
        self.assertEqual(["write_text"] + ["system_action"] * 8, [operation for operation, _ in bridge.requests])
        self.assertEqual({"action": "screenshot"}, bridge.requests[-1][1])

    def test_malformed_device_reply_is_an_error_instead_of_success(self):
        result, output, _ = self.run_program("""
            def work():
                with macro.execution_group("Work"):
                    macro.system_action("home")
            macro.start_routine("Work", work)
        """, Bridge(lambda operation, payload: {"completed": "true"}))
        self.assertEqual("error", result["status"])
        self.assertTrue(output.errors)

    def test_real_python_functions_classes_collections_and_lambdas(self):
        result, output, _ = self.run_program('''
            # The source is executed as ordinary Python, including imports.
            from __future__ import annotations
            from collections import Counter
            from dataclasses import dataclass
            @dataclass
            class Reward:
                values: list[int]
                def total(self):
                    return sum(map(lambda item: item * 2, self.values))
            def helper():
                return Reward([1, 2, 3]).total() + Counter("aba")["a"]
            def battle():
                macro.report(f"Reward {helper()}")
                macro.report(__file__)
            macro.start_routine("Battle", battle)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual(["Reward 14", "macro://test-owned-macro/7"], output.messages)
        self.assertEqual([], output.errors)

    def test_peer_routines_reuse_a_function_with_independent_arguments_defaults_and_locals(self):
        result, output, bridge = self.run_program('''
            import threading
            arrived = {"First": threading.Event(), "Second": threading.Event()}
            def sequence(label, start, count=2, *, step=3):
                values = [start]
                arrived[label].set()
                other = "Second" if label == "First" else "First"
                if not macro.wait_for(arrived[other].is_set, timeout=1):
                    raise AssertionError("The other caller never entered the helper")
                for _ in range(count):
                    values.append(values[-1] + step)
                return values
            def first():
                values = sequence("First", 1)
                assert values == [1, 4, 7]
                macro.report(f"First: {values}")
            def second():
                values = sequence("Second", 10, count=1, step=5)
                assert values == [10, 15]
                macro.report(f"Second: {values}")
            macro.start_routine("First", first)
            macro.start_routine("Second", second)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "First", "status": "completed"},
                          {"name": "Second", "status": "completed"}], result["routines"])
        self.assertCountEqual(["First: [1, 4, 7]", "Second: [10, 15]"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual([], bridge.requests)

    def test_function_return_is_an_ordinary_value_and_does_not_launch_managed_work(self):
        result, output, bridge = self.run_program('''
            def action():
                raise AssertionError("Returning a function must not execute it")
            def reusable():
                return action
            def play():
                returned = reusable()
                assert returned is action
                macro.report("The caller received the function unchanged")
                return returned
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Play", "status": "completed"}], result["routines"])
        self.assertEqual(["The caller received the function unchanged"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual([], bridge.requests)

    def test_cancelled_group_unwinds_nested_function_calls_and_preserves_caller_progress(self):
        result, output, bridge = self.run_program('''
            import threading
            helper_started = threading.Event()
            inner_finished = threading.Event()
            outer_finished = threading.Event()
            recovery_finished = threading.Event()
            def inner(progress):
                try:
                    helper_started.set()
                    macro.sleep(30)
                    raise AssertionError("A cancelled helper continued")
                finally:
                    inner_finished.set()
                return progress + 1
            def outer(progress):
                try:
                    return inner(progress)
                finally:
                    outer_finished.set()
            def battle():
                progress = 1
                try:
                    with macro.execution_group("Battle"):
                        progress = outer(progress)
                        raise AssertionError("The cancelled group returned normally")
                except macro.GroupCancelled:
                    assert progress == 1
                    assert inner_finished.is_set() and outer_finished.is_set()
                    macro.report("Nested helpers unwound; progress retained: 1")
                if not macro.wait_for(recovery_finished.is_set, timeout=1):
                    raise AssertionError("Recovery did not finish")
                macro.report(f"Caller continued with progress: {progress}")
            def recovery():
                if not macro.wait_for(helper_started.is_set, timeout=1):
                    raise AssertionError("The nested helper never started")
                with macro.execution_group("Recovery", policy="cancel"):
                    assert inner_finished.is_set() and outer_finished.is_set()
                recovery_finished.set()
            macro.start_routine("Battle", battle)
            macro.start_routine("Recovery", recovery)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Battle", "status": "completed"},
                          {"name": "Recovery", "status": "completed"}], result["routines"])
        self.assertEqual(["Nested helpers unwound; progress retained: 1",
                          "Caller continued with progress: 1"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual([], bridge.requests)

    def test_wrong_function_arity_is_contained_and_cleanly_stops_an_independent_peer(self):
        result, output, bridge = self.run_program('''
            import threading
            watcher_started = threading.Event()
            def watcher():
                watcher_started.set()
                while True:
                    macro.sleep(0.01)
            def reusable(required):
                raise AssertionError("A helper with missing arguments must not execute")
            def play():
                if not macro.wait_for(watcher_started.is_set, timeout=1):
                    raise AssertionError("Watcher did not start")
                reusable()
                macro.report("A failed helper returned")
            macro.start_routine("Watcher", watcher)
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("error", result["status"])
        self.assertEqual({"Watcher": "stopped", "Play": "error"},
                         {item["name"]: item["status"] for item in result["routines"]})
        self.assertEqual([], output.messages)
        self.assertEqual(1, len(output.errors))
        self.assertIn("TypeError", output.errors[0])
        self.assertIn("reusable() missing 1 required positional argument: 'required'", output.errors[0])
        self.assertNotIn("A helper with missing arguments must not execute", output.errors[0])
        self.assertEqual([], bridge.requests)

    def test_peer_and_owned_calls_forward_name_and_function_keywords_to_the_authored_body(self):
        result, output, bridge = self.run_program('''
            def reusable(name, function):
                macro.report(f"{name}: {function}")
                return function
            def play():
                with macro.execution_group("Owner"):
                    child = macro.parallel("Owned helper", reusable,
                                           name="Child argument", function="Child value")
                assert child.status == "completed"
                macro.report("Owned helper joined")
            macro.start_routine("Peer helper", reusable,
                                name="Peer argument", function="Peer value")
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Peer helper", "status": "completed"},
                          {"name": "Play", "status": "completed"}], result["routines"])
        self.assertCountEqual(["Peer argument: Peer value", "Child argument: Child value",
                               "Owned helper joined"], output.messages)
        self.assertLess(output.messages.index("Child argument: Child value"),
                        output.messages.index("Owned helper joined"))
        self.assertEqual([], output.errors)
        self.assertEqual([], bridge.requests)

    def test_visual_function_call_value_and_return_templates_execute_as_ordinary_python(self):
        source = ""

        def insert(block, template):
            nonlocal source
            analysis = json.loads(analyze_source(source))
            edit = json.loads(apply_structure(source, json.dumps({
                "revision": analysis["revision"], "operation": "insert",
                "block_id": block, "before_statement_id": None, "template": template,
            })))
            self.assertTrue(edit["applied"], edit["rejection"])
            source = edit["analysis"]["source"]

        insert("statement", {"kind": "function", "name": "reusable", "parameters": [
            {"name": "value", "default": {"kind": "int", "value": 9}},
        ]})
        insert("statement/0/body", {"kind": "return", "value": {"kind": "reference", "name": "value"}})
        insert("statement", {"kind": "function", "name": "play"})
        insert("statement/1/body", {"kind": "assign", "name": "default_result", "value": {
            "kind": "function_call", "name": "reusable",
        }})
        insert("statement/1/body", {"kind": "assign", "name": "keyword_result", "value": {
            "kind": "function_call", "name": "reusable", "arguments": [
                {"name": "value", "value": {"kind": "int", "value": 4}},
            ],
        }})
        insert("statement/1/body", {"kind": "report_value", "value": {
            "kind": "reference", "name": "default_result",
        }})
        insert("statement/1/body", {"kind": "report_value", "value": {
            "kind": "reference", "name": "keyword_result",
        }})
        insert("statement/1/body", {"kind": "return"})
        insert("statement/1/body", {"kind": "report", "text": "After Return must not run"})
        insert("statement", {"kind": "start_routine", "name": "play", "label": "Play"})

        result, output, bridge = self.run_program(source)
        self.assertEqual("completed", result["status"])
        self.assertEqual([{"name": "Play", "status": "completed"}], result["routines"])
        self.assertEqual(["9", "4"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual([], bridge.requests)

    def test_only_explicit_peers_start_and_both_finish(self):
        result, output, _ = self.run_program('''
            import threading
            ready = threading.Event()
            def unused():
                raise AssertionError("Not a startup routine")
            def first():
                if not ready.wait(1):
                    raise AssertionError("The second peer never started")
                macro.report("Both peers ran")
            def second():
                ready.set()
            macro.start_routine("First", first)
            macro.start_routine("Second", second)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual(["First", "Second"], [item["name"] for item in result["routines"]])
        self.assertEqual(["Both peers ran"], output.messages)
        self.assertEqual([], output.errors)

    def test_fresh_owned_detection_and_automatic_grouped_tap(self):
        def reply(operation, payload):
            if operation == "detect_image":
                self.assertEqual("owned-ready", payload["target"])
                return {"match": {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            return {"completed": True}
        result, output, bridge = self.run_program('''
            def play():
                first = macro.wait_for(lambda: macro.detect_image("owned-ready"), timeout=0.1)
                fresh = None
                def current_screen():
                    nonlocal fresh
                    fresh = macro.detect_image("owned-ready")
                    return fresh
                with macro.execution_group("Navigate", entry_check=current_screen) as group:
                    if group.allowed:
                        macro.tap(fresh["x"], fresh["y"])
                macro.report(first["x"])
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual(["detect_image", "detect_image", "tap"], [operation for operation, _ in bridge.requests])
        self.assertEqual(["42"], output.messages)
        self.assertEqual([], output.errors)

    def test_image_threshold_override_preserves_fresh_group_matches_and_normal_wait_timeouts(self):
        ready_checks = 0

        def reply(operation, payload):
            nonlocal ready_checks
            if operation == "detect_image":
                if payload["target"] == "owned-done":
                    self.assertEqual({"target": "owned-done", "threshold": 1}, payload)
                    return {"match": None}
                ready_checks += 1
                self.assertEqual({"target": "owned-ready"} if ready_checks == 1 else {
                    "target": "owned-ready", "threshold": 20}, payload)
                return {"match": {"x": 10 if ready_checks == 1 else 42, "y": 20,
                                  "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 42.0, "y": 20.0}, payload)
            return {"completed": True}

        result, output, bridge = self.run_program('''
            def play():
                earlier = macro.wait_for(lambda: macro.detect_image("owned-ready"), timeout=0.1)
                with macro.execution_group("Fresh threshold match", entry_check=lambda:
                                           macro.detect_image("owned-ready", threshold=20)) as group:
                    if group.allowed:
                        macro.tap(group.entry_result["x"], group.entry_result["y"])
                missing = macro.wait_for(lambda: macro.detect_image("owned-done", threshold=1), timeout=0)
                macro.report(f"earlier={earlier['x']}; missing={missing}")
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["earlier=10; missing=None"], output.messages)
        self.assertEqual([
            ("detect_image", {"target": "owned-ready"}),
            ("detect_image", {"target": "owned-ready", "threshold": 20}),
            ("tap", {"x": 42.0, "y": 20.0}),
            ("detect_image", {"target": "owned-done", "threshold": 1}),
        ], bridge.requests)

    def test_authored_invalid_image_threshold_is_a_clear_error_before_host_dispatch(self):
        for threshold in ("True", "8.0", '"8"', "0", "21"):
            with self.subTest(threshold=threshold):
                result, output, bridge = self.run_program(f'''
                    def play():
                        macro.detect_image("owned-ready", threshold={threshold})
                    macro.start_routine("Play", play)
                ''')
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertEqual(1, len(output.errors))
                self.assertIn("integer from 1 to 20", output.errors[0])

    def test_combined_image_condition_uses_plain_nested_logic_and_returns_named_matches(self):
        expected_images = {
            "start": {"target": "owned-ready"},
            "ready": {"target": "owned-ready", "threshold": 3},
            "done": {"target": "owned-done", "threshold": 20},
        }
        ready = {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}

        def reply(operation, payload):
            self.assertEqual("detect_images", operation)
            self.assertEqual({"images": expected_images}, payload)
            return {"matches": {"start": None, "ready": ready, "done": None}}

        result, output, bridge = self.run_program('''
            def play():
                observed = macro.check_images({
                    "start": {"target": "owned-ready"},
                    "ready": {"target": "owned-ready", "threshold": 3},
                    "done": {"target": "owned-done", "threshold": 20},
                }, lambda found: (found["start"] or found["ready"]) and not found["done"])
                assert set(observed) == {"start", "ready", "done"}
                assert observed["start"] is None and observed["done"] is None
                macro.report(observed["ready"]["x"])
                editable = dict(observed["ready"])
                editable["x"] = 12
                assert observed["ready"].center.x == 42
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["42"], output.messages)
        self.assertEqual(42, ready["x"], "Editing a local copy must not alter the host observation")
        self.assertEqual(1, len(bridge.requests))

    def test_combined_wait_does_not_remember_matches_from_different_frames(self):
        checks = 0
        ready = {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}

        def reply(operation, payload):
            nonlocal checks
            checks += 1
            self.assertEqual("detect_images", operation)
            self.assertEqual({"images": {
                "start": {"target": "owned-ready"},
                "ready": {"target": "owned-done"},
            }}, payload)
            return {"matches": {"start": ready if checks % 2 else None,
                                "ready": None if checks % 2 else ready}}

        result, output, bridge = self.run_program('''
            def current_screen():
                return macro.check_images({
                    "start": {"target": "owned-ready"},
                    "ready": {"target": "owned-done"},
                }, lambda found: found["start"] and found["ready"])
            def play():
                observed = macro.wait_for(current_screen, timeout=0.1, poll_interval=0.001)
                assert observed is None, "Separate screens must not combine into a successful AND"
                macro.report("One shared timeout; no remembered matches")
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["One shared timeout; no remembered matches"], output.messages)
        self.assertGreaterEqual(len(bridge.requests), 2)

    def test_combined_wait_succeeds_only_when_all_images_share_a_later_batch(self):
        checks = 0
        ready = {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}

        def reply(operation, payload):
            nonlocal checks
            checks += 1
            self.assertEqual("detect_images", operation)
            return {"matches": {
                "start": ready if checks != 2 else None,
                "ready": ready if checks != 1 else None,
            }}

        result, output, bridge = self.run_program('''
            def current_screen():
                return macro.check_images({
                    "start": {"target": "owned-ready"},
                    "ready": {"target": "owned-done"},
                }, lambda found: found["start"] and found["ready"])
            def play():
                observed = macro.wait_for(current_screen, timeout=0.1, poll_interval=0.001)
                assert observed["start"] and observed["ready"]
                macro.report("Both visible together")
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Both visible together"], output.messages)
        self.assertEqual(3, len(bridge.requests))

    def test_combined_negative_only_success_returns_absence_without_invented_coordinates(self):
        result, output, bridge = self.run_program('''
            def play():
                observed = macro.check_images({
                    "done": {"target": "owned-done"},
                }, lambda found: not found["done"])
                assert observed == {"done": None}
                macro.report("Done is absent")
            macro.start_routine("Play", play)
        ''', Bridge(lambda operation, payload: {"matches": {"done": None}}))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["Done is absent"], output.messages)
        self.assertEqual([("detect_images", {"images": {"done": {"target": "owned-done"}}})],
                         bridge.requests)

    def test_combined_group_entry_uses_fresh_named_match_and_retains_earlier_local(self):
        checks = 0

        def reply(operation, payload):
            nonlocal checks
            if operation == "detect_images":
                checks += 1
                self.assertEqual({"images": {
                    "ready": {"target": "owned-ready", "threshold": 3},
                    "done": {"target": "owned-done"},
                }}, payload)
                return {"matches": {"ready": {
                    "x": 10 if checks == 1 else 42, "y": 67,
                    "frameWidth": 100, "frameHeight": 200,
                }, "done": None}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            return {"completed": True}

        result, output, bridge = self.run_program('''
            def current_screen():
                return macro.check_images({
                    "ready": {"target": "owned-ready", "threshold": 3},
                    "done": {"target": "owned-done"},
                }, lambda found: found["ready"] and not found["done"])
            def play():
                earlier = macro.wait_for(current_screen, timeout=0.1)
                with macro.execution_group("Navigate", entry_check=current_screen) as group:
                    if group.allowed:
                        fresh = group.entry_result["ready"]
                        macro.tap(fresh["x"], fresh["y"])
                macro.report(earlier["ready"]["x"])
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["10"], output.messages)
        self.assertEqual(["detect_images", "detect_images", "tap"],
                         [operation for operation, _ in bridge.requests])

    def test_combined_group_skips_if_condition_disappears_before_admission(self):
        checks = 0

        def reply(operation, payload):
            nonlocal checks
            checks += 1
            self.assertEqual("detect_images", operation, "A skipped activation must not tap")
            ready = {"x": 10, "y": 20, "frameWidth": 100, "frameHeight": 200}
            return {"matches": {"ready": ready if checks == 1 else None}}

        result, output, bridge = self.run_program('''
            def current_screen():
                return macro.check_images({"ready": {"target": "owned-ready"}},
                                          lambda found: found["ready"])
            def play():
                earlier = macro.check_images({"ready": {"target": "owned-ready"}},
                                             lambda found: found["ready"])
                with macro.execution_group("Navigate", entry_check=current_screen) as group:
                    if group.allowed:
                        raise AssertionError("A vanished entry condition was admitted")
                    else:
                        assert group.entry_result is None
                macro.report(earlier["ready"]["x"])
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["10"], output.messages)
        self.assertEqual(2, len(bridge.requests))

    def test_authored_invalid_combined_image_request_fails_before_host_dispatch(self):
        cases = (
            '{}',
            '{"ready": {"target": "owned-ready"}, "unknown": {"target": "foreign"}}',
            '{"ready": {"target": "owned-ready", "threshold": True}}',
            '{"ready": {"target": "owned-ready", "threshold": 3.0}}',
            '{"ready": {"target": "owned-ready", "threshold": None}}',
            '{"ready": {"target": "owned-ready", "threshold": 0}}',
            '{"ready": {"target": "owned-ready", "timeout": 1}}',
            '{"ready": "owned-ready"}',
            '{"": {"target": "owned-ready"}}',
            '{str(index): {"target": "owned-ready"} for index in range(65)}',
        )
        for images in cases:
            with self.subTest(images=images):
                result, output, bridge = self.run_program(f'''
                    def play():
                        macro.check_images({images}, lambda found: True)
                    macro.start_routine("Play", play)
                ''')
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertEqual(1, len(output.errors))
        result, output, bridge = self.run_program('''
            def play():
                macro.check_images({"ready": {"target": "owned-ready"}}, True)
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("error", result["status"])
        self.assertEqual([], bridge.requests)
        self.assertIn("must be callable", output.errors[0])

    def test_combined_host_error_does_not_become_an_ordinary_wait_timeout(self):
        class FailedBridge(Bridge):
            def submit(self, operation, payload):
                self.requests.append((operation, json.loads(payload)))
                self.pending[1] = json.dumps({"status": "error", "message": "Screen capture unavailable"})
                return 1

        result, output, bridge = self.run_program('''
            def play():
                observed = macro.wait_for(lambda: macro.check_images({
                    "ready": {"target": "owned-ready"},
                }, lambda found: found["ready"]), timeout=0)
                if observed is None:
                    macro.report("Ordinary timeout")
            macro.start_routine("Play", play)
        ''', FailedBridge())
        self.assertEqual("error", result["status"])
        self.assertEqual([], output.messages)
        self.assertEqual(1, len(output.errors))
        self.assertIn("Screen capture unavailable", output.errors[0])
        self.assertEqual(1, len(bridge.requests))

    def test_combined_predicate_cannot_return_unexecuted_async_or_generator_work(self):
        definitions = (
            ('async def condition(found):\n    return True', 0),
            ('def condition(found):\n    yield True', 0),
            ('async def condition(found):\n    yield True', 0),
            ('class Deferred:\n    def __await__(self):\n        yield True\n'
             'def condition(found):\n    return Deferred()', 1),
        )
        for definition, expected_requests in definitions:
            with self.subTest(definition=definition):
                source = definition + '''
def play():
    macro.check_images({"ready": {"target": "owned-ready"}}, condition)
    macro.report("Unexecuted work was accepted")
macro.start_routine("Play", play)
'''
                result, output, bridge = self.run_program(
                    source, Bridge(lambda operation, payload: {"matches": {"ready": None}}),
                )
                self.assertEqual("error", result["status"])
                self.assertEqual([], output.messages)
                self.assertEqual(1, len(output.errors))
                self.assertIn("synchronously", output.errors[0])
                self.assertEqual(expected_requests, len(bridge.requests))

    def test_checks_waits_and_entry_checks_never_accept_unexecuted_deferred_conditions(self):
        definitions = (
            'async def condition():\n    macro.report("Deferred body ran")\n    return True',
            'def condition():\n    macro.report("Deferred body ran")\n    yield True',
            'async def condition():\n    macro.report("Deferred body ran")\n    yield True',
            'class Deferred:\n    def __await__(self):\n        macro.report("Deferred body ran")\n        yield True\n'
            'def condition():\n    return Deferred()',
            'async def deferred():\n    macro.report("Deferred body ran")\n    return True\n'
            'def condition():\n    return deferred()',
        )
        operations = (
            'macro.check(condition)',
            'macro.wait_for(condition, timeout=0)',
            'with macro.execution_group("Entry", entry_check=condition):\n        macro.tap(10, 20)',
        )
        for definition in definitions:
            for operation in operations:
                with self.subTest(definition=definition, operation=operation):
                    source = definition + '\ndef play():\n    ' + operation + '\n    macro.report("Invalid condition accepted")\n'
                    source += 'macro.start_routine("Play", play)\n'
                    result, output, bridge = self.run_program(source)
                    self.assertEqual("error", result["status"])
                    self.assertEqual([], output.messages)
                    self.assertEqual([], bridge.requests)
                    self.assertEqual(1, len(output.errors))
                    self.assertIn("synchronously", output.errors[0])

    def test_prepared_fresh_match_proof_taps_the_entry_match_and_observes_done(self):
        ready_checks = 0
        tapped = False

        def reply(operation, payload):
            nonlocal ready_checks, tapped
            if operation == "detect_image":
                if payload["target"] == "ready":
                    ready_checks += 1
                    # The target moved between the initial wait and admission. The
                    # exact bundled specimen must tap the admitted observation.
                    x, y = (10, 20) if ready_checks == 1 else (42, 67)
                    return {"match": {"x": x, "y": y, "frameWidth": 100, "frameHeight": 200}}
                self.assertEqual("done", payload["target"])
                self.assertTrue(tapped, "Done must be checked after the actual tap")
                return {"match": {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program(FRESH_MATCH_SOURCE, Bridge(reply), {
            "id": "fresh-match-proof", "revision": 1, "name": "Fresh match proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual(["Fresh match proof passed: Ready -> Done"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual(["detect_image", "detect_image", "tap", "detect_image"],
                         [operation for operation, _ in bridge.requests])
        self.assertEqual(2, ready_checks)

        # The prepared specimen also remains readable by the same visual editor:
        # its tap is offered an entry match only in the positive allowed branch.
        analysis = json.loads(analyze_source(FRESH_MATCH_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])
        routine_body = analysis["statements"][0]["blocks"][0]
        ready_body = routine_body["statements"][0]["blocks"][0]
        group_body = ready_body["statements"][0]["blocks"][0]
        allowed, skipped = group_body["statements"][0]["blocks"]
        self.assertEqual([{"binding": "_macrion_group_1", "target_id": "ready", "label": "Tap Ready"}],
                         allowed["image_results"])
        self.assertEqual([], skipped["image_results"])

    def test_prepared_proof_skips_activation_if_ready_disappears_before_entry(self):
        ready_checks = 0

        def reply(operation, payload):
            nonlocal ready_checks
            self.assertEqual("detect_image", operation, "A rejected activation must not tap")
            self.assertEqual("ready", payload["target"])
            ready_checks += 1
            return {"match": {"x": 10, "y": 20, "frameWidth": 100, "frameHeight": 200}
                    if ready_checks == 1 else None}

        result, output, bridge = self.run_program(FRESH_MATCH_SOURCE, Bridge(reply), {
            "id": "fresh-match-proof", "revision": 1, "name": "Fresh match proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual(["Ready disappeared before execution; activation skipped"], output.messages)
        self.assertEqual([], output.errors)
        self.assertEqual(2, len(bridge.requests))

    def test_prepared_recovery_cancels_owned_work_retains_progress_and_stops_the_watcher(self):
        tapped = False

        def reply(operation, payload):
            nonlocal tapped
            if operation == "detect_image":
                self.assertIn(payload["target"], ("ready", "done"))
                self.assertEqual(payload["target"] == "done", tapped)
                return {"match": {"x": 42, "y": 67, "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program(RECOVERY_SOURCE, Bridge(reply), {
            "id": "recovery-proof", "revision": 1, "name": "Cancellation recovery proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("stopped", result["status"])
        self.assertEqual({"Independent watcher": "stopped", "Battle": "completed", "Recovery": "stopped"},
                         {item["name"]: item["status"] for item in result["routines"]})
        self.assertEqual([], output.errors)
        self.assertCountEqual([
            "Battle cancellation handled; progress retained: 1",
            "Owned attack loop drained before recovery",
            "Battle resumed with retained progress",
            "Recovery proof passed: progress retained; Ready -> Done; stopping watcher",
        ], output.messages)
        self.assertEqual("Recovery proof passed: progress retained; Ready -> Done; stopping watcher",
                         output.messages[-1])
        self.assertEqual(["detect_image", "tap", "detect_image"],
                         [operation for operation, _ in bridge.requests])
        analysis = json.loads(analyze_source(RECOVERY_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_prepared_recovery_clear_entry_failure_stops_peers_without_reporting_success(self):
        result, output, bridge = self.run_program(RECOVERY_SOURCE, Bridge(), {
            "id": "recovery-proof", "revision": 1, "name": "Cancellation recovery proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("error", result["status"])
        self.assertEqual(1, len(output.errors))
        self.assertIn("Ready was absent at recovery admission", output.errors[0])
        self.assertEqual([("detect_image", {"target": "ready"})], bridge.requests)
        self.assertFalse(any(message.startswith("Recovery proof passed") for message in output.messages))
        statuses = {item["name"]: item["status"] for item in result["routines"]}
        self.assertEqual("error", statuses["Recovery"])
        self.assertEqual("stopped", statuses["Independent watcher"])
        self.assertIn(statuses["Battle"], ("stopped", "cancelled"))

    def test_prepared_wait_results_retain_earlier_observation_and_take_the_timeout_branch(self):
        tapped = False
        ready_checks = 0
        earlier = {"x": 10, "y": 20, "frameWidth": 100, "frameHeight": 200}
        admitted = dict(earlier, x=42, y=67)

        def reply(operation, payload):
            nonlocal tapped, ready_checks
            if operation == "detect_image":
                if payload["target"] == "ready":
                    ready_checks += 1
                    return {"match": None if tapped else earlier if ready_checks == 1 else admitted}
                self.assertEqual("done", payload["target"])
                self.assertTrue(tapped)
                return {"match": admitted}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 42.0, "y": 67.0}, payload)
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program(WAIT_RESULT_SOURCE, Bridge(reply), {
            "id": "wait-result-proof", "revision": 1, "name": "Named wait result proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual([
            "Ready observation saved in a variable",
            "Standalone Done wait returned a match",
            "Absent Ready followed the timeout branch",
            "None",
            "Earlier Ready observation is unchanged",
            str(earlier),
            "Wait result proof passed: retained observation; Ready -> Done; normal timeout",
        ], output.messages)
        self.assertEqual(["detect_image", "detect_image", "tap", "detect_image"],
                         [operation for operation, _ in bridge.requests[:4]])
        self.assertGreaterEqual(ready_checks, 3)
        self.assertTrue(all(request == ("detect_image", {"target": "ready"})
                            for request in bridge.requests[4:]))
        analysis = json.loads(analyze_source(WAIT_RESULT_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_prepared_wait_results_entry_failure_does_not_take_timeout_or_success_paths(self):
        detections = 0

        def reply(operation, payload):
            nonlocal detections
            self.assertEqual(("detect_image", {"target": "ready"}), (operation, payload))
            detections += 1
            return {"match": {"x": 10, "y": 20, "frameWidth": 100, "frameHeight": 200}
                    if detections == 1 else None}

        result, output, bridge = self.run_program(WAIT_RESULT_SOURCE, Bridge(reply), {
            "id": "wait-result-proof", "revision": 1, "name": "Named wait result proof",
            "targets": ["ready", "done"], "settings": {},
        })
        self.assertEqual("error", result["status"])
        self.assertEqual(1, len(output.errors))
        self.assertIn("Ready disappeared before the fresh tap", output.errors[0])
        self.assertEqual(["Ready observation saved in a variable"], output.messages)
        self.assertEqual(2, len(bridge.requests))

    def test_authored_tap_can_explicitly_use_an_earlier_observation(self):
        checks = 0

        def reply(operation, payload):
            nonlocal checks
            if operation == "detect_image":
                self.assertEqual("owned-ready", payload["target"])
                checks += 1
                return {"match": {"x": 10 if checks == 1 else 42, "y": 20,
                                  "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 10.0, "y": 20.0}, payload)
            return {"completed": True}

        result, output, bridge = self.run_program('''
            def play():
                observed = macro.wait_for(lambda: macro.detect_image("owned-ready"), timeout=0.1)
                if observed:
                    with macro.execution_group("Respond to the past observation",
                                               entry_check=lambda: macro.detect_image("owned-ready")) as group:
                        if group.allowed:
                            macro.tap(observed['x'], observed['y'])
                    macro.report(observed['x'])
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual(["10"], output.messages)
        self.assertEqual(["detect_image", "detect_image", "tap"],
                         [operation for operation, _ in bridge.requests])

    def test_prepared_live_settings_reads_new_typed_values_without_rewriting_copied_locals(self):
        defaults = {"battle_count": 1, "settle_seconds": 0.5, "proof_message": "Original", "continue_run": False}
        selected = dict(defaults)
        gate_reads = 0
        ready_checks = 0
        tapped = False

        def reply(operation, payload):
            nonlocal gate_reads, ready_checks, tapped
            if operation == "read_setting":
                key = payload["key"]
                if key == "continue_run":
                    gate_reads += 1
                    if gate_reads == 2:
                        selected.update(battle_count=2, settle_seconds=0.25, proof_message="Updated", continue_run=True)
                return {"value": selected[key]}
            if operation == "detect_image":
                if payload["target"] == "ready":
                    ready_checks += 1
                    # The panel initially covers Ready; waiting must allow its close.
                    return {"match": None if ready_checks == 1 else {
                        "x": 42 if ready_checks == 2 else 64, "y": 67, "frameWidth": 100, "frameHeight": 200}}
                self.assertEqual("done", payload["target"])
                self.assertTrue(tapped)
                return {"match": {"x": 64, "y": 67, "frameWidth": 100, "frameHeight": 200}}
            self.assertEqual("tap", operation)
            self.assertEqual({"x": 64.0, "y": 67.0}, payload)
            tapped = True
            return {"completed": True}

        result, output, bridge = self.run_program(LIVE_SETTINGS_SOURCE, Bridge(reply), {
            "id": "live-settings-proof", "revision": 1, "name": "Typed live settings proof",
            "targets": ["ready", "done"], "settings": defaults,
        })
        self.assertEqual("completed", result["status"])
        self.assertEqual([], output.errors)
        self.assertEqual([
            "Copied settings: count=1; delay=0.5; message=Original; continue=False",
            "Edit toolbar Settings, enable Continue proof, save changes and close Settings.",
            "Later reads: count=2; delay=0.25; message=Updated",
            "Copied locals retained: count=1; delay=0.5; message=Original; continue=False",
            "Updated",
            "Live settings proof passed: later reads updated; copied locals retained; Ready -> Done",
        ], output.messages)
        self.assertEqual(defaults, {"battle_count": 1, "settle_seconds": 0.5, "proof_message": "Original", "continue_run": False})
        self.assertEqual(2, gate_reads)
        self.assertEqual(3, ready_checks)
        self.assertEqual(1, sum(operation == "tap" for operation, _ in bridge.requests))
        analysis = json.loads(analyze_source(LIVE_SETTINGS_SOURCE))
        self.assertTrue(analysis["valid"], analysis["diagnostics"])

    def test_prepared_live_settings_contains_a_wrong_type_as_a_run_error(self):
        defaults = {"battle_count": 1, "settle_seconds": 0.5, "proof_message": "Original", "continue_run": False}
        gate_reads = 0

        def reply(operation, payload):
            nonlocal gate_reads
            self.assertEqual("read_setting", operation)
            key = payload["key"]
            if key == "continue_run":
                gate_reads += 1
                if gate_reads == 2:
                    return {"value": "incorrect Boolean type"}
            return {"value": defaults[key]}

        result, output, bridge = self.run_program(LIVE_SETTINGS_SOURCE, Bridge(reply), {
            "id": "live-settings-proof", "revision": 1, "name": "Typed live settings proof",
            "targets": ["ready", "done"], "settings": defaults,
        })
        self.assertEqual("error", result["status"])
        self.assertEqual(1, len(output.errors))
        self.assertIn("invalid value for setting 'continue_run'", output.errors[0])
        self.assertEqual(5, len(bridge.requests))
        self.assertFalse(any(message.startswith("Live settings proof passed") for message in output.messages))

    def test_later_setting_reads_update_while_copied_local_stays(self):
        values = iter((1, 4))
        def reply(operation, payload):
            self.assertEqual("read_setting", operation)
            self.assertEqual({"key": "count"}, payload)
            return {"value": next(values)}
        result, output, bridge = self.run_program('''
            def play():
                copied = macro.setting("count")
                later = macro.setting("count")
                macro.report(f"{copied}/{later}")
            macro.start_routine("Play", play)
        ''', Bridge(reply))
        self.assertEqual("completed", result["status"])
        self.assertEqual(["1/4"], output.messages)
        self.assertEqual(2, len(bridge.requests))
        self.assertEqual([], output.errors)

    def test_unknown_owned_target_or_setting_fails_without_host_request(self):
        for call in ('macro.detect_image("foreign")', 'macro.setting("foreign")'):
            with self.subTest(call=call):
                result, output, bridge = self.run_program(f'''
                    def play():
                        {call}
                    macro.start_routine("Play", play)
                ''')
                self.assertEqual("error", result["status"])
                self.assertEqual([], bridge.requests)
                self.assertEqual(1, len(output.errors))

    def test_absent_target_is_an_authored_false_branch(self):
        result, output, _ = self.run_program('''
            def play():
                if macro.wait_for(lambda: macro.detect_image("owned-ready"), timeout=0):
                    raise AssertionError("An absent match became true")
                else:
                    macro.report("Ordinary timeout")
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("completed", result["status"])
        self.assertEqual(["Ordinary timeout"], output.messages)
        self.assertEqual([], output.errors)

    def test_malformed_or_wrong_type_live_setting_is_a_run_error(self):
        for value in ({}, {"value": False}, {"value": []}, {"value": float("nan")}):
            with self.subTest(value=value):
                result, output, _ = self.run_program('''
                    def play():
                        macro.setting("count")
                    macro.start_routine("Play", play)
                ''', Bridge(lambda operation, payload: value))
                self.assertEqual("error", result["status"])
                self.assertEqual(1, len(output.errors))

    def test_standalone_gestures_dispatch_without_an_explicit_group(self):
        for gesture in ("macro.tap(1, 2)", "macro.tap(1, 2, duration=1.0)",
                        "macro.swipe(1, 2, 3, 4, duration=0.6)"):
            with self.subTest(gesture=gesture):
                bridge = Bridge(lambda operation, payload: {"completed": True})
                result, output, bridge = self.run_program(f'''
                    def play():
                        assert {gesture}
                    macro.start_routine("Play", play)
                ''', bridge)
                self.assertEqual("completed", result["status"])
                self.assertEqual([], output.errors)
                self.assertEqual(["swipe" if "swipe" in gesture else "tap"], [op for op, _ in bridge.requests])
                self.assertEqual({}, bridge.pending)

    def test_authored_repeat_options_work_without_imports_and_keep_durations_separate(self):
        bridge = Bridge(lambda operation, payload: {"completed": True})
        result, output, bridge = self.run_program('''
            def play():
                assert macro.tap(10, 20, duration=0.08, repeat=2, delay_before=0, delay_after=0)
                assert macro.swipe(10, 20, 30, 40, duration=0.3, repeat=2, delay_after=0)
                assert macro.gesture("collect_reward", repeat=2, delay_after=0)
            macro.start_routine("Play", play)
        ''', bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual(["tap", "tap", "swipe", "swipe", "gesture", "gesture"],
                         [op for op, _ in bridge.requests])
        self.assertEqual([80, 80, 300, 300], [payload["durationMs"] for _, payload in bridge.requests[:4]])
        self.assertEqual({}, bridge.pending)

    def test_syntax_error_is_reported_with_saved_filename_and_line(self):
        result, output, bridge = self.run_program("def play(:\n    pass\n")
        self.assertEqual("error", result["status"])
        self.assertEqual([], bridge.requests)
        self.assertEqual(1, len(output.errors))
        self.assertIn("macro://test-owned-macro/7", output.errors[0])
        self.assertIn("line 1", output.errors[0])

    def test_clear_peer_failure_is_reported_before_another_peer_drains(self):
        output = Output()
        # A known failure must reach Android even if a separate authored peer
        # has not reached a cooperative Macrion operation yet. This trusted
        # sample releases it on the error event instead of operating a device.
        class BridgeWithSignals(Bridge):
            pass
        bridge = BridgeWithSignals()
        bridge.error_event = output.error_seen
        bridge.ready = threading.Event()
        source = '''
            def blocked():
                gate.ready.set()
                if not gate.error_event.wait(1):
                    raise AssertionError("Known failure was withheld until peer drain")
            def broken():
                if not gate.ready.wait(1):
                    raise AssertionError("Blocked peer did not start")
                raise ValueError("Invalid battle parameter")
            macro.start_routine("Blocked", blocked)
            macro.start_routine("Broken", broken)
        '''
        # No extra globals are part of the macro API; the controlled test uses
        # an ordinary Python module import for its trusted coordination signals.
        import types
        module = types.ModuleType("macrion_test_signals")
        module.gate = bridge
        sys.modules[module.__name__] = module
        try:
            result = run_source(
                "from macrion_test_signals import gate\n" + textwrap.dedent(source),
                json.dumps({"id": "test", "revision": 1, "name": "Test", "targets": [], "settings": {}}),
                output, bridge,
            )
        finally:
            del sys.modules[module.__name__]
        self.assertEqual("error", result["status"])
        self.assertEqual(1, len(output.errors))
        self.assertIn("Invalid battle parameter", output.errors[0])

    def test_top_level_failure_cancels_started_watchers(self):
        result, output, _ = self.run_program('''
            def watcher():
                while True:
                    macro.sleep(0.01)
            macro.start_routine("Watcher", watcher)
            raise ValueError("Invalid top-level parameter")
        ''')
        self.assertEqual("error", result["status"])
        self.assertEqual(1, len(output.errors))
        self.assertIn("Invalid top-level parameter", output.errors[0])

    def test_explicit_stop_ends_peers_without_error(self):
        result, output, _ = self.run_program('''
            def watcher():
                while True:
                    macro.sleep(0.01)
            def play():
                macro.stop_macro()
            macro.start_routine("Watcher", watcher)
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("stopped", result["status"])
        self.assertEqual([], output.errors)

    def test_startup_stop_never_returns_to_following_python_statements(self):
        for request in ("macro.stop_macro()", "def stop_now():\n    macro.stop_macro()\nstop_now()"):
            with self.subTest(request=request):
                result, output, bridge = self.run_program(request + '\nraise AssertionError("Stop returned to startup")')
                self.assertEqual("stopped", result["status"], output.errors)
                self.assertEqual([], output.errors)
                self.assertEqual([], bridge.requests)

    def test_async_and_generator_routine_bodies_cannot_report_false_completion(self):
        for definition in ('async def play():\n    return 1', 'def play():\n    yield 1'):
            with self.subTest(definition=definition):
                result, output, _ = self.run_program(definition + '\nmacro.start_routine("Play", play)')
                self.assertEqual("error", result["status"])
                self.assertIn("synchronously", output.errors[0])

    def test_peer_stop_unwinds_top_level_checkpoint_without_error(self):
        result, output, _ = self.run_program('''
            import threading
            stopped = threading.Event()
            def stopper():
                try:
                    macro.stop_macro()
                finally:
                    stopped.set()
            macro.start_routine("Stopper", stopper)
            if not stopped.wait(1):
                raise AssertionError("The Stop routine did not run")
            macro.report("A checkpoint after Stop must not run")
        ''')
        self.assertEqual("stopped", result["status"])
        self.assertEqual([], output.messages)
        self.assertEqual([], output.errors)

    def test_bad_snapshot_prevents_any_authored_execution(self):
        for patch in (
            {"targets": ["duplicate", "duplicate"]}, {"settings": {"bad": []}},
            {"revision": "1"}, {"revision": True}, {"revision": 0}, {"revision": -1}, {"revision": 1.0},
        ):
            snapshot = {"id": "test", "revision": 1, "name": "Test", "targets": [], "settings": {}}
            snapshot.update(patch)
            result, output, _ = self.run_program('raise AssertionError("Authored code ran")', snapshot=snapshot)
            self.assertEqual("error", result["status"])
            self.assertNotIn("Authored code ran", output.errors[0])

    def test_android_store_metadata_types_are_accepted_without_coercion(self):
        # Mirrors workerMetadataJson: revision is a Kotlin Long, settings are
        # raw JSONObject boolean/Long/Double/String defaults, and targets are IDs.
        snapshot = {
            "id": "0796bf19-4d1b-46e3-99bc-63c08e21d04d", "revision": 2,
            "name": "Saved screen capability proof", "targets": ["ready", "done"],
            "settings": {"collect": True, "count": 3, "delay": 0.25, "label": "Battle"},
        }
        result, output, _ = self.run_program('''
            def play():
                macro.report(__file__)
            macro.start_routine("Play", play)
        ''', snapshot=snapshot)
        self.assertEqual("completed", result["status"])
        self.assertEqual(["macro://0796bf19-4d1b-46e3-99bc-63c08e21d04d/2"], output.messages)
        self.assertEqual([], output.errors)


if __name__ == "__main__":
    print(f"CPython {sys.version_info.major}.{sys.version_info.minor}", flush=True)
    unittest.main(verbosity=2)
