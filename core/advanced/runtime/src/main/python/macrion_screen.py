# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Live screen source and explicitly owned, immutable captured pixels."""

from dataclasses import dataclass, field, replace
import math
import threading
import uuid

from macrion_capabilities import CapabilityError


def _finite(value, name, minimum, maximum, *, exclusive_minimum=False):
    if type(value) not in (int, float):
        raise ValueError(f"{name} must be a finite number")
    try:
        value = float(value)
    except OverflowError as error:
        raise ValueError(f"{name} is outside the supported range") from error
    if not math.isfinite(value) or value > maximum or value < minimum or exclusive_minimum and value == minimum:
        raise ValueError(f"{name} is outside the supported range")
    return value


@dataclass(frozen=True, slots=True)
class Point:
    """An actual screen-pixel position, including when returned by detection."""
    x: float
    y: float

    def __post_init__(self):
        for value in (self.x, self.y):
            _finite(value, "Actual pixel coordinate", 0, 2_147_483_647)


@dataclass(frozen=True, slots=True)
class Bounds:
    """Actual pixel bounds. Right and bottom are exclusive, as with Python slices."""
    left: int
    top: int
    right: int
    bottom: int

    def __post_init__(self):
        if (any(type(value) is not int or not 0 <= value <= 2_147_483_647
                for value in (self.left, self.top, self.right, self.bottom))
                or self.right <= self.left or self.bottom <= self.top):
            raise ValueError("Bounds must be a positive rectangle of actual pixel indices")

    @property
    def width(self):
        return self.right - self.left

    @property
    def height(self):
        return self.bottom - self.top

    @property
    def center(self):
        return Point(self.left + self.width // 2, self.top + self.height // 2)


_UNSET = object()


@dataclass(frozen=True, slots=True)
class Template:
    """Reusable image defaults. Variants never change this object or its resource."""
    resource: str
    similarity: float = 0.7
    scale: float = 1.0
    color_tolerance: float | None = None

    def __post_init__(self):
        if not isinstance(self.resource, str) or not self.resource:
            raise ValueError("A Template requires an owned image resource key")
        _finite(self.similarity, "Similarity", 0, 1, exclusive_minimum=True)
        _finite(self.scale, "Template scale", 0, 16, exclusive_minimum=True)
        if self.color_tolerance is not None:
            _finite(self.color_tolerance, "Color tolerance", 0, 100)

    def with_options(self, *, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET):
        values = {key: value for key, value in (
            ("similarity", similarity), ("scale", scale), ("color_tolerance", color_tolerance)) if value is not _UNSET}
        return replace(self, **values)


@dataclass(frozen=True, slots=True)
class Match:
    """A fixed image observation; clicking uses this recorded position."""
    score: float
    bounds: Bounds
    _click: object = field(repr=False, compare=False)

    @property
    def center(self):
        return self.bounds.center

    def click(self, duration=None, *, repeat=1, delay_before=0, delay_after=0.1):
        """Click the recorded center; repeats/delays use the normal gesture lane."""
        return self._click(self.center, duration, repeat=repeat, delay_before=delay_before, delay_after=delay_after)


def _find(capabilities, image, region, similarity, scale, color_tolerance, limit, frame=None, dimensions=None):
    # Match Macrorify: a configured Template's settings take precedence over
    # per-search matching options, including its defaults. Regions/limits still
    # belong to the search. Use with_options() to create a changed Template.
    template = image if isinstance(image, Template) else Template(image).with_options(
        similarity=similarity, scale=scale, color_tolerance=color_tolerance)
    if region is not None and not isinstance(region, Bounds):
        raise ValueError("Use Bounds for an explicit region in actual screen pixels")
    if type(limit) is not int or not 1 <= limit <= 256:
        raise ValueError("Image result limit must be an integer from 1 to 256")
    result = capabilities.find_images(template.resource, similarity=float(template.similarity), scale=float(template.scale),
        color_tolerance=None if template.color_tolerance is None else float(template.color_tolerance),
        region=None if region is None else dict(left=region.left, top=region.top, right=region.right, bottom=region.bottom),
        limit=limit, frame=frame)
    if not isinstance(result, dict) or set(result) != {"width", "height", "matches"}:
        raise CapabilityError("Image search returned invalid observation metadata")
    width, height = result["width"], result["height"]
    if (any(type(v) is not int or not 0 < v <= 2_147_483_647 for v in (width, height))
            or dimensions is not None and dimensions != (width, height)):
        raise CapabilityError("Image search returned inconsistent Frame dimensions")
    entries = result["matches"]
    if not isinstance(entries, list) or len(entries) > limit:
        raise CapabilityError("Image search returned an invalid match list")
    matches = []
    for entry in entries:
        try:
            if not isinstance(entry, dict) or set(entry) != {"left", "top", "right", "bottom", "score"}:
                raise ValueError("Invalid match fields")
            score = _finite(entry["score"], "Match score", float(template.similarity), 1)
            bounds = Bounds(entry["left"], entry["top"], entry["right"], entry["bottom"])
            if bounds.right > width or bounds.bottom > height:
                raise ValueError("Match outside screen")
            if region is not None and (bounds.left < region.left or bounds.top < region.top or
                                      bounds.right > region.right or bounds.bottom > region.bottom):
                raise ValueError("Match outside region")
            if matches and score > matches[-1].score:
                raise ValueError("Matches are not ordered by score")
            if any(bounds.left < old.bounds.right and bounds.right > old.bounds.left and
                   bounds.top < old.bounds.bottom and bounds.bottom > old.bounds.top for old in matches):
                raise ValueError("Duplicate overlapping image occurrences")
        except (ValueError, TypeError, OverflowError) as error:
            raise CapabilityError("Image search returned invalid match data") from error
        matches.append(Match(score, bounds, capabilities.click_point))
    return matches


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

    def pixel(self, x, y=None):
        """Read the RGB color at an actual screenshot pixel index."""
        return self.pixels([x if isinstance(x, Point) and y is None else (x, y)])[0]

    def pixels(self, points):
        """Read 1–1024 actual pixel positions from this same captured picture."""
        with self._lock:
            self._require_open()
            if not isinstance(points, (list, tuple)) or not 1 <= len(points) <= 1024:
                raise ValueError("Read from 1 to 1024 pixel positions at a time")
            detached = []
            for point in points:
                if isinstance(point, Point):
                    point = (math.floor(point.x), math.floor(point.y))
                if not isinstance(point, (list, tuple)) or len(point) != 2:
                    raise ValueError("A pixel position needs x and y")
                x, y = point
                if type(x) is not int or type(y) is not int or not (0 <= x < self.width and 0 <= y < self.height):
                    raise ValueError("Pixel indices must be whole numbers inside this Frame")
                detached.append([x, y])
            colors = self._capabilities.frame_pixels(self._id, detached)
            return [PixelColor((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255) for rgb in colors]

    def find(self, image, *, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET):
        """Find the best image in this picture. Template settings take precedence."""
        hits = self.find_multi(image, region=region, similarity=similarity, scale=scale,
                             color_tolerance=color_tolerance, limit=1)
        return hits[0] if hits else None

    def find_multi(self, image, *, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, limit=256):
        """Find separate, non-overlapping image occurrences, best score first."""
        with self._lock:
            self._require_open()
            return _find(self._capabilities, image, region, similarity, scale, color_tolerance, limit,
                         frame=self._id, dimensions=(self.width, self.height))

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

    def template(self, resource, *, similarity=0.7, scale=1.0, color_tolerance=None):
        """Configure reusable defaults. Scale multiplies automatic display scaling."""
        self._capabilities.require_owned_target(resource)
        return Template(resource, similarity, scale, color_tolerance)

    def find(self, image, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET):
        """Find the best match, optionally waiting on current pictures. Times are seconds."""
        hits = self.find_multi(image, region=region, similarity=similarity, scale=scale,
                             color_tolerance=color_tolerance, limit=1, timeout=timeout, scan_rate=scan_rate)
        return hits[0] if hits else None

    def find_multi(self, image, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, limit=256):
        """Return separate occurrences from the first successful current picture."""
        return self._capabilities.wait_for_scans(
            lambda: _find(self._capabilities, image, region, similarity, scale, color_tolerance, limit),
            timeout, scan_rate) or []

    def wait(self, image, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET):
        """Wait for disappearance, matching Macrorify Region.wait; return a boolean."""
        return bool(self._capabilities.wait_for_scans(
            lambda: not _find(self._capabilities, image, region, similarity, scale, color_tolerance, 1),
            timeout, scan_rate))

    def capture(self):
        """Retain a current screenshot. Prefer `with macro.screen.capture() as frame:`."""
        # Knowing the ID before submission allows cleanup even if cancellation
        # wins over the host's successful capture reply.
        frame_id = uuid.uuid4().hex
        width, height = self._capabilities.capture_frame(frame_id)
        return Frame(self._capabilities, frame_id, width, height)
