# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Macrion Advanced mode Python SDK."""

from .errors import CapabilityError, GroupCancelled, MacroStopped
from .geometry import Bounds, Insets, Layout, PixelColor, Point, ScreenInfo, SwipePoint
from .program import MacroSession, current, run_source, stop_run
from .runtime import ExecutionGroup, WorkHandle
from .screen import Frame, Match, NumberMatch, OcrCandidate, OcrReadResult, Screen, Template
from .touch import Touch

__all__ = [
    "Bounds",
    "CapabilityError",
    "ExecutionGroup",
    "Frame",
    "GroupCancelled",
    "Insets",
    "Layout",
    "MacroSession",
    "MacroStopped",
    "Match",
    "NumberMatch",
    "OcrCandidate",
    "OcrReadResult",
    "PixelColor",
    "Point",
    "Screen",
    "ScreenInfo",
    "SwipePoint",
    "Template",
    "Touch",
    "WorkHandle",
    "current",
    "run_source",
    "stop_run",
]
