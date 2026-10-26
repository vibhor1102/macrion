# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Internal routine/group foundation, independent of Android capabilities.

Ordinary Python functions remain sequential. Managed work cooperates with
cancellation at Macrion operations; terminating a worker which is stuck in
arbitrary Python remains the host's responsibility. This is an alpha runtime,
not the final public authoring API.
"""

from contextlib import AbstractContextManager
from typing import Generic, TypeVar
import inspect
import math
import threading
import time
import traceback


_Result = TypeVar("_Result")


def _validate_condition(predicate):
    if not callable(predicate):
        raise TypeError("A condition must be callable")
    if inspect.iscoroutinefunction(predicate) or inspect.isgeneratorfunction(predicate) or inspect.isasyncgenfunction(predicate):
        raise TypeError("Condition callbacks must execute synchronously")


def _require_synchronous_result(result, description):
    if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
        if inspect.iscoroutine(result) or inspect.isgenerator(result):
            result.close()
        raise TypeError(f"{description} must execute synchronously; returned asynchronous/generator work was not run")
    return result


class GroupCancelled(BaseException):
    """An execution group was cancelled; catch outside that group's body."""


class MacroStopped(BaseException):
    """Internal control flow used to unwind a whole-run Stop or failure."""


class _Token:
    def __init__(self, parent=None, macro=False):
        self.parent = parent
        self.macro = macro
        self.event = threading.Event()

    def cancel(self):
        self.event.set()

    def checkpoint(self):
        # A whole-run Stop takes precedence over a local group cancellation.
        if self.parent is not None:
            self.parent.checkpoint()
        if self.event.is_set():
            if self.macro:
                raise MacroStopped()
            raise GroupCancelled()


class WorkHandle:
    """Diagnostic result and completion signal for one managed function."""

    def __init__(self, name, runtime):
        self.name = name
        self._runtime = runtime
        self.status = "pending"
        self.error = None
        self.done = threading.Event()
        self.thread = None

    def join(self, timeout=None):
        self._runtime._check_callback()
        if self.thread is threading.current_thread():
            raise RuntimeError("Managed work cannot join itself")
        runtime = self._runtime
        # Startup is authored work too. A raw Event.wait here would ignore
        # whole-run Stop until the target happened to finish, then return to
        # later startup statements as though the join had succeeded normally.
        deadline = None if timeout is None else time.monotonic() + runtime._seconds(timeout, "Join timeout")
        while True:
            runtime.checkpoint()
            if self.done.is_set():
                return True
            remaining = None if deadline is None else deadline - time.monotonic()
            if remaining is not None and remaining <= 0:
                return False
            self.done.wait(0.02 if remaining is None else min(remaining, 0.02))


