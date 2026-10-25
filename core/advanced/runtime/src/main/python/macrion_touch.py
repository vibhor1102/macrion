# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Typed authored waypoints, independent of recorded Bezier resources."""
from dataclasses import dataclass
import math

from macrion_screen import Point, _finite


@dataclass(frozen=True, slots=True)
class SwipePoint:
    """An actual Point, a finger-down hold in seconds, and outgoing reference-pixel speed."""
    position: Point
    hold: float = 0
    speed: float = 20

    def __post_init__(self):
        if not isinstance(self.position, Point):
            raise ValueError("A SwipePoint needs an actual Point; use Layout.point() for portable coordinates")
        _finite(self.hold, "Waypoint hold", 0, 60)
        _finite(self.speed, "Waypoint speed", 0, 2_147_483_647, exclusive_minimum=True)


def swipe_paths(paths, *, minimum_paths):
    """Detach the whole authored gesture before it waits for an execution turn."""
    if not isinstance(paths, (list, tuple)) or not minimum_paths <= len(paths) <= 10:
        raise ValueError(f"Provide {minimum_paths} to 10 finger paths")
    result, total = [], 0
    for path in paths:
        if not isinstance(path, (list, tuple)) or not 2 <= len(path) <= 256:
            raise ValueError("Each finger path needs 2 to 256 Points or SwipePoints")
        total += len(path)
        if total > 1024:
            raise ValueError("A gesture supports at most 1024 waypoints")
        points, held = [], 0
        for point in path:
            point = SwipePoint(point) if isinstance(point, Point) else point
            if not isinstance(point, SwipePoint):
                raise ValueError("Use actual Points or SwipePoints for a finger path")
            hold = math.floor(float(point.hold) * 1000 + 0.5)
            held += hold
            if held > 60000:
                raise ValueError("A finger path's holds exceed sixty seconds")
            points.append(dict(x=float(point.position.x), y=float(point.position.y), holdMs=hold, speed=float(point.speed)))
        result.append(points)
    return result
