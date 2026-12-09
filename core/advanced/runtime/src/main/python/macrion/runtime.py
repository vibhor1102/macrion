# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Cooperative execution runtime, structured groups, and immediate stop unwinding."""

from contextlib import AbstractContextManager
import ctypes
import inspect
import math
import threading
import time
import traceback

from .errors import GroupCancelled, MacroStopped
from .geometry import finite_number

_SET_ASYNC_EXC_LOCK = threading.Lock()
_SET_ASYNC_EXC = None


def _get_set_async_exc():
    global _SET_ASYNC_EXC
    with _SET_ASYNC_EXC_LOCK:
        if _SET_ASYNC_EXC is None:
            fn = ctypes.pythonapi.PyThreadState_SetAsyncExc
            fn.argtypes = [ctypes.c_ulong, ctypes.py_object]
            fn.restype = ctypes.c_int
            _SET_ASYNC_EXC = fn
        return _SET_ASYNC_EXC


def _inject_async_stop(thread: threading.Thread):
    if thread is threading.current_thread() or not thread.is_alive() or thread.ident is None:
        return
    try:
        fn = _get_set_async_exc()
        count = fn(ctypes.c_ulong(thread.ident), ctypes.py_object(MacroStopped))
        if count > 1:
            fn(ctypes.c_ulong(thread.ident), ctypes.py_object(None))
    except Exception:
        pass


def _run_uninterruptible_cleanup(fn):
    """Ensure cleanup completes even if an async MacroStopped lands at a finally boundary."""
    while True:
        try:
            fn()
            return
        except MacroStopped:
            pass


def _validate_condition(predicate):
    if not callable(predicate):
        raise TypeError("A condition must be callable")
    if inspect.iscoroutinefunction(predicate) or inspect.isgeneratorfunction(predicate) or inspect.isasyncgenfunction(predicate):
        raise TypeError("Condition callbacks must execute synchronously")


def _require_synchronous_result(result, description: str):
    if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
        if inspect.iscoroutine(result) or inspect.isgenerator(result):
            result.close()
        raise TypeError(f"{description} must execute synchronously")
    return result


class _CancellationToken:
    def __init__(self, parent=None, *, is_macro: bool = False):
        self.parent = parent
        self.is_macro = is_macro
        self.event = threading.Event()
        self.reason = "stopped"

    def cancel(self, reason: str = "stopped"):
        self.reason = reason
        self.event.set()

    def is_cancelled(self) -> bool:
        if self.parent is not None and self.parent.is_cancelled():
            return True
        return self.event.is_set()

    def checkpoint(self):
        if self.parent is not None:
            self.parent.checkpoint()
        if self.event.is_set():
            if self.is_macro:
                raise MacroStopped(self.reason)
            raise GroupCancelled()


class WorkHandle:
    """Completion handle for a managed routine started via macro.start_routine."""

    def __init__(self, name: str, runtime: "Runtime"):
        self.name = name
        self._runtime = runtime
        self.status = "pending"
        self.error = None
        self.done = threading.Event()
        self.thread: threading.Thread | None = None

    def join(self, timeout: float | None = None) -> bool:
        self._runtime._check_callback()
        if self.thread is threading.current_thread():
            raise RuntimeError("Managed work cannot join itself")
        deadline = None if timeout is None else time.monotonic() + finite_number(timeout, "Join timeout", 0.0, 86_400.0)
        while True:
            self._runtime.checkpoint()
            if self.done.is_set():
                return True
            remaining = None if deadline is None else deadline - time.monotonic()
            if remaining is not None and remaining <= 0:
                return False
            self._runtime._macro_token.event.wait(0.02 if remaining is None else min(remaining, 0.02))