class ExecutionGroup(AbstractContextManager, Generic[_Result]):
    """An admitted action turn and the unchanged result of its entry check.

    Obtain groups from macro.execution_group(). The body must explicitly guard
    its actions with allowed or entry_result; a false check cannot skip a Python
    with-block automatically.
    """
    def __init__(self, runtime, name, policy, entry_check):
        if policy not in ("wait", "cancel", "concurrent"):
            raise ValueError(f"Unknown execution policy: {policy}")
        if entry_check is not None:
            _validate_condition(entry_check)
        self.runtime = runtime
        self.name = name
        self.policy = policy
        self.entry_check = entry_check
        self.entry_result = None
        self.allowed = False
        self.token = None
        self.children = []
        self.children_lock = threading.Lock()
        self.owns_turn = False
        self.entered = False
        self.closed = False

    def __enter__(self):
        runtime = self.runtime
        runtime._require_managed()
        if self.token is not None or self.closed:
            raise RuntimeError("An execution group context can only be entered once")
        runtime.checkpoint()
        self.token = _Token(runtime._current_token())
        groups = runtime._local.groups
        # Nested groups, including groups in owned child work, share their
        # ancestor's turn instead of blocking on their own execution lease.
        self.owns_turn = not groups
        groups.append(self)
        try:
            if self.owns_turn:
                runtime._acquire_group(self)
            runtime.checkpoint()
            if self.entry_check is None:
                self.allowed = True
            else:
                self.entry_result = runtime.check(self.entry_check)
                self.allowed = bool(self.entry_result)
            runtime._emit(
                "group_started" if self.allowed else "group_skipped",
                group=self.name,
                policy=self.policy,
            )
            self.entered = True
            return self
        except BaseException:
            # Python does not call __exit__ if __enter__ raises.
            if self.owns_turn:
                runtime._release_group(self)
            groups.pop()
            self.closed = True
            raise

    def __exit__(self, exc_type, exc, tb):
        runtime = self.runtime
        cancelled = isinstance(exc, (GroupCancelled, MacroStopped))
        if exc is not None:
            self.token.cancel()
        try:
            # Children drain while this group still owns its execution turn.
            # An uncooperative authored child needs the host's hard Stop.
            self._join_children()
            if exc is None:
                try:
                    self.token.checkpoint()
                except (GroupCancelled, MacroStopped):
                    cancelled = True
                    raise
        finally:
            self.closed = True
            runtime._local.groups.pop()
            try:
                runtime._emit(
                    "group_cancelled" if cancelled else "group_finished",
                    group=self.name,
                    policy=self.policy,
                    allowed=self.allowed,
                )
            finally:
                if self.owns_turn:
                    runtime._release_group(self)
        return False

    def _join_children(self):
        while True:
            with self.children_lock:
                children = tuple(self.children)
            for child in children:
                child.done.wait(0.02)
            # A still-running child may explicitly launch another owned child.
            with self.children_lock:
                if all(child.done.is_set() for child in self.children):
                    return


