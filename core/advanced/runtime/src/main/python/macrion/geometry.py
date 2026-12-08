# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Immutable geometry, color, layout, and touch waypoint types."""

from dataclasses import dataclass, replace
import math

_MAX_COORD = 2_147_483_647
_UNSET = object()

_LAYOUT_ANCHORS = {
    "top_left": (0.0, 0.0),
    "top": (0.5, 0.0),
    "top_right": (1.0, 0.0),
    "left": (0.0, 0.5),
    "center": (0.5, 0.5),
    "right": (1.0, 0.5),
    "bottom_left": (0.0, 1.0),
    "bottom": (0.5, 1.0),
    "bottom_right": (1.0, 1.0),
}


def finite_number(
    value,
    name: str,
    minimum: float,
    maximum: float,
    *,
    exclusive_minimum: bool = False,
) -> float:
    if type(value) not in (int, float):
        raise ValueError(f"{name} must be a finite number")
    try:
        numeric = float(value)
    except OverflowError as error:
        raise ValueError(f"{name} is outside the supported range") from error
    if (
        not math.isfinite(numeric)
        or numeric > maximum
        or numeric < minimum
        or (exclusive_minimum and numeric == minimum)
    ):
        raise ValueError(f"{name} is outside the supported range")
    return numeric


@dataclass(frozen=True, slots=True)
class Point:
    """Actual screen-pixel coordinate."""

    x: float
    y: float

    def __post_init__(self):
        finite_number(self.x, "Point x", 0, _MAX_COORD)
        finite_number(self.y, "Point y", 0, _MAX_COORD)

    def offset(self, dx: float, dy: float = 0) -> "Point":
        dx_f = finite_number(dx, "Pixel x offset", -_MAX_COORD, _MAX_COORD)
        dy_f = finite_number(dy, "Pixel y offset", -_MAX_COORD, _MAX_COORD)
        return Point(self.x + dx_f, self.y + dy_f)


