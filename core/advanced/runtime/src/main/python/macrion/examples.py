# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Straightforward built-in example scripts for Macrion Advanced mode."""

CAPTURE_MATCH_TAP_EXAMPLE = '''"""Capture a frame, match an image template, and tap the matched button."""

with macro.screen.capture() as frame:
    match = frame.find("target_button", similarity=0.85)
    if match is not None:
        macro.log(f"Found target at {match.click_point.x},{match.click_point.y} (score={match.score:.2f})")
        match.tap()
    else:
        macro.log("Target not found on screen")
'''

MULTI_CHECK_REGION_EXAMPLE = '''"""Check multiple conditions against one captured frame within a bounded region."""

hud = macro.screen.layout(1080, 2400).bounds(60, 1700, 1020, 2260)

with macro.screen.capture() as frame:
    ready, confirm = frame.find_all(["ready_badge", "confirm_btn"], region=hud)
    if ready and confirm:
        macro.log(f"Confirmed via {confirm.template} (score={confirm.score:.2f})")
        confirm.tap()
    else:
        fallback = frame.find_any(["claim_btn", "skip_btn"], region=hud)
        if fallback is not None:
            macro.log(f"Handled fallback {fallback.template}")
            fallback.tap()
'''

MIXED_FRAME_PARITY_EXAMPLE = '''"""Compose number OCR, color-area matching, and text OCR over a single retained Frame."""

hud = macro.screen.layout(1080, 2400)
hp_roi = hud.bounds(140, 1800, 360, 1860)
ready_roi = hud.bounds(40, 1800, 120, 1880)
btn_roi = hud.bounds(600, 1780, 1000, 1920)

with macro.screen.capture() as frame:
    hp = frame.find_number(region=hp_roi, min_confidence=0.80)
    ready_color = frame.find_color("#2EAF50", region=ready_roi, tolerance=8)
    heal_btn = frame.find_text("HEAL", region=btn_roi, similarity=0.85)
    if hp is not None and hp.value < 50 and ready_color is not None and heal_btn is not None:
        macro.log(f"HP={hp.value:.0f} ({hp.text}); tapping {heal_btn.text}")
        heal_btn.tap()
'''

MACRION_SETTINGS_SELF_CHECK = '''"""Run from Macrion's Advanced tab on the English 1080×1920 portrait QA emulator."""

from time import monotonic

ui = macro.screen.layout(1080, 1920)
top_bar = ui.bounds(0, 40, 1080, 260)
settings_button = ui.bounds(944, 85, 1070, 211)


def wait_for_header(text, timeout, consecutive=2):
    deadline = monotonic() + timeout
    matches = 0
    while True:
        with macro.screen.capture() as frame:
            match = frame.find_text(text, region=top_bar, similarity=0.85)
        matches = matches + 1 if match is not None else 0
        if matches >= consecutive:
            return match
        remaining = deadline - monotonic()
        if remaining <= 0:
            return None
        macro.sleep(min(0.2, remaining))


def require_header(text, snapshot_name):
    match = wait_for_header(text, timeout=4.0)
    if match is None:
        snapshot = macro.screen.save_frame(snapshot_name)
        raise TimeoutError(f"Expected {text!r}. Screenshot saved in log/frames/{snapshot.name}")
    return match


require_header("Advanced scripts", "missing_home.png")
macro.tap(settings_button)
settings = require_header("Settings", "missing_settings.png")

# Deliberately look for an absent label to exercise diagnostic capture.
if wait_for_header("NONEXISTENT_QA_BADGE", timeout=0.35, consecutive=1) is None:
    snapshot = macro.screen.save_frame("verify_timeout.png")
    macro.log(f"Expected timeout. Screenshot saved in log/frames/{snapshot.name}")
else:
    raise AssertionError("Unexpected QA badge in Settings")

macro.touch.back()
restored = require_header("Advanced scripts", "missing_return.png")
macro.log(f"Self-check completed: opened={settings.text} restored={restored.text}")
'''
