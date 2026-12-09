# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""MacroSession facade and isolated script runner for Macrion Advanced mode."""

import builtins
from contextlib import redirect_stdout
import importlib
import io
import json
import linecache
from pathlib import Path
import re
import sys
import threading
import traceback
import types

from .errors import CapabilityError, GroupCancelled, MacroStopped
from .runtime import Runtime
from .screen import Screen
from .touch import Touch

_MAX_SOURCE_LENGTH = 256_000
_MAX_PENDING_STOPS = 128
_HOST_DATA_PREFIX_RE = re.compile(r"/data/(?:user/\d+|data)/[^/\s\"']+(?:/files|/no_backup|/cache)?/")
_MACRION_PKG_DIR = Path(__file__).resolve().parent
_PYTHON_STDLIB_DIR = Path(traceback.__file__).resolve().parent
_HOST_RUNNER_FUNCTIONS = {"run_entrypoint", "target", "execute"}


def _normalize_script_label(script_name: str) -> str:
    clean = (script_name or "program.py").replace("\\", "/").lstrip("/")
    return clean or "program.py"


def _make_error_formatter(
    *,
    cache_key: str,
    script_label: str,
    project_root: Path | None,
    data_root: Path | None,
    log_root: Path | None,
):
    resolved_project = project_root.resolve() if project_root is not None else None
    resolved_data = data_root.resolve() if data_root is not None else None
    resolved_log = log_root.resolve() if log_root is not None else None

    replacements: list[tuple[str, str]] = [(cache_key, script_label)]
    if resolved_project is not None:
        replacements.append((str(resolved_project), ""))
    if resolved_data is not None:
        replacements.append((str(resolved_data), "<data_dir>"))
    if resolved_log is not None:
        replacements.append((str(resolved_log), "<log_dir>"))
    replacements.append((str(_MACRION_PKG_DIR), "<macrion>"))
    replacements.sort(key=lambda item: len(item[0]), reverse=True)

    def sanitize_path(raw_path: str | None) -> tuple[str | None, bool]:
        if not raw_path:
            return (None, False)
        if raw_path == cache_key:
            return (script_label, True)
        if raw_path.startswith("<frozen ") or (raw_path.startswith("<") and raw_path.endswith(">")):
            return (raw_path, False)
        normalized = raw_path.replace("\\", "/")
        if normalized.startswith("AssetFinder/"):
            parts = normalized.split("/", 2)
            if len(parts) >= 3 and parts[1].startswith("stdlib-"):
                return (f"<stdlib>/{parts[2]}", False)
            if "macrion/" in normalized:
                return ("<macrion>/" + normalized.split("macrion/", 1)[1], False)
            return (f"<asset>/{parts[-1]}", False)
        try:
            resolved = Path(raw_path).resolve()
        except Exception:
            resolved = None
        if resolved is not None:
            if resolved_project is not None and (resolved == resolved_project or resolved_project in resolved.parents):
                rel = resolved.relative_to(resolved_project).as_posix()
                return ((script_label if rel == "." else rel), True)
            if resolved_data is not None and (resolved == resolved_data or resolved_data in resolved.parents):
                rel = resolved.relative_to(resolved_data).as_posix()
                return (("<data_dir>" if rel == "." else f"<data_dir>/{rel}"), False)
            if resolved_log is not None and (resolved == resolved_log or resolved_log in resolved.parents):
                rel = resolved.relative_to(resolved_log).as_posix()
                return (("<log_dir>" if rel == "." else f"<log_dir>/{rel}"), False)
            if resolved == _MACRION_PKG_DIR or _MACRION_PKG_DIR in resolved.parents:
                rel = resolved.relative_to(_MACRION_PKG_DIR).as_posix()
                return (f"<macrion>/{rel}", False)
            if resolved == _PYTHON_STDLIB_DIR or _PYTHON_STDLIB_DIR in resolved.parents:
                rel = resolved.relative_to(_PYTHON_STDLIB_DIR).as_posix()
                return (f"<stdlib>/{rel}", False)
        redacted = _HOST_DATA_PREFIX_RE.sub("<app>/", normalized)
        return (redacted, False)

    def sanitize_text(text: str | None) -> str:
        if not text:
            return ""
        out = text
        for prefix, label in replacements:
            if not prefix:
                continue
            if label:
                out = out.replace(prefix + "/", label + "/").replace(prefix + "\\", label + "/").replace(prefix, label)
            else:
                out = out.replace(prefix + "/", "").replace(prefix + "\\", "").replace(prefix, ".")
        return _HOST_DATA_PREFIX_RE.sub("<app>/", out)

    def sanitize_tb_exception(te: traceback.TracebackException):
        if te.stack:
            filtered = []
            dropping_host_prefix = True
            for frame in te.stack:
                clean_name, _ = sanitize_path(frame.filename)
                if dropping_host_prefix and clean_name in ("<macrion>/runtime.py", "<macrion>/program.py") and frame.name in _HOST_RUNNER_FUNCTIONS:
                    continue
                dropping_host_prefix = False
                frame.filename = clean_name or script_label
                filtered.append(frame)
            te.stack[:] = filtered
        te_filename = getattr(te, "filename", None)
        if te_filename:
            clean_file, _ = sanitize_path(te_filename)
            te.filename = clean_file or script_label
        te_msg = getattr(te, "msg", None)
        if te_msg:
            te.msg = sanitize_text(te_msg)
        if te.__cause__ is not None:
            sanitize_tb_exception(te.__cause__)
        if te.__context__ is not None:
            sanitize_tb_exception(te.__context__)

    def format_error(exc: BaseException) -> tuple[str, str, str, str | None, int | None]:
        te = traceback.TracebackException.from_exception(exc)
        user_location: tuple[str, int] | None = None
        fallback_location: tuple[str | None, int | None] | None = None
        if te.stack:
            for frame in te.stack:
                clean_name, is_user = sanitize_path(frame.filename)
                if clean_name in ("<macrion>/runtime.py", "<macrion>/program.py") and frame.name in _HOST_RUNNER_FUNCTIONS:
                    continue
                if is_user and clean_name:
                    user_location = (clean_name, frame.lineno)
                if clean_name and not clean_name.startswith("<macrion>/"):
                    fallback_location = (clean_name, frame.lineno)
                elif fallback_location is None:
                    fallback_location = (clean_name, frame.lineno)

        sanitize_tb_exception(te)

        if isinstance(exc, SyntaxError):
            err_file, _ = sanitize_path(exc.filename)
            err_file = err_file or script_label
            err_line = exc.lineno
            if getattr(exc, "msg", None):
                err_msg = sanitize_text(exc.msg)
                if err_line is not None:
                    err_msg = f"{err_msg} ({err_file}, line {err_line})"
            else:
                err_msg = sanitize_text(str(exc))
        else:
            if user_location is not None:
                err_file, err_line = user_location
            elif fallback_location is not None:
                err_file, err_line = fallback_location
            else:
                err_file, err_line = (script_label, None)
            err_msg = sanitize_text(str(exc))

        tb_text = sanitize_text("".join(te.format())).rstrip()
        return (type(exc).__name__, err_msg, tb_text, err_file, err_line)

    return format_error