@dataclass(frozen=True, slots=True)
class Bounds:
    """Actual pixel bounds; right and bottom are exclusive."""

    left: int
    top: int
    right: int
    bottom: int

    def __post_init__(self):
        if (
            any(type(v) is not int or not 0 <= v <= _MAX_COORD for v in (self.left, self.top, self.right, self.bottom))
            or self.right <= self.left
            or self.bottom <= self.top
        ):
            raise ValueError("Bounds must be a nonempty rectangle of nonnegative pixel integers")

    @property
    def width(self) -> int:
        return self.right - self.left

    @property
    def height(self) -> int:
        return self.bottom - self.top

    @property
    def center(self) -> Point:
        return Point(self.left + self.width // 2, self.top + self.height // 2)

    def offset(self, dx: int, dy: int = 0, *, width: int | None = None, height: int | None = None) -> "Bounds":
        target_w = self.width if width is None else width
        target_h = self.height if height is None else height
        if any(type(v) is not int for v in (dx, dy, target_w, target_h)):
            raise ValueError("Bounds offsets and dimensions must be integers")
        left = self.left + dx
        top = self.top + dy
        return Bounds(left, top, left + target_w, top + target_h)

    def pad_pixels(self, left: int, top: int = 0, right: int = 0, bottom: int = 0) -> "Bounds":
        if any(type(v) is not int for v in (left, top, right, bottom)):
            raise ValueError("Bounds padding must use integers")
        return Bounds(self.left + left, self.top + top, self.right - right, self.bottom - bottom)


@dataclass(frozen=True, slots=True)
class Insets:
    """Display cutout/safe insets in actual pixels."""

    left: int
    top: int
    right: int
    bottom: int

    def __post_init__(self):
        if any(type(v) is not int or not 0 <= v <= _MAX_COORD for v in (self.left, self.top, self.right, self.bottom)):
            raise ValueError("Insets must be nonnegative pixel integers")


@dataclass(frozen=True, slots=True)
class ScreenInfo:
    """Display geometry metadata without implicitly capturing pixels."""

    width: int
    height: int
    rotation: int | None = None
    density_dpi: int | None = None
    cutout_insets: Insets | None = None

    def __post_init__(self):
        if any(type(v) is not int or not 0 < v <= _MAX_COORD for v in (self.width, self.height)):
            raise ValueError("Display dimensions must be positive integers")
        if self.rotation is not None and (type(self.rotation) is not int or self.rotation not in (0, 90, 180, 270)):
            raise ValueError("Display rotation must be 0, 90, 180, 270, or None")
        if self.density_dpi is not None and (type(self.density_dpi) is not int or not 0 < self.density_dpi <= _MAX_COORD):
            raise ValueError("Display density must be a positive integer or None")
        if self.cutout_insets is not None and (
            not isinstance(self.cutout_insets, Insets)
            or self.cutout_insets.left > self.width
            or self.cutout_insets.right > self.width
            or self.cutout_insets.top > self.height
            or self.cutout_insets.bottom > self.height
        ):
            raise ValueError("Cutout insets must fit within the display")

    @property
    def bounds(self) -> Bounds:
        return Bounds(0, 0, self.width, self.height)


@dataclass(frozen=True, slots=True)
class PixelColor:
    """RGB color sample at an actual screen pixel."""

    r: int
    g: int
    b: int

    def __post_init__(self):
        if any(type(v) is not int or not 0 <= v <= 255 for v in (self.r, self.g, self.b)):
            raise ValueError("RGB channels must be integers in 0..255")

    @classmethod
    def from_rgb_int(cls, rgb: int) -> "PixelColor":
        if type(rgb) is not int:
            raise ValueError("RGB integer expected")
        return cls((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF)

    @property
    def rgb(self) -> int:
        return (self.r << 16) | (self.g << 8) | self.b

    @property
    def hex(self) -> str:
        return f"#{self.r:02X}{self.g:02X}{self.b:02X}"


@dataclass(frozen=True, slots=True)
class Layout:
    """Reference-to-device coordinate mapper producing actual pixels."""

    reference_width: int
    reference_height: int
    device_width: int
    device_height: int
    policy: str = "shorter_edge"
    anchor: str = "center"
    viewport: Bounds | None = None

    def __post_init__(self):
        if any(
            type(v) is not int or not 0 < v <= _MAX_COORD
            for v in (self.reference_width, self.reference_height, self.device_width, self.device_height)
        ):
            raise ValueError("Layout dimensions must be positive integers")
        if self.policy not in ("shorter_edge", "fit"):
            raise ValueError("Layout policy must be 'shorter_edge' or 'fit'")
        if not isinstance(self.anchor, str) or self.anchor not in _LAYOUT_ANCHORS:
            raise ValueError(f"Unknown layout anchor: {self.anchor!r}")
        area = self.area
        if area.right > self.device_width or area.bottom > self.device_height:
            raise ValueError("Layout viewport must lie inside device screen")
        if (
            self.reference_width != self.reference_height
            and area.width != area.height
            and (self.reference_width > self.reference_height) != (area.width > area.height)
        ):
            raise ValueError("Reference and viewport orientations must match")

    @property
    def area(self) -> Bounds:
        if self.viewport is None:
            return Bounds(0, 0, self.device_width, self.device_height)
        if not isinstance(self.viewport, Bounds):
            raise ValueError("Layout viewport must be a Bounds")
        return self.viewport

    @property
    def scale(self) -> float:
        area = self.area
        if self.policy == "fit":
            return min(area.width / self.reference_width, area.height / self.reference_height)
        return min(area.width, area.height) / min(self.reference_width, self.reference_height)

    def _mapped(self, x: float, y: float) -> tuple[float, float]:
        area = self.area
        scale = self.scale
        ax, ay = _LAYOUT_ANCHORS[self.anchor]
        return (
            area.left + (area.width - self.reference_width * scale) * ax + x * scale,
            area.top + (area.height - self.reference_height * scale) * ay + y * scale,
        )

    def point(self, x: float, y: float) -> Point:
        rx = finite_number(x, "Reference x", 0, self.reference_width)
        ry = finite_number(y, "Reference y", 0, self.reference_height)
        if rx >= self.reference_width or ry >= self.reference_height:
            raise ValueError("Reference point must be strictly inside the reference display")
        mx, my = self._mapped(rx, ry)
        area = self.area
        if not area.left <= mx < area.right or not area.top <= my < area.bottom:
            raise ValueError("Mapped point falls outside viewport")
        return Point(
            min(area.right - 1, math.floor(mx + 0.5)),
            min(area.bottom - 1, math.floor(my + 0.5)),
        )

    def bounds(self, left: float, top: float, right: float, bottom: float) -> Bounds:
        rl = finite_number(left, "Reference left", 0, self.reference_width)
        rr = finite_number(right, "Reference right", 0, self.reference_width)
        rt = finite_number(top, "Reference top", 0, self.reference_height)
        rb = finite_number(bottom, "Reference bottom", 0, self.reference_height)
        if rl >= rr or rt >= rb:
            raise ValueError("Reference bounds must be a nonempty rectangle")
        ml, mt = self._mapped(rl, rt)
        mr, mb = self._mapped(rr, rb)
        area = self.area
        px_l = max(area.left, math.floor(ml))
        px_t = max(area.top, math.floor(mt))
        px_r = min(area.right, math.ceil(mr))
        px_b = min(area.bottom, math.ceil(mb))
        if px_r <= px_l or px_b <= px_t:
            raise ValueError("Mapped bounds lie outside viewport")
        return Bounds(px_l, px_t, px_r, px_b)

    def with_options(self, *, policy=_UNSET, anchor=_UNSET, viewport=_UNSET) -> "Layout":
        updates = {}
        if policy is not _UNSET:
            updates["policy"] = policy
        if anchor is not _UNSET:
            updates["anchor"] = anchor
        if viewport is not _UNSET:
            updates["viewport"] = viewport
        return replace(self, **updates)


@dataclass(frozen=True, slots=True)
class SwipePoint:
    """Waypoints for timed multi-point or multi-finger gestures."""

    position: Point
    hold: float = 0.0
    speed: float = 20.0

    def __post_init__(self):
        if not isinstance(self.position, Point):
            raise ValueError("SwipePoint requires a Point")
        finite_number(self.hold, "Waypoint hold", 0.0, 60.0)
        finite_number(self.speed, "Waypoint speed", 0.0, _MAX_COORD, exclusive_minimum=True)
