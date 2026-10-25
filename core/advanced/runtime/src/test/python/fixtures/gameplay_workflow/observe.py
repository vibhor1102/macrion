# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Authored workflow fixture: all scene classifications come from one picture."""
from dataclasses import dataclass
from macrion import Layout, Match, NumberReading


@dataclass(frozen=True)
class View:
    layout: Layout
    home: Match | None
    popup: Match | None
    results: Match | None
    units: tuple[Match, ...]
    ready: bool
    reward: NumberReading | None
    result_label: Match | None


def observe():
    with macro.screen.capture() as frame:
        layout = frame.layout()
        scenes = frame.find_any(["home", "popup", "results"]) or [None] * 3
        units = tuple(frame.find_multi("unit", region=layout.bounds(0, 600, 1280, 720)))
        # Follow-up sampling/regions use the match's actual pixels. They do not
        # reacquire the screen or apply the macro layout a second time.
        ready = frame.pixel(units[0].center.offset(0, units[0].bounds.height / 2)).is_same("#00CC00") if units else False
        result_label = frame.find_text("Battle complete", segment="auto", similarity=1,
            region=scenes[2].bounds.pad_pixels(0, -scenes[2].bounds.height, 0, -scenes[2].bounds.height),
            scale=1.5) if scenes[2] else None
        reward = frame.read_number(region=layout.bounds(900, 40, 1200, 100),
            whitelist="0123456789.,+-", scale=2) if scenes[2] else None
        return View(layout, *scenes, units, ready, reward, result_label)
