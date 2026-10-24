# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Live screen source and explicitly owned, immutable captured pixels."""

from dataclasses import dataclass
import threading
import uuid


@dataclass(frozen=True, slots=True)
class PixelColor:
    """An RGB sample; each channel is an integer from 0 to 255."""

    red: int
    green: int
    blue: int

    @property
    def rgb(self):
        return (self.red << 16) | (self.green << 8) | self.blue

    def __str__(self):
        return f"#{self.rgb:06X}"


class Frame:
    """One host-owned screenshot. Pixel indices address its actual raster.

    No operation on this object reacquires the screen. Retaining a Frame does
    not reserve an execution turn or stop other routines from capturing.
    """

    def __init__(self, capabilities, frame_id, width, height):
        self._capabilities = capabilities
        self._id = frame_id
        self._width, self._height = width, height
        self._lock = threading.RLock()
        self._closed = False
        self._entered = False

    @property
    def width(self):
        return self._width

    @property
    def height(self):
        return self._height

    @property
    def closed(self):
        with self._lock:
            return self._closed

    def __enter__(self):
        with self._lock:
            self._require_open()
            if self._entered:
                raise RuntimeError("A Frame cannot be entered twice")
            self._entered = True
            return self

    def __exit__(self, exc_type, exc, tb):
        if exc is None:
            self.close()
        else:
            try:
                self.close()
            except Exception:
                # Keep the original authored error/cancellation. The host's
                # session teardown is the backstop if the transport has ended.
                pass
        return False

    def pixel(self, x, y):
        """Read the RGB color at an actual screenshot pixel index."""
        return self.pixels([(x, y)])[0]

    def pixels(self, points):
        """Read 1–1024 actual pixel positions from this same captured picture."""
        with self._lock:
            self._require_open()
            if not isinstance(points, (list, tuple)) or not 1 <= len(points) <= 1024:
                raise ValueError("Read from 1 to 1024 pixel positions at a time")
            detached = []
            for point in points:
                if not isinstance(point, (list, tuple)) or len(point) != 2:
                    raise ValueError("A pixel position needs x and y")
                x, y = point
                if type(x) is not int or type(y) is not int or not (0 <= x < self.width and 0 <= y < self.height):
                    raise ValueError("Pixel indices must be whole numbers inside this Frame")
                detached.append([x, y])
            colors = self._capabilities.frame_pixels(self._id, detached)
            return [PixelColor((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255) for rgb in colors]

    def close(self):
        """Release captured pixels, including after Stop or group cancellation."""
        with self._lock:
            if self._closed:
                return
            try:
                self._capabilities.release_frame(self._id)
            finally:
                self._closed = True

    def _require_open(self):
        if self._closed:
            raise RuntimeError("This Frame is closed")


class Screen:
    """The live screen capture source for this macro run."""

    def __init__(self, capabilities):
        self._capabilities = capabilities

    def capture(self):
        """Retain a current screenshot. Prefer `with macro.screen.capture() as frame:`."""
        # Knowing the ID before submission allows cleanup even if cancellation
        # wins over the host's successful capture reply.
        frame_id = uuid.uuid4().hex
        width, height = self._capabilities.capture_frame(frame_id)
        return Frame(self._capabilities, frame_id, width, height)