class Runtime:
    """Owns the program, peer routines, group turns and capability operations."""

    def __init__(self, on_event=None):
        if on_event is not None and not callable(on_event):
            raise TypeError("The event callback must be callable")
        self._on_event = on_event
        self._callback_failed = False
        self._local = threading.local()
        self._macro_token = _Token(macro=True)
        self._condition = threading.Condition()
        self._action_lock = threading.Lock()
        self._event_lock = threading.Lock()
        self._sequence = 0
        self._routines = []
        self._program = None
        self._active_groups = []
        self._group_queue = []
        self._closed = False
        self._stop_requested = False
        self._error = None

    def start_program(self, function):
        """Start the authored entry point as managed work, alongside explicit peers.

        Its identity is separate from user routine names. Finishing the program
        does not stop independent peers, and no public name is reserved for it.
        """
        if not callable(function):
            raise TypeError("The program body must be callable")
        self.checkpoint()
        handle = WorkHandle("program.py", self)
        with self._condition:
            if self._closed or self._program is not None:
                raise RuntimeError("The program has already started or finished")
            self._macro_token.checkpoint()
            self._program = handle
        self._start_work(handle, function, (), {}, (), self._macro_token, peer=True, program=True)
        return handle

    def start_routine(self, name, function, /, *args, **kwargs):
        """Start macro-owned work, independent of the caller's group lifetime.

        Launch metadata is positional so body parameters named ``name`` or
        ``function`` still receive their ordinary keyword arguments.
        """
        if not callable(function):
            raise TypeError("A routine body must be callable")
        self.checkpoint()
        handle = WorkHandle(name, self)
        with self._condition:
            if self._closed:
                raise RuntimeError("The macro has already finished")
            self._macro_token.checkpoint()
            if any(item.name == name and not item.done.is_set() for item in self._routines):
                raise ValueError(f"A routine named {name!r} is already running")
            self._routines.append(handle)
        self._start_work(handle, function, args, kwargs, (), self._macro_token, peer=True)
        return handle

    def parallel(self, name, function, /, *args, **kwargs):
        """Start group-owned child work, forwarding every keyword to its body."""
        if not callable(function):
            raise TypeError("A parallel body must be callable")
        self._require_managed()
        self.checkpoint()
        groups = tuple(self._local.groups)
        if not groups:
            raise RuntimeError("Owned parallel work requires an execution group")
        group = groups[-1]
        if any(not ancestor.allowed or ancestor.closed for ancestor in groups):
            raise RuntimeError("Cannot launch work from an inactive execution group")
        handle = WorkHandle(name, self)
        with group.children_lock:
            group.children.append(handle)
        self._start_work(handle, function, args, kwargs, groups, group.token, peer=False)
        return handle

    def execution_group(self, name, policy="wait", entry_check=None):
        """Guard the body with allowed and use entry_result for its fresh match.

        The entry check runs once after admission, preserving its return value
        without rewriting earlier observations. Without a check, allowed is
        True and entry_result remains None.
        """
        self._check_callback()
        return ExecutionGroup(self, name, policy, entry_check)

    def run(self, timeout=None):
        return self.wait(timeout)

    def wait(self, timeout=None):
        """Wait until every peer and its owned work has finished."""
        self._check_callback()
        if getattr(self._local, "handle", None) is not None:
            raise RuntimeError("A routine cannot wait for the entire macro containing itself")
        deadline = None if timeout is None else time.monotonic() + self._seconds(timeout, "Wait timeout")
        with self._condition:
            while (self._program is not None and not self._program.done.is_set()
                   or any(not handle.done.is_set() for handle in self._routines)):
                remaining = None if deadline is None else deadline - time.monotonic()
                if remaining is not None and remaining <= 0:
                    raise TimeoutError("Managed work is still running")
                self._condition.wait(0.02 if remaining is None else min(remaining, 0.02))
            self._closed = True
            status = "error" if self._error else "stopped" if self._stop_requested else "completed"
            result = {
                "status": status,
                "routines": [
                    {"name": item.name, "status": item.status, **({"error": item.error} if item.error else {})}
                    for item in self._routines
                ],
            }
            if self._program is not None:
                result["program"] = {
                    "status": self._program.status,
                    **({"error": self._program.error} if self._program.error else {}),
                }
            if self._error:
                result["error"] = self._error
            return result

    def stop_macro(self):
        """End all peers and groups; the host remains able to hard-stop Python."""
        self._check_callback()
        with self._condition:
            first_stop = not self._macro_token.event.is_set()
            self._stop_requested = True
            self._macro_token.cancel()
            self._condition.notify_all()
        if first_stop:
            self._emit("macro_stopped")
        if getattr(self._local, "handle", None) is not None:
            raise MacroStopped()

    def checkpoint(self):
        self._check_callback()
        self._current_token().checkpoint()

    def sleep(self, seconds):
        seconds = self._seconds(seconds, "Sleep duration")
        deadline = time.monotonic() + seconds
        while True:
            self.checkpoint()
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return
            # Waits are interruptible without injecting exceptions into threads.
            self._macro_token.event.wait(min(remaining, 0.02))

    def check(self, predicate):
        self.checkpoint()
        _validate_condition(predicate)
        try:
            result = predicate()
            return _require_synchronous_result(result, "Condition callbacks")
        finally:
            # Validation disposes native coroutine/generator results before
            # checking the token. Cancellation also takes precedence if a
            # predicate or a nested screen-condition validator raised.
            self.checkpoint()

    def wait_for(self, predicate, timeout, poll_interval=0.02):
        """Immediate check plus bounded polling, returning a fresh match or None."""
        timeout = self._seconds(timeout, "Detection timeout")
        poll_interval = self._seconds(poll_interval, "Polling interval")
        if poll_interval == 0:
            raise ValueError("Polling interval must be greater than zero")
        return self._wait_for(predicate, timeout, poll_interval, scan_cadence=False)

    def wait_for_scans(self, predicate, timeout=0, scan_rate=3):
        """Macrorify-style scan-start cadence; a negative timeout waits until Stop."""
        if type(timeout) not in (int, float) or type(scan_rate) not in (int, float):
            raise ValueError("Search timeout and scan rate must be finite numbers")
        try:
            timeout = float(timeout)
            scan_rate = float(scan_rate)
        except OverflowError as error:
            raise ValueError("Search timeout and scan rate must be finite numbers") from error
        if not math.isfinite(timeout) or not math.isfinite(scan_rate) or scan_rate <= 0:
            raise ValueError("Search timeout must be finite and scan rate must be positive and finite")
        period = self._seconds(1 / scan_rate, "Scan interval")
        return self._wait_for(predicate, None if timeout < 0 else timeout, period, scan_cadence=True)

    def _wait_for(self, predicate, timeout, interval, scan_cadence):
        deadline = None if timeout is None else time.monotonic() + timeout
        while True:
            started = time.monotonic()
            result = self.check(predicate)
            if result:
                return result
            now = time.monotonic()
            remaining = None if deadline is None else deadline - now
            if remaining is not None and remaining <= 0:
                return None
            # The retry is admitted when this failed scan finishes. Like
            # Macrorify, its scheduled start may fall beyond the deadline.
            if scan_cadence:
                self.sleep(max(0, interval - (now - started)))
            else:
                self.sleep(interval if remaining is None else min(interval, remaining))

    def action(self, name, duration=0, fn=None):
        """Run an action, obtaining a default Wait turn when outside a group.

        Explicit groups retain their turn across related actions. Physical
        operations serialize even inside Concurrent groups.
        """
        self._require_managed()
        duration = self._seconds(duration, "Action duration")
        if fn is not None and not callable(fn):
            raise TypeError("An action body must be callable")
        if getattr(self._local, "in_action", False):
            raise RuntimeError("A capability operation cannot recursively invoke another action")
        if not self._local.groups:
            with self.execution_group(name):
                return self._perform_action(name, duration, fn)
        return self._perform_action(name, duration, fn)

    def _perform_action(self, name, duration, fn):
        if any(not ancestor.allowed or ancestor.closed for ancestor in self._local.groups):
            raise RuntimeError("A capability operation requires an active execution group")
        acquired = False
        try:
            while not acquired:
                self.checkpoint()
                acquired = self._action_lock.acquire(timeout=0.02)
            self.checkpoint()
            self._local.in_action = True
            self._emit("action_started", action=name, name=name)
            result = fn() if fn is not None else None
            self.sleep(duration)
            self.checkpoint()
            self._emit("action_finished", action=name, name=name)
            return result
        finally:
            if acquired:
                self._local.in_action = False
                self._action_lock.release()

    def _start_work(self, handle, function, args, kwargs, groups, token, peer, program=False):
        kind = "program" if program else "routine" if peer else "child"

        def body():
            self._local.handle = handle
            self._local.groups = list(groups)
            self._local.token = token
            handle.status = "running"
            try:
                self._emit(f"{kind}_started", name=handle.name)
                self.checkpoint()
                function(*args, **kwargs)
                self.checkpoint()
                handle.status = "completed"
            except GroupCancelled:
                handle.status = "cancelled"
            except MacroStopped:
                handle.status = "stopped"
            except BaseException as error:
                handle.status = "error"
                handle.error = f"{type(error).__name__}: {error}"
                self._fail(handle.error, traceback.format_exc())
            finally:
                try:
                    self._emit(
                        f"{kind}_finished",
                        name=handle.name,
                        status=handle.status,
                        **({"error": handle.error} if handle.error else {}),
                    )
                finally:
                    handle.done.set()
                    with self._condition:
                        self._condition.notify_all()
                    self._local.handle = None
                    self._local.groups = []
                    self._local.token = self._macro_token

        handle.thread = threading.Thread(target=body, name=f"Macrion-{handle.name}", daemon=True)
        try:
            handle.thread.start()
        except BaseException:
            handle.status = "error"
            handle.done.set()
            raise

    def _acquire_group(self, group):
        queued = group.policy != "concurrent"
        waiting = queued
        if queued:
            with self._condition:
                if group.policy == "cancel":
                    # Recovery cancels only execution ongoing at arrival and
                    # reserves the next exclusive turn while that work drains.
                    # Earlier recovery reservations retain their order; queued
                    # Wait groups will still perform a fresh entry check later.
                    index = next(
                        (i for i, item in enumerate(self._group_queue) if item.policy != "cancel"),
                        len(self._group_queue),
                    )
                    self._group_queue.insert(index, group)
                    for previous in self._active_groups:
                        previous.token.cancel()
                else:
                    self._group_queue.append(group)
                self._condition.notify_all()
        else:
            with self._condition:
                waiting = any(item.policy == "cancel" for item in self._group_queue)
        acquired = False
        try:
            if waiting:
                self._emit("group_waiting", group=group.name, policy=group.policy)
            with self._condition:
                while True:
                    group.token.checkpoint()
                    pending_recovery = any(item.policy == "cancel" for item in self._group_queue)
                    if (group.policy == "concurrent" and not pending_recovery) or (
                        queued and
                        self._group_queue[0] is group and not self._active_groups
                    ):
                        self._active_groups.append(group)
                        if queued:
                            self._group_queue.remove(group)
                        acquired = True
                        return
                    self._condition.wait(0.02)
        finally:
            if queued and not acquired:
                with self._condition:
                    if group in self._group_queue:
                        self._group_queue.remove(group)
                    self._condition.notify_all()

    def _release_group(self, group):
        with self._condition:
            if group in self._active_groups:
                self._active_groups.remove(group)
            self._condition.notify_all()

    def _current_token(self):
        groups = getattr(self._local, "groups", ())
        if groups:
            return groups[-1].token
        return getattr(self._local, "token", self._macro_token)

    def _require_managed(self):
        self._check_callback()
        if getattr(self._local, "handle", None) is None:
            raise RuntimeError("This operation requires a managed routine or child")

    def _check_callback(self):
        if getattr(self._local, "in_callback", False):
            raise RuntimeError("Diagnostic callbacks cannot invoke or wait for managed operations")

    def _fail(self, message, detail):
        with self._condition:
            first_error = self._error is None
            if first_error:
                self._error = message
            self._macro_token.cancel()
            self._condition.notify_all()
        if first_error:
            self._emit("macro_error", error=message, detail=detail)

    def _emit(self, event_type, **fields):
        if self._on_event is None or self._callback_failed:
            return
        with self._event_lock:
            self._sequence += 1
            sequence = self._sequence
        handle = getattr(self._local, "handle", None)
        event = {"seq": sequence, "type": event_type, **fields}
        if handle is not None:
            event["routine"] = handle.name
        # This trusted diagnostic transport runs outside coordinator locks. It
        # must be thread-safe, return promptly, and not invoke or wait for
        # managed operations; seq preserves logical diagnostic ordering.
        self._local.in_callback = True
        try:
            self._on_event(event)
        except Exception as error:
            # Disable a broken transport rather than recursively reporting
            # its failure through that same callback.
            self._callback_failed = True
            message = f"Diagnostic transport failed: {type(error).__name__}: {error}"
            with self._condition:
                if self._error is None:
                    self._error = message
                self._macro_token.cancel()
                self._condition.notify_all()
            raise RuntimeError(message) from error
        finally:
            self._local.in_callback = False

    @staticmethod
    def _seconds(value, label):
        value = float(value)
        if not math.isfinite(value) or value < 0:
            raise ValueError(f"{label} must be finite and nonnegative")
        return value
