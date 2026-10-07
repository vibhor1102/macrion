# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Execute trusted authored samples against a simulated Android boundary."""

import json
from pathlib import Path
import sys
import textwrap
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import run_source
from macrion_source_analysis import analyze_source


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

    def test_tap_outside_group_is_a_known_error_before_host_dispatch(self):
        result, output, bridge = self.run_program('''
            def play():
                macro.tap(1, 2)
            macro.start_routine("Play", play)
        ''')
        self.assertEqual("error", result["status"])
        self.assertEqual([], bridge.requests)
        self.assertIn("active execution group", output.errors[0])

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
