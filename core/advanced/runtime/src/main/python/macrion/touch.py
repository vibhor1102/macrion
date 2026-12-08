# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Touch gestures and system navigation actions backed by AndroidActionExecutor."""

import json
import math
import random
import re

from .errors import CapabilityError
from .geometry import Bounds, Point, SwipePoint, finite_number
from .screen import Match, NumberMatch, OcrCandidate, TextMatch, _call_bridge

_PACKAGE_NAME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")

_TAPPABLE_MATCH_TYPES = (Match, TextMatch, OcrCandidate, NumberMatch)

_MAX_GESTURE_DURATION_S = 60.0
_MAX_COORD = 2_147_483_647


def _coerce_point(target_or_x, y=None) -> Point:
    if isinstance(target_or_x, _TAPPABLE_MATCH_TYPES):
        if y is not None:
            raise ValueError(f"Do not pass y when tapping a {type(target_or_x).__name__}")
        return target_or_x.click_point
    if isinstance(target_or_x, Bounds):
        if y is not None:
            raise ValueError("Do not pass y when tapping Bounds")
        return target_or_x.center
    if isinstance(target_or_x, Point):
        if y is not None:
            raise ValueError("Do not pass y when passing a Point")
        return target_or_x
    if isinstance(target_or_x, (tuple, list)) and len(target_or_x) == 2 and y is None:
        return Point(
            finite_number(target_or_x[0], "x", 0, _MAX_COORD),
            finite_number(target_or_x[1], "y", 0, _MAX_COORD),
        )
    if type(target_or_x) in (int, float) and type(y) in (int, float):
        return Point(
            finite_number(target_or_x, "x", 0, _MAX_COORD),
            finite_number(y, "y", 0, _MAX_COORD),
        )
    raise ValueError("Expected Match, Point, Bounds, (x, y) tuple, or x and y numbers")


