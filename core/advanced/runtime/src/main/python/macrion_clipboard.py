# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Clipboard operations use the same managed Android action boundary as text input."""


class Clipboard:
    def __init__(self, action):
        self._action = action

    def copy(self, text):
        """Replace the device clipboard with text; return whether the request was accepted."""
        return self._action("clipboard_copy", text=text)

    def clear(self):
        """Clear the device clipboard (replace with empty text on Android 8 and older)."""
        return self._action("clipboard_clear")

    def paste(self, text=None):
        """Optionally copy text, then paste into the focused accessibility field."""
        return self._action("clipboard_paste", text=text)
