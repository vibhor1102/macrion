# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Execute one exact saved Python revision inside the isolated worker.

The injected ``macro`` facade is provisional for the internal architecture
alpha. Ordinary Python remains ordinary Python; the facade owns explicit peers,
execution groups and calls to host-owned Android capabilities.
"""

import inspect
import builtins
from contextlib import nullcontext
import json
import math
import sys
import threading
import traceback
import types

from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import ExecutionGroup, GroupCancelled, MacroStopped, Runtime, WorkHandle
from macrion_screen import Screen, Frame, PixelColor, Template, Match, Point, Bounds, Layout, Insets, ScreenInfo
from macrion_touch import SwipePoint, swipe_paths
from macrion_clipboard import Clipboard
from macrion_ocr import TextMatch, NumberReading
from macrion_text_search import TextTemplate
from macrion_project import read_project, import_project, MAX_FILE_BYTES
from macrion_run_files import RuntimePaths, RunConsole


_MAX_SOURCE_LENGTH = 128_000
_MAX_SNAPSHOT_LENGTH = 64_000


def _primitive(value):
    if type(value) not in (type(None), bool, int, float, str):
        return False
    return not isinstance(value, float) or math.isfinite(value)


def _setting_type(value):
    # JSON does not retain an integer-versus-float distinction consistently
    # across the Android boundary, but a bool must never stand in for a number.
    return "number" if type(value) in (int, float) else type(value)


def _snapshot(snapshot_json):
    if not isinstance(snapshot_json, str) or len(snapshot_json) > _MAX_SNAPSHOT_LENGTH:
        raise ValueError("Missing or oversized saved-program snapshot")
    snapshot = json.loads(snapshot_json)
    if not isinstance(snapshot, dict):
        raise ValueError("The saved-program snapshot must be an object")
    for key in ("id", "name"):
        if not isinstance(snapshot.get(key), str) or not snapshot[key]:
            raise ValueError(f"The saved-program snapshot requires {key}")
    if type(snapshot.get("revision")) is not int or snapshot["revision"] <= 0:
        raise ValueError("The saved-program snapshot requires a positive integer revision")
    targets = snapshot.get("targets")
    if not isinstance(targets, list) or any(not isinstance(target, str) or not target for target in targets):
        raise ValueError("Owned target IDs must be a list of nonempty strings")
    if len(set(targets)) != len(targets):
        raise ValueError("Owned target IDs must be unique")
    settings = snapshot.get("settings")
    if not isinstance(settings, dict) or any(
        not isinstance(key, str) or not key or not _primitive(value)
        for key, value in settings.items()
    ):
        raise ValueError("Setting defaults must be named finite JSON primitives")
    if "referenceLayout" in snapshot:
        reference = snapshot["referenceLayout"]
        if not isinstance(reference, dict) or set(reference) != {"width", "height", "policy", "anchor"}:
            raise ValueError("Invalid saved reference layout")
        Layout(reference["width"], reference["height"], reference["width"], reference["height"],
               reference["policy"], reference["anchor"])
    return snapshot


class _Macro:
    """Session-bound facade; users can catch cancellation outside a group."""

    GroupCancelled = GroupCancelled

    def __init__(self, runtime, capabilities, settings, output, reference=None, paths=None):
        self._runtime = runtime
        self._capabilities = capabilities
        self._settings = dict(settings)
        self._output = output
        self._screen = Screen(capabilities, reference=reference)
        self._clipboard = Clipboard(self._device_action)
        self._paths = paths

    def _runtime_paths(self):
        if self._paths is None:
            raise RuntimeError("Runtime file paths are available in a saved macro run")
        return self._paths

    @property
    def data_dir(self):
        return self._runtime_paths().data_dir

    @property
    def log_dir(self):
        return self._runtime_paths().log_dir

    @property
    def log_file(self):
        return self._runtime_paths().log_file

    @property
    def screen(self):
        return self._screen

    @property
    def clipboard(self):
        return self._clipboard

    def start_routine(self, name, function, /, *args, **kwargs):
        return self._runtime.start_routine(name, self._body(function), *args, **kwargs)

    def parallel(self, name, function, /, *args, **kwargs):
        return self._runtime.parallel(name, self._body(function), *args, **kwargs)

    def execution_group(self, name, policy="wait", entry_check=None):
        return self._runtime.execution_group(name, policy=policy, entry_check=entry_check)

    def check(self, predicate):
        return self._runtime.check(predicate)

    def wait_for(self, predicate, timeout, poll_interval=0.02):
        return self._runtime.wait_for(predicate, timeout, poll_interval)

    def sleep(self, seconds):
        return self._runtime.sleep(seconds)

    def detect_image(self, target, *, threshold=None, region=None, layout=None):
        return self._capabilities.detect_image(target, threshold=threshold, region=region, layout=layout)

    def detect_color(self, target, *, threshold=None, region=None, layout=None):
        return self._capabilities.detect_color(target, threshold=threshold, region=region, layout=layout)

    def detect_text(self, target, *, min_similarity=None, region=None, layout=None):
        return self._capabilities.detect_text(target, min_similarity=min_similarity, region=region, layout=layout)

    def detect_number(self, target, *, region=None, layout=None):
        return self._capabilities.detect_number(target, region=region, layout=layout)

    def check_images(self, images, predicate):
        """Return one current image batch when an ordinary Python condition holds."""
        if not callable(predicate):
            raise TypeError("A screen condition predicate must be callable")
        matches = self._capabilities.detect_images(images)
        return self._check_matches(matches, predicate)

    def check_screen(self, checks, predicate):
        """Evaluate an ordinary condition over one current image/color/text/number batch."""
        if not callable(predicate):
            raise TypeError("A screen condition predicate must be callable")
        if inspect.iscoroutinefunction(predicate) or inspect.isgeneratorfunction(predicate) or inspect.isasyncgenfunction(predicate):
            raise TypeError("Screen condition predicates must execute synchronously")
        matches = self._capabilities.detect_screen(checks)
        return self._check_matches(matches, predicate)

    def _check_matches(self, matches, predicate):
        def evaluate():
            result = predicate(matches)
            if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
                if inspect.iscoroutine(result) or inspect.isgenerator(result):
                    result.close()
                raise TypeError("Screen condition predicates must execute synchronously; returned asynchronous/generator work was not run")
            return bool(result)

        return matches if self._runtime.check(evaluate) else None

    def tap(self, x, y=None, duration=None, *, repeat=1, delay_before=0, delay_after=0.1):
        if isinstance(x, Point):
            if y is not None:
                raise ValueError("A Point already contains x and y; supply duration by keyword")
            x, y = math.floor(x.x + 0.5), math.floor(x.y + 0.5)
        return self._capabilities.perform_tap(x, y, duration, repeat=repeat,
                                              delay_before=delay_before, delay_after=delay_after)

    def swipe(self, start_x, start_y, end_x=None, end_y=None, duration=None, *, repeat=1, delay_before=0, delay_after=0.1):
        if isinstance(start_x, Point) or isinstance(start_y, Point):
            if not isinstance(start_x, Point) or not isinstance(start_y, Point) or end_x is not None or end_y is not None:
                raise ValueError("Use two Points or four numeric swipe coordinates; supply duration by keyword")
            start_x, start_y, end_x, end_y = (math.floor(v + 0.5) for v in (start_x.x, start_x.y, start_y.x, start_y.y))
        return self._capabilities.perform_swipe(start_x, start_y, end_x, end_y, duration, repeat=repeat,
                                                delay_before=delay_before, delay_after=delay_after)

    def gesture(self, strokes, *, layout=None, repeat=1, delay_before=0, delay_after=0.1):
        return self._capabilities.perform_gesture(strokes, layout=layout, repeat=repeat,
                                                  delay_before=delay_before, delay_after=delay_after)

    def swipe_path(self, points, *, repeat=1, delay_before=0, delay_after=0.1):
        return self._capabilities.perform_timed_swipe(swipe_paths([points], minimum_paths=1),
            repeat=repeat, delay_before=delay_before, delay_after=delay_after)

    def multi_swipe(self, paths, *, repeat=1, delay_before=0, delay_after=0.1):
        return self._capabilities.perform_timed_swipe(swipe_paths(paths, minimum_paths=2),
            repeat=repeat, delay_before=delay_before, delay_after=delay_after)

    def _device_action(self, operation, **options):
        return self._runtime.action(operation, fn=lambda: self._capabilities.device_action(operation, **options))

    def write_text(self, text, validate=False):
        return self._device_action("write_text", text=text, validate=validate)

    def system_action(self, action):
        return self._device_action("system_action", action=action)

    def external_action(self, name):
        return self._device_action("external_action", name=name)

    def notify(self, title, message, importance=3):
        return self._device_action("notify", title=title, message=message, importance=importance)

    def play_sound(self, uri):
        return self._device_action("play_sound", uri=uri)

    def capture_screenshot(self, folder_uri=None, folder_name=None):
        return self._device_action("capture_screenshot", folder_uri=folder_uri, folder_name=folder_name)

    def send_intent(self, action, broadcast=False, component=None, data=None, flags=0, extras=None):
        return self._device_action("send_intent", action=action, broadcast=broadcast,
                                   component=component, data=data, flags=flags,
                                   extras={} if extras is None else extras)

    def stop_macro(self):
        return self._runtime.stop_macro()

    def report(self, message):
        self._runtime.checkpoint()
        self._output.write(str(message))

    def setting(self, key):
        if not isinstance(key, str) or key not in self._settings:
            raise ValueError(f"Unknown declared macro setting: {key}")
        value = self._capabilities.read_setting(key)
        if not _primitive(value) or _setting_type(value) != _setting_type(self._settings[key]):
            raise CapabilityError(f"The host returned an invalid value for setting {key!r}")
        # This is a newly received ordinary Python value. Earlier locals are
        # intentionally retained when the host's chosen value changes later.
        return value

    @staticmethod
    def _body(function):
        if not callable(function):
            raise TypeError("A routine body must be callable")

        def call(*args, **kwargs):
            result = function(*args, **kwargs)
            if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
                if inspect.iscoroutine(result) or inspect.isgenerator(result):
                    result.close()
                raise TypeError("Managed routine bodies must execute synchronously; returned asynchronous/generator work was not run")
            return result

        return call


def run_project(directory, snapshot_json, output, bridge):
    """Run the complete staged project; only program.py starts automatically."""
    return _run_program(None, snapshot_json, output, bridge, directory)


def run_source(source, snapshot_json, output, bridge):
    return _run_program(source, snapshot_json, output, bridge)


def _run_program(source, snapshot_json, output, bridge, directory=None):
    try:
        snapshot = _snapshot(snapshot_json)
        paths = RuntimePaths.from_metadata(snapshot["runtimeFiles"]) if "runtimeFiles" in snapshot else None
        with (RunConsole(paths, output) if paths is not None else nullcontext(output)) as run_output:
            try:
                root = None
                if directory is not None:
                    root, source = read_project(directory)
                with (import_project(root) if root is not None else nullcontext()):
                    return _execute_source(source, snapshot, run_output, bridge, root, paths)
            except BaseException:
                run_output.error(traceback.format_exc())
                return {"status": "error"}
    except BaseException:
        output.error(traceback.format_exc())
        return {"status": "error"}


def _execute_source(source, snapshot, output, bridge, project_directory, paths):
    """Compile/execute once, then join explicit macro-owned peers.

    A first clear failure is reported before joining so Android can invalidate
    capabilities and terminate a worker whose other authored peer is stuck.
    No arbitrary Python instruction is executed by the host/editor process.
    """
    failure_lock = threading.Lock()
    failed = False

    def failure(detail):
        nonlocal failed
        with failure_lock:
            if failed:
                return
            failed = True
        output.error(detail)

    def event(item):
        if item["type"] == "macro_error":
            failure(item.get("detail") or item["error"])

    runtime = Runtime(on_event=event)
    module_name = "__macrion_macro__" if project_directory is None else "__main__"
    missing = object()
    previous_module = sys.modules.get(module_name, missing)
    module = None
    sdk = None
    previous_sdk = sys.modules.get("macrion", missing)
    previous_macro = getattr(builtins, "macro", missing)
    macro = None
    try:
        if not isinstance(source, str) or (len(source) > _MAX_SOURCE_LENGTH if project_directory is None else
                                          len(source.encode("utf-8")) > MAX_FILE_BYTES):
            raise ValueError("Missing or oversized saved Python source")
        filename = f"macro://{snapshot['id']}/{snapshot['revision']}" if project_directory is None else str(project_directory / "program.py")
        code = compile(source, filename, "exec", dont_inherit=True)
        capabilities = Capabilities(runtime, bridge, targets=snapshot["targets"])
        macro = _Macro(runtime, capabilities, snapshot["settings"], output, snapshot.get("referenceLayout"), paths)
        # Every ordinary imported helper sees the same run-scoped built-in.
        builtins.macro = macro
        module = types.ModuleType(module_name)
        module.__file__ = filename
        module.macro = macro
        sdk = types.ModuleType("macrion")
        sdk.macro = macro
        sdk.Screen, sdk.Frame, sdk.PixelColor = Screen, Frame, PixelColor
        sdk.Template, sdk.Match, sdk.Point, sdk.Bounds = Template, Match, Point, Bounds
        sdk.Layout = Layout
        sdk.Insets, sdk.ScreenInfo = Insets, ScreenInfo
        sdk.SwipePoint = SwipePoint
        sdk.Clipboard = Clipboard
        sdk.TextMatch, sdk.NumberReading = TextMatch, NumberReading
        sdk.TextTemplate = TextTemplate
        sdk.ExecutionGroup, sdk.WorkHandle = ExecutionGroup, WorkHandle
        sdk.__all__ = ["macro", "Screen", "Frame", "PixelColor", "Template", "TextTemplate", "Match", "Point", "Bounds", "Layout", "Insets", "ScreenInfo", "SwipePoint", "Clipboard", "TextMatch", "NumberReading", "ExecutionGroup", "WorkHandle"]
        sys.modules["macrion"] = sdk
        # Standard Python helpers such as dataclasses resolve a class's module
        # through sys.modules. Retain the module until every managed peer drains.
        sys.modules[module_name] = module
        exec(code, module.__dict__, module.__dict__)
    except MacroStopped:
        # A peer can stop the macro while module-level authored setup is still
        # reaching a Macrion checkpoint. Preserve Stop as control flow; a known
        # peer error has already emitted its separate macro_error event.
        runtime.stop_macro()
        return runtime.run()
    except BaseException:
        failure(traceback.format_exc())
        runtime.stop_macro()
        runtime.run()
        return {"status": "error"}
    else:
        result = runtime.run()
        if result["status"] == "error":
            failure(result["error"])
        return result
    finally:
        if macro is not None:
            if previous_macro is missing:
                builtins.__dict__.pop("macro", None)
            else:
                builtins.macro = previous_macro
        if sdk is not None and sys.modules.get("macrion") is sdk:
            if previous_sdk is missing:
                del sys.modules["macrion"]
            else:
                sys.modules["macrion"] = previous_sdk
        if module is not None and sys.modules.get(module_name) is module:
            if previous_module is missing:
                del sys.modules[module_name]
            else:
                sys.modules[module_name] = previous_module
