# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Typed errors and cancellation control flow for Macrion Advanced mode."""


class CapabilityError(Exception):
    """Raised when an Android capability fails or is unavailable.

    Distinct from returning None when an image or target is simply not present on screen.
    """


class GroupCancelled(BaseException):
    """Raised when a structured execution group is cancelled."""


class MacroStopped(BaseException):
    """Raised to unwind script execution immediately on Stop or permission revocation."""

    def __init__(self, reason: str = "stopped"):
        super().__init__(reason)
        self.reason = reason