_ACTIVE_RUNTIMES_LOCK = threading.Lock()
_ACTIVE_RUNTIMES: dict[str, Runtime] = {}
_ORPHAN_RUNTIMES: dict[str, Runtime] = {}
_PENDING_STOPS: dict[str, str] = {}
_CURRENT_MACRO = threading.local()


class _LogWriter(io.TextIOBase):
    """Line-buffered writer routing script print() calls into Runtime logs."""

    def __init__(self, runtime: Runtime):
        self._runtime = runtime
        self._buffer = ""

    def write(self, text: str) -> int:
        if not text:
            return 0
        self._buffer += text
        while "\n" in self._buffer:
            line, self._buffer = self._buffer.split("\n", 1)
            self._runtime.log(line)
        return len(text)

    def flush(self):
        if self._buffer:
            self._runtime.log(self._buffer)
            self._buffer = ""


class MacroSession:
    """Primary user-facing facade exposed as `macro` during script execution."""

    CapabilityError = CapabilityError
    GroupCancelled = GroupCancelled

    def __init__(
        self,
        runtime: Runtime,
        bridge,
        *,
        settings: dict | None = None,
        data_dir: Path | None = None,
        log_dir: Path | None = None,
    ):
        self._runtime = runtime
        self._bridge = bridge
        self._settings = dict(settings or {})
        self._data_dir = data_dir
        self._log_dir = log_dir
        self._screen: Screen | None = None
        self._touch: Touch | None = None

        def tap_delegate(target_or_x, y=None, **kwargs):
            return self.touch.tap(target_or_x, y, **kwargs)

        self._screen = Screen(runtime, bridge, tap_delegate)
        self._touch = Touch(runtime, bridge, self._screen)

    @property
    def screen(self) -> Screen:
        return self._screen

    @property
    def touch(self) -> Touch:
        return self._touch

    @property
    def is_stopping(self) -> bool:
        return self._runtime.is_stopping

    @property
    def data_dir(self) -> Path:
        if self._data_dir is None:
            raise RuntimeError("data_dir is unavailable without a configured script directory")
        return self._data_dir

    @property
    def log_dir(self) -> Path:
        if self._log_dir is None:
            raise RuntimeError("log_dir is unavailable without a configured script directory")
        return self._log_dir

    def tap(self, target_or_x, y=None, **kwargs) -> bool:
        return self.touch.tap(target_or_x, y, **kwargs)

    def swipe(self, start, end, **kwargs) -> bool:
        return self.touch.swipe(start, end, **kwargs)

    def sleep(self, seconds: float):
        self._runtime.sleep(seconds)

    def checkpoint(self):
        self._runtime.checkpoint()

    def stop(self, reason: str = "stopped"):
        self._runtime.stop_macro(reason)
        raise MacroStopped(reason)

    def log(self, *args, sep: str = " "):
        self._runtime.log(sep.join(str(arg) for arg in args))

    def setting(self, name: str, default=None):
        if not isinstance(name, str) or not name:
            raise ValueError("Setting name must be a non-empty string")
        if name in self._settings:
            return self._settings[name]
        return default

    def execution_group(self, name: str, policy: str = "wait", entry_check=None):
        return self._runtime.execution_group(name, policy=policy, entry_check=entry_check)

    def start_routine(self, name: str, fn, /, *args, **kwargs):
        return self._runtime.start_routine(name, fn, *args, **kwargs)


