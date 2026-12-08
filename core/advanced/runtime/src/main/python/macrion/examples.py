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
