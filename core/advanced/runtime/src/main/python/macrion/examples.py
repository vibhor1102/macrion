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