def current() -> MacroSession:
    """Return the MacroSession active on the current run thread."""
    session = getattr(_CURRENT_MACRO, "session", None)
    if session is None:
        raise RuntimeError("No active Macrion macro session on this thread")
    return session


def _is_module_under_dir(module, project_root: Path) -> bool:
    if module is None:
        return False
    mod_file = getattr(module, "__file__", None)
    if mod_file:
        try:
            resolved = Path(mod_file).resolve()
            if resolved == project_root or project_root in resolved.parents:
                return True
        except Exception:
            pass
    spec = getattr(module, "__spec__", None)
    locations = getattr(spec, "submodule_search_locations", None) if spec is not None else None
    if locations:
        for loc in locations:
            try:
                resolved = Path(loc).resolve()
                if resolved == project_root or project_root in resolved.parents:
                    return True
            except Exception:
                pass
    return False


def has_active_workers() -> bool:
    """Return True while any prior script child routine thread is still winding down."""
    with _ACTIVE_RUNTIMES_LOCK:
        return bool(_ACTIVE_RUNTIMES or _ORPHAN_RUNTIMES)


def stop_run(run_id: str, reason: str = "stopped", interrupt: bool = True) -> bool:
    """Signal a specific run (or its surviving routines) to stop immediately; never touches other runs."""
    with _ACTIVE_RUNTIMES_LOCK:
        runtime = _ACTIVE_RUNTIMES.get(run_id) or _ORPHAN_RUNTIMES.get(run_id)
        if runtime is None:
            _PENDING_STOPS[run_id] = reason
            if len(_PENDING_STOPS) > _MAX_PENDING_STOPS:
                _PENDING_STOPS.pop(next(iter(_PENDING_STOPS)))
            return False
    runtime.stop_macro(reason)
    if interrupt:
        runtime.interrupt_threads()
    return True


