# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted, simulated-screen samples for the routine foundation proof.

These programs exercise the reusable runtime without capture, Android gestures,
or user-authored source. Their event barriers establish ordering; short action
durations merely make the diagnostic sequence easier to follow on a phone.
"""

import threading
import time

from macrion_runtime import GroupCancelled, Runtime


class ProofLog:
    def __init__(self, output):
        self.output = output
        self._lock = threading.Lock()
        self._signals = {}

    def signal_on(self, event_type, name, signal):
        self._signals[(event_type, name)] = signal

    def write(self, message):
        with self._lock:
            self.output.write(message)

    def event(self, event):
        with self._lock:
            event_type = event["type"]
            name = event.get("group") or event.get("routine") or event.get("name")
            signal = self._signals.get((event_type, name))
            if signal is not None:
                signal.set()
            if event_type == "group_waiting":
                self.output.write(f"{name}: waiting for an execution turn")
            elif event_type == "group_started":
                self.output.write(f"{name}: execution started")
            elif event_type == "group_cancelled":
                self.output.write(f"{name}: cancelled")
            elif event_type == "group_skipped":
                self.output.write(f"{name}: skipped after the fresh condition check")
            elif event_type == "action_started":
                self.output.write(f"Gesture: {event['action']}")


def _require(condition, message):
    if not condition:
        raise AssertionError(message)


def _await(runtime, signal, label):
    # This deadline reports a failed proof barrier, rather than attempting to
    # diagnose an arbitrary author's automation as stuck.
    _require(runtime.wait_for(signal.is_set, timeout=3), f"Proof barrier timed out: {label}")


def _finish(runtime, expected_status):
    result = runtime.run()
    if result["status"] == "error":
        raise RuntimeError(f"Routine proof failed: {result.get('error', result)}")
    _require(result["status"] == expected_status, f"Unexpected macro outcome: {result}")
    return result


def _battle_recovery(log):
    runtime = Runtime(on_event=log.event)
    initialized = threading.Event()
    child_started = threading.Event()
    child_finished = threading.Event()
    recovered = threading.Event()
    watcher_started = threading.Event()
    watcher_finished = threading.Event()
    log.signal_on("routine_finished", "Initialization", initialized)
    progress = {"completed": 0, "cancellations": 0}
    screen = {"network_connected": True}

    def initialization():
        log.write("Initialization routine completes independently.")

    def attack_loop():
        try:
            runtime.action("Attack from the owned child", duration=0.08)
            child_started.set()
            # The watcher will cancel this group while both its ordinary nested
            # call and owned attack child are still running.
            _require(runtime.wait_for(lambda: False, timeout=3), "Attack child was not cancelled")
        finally:
            child_finished.set()
            log.write("Owned attack child unwound before recovery executes.")

    def nested_battle_actions():
        runtime.parallel("Owned attack loop", attack_loop)
        _await(runtime, child_started, "owned attack child started")
        _require(runtime.wait_for(lambda: False, timeout=3), "Nested battle call was not cancelled")

    def watcher():
        try:
            watcher_started.set()
            _await(runtime, child_started, "battle is attacking")
            screen["network_connected"] = False
            log.write("Watcher detected a simulated network disconnect.")
            with runtime.execution_group("Network recovery", policy="cancel") as group:
                if group.allowed:
                    _require(child_finished.is_set(), "Recovery overlapped its cancelled owned child")
                    runtime.action("Reconnect", duration=0.08)
                    screen["network_connected"] = True
                    recovered.set()
                    log.write("Network restored; watcher returns to observing.")
            # The watcher remains a peer until the battle explicitly stops the
            # macro. A normally completed peer does not end it implicitly.
            _require(runtime.wait_for(lambda: False, timeout=3), "Watcher ended before Stop Macro")
        finally:
            watcher_finished.set()

    def battle():
        _await(runtime, watcher_started, "watcher started")
        _await(runtime, initialized, "initialization routine completed")
        _require(not watcher_finished.is_set(), "Completing a peer stopped the watcher")
        log.write("A completed peer left the watcher running.")
        with runtime.execution_group("Battle 1") as group:
            if group.allowed:
                runtime.action("Complete battle 1", duration=0.08)
                progress["completed"] += 1
        try:
            with runtime.execution_group("Interrupted battle", entry_check=lambda: screen["network_connected"]) as group:
                if group.allowed:
                    nested_battle_actions()
                    raise AssertionError("Cancelled battle continued its success path")
        except GroupCancelled:
            progress["cancellations"] += 1
            _require(progress["completed"] == 1, "Cancellation reset completed battle progress")
            log.write("Authored cancellation handler retained 1 completed battle.")
            _await(runtime, recovered, "recovery completed")
            _require(runtime.check(lambda: screen["network_connected"]), "Recovery did not restore detection")
            log.write("Battle returned to detection, then starts fresh actions.")
        with runtime.execution_group("Battle 2", entry_check=lambda: screen["network_connected"]) as group:
            if group.allowed:
                runtime.action("Complete battle 2", duration=0.08)
                progress["completed"] += 1
        _require(progress["completed"] == 2, "Fresh battle did not complete")
        log.write("Target reached: explicit Stop Macro ends the idle watcher.")
        runtime.stop_macro()

    runtime.start_routine("Initialization", initialization)
    runtime.start_routine("Network watcher", watcher)
    runtime.start_routine("Battle", battle)
    _finish(runtime, "stopped")
    _require(progress == {"completed": 2, "cancellations": 1}, "Battle progress or recovery count changed")
    _require(child_finished.is_set() and watcher_finished.is_set(), "Stop left managed work running")
    log.write("PROOF PASSED: cancellation, owned work, retained progress and explicit Stop Macro.")


def _group_wait(log):
    runtime = Runtime(on_event=log.event)
    holder_started = threading.Event()
    waiter_queued = threading.Event()
    log.signal_on("group_waiting", "Queued sequence", waiter_queued)
    actions = []

    def action(name):
        runtime.action(name, duration=0.08, fn=lambda: actions.append(name))

    def holder():
        with runtime.execution_group("First sequence") as group:
            if group.allowed:
                holder_started.set()
                _await(runtime, waiter_queued, "second sequence queued")
                action("First 1")
                action("First 2")

    def waiter():
        _await(runtime, holder_started, "first sequence started")
        with runtime.execution_group("Queued sequence") as group:
            if group.allowed:
                action("Second 1")
                action("Second 2")

    runtime.start_routine("First", holder)
    runtime.start_routine("Second", waiter)
    _finish(runtime, "completed")
    _require(actions == ["First 1", "First 2", "Second 1", "Second 2"], f"Wait mixed navigation steps: {actions}")
    log.write("PROOF PASSED: Wait keeps each complete action sequence together.")


def _group_concurrent(log):
    runtime = Runtime(on_event=log.event)
    ready = {"A": threading.Event(), "B": threading.Event()}
    lock = threading.Lock()
    counts = {"groups": 0, "max_groups": 0, "gestures": 0, "max_gestures": 0, "completed_gestures": 0}

    def gesture():
        with lock:
            counts["gestures"] += 1
            counts["max_gestures"] = max(counts["max_gestures"], counts["gestures"])
        try:
            # This represents an already submitted physical gesture. The runtime
            # must serialize callbacks even when logical groups overlap.
            time.sleep(0.08)
        finally:
            with lock:
                counts["gestures"] -= 1
                counts["completed_gestures"] += 1

    def sequence(name, other):
        with runtime.execution_group(f"Concurrent {name}", policy="concurrent") as group:
            if group.allowed:
                with lock:
                    counts["groups"] += 1
                    counts["max_groups"] = max(counts["max_groups"], counts["groups"])
                try:
                    ready[name].set()
                    _await(runtime, ready[other], "both concurrent groups entered")
                    runtime.action(f"{name} 1", fn=gesture)
                    runtime.action(f"{name} 2", fn=gesture)
                finally:
                    with lock:
                        counts["groups"] -= 1

    runtime.start_routine("Concurrent A", sequence, "A", "B")
    runtime.start_routine("Concurrent B", sequence, "B", "A")
    _finish(runtime, "completed")
    _require(counts["max_groups"] == 2, "Concurrent groups did not overlap logically")
    _require(counts["max_gestures"] == 1, "Concurrent groups overlapped physical gestures")
    _require(counts["completed_gestures"] == 4, "Concurrent execution lost a gesture")
    log.write("PROOF PASSED: 2 logical groups overlap; physical gestures take turns.")


def _stale_activation(log):
    runtime = Runtime(on_event=log.event)
    holder_started = threading.Event()
    popup_queued = threading.Event()
    log.signal_on("group_waiting", "Popup response", popup_queued)
    screen = {"popup_visible": True}
    observation = {"initial": False, "fresh_checks": 0, "actions": 0, "skipped": False}

    def holder():
        with runtime.execution_group("Navigation") as group:
            if group.allowed:
                holder_started.set()
                _await(runtime, popup_queued, "popup response queued")
                screen["popup_visible"] = False
                runtime.action("Navigate away from popup", duration=0.08)
                log.write("Navigation changed the screen while the popup response waited.")

    def fresh_condition():
        observation["fresh_checks"] += 1
        log.write(f"Fresh entry check: popup visible = {screen['popup_visible']}.")
        return screen["popup_visible"]

    def detector():
        _await(runtime, holder_started, "navigation started")
        observation["initial"] = runtime.check(lambda: screen["popup_visible"])
        _require(observation["initial"], "Popup was absent before the activation queued")
        log.write("Detector observed a popup; its response needs an execution turn.")
        with runtime.execution_group("Popup response", entry_check=fresh_condition) as group:
            if group.allowed:
                observation["actions"] += 1
                runtime.action("Tap obsolete popup")
            else:
                observation["skipped"] = True

    runtime.start_routine("Navigation", holder)
    runtime.start_routine("Popup detector", detector)
    _finish(runtime, "completed")
    _require(observation["initial"] and observation["fresh_checks"] == 1, "Entry did not perform exactly one fresh check")
    _require(observation["skipped"] and observation["actions"] == 0, "Stale activation executed an action")
    log.write("PROOF PASSED: a stale queued activation is skipped without a tap or implicit retry.")


_SAMPLES = {
    "battle_recovery": _battle_recovery,
    "group_wait": _group_wait,
    "group_concurrent": _group_concurrent,
    "stale_activation": _stale_activation,
}


def run_sample(program, output):
    sample = _SAMPLES.get(program)
    if sample is None:
        raise ValueError(f"Unknown routine proof sample: {program}")
    log = ProofLog(output)
    log.write(f"Simulated-screen proof: {program}.")
    sample(log)
