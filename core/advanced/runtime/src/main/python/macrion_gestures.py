# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Bounded recorded geometry shared by authoring and the capability adapter."""
import json
import math


def validate_recorded_strokes(strokes):
    if not isinstance(strokes, list) or not 1 <= len(strokes) <= 10:
        raise ValueError("A gesture needs one to ten strokes")
    encoded = json.dumps(strokes, allow_nan=False)
    if len(encoded) > 128000:
        raise ValueError("Recorded gesture is too large")
    result = json.loads(encoded)
    total = 0
    def number(value):
        try:
            finite = type(value) in (int, float) and math.isfinite(value)
        except OverflowError:
            finite = False
        if not finite:
            raise ValueError("Gesture values must be finite numbers")
        return value
    def point(value):
        if not isinstance(value, dict) or set(value) != {"x", "y"} or any(not 0 <= number(value[k]) <= 2147483647 for k in ("x", "y")):
            raise ValueError("Invalid recorded point")
    for stroke in result:
        if not isinstance(stroke, dict) or set(stroke) != {"path", "duration", "start"}:
            raise ValueError("A stroke requires path, duration and start")
        duration, start = number(stroke["duration"]), number(stroke["start"])
        if duration < .001 or start < 0 or round(start * 1000) + round(duration * 1000) > 60000:
            raise ValueError("Gesture timing must fit within sixty seconds")
        path = stroke["path"]
        if not isinstance(path, dict) or set(path) != {"nodes"} or not isinstance(path["nodes"], list) or not 1 <= len(path["nodes"]) <= 256:
            raise ValueError("Invalid recorded path")
        nodes = path["nodes"]
        total += len(nodes)
        if total > 1024:
            raise ValueError("Recorded gesture is too large")
        for node in nodes:
            if not isinstance(node, dict) or "position" not in node or set(node) - {"position", "controlIn", "controlOut"}:
                raise ValueError("Invalid recorded node")
            point(node["position"])
            for control in ("controlIn", "controlOut"):
                if node.get(control) is not None:
                    point(node[control])
        if len(nodes) == 1 and any(nodes[0].get(k) is not None for k in ("controlIn", "controlOut")):
            raise ValueError("A tap cannot have curve controls")
        for first, second in zip(nodes, nodes[1:]):
            if (first.get("controlOut") is None) != (second.get("controlIn") is None):
                raise ValueError("Curve controls must be paired")
        if len(nodes) > 1 and not any(first["position"] != second["position"] or first.get("controlOut") is not None
                                      for first, second in zip(nodes, nodes[1:])):
            raise ValueError("A swipe must move")
    return result