def run_source(
    source: str,
    bridge,
    *,
    run_id: str = "default",
    script_name: str = "program.py",
    settings_json: str | None = None,
    data_dir: str | None = None,
    log_dir: str | None = None,
    project_dir: str | None = None,
    on_log=None,
) -> str:
    """Compile and run user Python source synchronously in an isolated module namespace.

    Returns a JSON string with keys:
      status: 'completed' | 'stopped' | 'error'
      reason, error_type, error_message, traceback, error_file, error_line, logs
    """
    if not isinstance(source, str) or not source.strip():
        return json.dumps({
            "status": "error",
            "reason": None,
            "error_type": "ValueError",
            "error_message": "Script source is empty",
            "traceback": None,
            "error_file": None,
            "error_line": None,
            "logs": [],
        })
    if len(source) > _MAX_SOURCE_LENGTH:
        return json.dumps({
            "status": "error",
            "reason": None,
            "error_type": "ValueError",
            "error_message": f"Script exceeds maximum source size ({_MAX_SOURCE_LENGTH} chars)",
            "traceback": None,
            "error_file": None,
            "error_line": None,
            "logs": [],
        })

    settings = json.loads(settings_json) if settings_json else {}
    if not isinstance(settings, dict):
        return json.dumps({
            "status": "error",
            "reason": None,
            "error_type": "ValueError",
            "error_message": "Settings JSON must decode to an object",
            "traceback": None,
            "error_file": None,
            "error_line": None,
            "logs": [],
        })

    on_routine_started = getattr(bridge, "notifyRoutineStarted", None)
    on_routine_finished = getattr(bridge, "notifyRoutineFinished", None)
    cleanup_env_fn = None

    def _on_runtime_quiescent():
        with _ACTIVE_RUNTIMES_LOCK:
            _ORPHAN_RUNTIMES.pop(run_id, None)
        if cleanup_env_fn is not None:
            cleanup_env_fn()

    data_path = Path(data_dir) if data_dir else None
    log_path = Path(log_dir) if log_dir else None
    project_path = Path(project_dir) if project_dir else None
    script_label = _normalize_script_label(script_name)
    cache_key = f"<macrion:{run_id}:{script_label}>"

    runtime = Runtime(
        on_log=on_log,
        on_routine_started=on_routine_started,
        on_routine_finished=on_routine_finished,
        on_quiescent=_on_runtime_quiescent,
        error_formatter=_make_error_formatter(
            cache_key=cache_key,
            script_label=script_label,
            project_root=project_path,
            data_root=data_path,
            log_root=log_path,
        ),
    )

    macro = MacroSession(
        runtime,
        bridge,
        settings=settings,
        data_dir=data_path,
        log_dir=log_path,
    )

    module_name = f"macrion_user_{run_id}"
    module = types.ModuleType(module_name)
    module.__file__ = script_label
    module.__package__ = ""
    module.__dict__["macro"] = macro
    linecache.cache[cache_key] = (
        len(source),
        None,
        source.splitlines(True),
        cache_key,
    )

    missing = object()
    previous_macro = builtins.__dict__.get("macro", missing)
    previous_module = sys.modules.get(module_name, missing)
    previous_session = getattr(_CURRENT_MACRO, "session", missing)
    preexisting_modules = set(sys.modules.keys())
    added_sys_path = None
    resolved_project_dir = None
    registered = False
    log_writer = _LogWriter(runtime)
    cleanup_lock = threading.Lock()
    env_cleaned = False

    def cleanup_environment():
        nonlocal env_cleaned
        with cleanup_lock:
            if env_cleaned:
                return
            env_cleaned = True
        linecache.cache.pop(cache_key, None)
        # Evict project modules BEFORE removing project_dir from sys.path so shared
        # _NamespacePath entries retain their search locations while inspected.
        if resolved_project_dir is not None:
            for loaded_name in list(sys.modules.keys()):
                if loaded_name in preexisting_modules or loaded_name == module_name:
                    continue
                loaded_mod = sys.modules.get(loaded_name)
                if _is_module_under_dir(loaded_mod, resolved_project_dir):
                    sys.modules.pop(loaded_name, None)
                    parent_name, _, child_attr = loaded_name.rpartition(".")
                    if parent_name:
                        parent_mod = sys.modules.get(parent_name)
                        if parent_mod is not None and getattr(parent_mod, child_attr, None) is loaded_mod:
                            try:
                                delattr(parent_mod, child_attr)
                            except AttributeError:
                                pass
        if added_sys_path is not None:
            try:
                sys.path.remove(added_sys_path)
            except ValueError:
                pass
            importlib.invalidate_caches()
        if previous_macro is missing:
            builtins.__dict__.pop("macro", None)
        else:
            builtins.macro = previous_macro
        if previous_module is missing:
            sys.modules.pop(module_name, None)
        else:
            sys.modules[module_name] = previous_module

    cleanup_env_fn = cleanup_environment

    try:
        if data_path is not None:
            data_path.mkdir(parents=True, exist_ok=True)
        if log_path is not None:
            log_path.mkdir(parents=True, exist_ok=True)

        with _ACTIVE_RUNTIMES_LOCK:
            pending_reason = _PENDING_STOPS.pop(run_id, None)
            if pending_reason is not None:
                return json.dumps({
                    "status": "stopped",
                    "reason": pending_reason,
                    "error_type": None,
                    "error_message": None,
                    "traceback": None,
                    "error_file": None,
                    "error_line": None,
                    "logs": [],
                })
            _ACTIVE_RUNTIMES[run_id] = runtime
            registered = True

        builtins.macro = macro
        _CURRENT_MACRO.session = macro
        sys.modules[module_name] = module
        if project_dir:
            resolved_project_dir = Path(project_dir).resolve()
            resolved_dir = str(resolved_project_dir)
            if resolved_dir not in sys.path:
                sys.path.insert(0, resolved_dir)
                added_sys_path = resolved_dir
            importlib.invalidate_caches()

        def execute():
            code = compile(source, cache_key, "exec")
            with redirect_stdout(log_writer):
                exec(code, module.__dict__, module.__dict__)
                log_writer.flush()

        result = runtime.run_entrypoint(execute)
        log_writer.flush()
        result["logs"] = runtime.logs
        return json.dumps(result)
    finally:
        if previous_session is missing:
            if hasattr(_CURRENT_MACRO, "session"):
                delattr(_CURRENT_MACRO, "session")
        else:
            _CURRENT_MACRO.session = previous_session

        orphaned = False
        if registered:
            with _ACTIVE_RUNTIMES_LOCK:
                if _ACTIVE_RUNTIMES.get(run_id) is runtime:
                    del _ACTIVE_RUNTIMES[run_id]
                if runtime.has_live_routines():
                    _ORPHAN_RUNTIMES[run_id] = runtime
                    orphaned = True
        if not orphaned:
            cleanup_environment()