class Touch:
    """Touch and global action controller bound to the active Android accessibility session."""

    def __init__(self, runtime, bridge, screen):
        self._runtime = runtime
        self._bridge = bridge
        self._screen = screen

    def tap(
        self,
        target_or_x,
        y=None,
        *,
        duration: float = 0.05,
        repeat: int = 1,
        delay_before: float = 0.0,
        delay_after: float = 0.0,
        jitter: float = 0.0,
    ) -> bool:
        base = _coerce_point(target_or_x, y)
        geometry_gen = target_or_x._geometry_gen if isinstance(target_or_x, _TAPPABLE_MATCH_TYPES) else None
        duration_ms = max(1, int(round(finite_number(duration, "Tap duration", 0.001, _MAX_GESTURE_DURATION_S) * 1000.0)))
        if type(repeat) is not int or repeat < 0:
            raise ValueError("repeat must be a nonnegative integer")
        delay_before_s = finite_number(delay_before, "delay_before", 0.0, 600.0)
        delay_after_s = finite_number(delay_after, "delay_after", 0.0, 600.0)
        jitter_px = finite_number(jitter, "jitter", 0.0, 500.0)

        if repeat == 0:
            self._runtime.checkpoint()
            return True

        bounds_info = self._screen.info() if jitter_px > 0.0 else None
        for _ in range(repeat):
            self._runtime.sleep(delay_before_s)
            px, py = int(round(base.x)), int(round(base.y))
            if bounds_info is not None:
                px = min(bounds_info.width - 1, max(0, int(round(base.x + random.uniform(-jitter_px, jitter_px)))))
                py = min(bounds_info.height - 1, max(0, int(round(base.y + random.uniform(-jitter_px, jitter_px)))))
            tap_payload: dict = {"x": px, "y": py, "durationMs": duration_ms}
            if geometry_gen is not None:
                tap_payload["geometryGen"] = geometry_gen
            data = _call_bridge(
                self._runtime,
                self._bridge.tapJson,
                json.dumps(tap_payload),
            )
            if not isinstance(data, dict) or data.get("completed") is not True:
                raise CapabilityError("Host tap gesture did not complete")
            self._runtime.sleep(delay_after_s)
        return True

    def swipe(
        self,
        start,
        end,
        *,
        duration: float = 0.3,
        repeat: int = 1,
        delay_before: float = 0.0,
        delay_after: float = 0.0,
    ) -> bool:
        p1 = _coerce_point(start)
        p2 = _coerce_point(end)
        duration_ms = max(1, int(round(finite_number(duration, "Swipe duration", 0.001, _MAX_GESTURE_DURATION_S) * 1000.0)))
        if type(repeat) is not int or repeat < 0:
            raise ValueError("repeat must be a nonnegative integer")
        delay_before_s = finite_number(delay_before, "delay_before", 0.0, 600.0)
        delay_after_s = finite_number(delay_after, "delay_after", 0.0, 600.0)

        if repeat == 0:
            self._runtime.checkpoint()
            return True

        payload = json.dumps({
            "startX": int(round(p1.x)),
            "startY": int(round(p1.y)),
            "endX": int(round(p2.x)),
            "endY": int(round(p2.y)),
            "durationMs": duration_ms,
        })
        for _ in range(repeat):
            self._runtime.sleep(delay_before_s)
            data = _call_bridge(self._runtime, self._bridge.swipeJson, payload)
            if not isinstance(data, dict) or data.get("completed") is not True:
                raise CapabilityError("Host swipe gesture did not complete")
            self._runtime.sleep(delay_after_s)
        return True

    def multi_swipe(
        self,
        paths,
        *,
        delay_before: float = 0.0,
        delay_after: float = 0.0,
    ) -> bool:
        if not isinstance(paths, (list, tuple)) or not 1 <= len(paths) <= 10:
            raise ValueError("Provide 1 to 10 finger paths")
        delay_before_s = finite_number(delay_before, "delay_before", 0.0, 600.0)
        delay_after_s = finite_number(delay_after, "delay_after", 0.0, 600.0)

        serialized_paths = []
        total_points = 0
        for path in paths:
            if not isinstance(path, (list, tuple)) or not 2 <= len(path) <= 256:
                raise ValueError("Each finger path must have 2 to 256 waypoints")
            total_points += len(path)
            if total_points > 1024:
                raise ValueError("Multi-swipe exceeds 1024 total waypoints")
            waypoints = []
            for wp in path:
                item = SwipePoint(wp) if isinstance(wp, Point) else wp
                if not isinstance(item, SwipePoint):
                    raise ValueError("Waypoints must be Point or SwipePoint instances")
                waypoints.append({
                    "x": float(item.position.x),
                    "y": float(item.position.y),
                    "holdMs": int(math.floor(float(item.hold) * 1000.0 + 0.5)),
                    "speed": float(item.speed),
                })
            serialized_paths.append(waypoints)

        self._runtime.sleep(delay_before_s)
        data = _call_bridge(
            self._runtime,
            self._bridge.multiSwipeJson,
            json.dumps({"paths": serialized_paths}),
        )
        if not isinstance(data, dict) or data.get("completed") is not True:
            raise CapabilityError("Host multi-swipe gesture did not complete")
        self._runtime.sleep(delay_after_s)
        return True

    def back(self) -> bool:
        return self._global_action("back")

    def home(self) -> bool:
        return self._global_action("home")

    def recents(self) -> bool:
        return self._global_action("recents")

    def set_text(self, text: str, *, submit: bool = False) -> bool:
        """Set text on the currently focused UI input via Accessibility.

        Falls back to paste if direct Accessibility text setting fails. Passing
        ``""`` clears the focused input. When ``submit=True``, requests IME enter
        afterward (Android 11+). Never logs the entered text. Returns ``False``
        when no focusable input is active or IME validation fails.
        """
        if not isinstance(text, str):
            raise ValueError("text must be a str")
        if len(text) > 10_000:
            raise ValueError("text length exceeds 10000 characters")
        if not isinstance(submit, bool):
            raise ValueError("submit must be a bool")

        payload = json.dumps({"text": text, "submit": submit}, ensure_ascii=False)
        data = _call_bridge(self._runtime, self._bridge.setTextJson, payload)
        return isinstance(data, dict) and data.get("completed") is True

    def launch_app(self, package_name: str) -> bool:
        """Launch an ordinary installed application's main launcher activity by package name."""
        if not isinstance(package_name, str):
            raise ValueError("package_name must be a str")
        clean = package_name.strip()
        if not clean or len(clean) > 255 or not _PACKAGE_NAME_RE.match(clean):
            raise ValueError("package_name must be a valid Android application package name")

        data = _call_bridge(self._runtime, self._bridge.launchAppJson, clean)
        return isinstance(data, dict) and data.get("completed") is True

    def _global_action(self, action: str) -> bool:
        data = _call_bridge(self._runtime, self._bridge.globalActionJson, action)
        return isinstance(data, dict) and data.get("completed") is True