class ExecutionGroup(AbstractContextManager):
    """Structured execution turn guard with optional wait/cancel/concurrent policies."""

    def __init__(self, runtime: "Runtime", name: str, policy: str, entry_check=None):
        if policy not in ("wait", "cancel", "concurrent"):
            raise ValueError(f"Unknown execution policy: {policy!r}")
        if entry_check is not None:
            _validate_condition(entry_check)
        self.runtime = runtime
        self.name = name
        self.policy = policy
        self.entry_check = entry_check
        self.entry_result = None
        self.allowed = False
        self.token: _CancellationToken | None = None
        self.children: list[WorkHandle] = []
        self.children_lock = threading.Lock()
        self.owns_turn = False
        self.entered = False
        self.closed = False

    def __enter__(self) -> "ExecutionGroup":
        runtime = self.runtime
        runtime._require_managed()
        if self.token is not None or self.closed:
            raise RuntimeError("An execution group can only be entered once")
        runtime.checkpoint()
        self.token = _CancellationToken(runtime._current_token())
        groups = runtime._local.groups
        groups.append(self)
        try:
            runtime._acquire_group(self)
            self.owns_turn = True
            self.token.checkpoint()
            if self.entry_check is None:
                self.allowed = True
            else:
                self.entry_result = _require_synchronous_result(self.entry_check(), "Execution group entry check")
                self.allowed = bool(self.entry_result)
            self.token.checkpoint()
            self.entered = True
            return self
        except BaseException:
            if self.owns_turn:
                runtime._release_group(self)
            groups.pop()
            self.closed = True
            raise

    def __exit__(self, exc_type, exc, tb):
        runtime = self.runtime
        if exc is not None:
            self.token.cancel("exception")
        try:
            self._join_children()
            if exc is None:
                self.token.checkpoint()
        finally:
            self.closed = True
            runtime._local.groups.pop()
            if self.owns_turn:
                runtime._release_group(self)
        return False

    def _join_children(self):
        stop_deadline = None
        while True:
            with self.children_lock:
                children = tuple(self.children)
            if all(child.done.is_set() for child in children):
                return
            if self.runtime.is_stopping:
                if stop_deadline is None:
                    stop_deadline = time.monotonic() + 0.25
                elif time.monotonic() >= stop_deadline:
                    return
            for child in children:
                if not child.done.is_set():
                    child.done.wait(0.02)


