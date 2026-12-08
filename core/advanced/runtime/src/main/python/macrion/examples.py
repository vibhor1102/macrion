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
