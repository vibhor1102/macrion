# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted runtime contracts using simulated capabilities and bounded barriers.

This suite deliberately exercises cooperative Macrion-operation cancellation.
It does not claim that arbitrary Python or native calls can be interrupted per
thread; hard Stop of the separate worker belongs to the existing host proof.
"""

from pathlib import Path
import inspect
import sys
import threading
import time
import unittest
from unittest.mock import patch

# Gradle launches this file in isolated mode. Import only checked-in trusted code.
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_runtime import GroupCancelled, MacroStopped, Runtime
from macrion_routine_proof import run_sample


class RuntimeTests(unittest.TestCase):
    def runtime(self, on_event=None):
        runtime = Runtime(on_event=on_event)
        self.addCleanup(self.stop_and_join, runtime)
        return runtime

    def stop_and_join(self, runtime):
        runtime.stop_macro()
        runtime.run(timeout=2)

    def await_signal(self, runtime, signal, message):
        self.assertTrue(runtime.wait_for(signal.is_set, timeout=2, poll_interval=0.005), message)

    def finish(self, runtime, expected="completed"):
        result = runtime.run(timeout=3)
        self.assertEqual(expected, result["status"], result)
        return result

    def test_peer_and_owned_child_receive_keywords_named_like_launch_metadata(self):
        runtime = self.runtime()
        received = []

        def receive(name, function):
            received.append((name, function))

        def parent():
            with runtime.execution_group("Owned work"):
                runtime.parallel("Child label", receive, name="child argument", function="child value")

        runtime.start_routine("Peer label", receive, name="peer argument", function="peer value")
        runtime.start_routine("Parent label", parent)
        self.finish(runtime)
        self.assertCountEqual([
            ("peer argument", "peer value"), ("child argument", "child value"),
        ], received)

    def test_completed_peer_does_not_stop_watcher_and_stop_ends_both(self):
        runtime = self.runtime()
        watcher_started = threading.Event()
        watcher_ended = threading.Event()

        def watcher():
            watcher_started.set()
            try:
                runtime.wait_for(lambda: False, timeout=5)
                self.fail("Watcher should be ended by Stop Macro, not its timeout")
            finally:
                watcher_ended.set()

        watcher_handle = runtime.start_routine("watcher", watcher)
        self.assertTrue(watcher_started.wait(2))
        completed = runtime.start_routine("finite peer", lambda: None)
        self.assertTrue(completed.join(2))
        self.assertEqual("completed", completed.status)
        self.assertFalse(watcher_handle.done.is_set())
        runtime.stop_macro()
        self.finish(runtime, "stopped")
        self.assertTrue(watcher_ended.is_set())
        self.assertEqual("stopped", watcher_handle.status)

    def test_startup_join_observes_stop_even_when_the_target_already_finished(self):
        runtime = self.runtime()
        stopped = runtime.start_routine("Stopper", runtime.stop_macro)
        self.assertTrue(stopped.done.wait(2))
        with self.assertRaises(MacroStopped):
            stopped.join(timeout=0)
        self.finish(runtime, "stopped")

    def test_startup_join_can_stop_without_waiting_for_uncooperative_target_completion(self):
        runtime = self.runtime()
        started, release, joining = threading.Event(), threading.Event(), threading.Event()

        def target():
            started.set()
            # This ordinary Python wait intentionally has no runtime checkpoints.
            # Its bound also prevents a failed contract from hanging the suite.
            release.wait(2)

        handle = runtime.start_routine("Uncooperative peer", target)
        self.assertTrue(started.wait(2))
        original_wait = handle.done.wait

        def wait(timeout=None):
            joining.set()
            return original_wait(timeout)

        def stop():
            if joining.wait(2):
                runtime.stop_macro()

        control = threading.Thread(target=stop, daemon=True)
        control.start()
        try:
            with patch.object(handle.done, "wait", side_effect=wait), self.assertRaises(MacroStopped):
                handle.join()
            self.assertFalse(handle.done.is_set(), "Join waited for the target instead of observing Stop")
        finally:
            release.set()
            control.join(2)
        self.assertFalse(control.is_alive())
        self.finish(runtime, "stopped")

    def test_startup_join_uses_the_same_timeout_validation_and_completion_contract_as_routines(self):
        runtime = self.runtime()
        release = threading.Event()
        handle = runtime.start_routine("Pending peer", lambda: release.wait(2))
        try:
            self.assertFalse(handle.join(timeout=0))
            for timeout in (-1, float("nan"), float("inf")):
                with self.subTest(timeout=timeout), self.assertRaises(ValueError):
                    handle.join(timeout)
        finally:
            release.set()
        self.assertTrue(handle.join(timeout=2))
        self.assertEqual("completed", handle.status)
        self.finish(runtime)

    def test_default_wait_keeps_entire_sequences_together(self):
        started = threading.Event()
        queued = threading.Event()
        operations = []

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "second":
                queued.set()

        runtime = self.runtime(events)

        def first():
            with runtime.execution_group("first") as group:
                self.assertTrue(group.allowed)
                started.set()
                self.await_signal(runtime, queued, "Second group did not queue")
                runtime.action("first 1", fn=lambda: operations.append("first 1"))
                runtime.action("first 2", fn=lambda: operations.append("first 2"))

        def second():
            self.await_signal(runtime, started, "First group did not start")
            with runtime.execution_group("second") as group:
                self.assertTrue(group.allowed)
                runtime.action("second 1", fn=lambda: operations.append("second 1"))
                runtime.action("second 2", fn=lambda: operations.append("second 2"))

        runtime.start_routine("first routine", first)
        runtime.start_routine("second routine", second)
        self.finish(runtime)
        self.assertEqual(["first 1", "first 2", "second 1", "second 2"], operations)

    def test_cancel_unwinds_nested_calls_and_joins_owned_child_before_replacement(self):
        runtime = self.runtime()
        child_started = threading.Event()
        child_ended = threading.Event()
        nested_started = threading.Event()
        nested_ended = threading.Event()
        handler_ran = threading.Event()
        operations = []

        def child():
            child_started.set()
            try:
                runtime.wait_for(lambda: False, timeout=5)
                self.fail("Owned child reached success after group cancellation")
            finally:
                child_ended.set()

        def nested():
            nested_started.set()
            try:
                runtime.wait_for(lambda: False, timeout=5)
                operations.append("aborted success")
            finally:
                nested_ended.set()

        def victim():
            try:
                with runtime.execution_group("victim") as group:
                    if group.allowed:
                        runtime.parallel("owned child", child)
                        nested()
            except GroupCancelled:
                handler_ran.set()

        def recovery():
            self.await_signal(runtime, child_started, "Owned child did not start")
            self.await_signal(runtime, nested_started, "Nested function did not start")
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertTrue(child_ended.is_set(), "Recovery raced the owned child")
                self.assertTrue(nested_ended.is_set(), "Recovery raced the nested call")
                runtime.action("recover", fn=lambda: operations.append("recover"))

        runtime.start_routine("victim", victim)
        runtime.start_routine("recovery", recovery)
        self.finish(runtime)
        self.assertTrue(handler_ran.is_set())
        self.assertEqual(["recover"], operations)

    def test_handled_cancellation_retains_locals_and_allows_fresh_group(self):
        runtime = self.runtime()
        entered = threading.Event()
        recovered = threading.Event()
        progress = []

        def battle():
            completed = 4
            try:
                with runtime.execution_group("battle") as group:
                    if group.allowed:
                        entered.set()
                        runtime.sleep(5)
                        self.fail("Cancelled body should not continue")
            except GroupCancelled:
                progress.append(completed)
                self.await_signal(runtime, recovered, "Recovery did not complete")
            with runtime.execution_group("fresh battle") as group:
                self.assertTrue(group.allowed)
                completed += 1
                progress.append(completed)

        def recovery():
            self.await_signal(runtime, entered, "Battle did not enter")
            with runtime.execution_group("recovery", policy="cancel") as group:
                if group.allowed:
                    recovered.set()

        runtime.start_routine("battle", battle)
        runtime.start_routine("recovery", recovery)
        self.finish(runtime)
        self.assertEqual([4, 5], progress)

    def test_explicit_independent_routine_survives_originating_group_cancellation(self):
        runtime = self.runtime()
        independent_started = threading.Event()
        release_independent = threading.Event()
        independent_finished = threading.Event()
        recovered = threading.Event()
        handles = []

        def independent():
            independent_started.set()
            self.await_signal(runtime, release_independent, "Independent peer was not released")
            independent_finished.set()

        def origin():
            try:
                with runtime.execution_group("origin") as group:
                    if group.allowed:
                        handles.append(runtime.start_routine("independent", independent))
                        runtime.wait_for(lambda: False, timeout=5)
            except GroupCancelled:
                self.await_signal(runtime, recovered, "Replacement did not complete")
                self.assertFalse(independent_finished.is_set())
                release_independent.set()

        def replacement():
            self.await_signal(runtime, independent_started, "Independent peer did not start")
            with runtime.execution_group("replacement", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertFalse(independent_finished.is_set())
                recovered.set()

        runtime.start_routine("origin", origin)
        runtime.start_routine("replacement", replacement)
        self.finish(runtime)
        self.assertTrue(independent_finished.is_set())
        self.assertEqual("completed", handles[0].status)

    def test_cancel_interrupts_join_of_independent_peer_without_cancelling_that_peer(self):
        runtime = self.runtime()
        watcher_started = threading.Event()
        joining = threading.Event()
        recovery_finished = threading.Event()
        release_watcher = threading.Event()
        watcher_finished = threading.Event()
        join_cancelled = threading.Event()
        handles = []

        def watcher():
            watcher_started.set()
            self.await_signal(runtime, release_watcher, "Recovery did not release the independent watcher")
            self.assertTrue(recovery_finished.is_set())
            watcher_finished.set()

        def origin():
            try:
                with runtime.execution_group("origin") as group:
                    self.assertTrue(group.allowed)
                    handle = runtime.start_routine("independent watcher", watcher)
                    handles.append(handle)
                    self.await_signal(runtime, watcher_started, "Independent watcher did not start")
                    joining.set()
                    handle.join()
                    self.fail("Cancelled join continued its success path")
            except GroupCancelled:
                join_cancelled.set()

        def recovery():
            self.await_signal(runtime, joining, "Origin did not begin joining its independent watcher")
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertFalse(handles[0].done.is_set(), "Group cancellation ended an independent watcher")
                runtime.action("recover", fn=recovery_finished.set)
            release_watcher.set()

        runtime.start_routine("origin", origin)
        runtime.start_routine("recovery", recovery)
        self.finish(runtime)
        self.assertTrue(join_cancelled.is_set())
        self.assertTrue(watcher_finished.is_set())
        self.assertEqual("completed", handles[0].status)

    def test_parent_group_joins_owned_work_before_releasing_its_turn(self):
        child_started = threading.Event()
        release_child = threading.Event()
        child_ended = threading.Event()
        parent_body_ended = threading.Event()
        parent_group_ended = threading.Event()
        queued = threading.Event()

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "following":
                queued.set()

        runtime = self.runtime(events)

        def child():
            child_started.set()
            self.await_signal(runtime, release_child, "Child was not released")
            child_ended.set()

        def parent():
            with runtime.execution_group("parent") as group:
                if group.allowed:
                    runtime.parallel("child", child)
                    self.await_signal(runtime, child_started, "Child did not start")
                    parent_body_ended.set()
            parent_group_ended.set()

        def following():
            self.await_signal(runtime, parent_body_ended, "Parent body did not finish")
            with runtime.execution_group("following") as group:
                self.assertTrue(group.allowed)
                self.assertTrue(child_ended.is_set(), "Following group raced unfinished owned work")

        runtime.start_routine("parent", parent)
        runtime.start_routine("following", following)
        self.assertTrue(queued.wait(2))
        self.assertFalse(parent_group_ended.is_set())
        self.assertFalse(child_ended.is_set())
        release_child.set()
        self.finish(runtime)
        self.assertTrue(parent_group_ended.is_set())

    def test_cancel_takes_next_turn_without_cancelling_an_older_queued_wait(self):
        active = threading.Event()
        waiter_queued = threading.Event()
        operations = []

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "queued wait":
                waiter_queued.set()

        runtime = self.runtime(events)

        def holder():
            with runtime.execution_group("holder") as group:
                self.assertTrue(group.allowed)
                active.set()
                runtime.sleep(5)

        def waiter():
            self.await_signal(runtime, active, "Holder did not start")
            with runtime.execution_group("queued wait") as group:
                self.assertTrue(group.allowed)
                operations.append("older wait")

        def recovery():
            with runtime.execution_group("cancel recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                operations.append("recovery")

        runtime.start_routine("holder", holder)
        waiter_handle = runtime.start_routine("waiter", waiter)
        self.assertTrue(waiter_queued.wait(2))
        runtime.start_routine("recovery", recovery)
        self.finish(runtime)
        self.assertEqual(["recovery", "older wait"], operations)
        self.assertEqual("completed", waiter_handle.status, "Cancel should not cancel queued work")

    def test_pending_cancel_blocks_new_concurrent_group_until_owned_cleanup_finishes(self):
        child_started = threading.Event()
        cleanup_started = threading.Event()
        release_cleanup = threading.Event()
        cleanup_finished = threading.Event()
        concurrent_waiting = threading.Event()
        concurrent_entered = threading.Event()

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "new concurrent":
                concurrent_waiting.set()

        runtime = self.runtime(events)

        def child():
            child_started.set()
            try:
                runtime.sleep(5)
            finally:
                # A bounded trusted cleanup barrier holds the old execution
                # lease while Cancel drains the owner's child. It is released
                # only after the new Concurrent group has actually waited.
                cleanup_started.set()
                self.assertTrue(release_cleanup.wait(2), "Cancelled child cleanup was not released")
                cleanup_finished.set()

        def owner():
            with runtime.execution_group("owner") as group:
                self.assertTrue(group.allowed)
                runtime.parallel("owned child", child)
                runtime.sleep(5)

        def recovery():
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertTrue(cleanup_finished.is_set(), "Recovery raced its cancelled owned work")

        def concurrent():
            with runtime.execution_group("new concurrent", policy="concurrent") as group:
                self.assertTrue(group.allowed)
                self.assertTrue(cleanup_finished.is_set(), "New Concurrent bypassed pending Cancel")
                concurrent_entered.set()

        runtime.start_routine("owner", owner)
        self.assertTrue(child_started.wait(2))
        runtime.start_routine("recovery", recovery)
        self.assertTrue(cleanup_started.wait(2))
        runtime.start_routine("concurrent", concurrent)
        try:
            self.assertTrue(concurrent_waiting.wait(2), "Pending Cancel did not delay Concurrent admission")
            self.assertFalse(concurrent_entered.is_set())
        finally:
            release_cleanup.set()
        self.finish(runtime)
        self.assertTrue(concurrent_entered.is_set())

    def test_concurrent_groups_overlap_but_physical_action_callbacks_do_not(self):
        runtime = self.runtime()
        both_groups = threading.Barrier(2, timeout=2)
        active_gesture = threading.Event()
        release_gesture = threading.Event()
        counters_lock = threading.Lock()
        counters = {"groups": 0, "max_groups": 0, "gestures": 0, "max_gestures": 0, "done": 0}

        def gesture():
            with counters_lock:
                counters["gestures"] += 1
                counters["max_gestures"] = max(counters["max_gestures"], counters["gestures"])
            try:
                active_gesture.set()
                self.assertTrue(release_gesture.wait(2), "Submitted gesture was not released")
            finally:
                with counters_lock:
                    counters["gestures"] -= 1
                    counters["done"] += 1

        def sequence(name):
            with runtime.execution_group(name, policy="concurrent") as group:
                self.assertTrue(group.allowed)
                with counters_lock:
                    counters["groups"] += 1
                    counters["max_groups"] = max(counters["max_groups"], counters["groups"])
                try:
                    both_groups.wait()
                    runtime.action(name, fn=gesture)
                finally:
                    with counters_lock:
                        counters["groups"] -= 1

        runtime.start_routine("A", sequence, "A")
        runtime.start_routine("B", sequence, "B")
        self.assertTrue(active_gesture.wait(2))
        release_gesture.set()
        self.finish(runtime)
        self.assertEqual(2, counters["max_groups"])
        self.assertEqual(1, counters["max_gestures"])
        self.assertEqual(2, counters["done"])

    def test_waiting_activation_rechecks_current_condition_and_skips_stale_match(self):
        holder_started = threading.Event()
        queued = threading.Event()
        screen = {"visible": True}
        outcome = {"old_match": None, "checks": 0, "actions": 0, "skipped": False}

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "response":
                queued.set()

        runtime = self.runtime(events)

        def holder():
            with runtime.execution_group("navigation") as group:
                self.assertTrue(group.allowed)
                holder_started.set()
                self.await_signal(runtime, queued, "Response did not queue")
                screen["visible"] = False

        def fresh_condition():
            outcome["checks"] += 1
            return {"x": 12, "y": 34} if screen["visible"] else None

        def response():
            self.await_signal(runtime, holder_started, "Navigation did not start")
            outcome["old_match"] = runtime.check(lambda: screen["visible"])
            with runtime.execution_group("response", entry_check=fresh_condition) as group:
                if group.allowed:
                    outcome["actions"] += 1
                    runtime.action("stale tap")
                else:
                    self.assertIsNone(group.entry_result)
                    outcome["skipped"] = True

        runtime.start_routine("navigation", holder)
        runtime.start_routine("response", response)
        self.finish(runtime)
        self.assertEqual({"old_match": True, "checks": 1, "actions": 0, "skipped": True}, outcome)

    def test_entry_condition_runs_once_and_does_not_rewrite_previous_observation(self):
        runtime = self.runtime()
        target = {"visible": True}
        result = {}

        def routine():
            original = runtime.check(lambda: dict(target))
            checks = []

            def fresh():
                checks.append(target["visible"])
                return target["visible"]

            with runtime.execution_group("response", entry_check=fresh) as group:
                self.assertTrue(group.allowed)
                self.assertIs(True, group.entry_result)
                runtime.action("navigate", fn=lambda: target.update(visible=False))
                runtime.action("follow authored sequence")
            result.update(original=original, checks=checks)

        runtime.start_routine("routine", routine)
        self.finish(runtime)
        self.assertEqual({"visible": True}, result["original"])
        self.assertEqual([True], result["checks"])
        self.assertFalse(target["visible"])

    def test_waiting_group_retains_fresh_match_for_tap_without_rewriting_ordinary_local(self):
        holder_started = threading.Event()
        queued = threading.Event()
        navigation_finished = threading.Event()
        old_match = {"x": 12, "y": 34}
        fresh_match = {"x": 56, "y": 78}
        screen = {"match": old_match}
        checks = []
        taps = []
        observations = []

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "response":
                queued.set()

        runtime = self.runtime(events)

        def holder():
            with runtime.execution_group("navigation") as group:
                self.assertTrue(group.allowed)
                holder_started.set()
                self.await_signal(runtime, queued, "Response did not queue")
                self.assertEqual([], checks, "Entry check ran before acquiring its turn")
                screen["match"] = fresh_match
                navigation_finished.set()

        def fresh_condition():
            self.assertTrue(navigation_finished.is_set(), "Entry check raced navigation")
            checks.append(screen["match"])
            return screen["match"]

        def response():
            self.await_signal(runtime, holder_started, "Navigation did not start")
            original = runtime.check(lambda: screen["match"])
            context = runtime.execution_group("response", entry_check=fresh_condition)
            self.assertIsNone(context.entry_result)
            with context as group:
                self.assertTrue(group.allowed)
                self.assertIs(fresh_match, group.entry_result)
                runtime.action(
                    "tap fresh match",
                    fn=lambda: taps.append((group.entry_result["x"], group.entry_result["y"])),
                )
                observations.append(original)

        runtime.start_routine("navigation", holder)
        runtime.start_routine("response", response)
        self.finish(runtime)
        self.assertEqual([fresh_match], checks)
        self.assertEqual([(56, 78)], taps)
        self.assertEqual([old_match], observations)
        self.assertIs(old_match, observations[0], "Rechecking rewrote the author's ordinary local")

    def test_unchecked_and_boolean_groups_keep_distinct_entry_results(self):
        runtime = self.runtime()

        def routine():
            with runtime.execution_group("unchecked") as group:
                self.assertTrue(group.allowed)
                self.assertIsNone(group.entry_result)
            for value in (False, True):
                with runtime.execution_group("boolean", entry_check=lambda: value) as group:
                    self.assertIs(value, group.allowed)
                    self.assertIs(value, group.entry_result)

        runtime.start_routine("routine", routine)
        self.finish(runtime)

    def test_entry_check_error_propagates_without_entering_success_or_absent_branch(self):
        runtime = self.runtime()
        outcomes = []

        def missing_asset():
            raise FileNotFoundError("entry target image is missing")

        def routine():
            context = runtime.execution_group("invalid target", entry_check=missing_asset)
            try:
                with context as group:
                    outcomes.append("success" if group.allowed else "absent")
            except FileNotFoundError as error:
                self.assertEqual("entry target image is missing", str(error))
                outcomes.append("handled error")
            self.assertIsNone(context.entry_result)
            self.assertFalse(context.allowed)
            self.assertTrue(context.closed)
            with runtime.execution_group("next group") as group:
                self.assertTrue(group.allowed)
                runtime.action("continue", fn=lambda: outcomes.append("continued"))

        runtime.start_routine("routine", routine)
        self.finish(runtime)
        self.assertEqual(["handled error", "continued"], outcomes)

    def test_entry_check_cancellation_propagates_without_entering_success_or_absent_branch(self):
        checking = threading.Event()
        outcomes = []
        contexts = []
        runtime = self.runtime()

        def blocked_check():
            checking.set()
            return runtime.wait_for(lambda: False, timeout=5)

        def victim():
            context = runtime.execution_group("victim", entry_check=blocked_check)
            contexts.append(context)
            try:
                with context as group:
                    outcomes.append("success" if group.allowed else "absent")
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            self.await_signal(runtime, checking, "Entry check did not start")
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)

        runtime.start_routine("victim", victim)
        runtime.start_routine("recovery", recovery)
        self.finish(runtime)
        self.assertEqual(["cancelled"], outcomes)
        self.assertIsNone(contexts[0].entry_result)
        self.assertFalse(contexts[0].allowed)
        self.assertTrue(contexts[0].closed)

    def test_stop_during_entry_check_cannot_publish_a_false_or_success_result(self):
        checking = threading.Event()
        outcomes = []
        contexts = []
        runtime = self.runtime()

        def blocked_check():
            checking.set()
            return runtime.wait_for(lambda: False, timeout=5)

        def routine():
            context = runtime.execution_group("response", entry_check=blocked_check)
            contexts.append(context)
            with context as group:
                outcomes.append("success" if group.allowed else "absent")

        handle = runtime.start_routine("routine", routine)
        self.assertTrue(checking.wait(2), "Entry check did not start")
        runtime.stop_macro()
        self.finish(runtime, "stopped")
        self.assertEqual("stopped", handle.status)
        self.assertEqual([], outcomes)
        self.assertIsNone(contexts[0].entry_result)
        self.assertFalse(contexts[0].allowed)
        self.assertTrue(contexts[0].closed)

    def test_reentering_group_context_fails_without_leaking_the_execution_turn(self):
        runtime = self.runtime()
        operations = []

        def routine():
            context = runtime.execution_group("single use")
            with context as group:
                self.assertTrue(group.allowed)
                with self.assertRaisesRegex(RuntimeError, "once"):
                    with context:
                        self.fail("Nested entry into the same context was allowed")
                runtime.action("outer continues", fn=lambda: operations.append("outer"))
            with self.assertRaisesRegex(RuntimeError, "once"):
                with context:
                    self.fail("A closed context was reusable")
            with runtime.execution_group("fresh context") as group:
                self.assertTrue(group.allowed)
                runtime.action("fresh context works", fn=lambda: operations.append("fresh"))

        runtime.start_routine("routine", routine)
        self.finish(runtime)
        self.assertEqual(["outer", "fresh"], operations)

    def test_standalone_actions_take_individual_wait_turns_between_protected_sequences(self):
        holder_started = threading.Event()
        standalone_queued = threading.Event()
        follower_queued = threading.Event()
        follower_finished = threading.Event()
        operations = []
        returned = object()

        def events(event):
            if event["type"] == "group_waiting":
                if event["group"] == "standalone 1":
                    standalone_queued.set()
                elif event["group"] == "follower":
                    follower_queued.set()

        runtime = self.runtime(events)

        def holder():
            with runtime.execution_group("holder"):
                holder_started.set()
                self.await_signal(runtime, follower_queued, "Follower did not queue")
                runtime.action("first", fn=lambda: operations.append("first"))
                runtime.action("second", fn=lambda: operations.append("second"))

        def standalone():
            self.await_signal(runtime, holder_started, "Holder did not start")
            value = runtime.action("standalone 1", fn=lambda: (operations.append("standalone 1"), returned)[1])
            self.assertIs(returned, value)
            self.await_signal(runtime, follower_finished, "Standalone action retained its turn after returning")
            runtime.action("standalone 2", fn=lambda: operations.append("standalone 2"))

        def follower():
            self.await_signal(runtime, standalone_queued, "Standalone action did not queue")
            with runtime.execution_group("follower"):
                runtime.action("follower 1", fn=lambda: operations.append("follower 1"))
                runtime.action("follower 2", fn=lambda: operations.append("follower 2"))
            follower_finished.set()

        runtime.start_routine("holder", holder)
        runtime.start_routine("standalone", standalone)
        runtime.start_routine("follower", follower)
        self.finish(runtime)
        self.assertEqual(["first", "second", "standalone 1", "follower 1", "follower 2", "standalone 2"], operations)

    def test_standalone_errors_release_the_turn_and_allow_explicit_or_standalone_recovery(self):
        runtime = self.runtime()
        operations = []

        def fail():
            raise ValueError("Authored action failed")

        def routine():
            with self.assertRaisesRegex(ValueError, "Authored action failed"):
                runtime.action("failure", fn=fail)
            with runtime.execution_group("recovery"):
                runtime.action("grouped", fn=lambda: operations.append("grouped"))
            runtime.action("standalone", fn=lambda: operations.append("standalone"))

        runtime.start_routine("routine", routine)
        self.finish(runtime)
        self.assertEqual(["grouped", "standalone"], operations)

    def test_stop_cancels_a_queued_standalone_action_before_its_body_runs(self):
        holder_started = threading.Event()
        queued = threading.Event()
        operations = []

        def events(event):
            if event["type"] == "group_waiting" and event["group"] == "queued action":
                queued.set()

        runtime = self.runtime(events)

        def holder():
            with runtime.execution_group("holder"):
                holder_started.set()
                runtime.wait_for(lambda: False, timeout=5)

        runtime.start_routine("holder", holder)
        self.assertTrue(holder_started.wait(2))
        runtime.start_routine("queued", lambda: runtime.action("queued action", fn=lambda: operations.append("ran")))
        self.assertTrue(queued.wait(2))
        runtime.stop_macro()
        result = self.finish(runtime, "stopped")
        self.assertEqual([], operations)
        self.assertEqual(["stopped", "stopped"], [item["status"] for item in result["routines"]])

    def test_standalone_actions_do_not_let_skipped_groups_bypass_execution_admission(self):
        runtime = self.runtime()
        operations = []

        def record(name):
            operations.append(name)

        def routine():
            runtime.action("ungrouped", fn=lambda: record("ungrouped"))
            with runtime.execution_group("skipped", entry_check=lambda: False) as group:
                self.assertFalse(group.allowed)
                with self.assertRaises(RuntimeError):
                    runtime.action("skipped", fn=lambda: record("skipped"))
                with runtime.execution_group("nested in skipped", entry_check=lambda: True) as nested:
                    self.assertTrue(nested.allowed)
                    with self.assertRaises(RuntimeError):
                        runtime.action("nested bypass", fn=lambda: record("nested bypass"))
                    with self.assertRaises(RuntimeError):
                        runtime.parallel("nested child bypass", lambda: record("child bypass"))
            with runtime.execution_group("valid") as group:
                self.assertTrue(group.allowed)
                runtime.action("valid", fn=lambda: record("valid"))

        runtime.start_routine("routine", routine)
        self.finish(runtime)
        self.assertEqual(["ungrouped", "valid"], operations)

    def test_immediate_and_bounded_wait_return_current_match_without_accumulating_child_timeouts(self):
        runtime = self.runtime()
        calls = []
        match = {"x": 12, "y": 34}
        self.assertIs(match, runtime.check(lambda: match))
        self.assertIs(match, runtime.wait_for(lambda: match, timeout=0))

        def combined_condition():
            calls.append(time.monotonic())
            # Both terms are evaluated under one outer deadline.
            return all((True, False))

        started = time.monotonic()
        self.assertIsNone(runtime.wait_for(combined_condition, timeout=0.04, poll_interval=0.005))
        duration = time.monotonic() - started
        self.assertGreaterEqual(duration, 0.03)
        self.assertLess(duration, 0.75, "One combined wait exceeded its bounded deadline")
        self.assertGreater(len(calls), 1)

    def test_wait_for_returns_new_result_when_condition_becomes_available(self):
        runtime = self.runtime()
        attempts = []
        fresh = {"text": "ready"}

        def condition():
            attempts.append(None)
            return fresh if len(attempts) == 3 else None

        self.assertIs(fresh, runtime.wait_for(condition, timeout=0.2, poll_interval=0.005))
        self.assertEqual(3, len(attempts))

    def test_conditions_reject_direct_and_wrapped_deferred_work_without_running_it(self):
        runtime = self.runtime()
        executed, created = [], []

        async def coroutine():
            executed.append("coroutine")
            return True

        def generator():
            executed.append("generator")
            yield True

        async def async_generator():
            executed.append("async generator")
            yield True

        class Awaitable:
            def __await__(self):
                executed.append("awaitable")
                yield True

        def wrapped(factory):
            def condition():
                value = factory()
                created.append(value)
                return value
            return condition

        callbacks = (coroutine, generator, async_generator, wrapped(coroutine), wrapped(generator),
                     wrapped(async_generator), wrapped(Awaitable))
        checks = (runtime.check, lambda predicate: runtime.wait_for(predicate, timeout=0),
                  lambda predicate: runtime.wait_for_scans(predicate, timeout=0))
        for callback in callbacks:
            for check in checks:
                with self.subTest(callback=callback, check=check), self.assertRaisesRegex(TypeError, "synchronously"):
                    check(callback)
        self.assertEqual([], executed)
        for value in created:
            if inspect.iscoroutine(value):
                self.assertIsNone(value.cr_frame, "A rejected coroutine was left unclosed")
            elif inspect.isgenerator(value):
                self.assertIsNone(value.gi_frame, "A rejected generator was left unclosed")
        observation = object()
        self.assertIs(observation, runtime.check(lambda: observation))

    def test_known_async_entry_is_rejected_before_it_can_cancel_an_active_group(self):
        runtime = self.runtime()
        entered, release = threading.Event(), threading.Event()
        operations = []

        def holder():
            with runtime.execution_group("Valid work"):
                entered.set()
                self.await_signal(runtime, release, "Valid work was never released")
                operations.append("valid work finished")

        async def invalid_entry():
            operations.append("async entry executed")
            return True

        def recovery():
            with self.assertRaisesRegex(TypeError, "synchronously"):
                with runtime.execution_group("Invalid recovery", policy="cancel", entry_check=invalid_entry):
                    runtime.action("Must never run", fn=lambda: operations.append("invalid action"))
            operations.append("invalid recovery refused")
            release.set()
            with runtime.execution_group("Later valid turn"):
                runtime.action("Allowed", fn=lambda: operations.append("later input"))

        holder_handle = runtime.start_routine("Holder", holder)
        self.assertTrue(entered.wait(2))
        runtime.start_routine("Recovery", recovery)
        self.finish(runtime)
        self.assertEqual("completed", holder_handle.status)
        self.assertEqual(["invalid recovery refused", "valid work finished", "later input"], operations)

    def test_stop_takes_precedence_while_rejected_coroutine_results_are_still_closed(self):
        runtime = self.runtime()

        async def deferred():
            self.fail("Deferred condition executed")

        returned = deferred()

        def stop_then_return():
            runtime.stop_macro()
            return returned

        with self.assertRaises(MacroStopped):
            runtime.check(stop_then_return)
        self.assertIsNone(returned.cr_frame)
        self.finish(runtime, "stopped")

    def test_cancelled_deferred_entry_releases_its_turn_without_publishing_a_result(self):
        runtime = self.runtime()
        contexts, deferred_results, operations = [], [], []

        async def deferred():
            self.fail("Deferred condition executed")

        def entry():
            contexts[0].token.cancel()
            value = deferred()
            deferred_results.append(value)
            return value

        def routine():
            context = runtime.execution_group("Invalid entry", entry_check=entry)
            contexts.append(context)
            with self.assertRaises(GroupCancelled):
                with context:
                    self.fail("An invalid cancelled entry admitted its body")
            with runtime.execution_group("Later"):
                runtime.action("Input", fn=lambda: operations.append("later input"))

        runtime.start_routine("Observe", routine)
        self.finish(runtime)
        self.assertFalse(contexts[0].allowed)
        self.assertIsNone(contexts[0].entry_result)
        self.assertTrue(contexts[0].closed)
        self.assertIsNone(deferred_results[0].cr_frame)
        self.assertEqual(["later input"], operations)

    def test_stop_during_a_predicate_does_not_become_a_secondary_validation_error(self):
        runtime = self.runtime()

        def stopped_validation():
            runtime.stop_macro()
            raise TypeError("A nested condition validator rejected its result")

        with self.assertRaises(MacroStopped):
            runtime.check(stopped_validation)
        self.finish(runtime, "stopped")

    def test_scan_rate_counts_work_time_and_does_not_add_an_extra_full_interval(self):
        runtime = self.runtime()
        clock = [0.0]
        attempts = []
        found = object()

        def scan():
            attempts.append(clock[0])
            clock[0] += 0.0625
            return found if len(attempts) == 3 else None

        def sleep(seconds):
            runtime.checkpoint()
            clock[0] += seconds

        with patch("macrion_runtime.time.monotonic", side_effect=lambda: clock[0]), patch.object(runtime, "sleep", side_effect=sleep):
            self.assertIs(found, runtime.wait_for_scans(scan, timeout=2, scan_rate=4))
        self.assertEqual([0.0, 0.25, 0.5], attempts)

    def test_scan_timeout_matches_macrorify_single_check_final_retry_and_exact_boundary(self):
        runtime = self.runtime()
        for timeout, work, succeeds, expected_starts, expected in (
            (0, 0, False, [0], None),
            (0, 0, True, [0], True),
            (0.125, 0, False, [0, 0.25], None),
            (0.125, 0, True, [0, 0.25], True),
            (0.125, 0.125, False, [0], None),
        ):
            clock = [0.0]
            attempts = []

            def scan():
                attempts.append(clock[0])
                clock[0] += work
                return True if succeeds and (timeout == 0 or len(attempts) > 1) else None

            def sleep(seconds):
                runtime.checkpoint()
                clock[0] += seconds

            with self.subTest(timeout=timeout, work=work, succeeds=succeeds), \
                    patch("macrion_runtime.time.monotonic", side_effect=lambda: clock[0]), \
                    patch.object(runtime, "sleep", side_effect=sleep):
                self.assertIs(expected, runtime.wait_for_scans(scan, timeout=timeout, scan_rate=4))
                self.assertEqual(expected_starts, attempts)

    def test_slow_scans_do_not_accumulate_delay_or_missed_scan_backlog(self):
        runtime = self.runtime()
        clock = [0.0]
        attempts = []

        def scan():
            attempts.append(clock[0])
            clock[0] += 0.5
            return True if len(attempts) == 3 else None

        def sleep(seconds):
            clock[0] += seconds

        with patch("macrion_runtime.time.monotonic", side_effect=lambda: clock[0]), patch.object(runtime, "sleep", side_effect=sleep):
            self.assertTrue(runtime.wait_for_scans(scan, timeout=2, scan_rate=4))
        self.assertEqual([0, 0.5, 1.0], attempts)

    def test_negative_scan_timeout_is_explicit_unlimited_wait_and_still_stops(self):
        runtime = self.runtime()
        started = threading.Event()
        scans = []

        def absent():
            scans.append(None)
            started.set()
            return None

        handle = runtime.start_routine("Wait until Stop", lambda: runtime.wait_for_scans(absent, timeout=-1))
        self.assertTrue(started.wait(2))
        runtime.stop_macro()
        result = self.finish(runtime, "stopped")
        self.assertEqual("stopped", handle.status)
        self.assertTrue(scans)

    def test_invalid_scan_timing_never_evaluates_the_condition(self):
        runtime = self.runtime()
        attempts = []
        for options in (dict(timeout=True), dict(timeout=None), dict(timeout="1"), dict(timeout=float("inf")),
                        dict(timeout=float("nan")), dict(timeout=2**2000), dict(scan_rate=0), dict(scan_rate=-1),
                        dict(scan_rate=True), dict(scan_rate=float("nan")), dict(scan_rate=float("inf")), dict(scan_rate=1e-320)):
            with self.subTest(options=options), self.assertRaises(ValueError):
                runtime.wait_for_scans(lambda: attempts.append(None), **options)
        self.assertEqual([], attempts)

    def test_condition_errors_are_not_reported_as_absent_targets(self):
        runtime = self.runtime()

        def missing_asset():
            raise FileNotFoundError("target image is missing")

        with self.assertRaisesRegex(FileNotFoundError, "target image"):
            runtime.check(missing_asset)
        with self.assertRaisesRegex(FileNotFoundError, "target image"):
            runtime.wait_for(missing_asset, timeout=0.1)
        self.assertFalse(runtime.check(lambda: False))

    def test_authored_error_handler_keeps_peers_and_future_steps_running(self):
        runtime = self.runtime()
        peer_started = threading.Event()
        handled = threading.Event()
        operations = []

        def invalid_condition():
            raise ValueError("author can handle this")

        def peer():
            peer_started.set()
            self.await_signal(runtime, handled, "Authored error handler did not run")
            operations.append("peer completed")

        def author():
            self.await_signal(runtime, peer_started, "Peer did not start")
            try:
                runtime.check(invalid_condition)
            except ValueError as error:
                self.assertEqual("author can handle this", str(error))
                operations.append("handled")
                handled.set()
            with runtime.execution_group("next steps") as group:
                self.assertTrue(group.allowed)
                runtime.action("continue", fn=lambda: operations.append("author continued"))

        peer_handle = runtime.start_routine("peer", peer)
        author_handle = runtime.start_routine("author", author)
        self.finish(runtime)
        self.assertEqual("completed", peer_handle.status)
        self.assertEqual("completed", author_handle.status)
        self.assertEqual("handled", operations[0])
        self.assertCountEqual(["handled", "peer completed", "author continued"], operations)

    def test_cancellation_is_not_an_exception_handler_or_false_timeout_path(self):
        runtime = self.runtime()
        entered = threading.Event()
        outcomes = []

        def waiting():
            try:
                with runtime.execution_group("waiting") as group:
                    if group.allowed:
                        entered.set()
                        try:
                            if runtime.wait_for(lambda: False, timeout=5):
                                outcomes.append("success")
                            else:
                                outcomes.append("false")
                        except Exception:
                            outcomes.append("ordinary exception")
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            self.await_signal(runtime, entered, "Waiting group did not enter")
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)

        runtime.start_routine("waiting", waiting)
        runtime.start_routine("recovery", recovery)
        self.finish(runtime)
        self.assertEqual(["cancelled"], outcomes)
        self.assertFalse(issubclass(GroupCancelled, Exception))

    def test_unhandled_group_cancellation_ends_only_affected_routine(self):
        runtime = self.runtime()
        victim_started = threading.Event()
        recovery_finished = threading.Event()
        peer_finished = threading.Event()

        def victim():
            with runtime.execution_group("victim") as group:
                if group.allowed:
                    victim_started.set()
                    runtime.sleep(5)
                    self.fail("Cancelled victim continued")

        def recovery():
            self.await_signal(runtime, victim_started, "Victim did not start")
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
            recovery_finished.set()

        def peer():
            self.await_signal(runtime, recovery_finished, "Recovery did not finish")
            peer_finished.set()

        victim_handle = runtime.start_routine("victim", victim)
        runtime.start_routine("recovery", recovery)
        peer_handle = runtime.start_routine("peer", peer)
        self.finish(runtime)
        self.assertEqual("cancelled", victim_handle.status)
        self.assertEqual("completed", peer_handle.status)
        self.assertTrue(peer_finished.is_set())

    def test_unhandled_routine_error_stops_other_managed_work_cleanly(self):
        runtime = self.runtime()
        peer_started = threading.Event()
        peer_ended = threading.Event()

        def peer():
            peer_started.set()
            try:
                runtime.sleep(5)
                self.fail("Errored macro did not stop its peer")
            finally:
                peer_ended.set()

        def invalid_configuration():
            self.await_signal(runtime, peer_started, "Peer did not start")
            raise ValueError("required target is missing")

        peer_handle = runtime.start_routine("peer", peer)
        failing_handle = runtime.start_routine("invalid configuration", invalid_configuration)
        result = self.finish(runtime, "error")
        self.assertIn("ValueError: required target is missing", result["error"])
        self.assertEqual("error", failing_handle.status)
        self.assertEqual("stopped", peer_handle.status)
        self.assertTrue(peer_ended.is_set())

    def test_owned_child_error_stops_group_and_other_peers(self):
        runtime = self.runtime()
        peer_started = threading.Event()
        owner_ended = threading.Event()
        children = []

        def peer():
            peer_started.set()
            runtime.sleep(5)

        def invalid_action():
            raise ValueError("invalid action parameter")

        def owner():
            self.await_signal(runtime, peer_started, "Peer did not start")
            try:
                with runtime.execution_group("owner") as group:
                    if group.allowed:
                        children.append(runtime.parallel("invalid child", invalid_action))
                        runtime.sleep(5)
            finally:
                owner_ended.set()

        peer_handle = runtime.start_routine("peer", peer)
        runtime.start_routine("owner", owner)
        result = self.finish(runtime, "error")
        self.assertIn("ValueError: invalid action parameter", result["error"])
        self.assertEqual("error", children[0].status)
        self.assertEqual("stopped", peer_handle.status)
        self.assertTrue(owner_ended.is_set())

    def test_runtime_timeout_is_explicit_and_does_not_implicitly_stop_work(self):
        runtime = self.runtime()
        started = threading.Event()
        release = threading.Event()

        def routine():
            started.set()
            self.await_signal(runtime, release, "Routine was not released")

        handle = runtime.start_routine("routine", routine)
        self.assertTrue(started.wait(2))
        with self.assertRaises(TimeoutError):
            runtime.run(timeout=0.01)
        self.assertFalse(handle.done.is_set())
        release.set()
        self.finish(runtime)
        self.assertEqual("completed", handle.status)

    def test_all_fixed_samples_assert_success_before_reporting_proof_passed(self):
        class Output:
            def __init__(self):
                self.messages = []
                self.lock = threading.Lock()

            def write(self, message):
                with self.lock:
                    self.messages.append(message)

        for program in ("battle_recovery", "group_wait", "group_concurrent", "stale_activation"):
            with self.subTest(program=program):
                output = Output()
                run_sample(program, output)
                passed = [message for message in output.messages if message.startswith("PROOF PASSED:")]
                self.assertEqual(1, len(passed), output.messages)
                self.assertEqual(passed[0], output.messages[-1])


if __name__ == "__main__":
    print(f"CPython {sys.version_info.major}.{sys.version_info.minor}", flush=True)
    unittest.main(verbosity=2)