class Runtime:
    """Owns cooperative cancellation, sleep, peer routines, and structured turns."""

    def __init__(
        self,
        on_log=None,
        *,
        on_routine_started=None,
        on_routine_finished=None,
        on_quiescent=None,
        error_formatter=None,
    ):
        self._on_log = on_log
        self._on_routine_started = on_routine_started
        self._on_routine_finished = on_routine_finished
        self._on_quiescent = on_quiescent
        self._error_formatter = error_formatter
        self._local = threading.local()
        self._macro_token = _CancellationToken(is_macro=True)
        self._condition = threading.Condition()
        self._routines: list[WorkHandle] = []
        self._live_routine_count = 0
        self._entrypoint_active = False
        self._quiescent_fired = False
        self._active_groups: list[ExecutionGroup] = []
        self._group_queue: list[ExecutionGroup] = []
        self._active_threads: set[threading.Thread] = set()
        self._threads_lock = threading.Lock()
        self._stop_requested = False
        self._stop_reason = "stopped"
        self._error: tuple[str, str, str, str | None, int | None] | None = None
        self._logs: list[str] = []
        self._logs_lock = threading.Lock()
        self._max_logs = 200

    @property
    def is_stopping(self) -> bool:
        return self._stop_requested or self._macro_token.event.is_set()

    @property
    def logs(self) -> list[str]:
        with self._logs_lock:
            return list(self._logs)

    def log(self, message: str):
        text = str(message)
        with self._logs_lock:
            self._logs.append(text)
            if len(self._logs) > self._max_logs:
                del self._logs[: len(self._logs) - self._max_logs]
        if self._on_log is not None:
            try:
                self._on_log(text)
            except Exception:
                pass

    def checkpoint(self):
        self._current_token().checkpoint()

    def sleep(self, seconds: float):
        delay = finite_number(seconds, "Sleep duration", 0.0, 86_400.0)
        self.checkpoint()
        if delay == 0.0:
            return
        # Wait directly on the macro stop event so stop() wakes sleep immediately.
        token = self._current_token()
        if token is self._macro_token:
            self._macro_token.event.wait(delay)
            self.checkpoint()
            return
        deadline = time.monotonic() + delay
        while True:
            self.checkpoint()
            remaining = deadline - time.monotonic()
            if remaining <= 0.0:
                return
            token.event.wait(min(remaining, 0.02))

    def stop_macro(self, reason: str = "stopped"):
        with self._condition:
            if not self._stop_requested:
                self._stop_requested = True
                self._stop_reason = reason
            self._macro_token.cancel(reason)
            for group in self._active_groups:
                if group.token is not None:
                    group.token.cancel(reason)
            for queued in self._group_queue:
                if queued.token is not None:
                    queued.token.cancel(reason)
            self._condition.notify_all()

    def interrupt_threads(self):
        """Best-effort CPython async exception injection for pure-Python CPU loops."""
        with self._threads_lock:
            threads = [t for t in self._active_threads if t.is_alive() and t.ident is not None]
        for thread in threads:
            _inject_async_stop(thread)

    def execution_group(self, name: str, policy: str = "wait", entry_check=None) -> ExecutionGroup:
        if not isinstance(name, str) or not name.strip():
            raise ValueError("Execution group name must be a non-empty string")
        return ExecutionGroup(self, name, policy, entry_check)

    def start_routine(self, name: str, fn, /, *args, **kwargs) -> WorkHandle:
        if not isinstance(name, str) or not name.strip():
            raise ValueError("Routine name must be a non-empty string")
        if not callable(fn):
            raise TypeError("Routine target must be callable")
        self.checkpoint()
        handle = WorkHandle(name, self)
        parent_token = self._current_token()
        with self._condition:
            self._routines.append(handle)
            self._live_routine_count += 1

        group = self._current_group()
        added_to_group = False
        thread: threading.Thread | None = None

        def _rollback_unstarted():
            if self._on_routine_finished is not None and added_to_group:
                try:
                    self._on_routine_finished()
                except Exception:
                    pass
            with self._condition:
                if handle in self._routines:
                    self._routines.remove(handle)
                self._live_routine_count = max(0, self._live_routine_count - 1)
                handle.done.set()
                self._condition.notify_all()
            if group is not None and added_to_group:
                with group.children_lock:
                    if handle in group.children:
                        group.children.remove(handle)

        def target():
            current_thread = threading.current_thread()
            self._init_thread_local(parent_token)
            try:
                with self._threads_lock:
                    self._active_threads.add(current_thread)
                self.checkpoint()
                _require_synchronous_result(fn(*args, **kwargs), f"Routine {name}")
                handle.status = "completed"
            except (MacroStopped, GroupCancelled):
                handle.status = "cancelled"
            except BaseException as exc:
                handle.status = "error"
                handle.error = exc
                self._record_error(exc)
                self.stop_macro("error")
            finally:
                def _finish():
                    with self._threads_lock:
                        self._active_threads.discard(current_thread)
                    handle.done.set()
                    if self._on_routine_finished is not None:
                        try:
                            self._on_routine_finished()
                        except Exception:
                            pass
                    fire_quiescent = False
                    with self._condition:
                        self._live_routine_count = max(0, self._live_routine_count - 1)
                        if not self._entrypoint_active and self._live_routine_count == 0 and not self._quiescent_fired:
                            self._quiescent_fired = True
                            fire_quiescent = True
                        self._condition.notify_all()
                    if fire_quiescent and self._on_quiescent is not None:
                        try:
                            self._on_quiescent()
                        except Exception:
                            pass

                _run_uninterruptible_cleanup(_finish)

        try:
            if self._on_routine_started is not None:
                self._on_routine_started()
            added_to_group = True
            if group is not None:
                with group.children_lock:
                    group.children.append(handle)
            thread = threading.Thread(target=target, name=f"MacrionPython-{name}", daemon=True)
            handle.thread = thread
            thread.start()
        except BaseException:
            # Only roll back if the OS thread never started; once ident is assigned,
            # target()'s finally handler owns decrementing _live_routine_count.
            if thread is None or (thread.ident is None and not handle.done.is_set()):
                _run_uninterruptible_cleanup(_rollback_unstarted)
            raise
        return handle

    def has_live_routines(self) -> bool:
        with self._condition:
            return self._live_routine_count > 0

    def run_entrypoint(self, fn) -> dict:
        current_thread = threading.current_thread()
        with self._condition:
            self._entrypoint_active = True
        self._init_thread_local(self._macro_token)
        try:
            with self._threads_lock:
                self._active_threads.add(current_thread)
            self.checkpoint()
            _require_synchronous_result(fn(), "Script entrypoint")
            self.join_routines()
            if self._error is not None:
                err_type, err_msg, err_tb, err_file, err_line = self._error
                return self._result(
                    "error",
                    error_type=err_type,
                    error_message=err_msg,
                    traceback_text=err_tb,
                    error_file=err_file,
                    error_line=err_line,
                )
            if self.is_stopping:
                return self._result("stopped", reason=self._stop_reason)
            return self._result("completed")
        except MacroStopped as stopped:
            self.stop_macro(stopped.reason)
            self.join_routines(timeout=0.35)
            reason = self._stop_reason if self._stop_requested else stopped.reason
            return self._result("stopped", reason=reason)
        except GroupCancelled:
            self.stop_macro("cancelled")
            self.join_routines(timeout=0.35)
            return self._result("stopped", reason=self._stop_reason)
        except BaseException as exc:
            self._record_error(exc)
            self.stop_macro("error")
            self.join_routines(timeout=0.35)
            err_type, err_msg, err_tb, err_file, err_line = self._error
            return self._result(
                "error",
                error_type=err_type,
                error_message=err_msg,
                traceback_text=err_tb,
                error_file=err_file,
                error_line=err_line,
            )
        finally:
            def _finish_entry():
                with self._threads_lock:
                    self._active_threads.discard(current_thread)
                fire_quiescent = False
                with self._condition:
                    self._entrypoint_active = False
                    if self._live_routine_count == 0 and not self._quiescent_fired:
                        self._quiescent_fired = True
                        fire_quiescent = True
                    self._condition.notify_all()
                if fire_quiescent and self._on_quiescent is not None:
                    try:
                        self._on_quiescent()
                    except Exception:
                        pass

            _run_uninterruptible_cleanup(_finish_entry)

    def join_routines(self, timeout: float | None = None):
        deadline = None if timeout is None else time.monotonic() + timeout
        while True:
            with self._condition:
                routines = tuple(self._routines)
            if all(r.done.is_set() for r in routines):
                return
            for routine in routines:
                if not routine.done.is_set():
                    wait_s = 0.02 if deadline is None else max(0.0, min(0.02, deadline - time.monotonic()))
                    routine.done.wait(wait_s)
            if deadline is not None and time.monotonic() >= deadline:
                return

    def _record_error(self, exc: BaseException):
        if self._error is not None:
            return
        if self._error_formatter is not None:
            try:
                self._error = self._error_formatter(exc)
                return
            except Exception:
                pass
        tb_text = "".join(traceback.format_exception(type(exc), exc, exc.__traceback__))
        err_file = None
        line = None
        if isinstance(exc, SyntaxError):
            err_file = exc.filename
            line = exc.lineno
        elif exc.__traceback__ is not None:
            frames = traceback.extract_tb(exc.__traceback__)
            if frames:
                err_file = frames[-1].filename
                line = frames[-1].lineno
        self._error = (type(exc).__name__, str(exc), tb_text, err_file, line)

    def _result(
        self,
        status: str,
        *,
        reason: str | None = None,
        error_type: str | None = None,
        error_message: str | None = None,
        traceback_text: str | None = None,
        error_file: str | None = None,
        error_line: int | None = None,
    ) -> dict:
        return {
            "status": status,
            "reason": reason,
            "error_type": error_type,
            "error_message": error_message,
            "traceback": traceback_text,
            "error_file": error_file,
            "error_line": error_line,
            "logs": self.logs,
        }

    def _init_thread_local(self, token: _CancellationToken):
        self._local.token = token
        self._local.groups = []

    def _current_token(self) -> _CancellationToken:
        return getattr(self._local, "token", self._macro_token)

    def _current_group(self) -> ExecutionGroup | None:
        groups = getattr(self._local, "groups", None)
        return groups[-1] if groups else None

    def _require_managed(self):
        if not hasattr(self._local, "groups"):
            raise RuntimeError("Managed execution API requires an active Macrion script run")

    def _check_callback(self):
        self._require_managed()

    def _acquire_group(self, group: ExecutionGroup):
        with self._condition:
            if group.policy == "cancel":
                for active in self._active_groups:
                    if active.token is not None:
                        active.token.cancel("preempted")
                for queued in self._group_queue:
                    if queued.token is not None:
                        queued.token.cancel("preempted")
            if self._can_enter_locked(group):
                self._active_groups.append(group)
                return
            self._group_queue.append(group)
            try:
                while True:
                    group.token.checkpoint()
                    if self._can_enter_locked(group) and self._group_queue[0] is group:
                        self._group_queue.pop(0)
                        self._active_groups.append(group)
                        return
                    self._condition.wait(0.02)
            except BaseException:
                if group in self._group_queue:
                    self._group_queue.remove(group)
                raise

    def _can_enter_locked(self, group: ExecutionGroup) -> bool:
        if not self._active_groups:
            return True
        if group.policy == "concurrent" and all(g.policy == "concurrent" for g in self._active_groups):
            return True
        return False

    def _release_group(self, group: ExecutionGroup):
        with self._condition:
            if group in self._active_groups:
                self._active_groups.remove(group)
            self._condition.notify_all()
