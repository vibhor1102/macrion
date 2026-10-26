# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Live screen source and explicitly owned, immutable captured pixels."""

from dataclasses import dataclass, field, replace
import math
import threading
import uuid

from macrion_capabilities import CapabilityError
from macrion_color import PixelColor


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

    def offset(self, dx, dy=0):
        """Return a shifted actual-pixel Point; never rescale or modify this observation."""
        dx = _finite(dx, "Pixel x offset", -2_147_483_647, 2_147_483_647)
        dy = _finite(dy, "Pixel y offset", -2_147_483_647, 2_147_483_647)
        return Point(self.x + dx, self.y + dy)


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

    def offset(self, dx, dy=0, *, width=None, height=None):
        """Shift by whole actual pixels, optionally replacing width/height, without clipping."""
        width = self.width if width is None else width
        height = self.height if height is None else height
        if any(type(value) is not int for value in (dx, dy, width, height)):
            raise ValueError("Bounds offsets and sizes must use whole actual pixels")
        left, top = self.left + dx, self.top + dy
        return Bounds(left, top, left + width, top + height)

    def pad_pixels(self, left, top=0, right=0, bottom=0):
        """Inset these edges by whole pixels; negative padding expands the rectangle."""
        if any(type(value) is not int for value in (left, top, right, bottom)):
            raise ValueError("Bounds padding must use whole actual pixels")
        return Bounds(self.left + left, self.top + top, self.right - right, self.bottom - bottom)


@dataclass(frozen=True, slots=True)
class Insets:
    """Reported edge insets in actual pixels; zero is different from unavailable metadata."""
    left: int
    top: int
    right: int
    bottom: int

    def __post_init__(self):
        if any(type(value) is not int or not 0 <= value <= 2_147_483_647
               for value in (self.left, self.top, self.right, self.bottom)):
            raise ValueError("Insets must be nonnegative whole pixel sizes")


@dataclass(frozen=True, slots=True)
class ScreenInfo:
    """One metadata observation, without a screenshot or an inferred game viewport."""
    width: int
    height: int
    rotation: int | None = None
    density_dpi: int | None = None
    cutout_insets: Insets | None = None

    def __post_init__(self):
        if any(type(value) is not int or not 0 < value <= 2_147_483_647 for value in (self.width, self.height)):
            raise ValueError("Display dimensions must be positive whole pixel sizes")
        if self.rotation is not None and (type(self.rotation) is not int or self.rotation not in (0, 90, 180, 270)):
            raise ValueError("Display rotation must be 0, 90, 180 or 270 degrees, or unavailable")
        if self.density_dpi is not None and (type(self.density_dpi) is not int or not 0 < self.density_dpi <= 2_147_483_647):
            raise ValueError("Display density must be a positive integer, or unavailable")
        inset = self.cutout_insets
        if inset is not None and (not isinstance(inset, Insets) or inset.left > self.width or inset.right > self.width
                                  or inset.top > self.height or inset.bottom > self.height):
            raise ValueError("Reported cutout insets must be inside the display")

    @property
    def bounds(self):
        return Bounds(0, 0, self.width, self.height)


_UNSET = object()


@dataclass(frozen=True, slots=True)
class Layout:
    """One reusable reference-to-device mapping. Outputs are actual pixels.

    A viewport is an explicit actual-pixel rectangle, for example an app's
    letterboxed content area. No game viewport or device cutout is inferred.
    """
    reference_width: int
    reference_height: int
    device_width: int
    device_height: int
    policy: str = "shorter_edge"
    anchor: str = "center"
    viewport: Bounds | None = None

    def __post_init__(self):
        if any(type(v) is not int or not 0 < v <= 2_147_483_647 for v in (
                self.reference_width, self.reference_height, self.device_width, self.device_height)):
            raise ValueError("Layout dimensions must be positive whole pixel sizes")
        if self.policy not in ("shorter_edge", "fit"):
            raise ValueError("Layout policy must be shorter_edge or fit")
        if not isinstance(self.anchor, str) or self.anchor not in _LAYOUT_ANCHORS:
            raise ValueError("Use center, an edge, or a corner such as bottom_right for the anchor")
        area = self.area
        if area.right > self.device_width or area.bottom > self.device_height:
            raise ValueError("The layout viewport must be inside the device screen")
        if (self.reference_width != self.reference_height and area.width != area.height and
                (self.reference_width > self.reference_height) != (area.width > area.height)):
            raise ValueError("The reference and viewport have different orientations; use a matching orientation")

    @property
    def area(self):
        if self.viewport is None:
            return Bounds(0, 0, self.device_width, self.device_height)
        if not isinstance(self.viewport, Bounds):
            raise ValueError("Use actual pixel Bounds for the layout viewport")
        return self.viewport

    @property
    def scale(self):
        area = self.area
        if self.policy == "fit":
            return min(area.width / self.reference_width, area.height / self.reference_height)
        return min(area.width, area.height) / min(self.reference_width, self.reference_height)

    def _mapped(self, x, y):
        area, scale = self.area, self.scale
        ax, ay = _LAYOUT_ANCHORS[self.anchor]
        return (area.left + (area.width - self.reference_width * scale) * ax + x * scale,
                area.top + (area.height - self.reference_height * scale) * ay + y * scale)

    def point(self, x, y):
        """Map a reference point to actual pixels, rounding once to the nearest pixel."""
        x = _finite(x, "Reference x", 0, self.reference_width)
        y = _finite(y, "Reference y", 0, self.reference_height)
        if x >= self.reference_width or y >= self.reference_height:
            raise ValueError("A reference point must be inside the reference display")
        x, y = self._mapped(x, y)
        area = self.area
        if not area.left <= x < area.right or not area.top <= y < area.bottom:
            raise ValueError("The mapped point is outside the viewport; use an edge anchor or fit policy")
        x, y = min(area.right - 1, math.floor(x + 0.5)), min(area.bottom - 1, math.floor(y + 0.5))
        return Point(x, y)

    def bounds(self, left, top, right, bottom):
        """Map a reference region, rounding outward and clipping to the viewport."""
        left = _finite(left, "Reference left", 0, self.reference_width)
        right = _finite(right, "Reference right", 0, self.reference_width)
        top = _finite(top, "Reference top", 0, self.reference_height)
        bottom = _finite(bottom, "Reference bottom", 0, self.reference_height)
        if left >= right or top >= bottom:
            raise ValueError("A reference region must be a nonempty rectangle")
        left, top = self._mapped(left, top)
        right, bottom = self._mapped(right, bottom)
        area = self.area
        left, top = max(area.left, math.floor(left)), max(area.top, math.floor(top))
        right, bottom = min(area.right, math.ceil(right)), min(area.bottom, math.ceil(bottom))
        if right <= left or bottom <= top:
            raise ValueError("The reference region is entirely outside the viewport")
        return Bounds(left, top, right, bottom)

    def with_options(self, *, policy=_UNSET, anchor=_UNSET, viewport=_UNSET):
        """Create an independent mapping variant; viewport=None uses the full display."""
        return replace(self, **{key: value for key, value in (
            ("policy", policy), ("anchor", anchor), ("viewport", viewport)) if value is not _UNSET})

    def _screen_options(self):
        # Each image retains its own capture resolution. Rebase this policy
        # and anchor onto that image's geometry in the host; do not pretend
        # every bitmap was captured at this layout's reference dimensions.
        area = self.area
        return dict(policy=self.policy, anchor=self.anchor, deviceWidth=self.device_width,
                    deviceHeight=self.device_height, viewport=dict(left=area.left, top=area.top,
                    right=area.right, bottom=area.bottom))


_LAYOUT_ANCHORS = {
    "top_left": (0, 0), "top": (0.5, 0), "top_right": (1, 0),
    "left": (0, 0.5), "center": (0.5, 0.5), "right": (1, 0.5),
    "bottom_left": (0, 1), "bottom": (0.5, 1), "bottom_right": (1, 1),
}


def _make_layout(reference, width, height, reference_width, reference_height, policy, anchor, viewport):
    use_saved = reference_width is None and reference_height is None
    if (reference_width is None) != (reference_height is None):
        raise ValueError("Supply both reference width and height, or omit both")
    saved = reference if use_saved and reference is not None else {}
    return Layout(saved.get("width", width) if use_saved else reference_width,
                  saved.get("height", height) if use_saved else reference_height, width, height,
                  saved.get("policy", "shorter_edge") if policy is _UNSET else policy,
                  saved.get("anchor", "center") if anchor is _UNSET else anchor, viewport)


@dataclass(frozen=True, slots=True)
class Template:
    """Reusable image defaults, color-preserving CCOEFF unless configured otherwise.

    method selects ccoeff, ccorr or sqdiff; grayscale explicitly ignores color.
    Optional scale_x/scale_y replace scale on that axis, before layout scaling.
    rotation is radians, applied after sizing and before grayscale/threshold.
    offset changes only the click destination, leaving the detected center intact.
    An optional mask selects nonblack pixels independently of mask alpha.
    Mask Templates use their own geometry/preprocessing; matching controls and
    nested mask metadata are ignored in that role. Variants change no resources.
    A name uses the latest run-local capture when present; this object freezes
    its settings, not the named image's pixels.
    """
    resource: str
    similarity: float = 0.7
    scale: float = 1.0
    color_tolerance: float | None = None
    layout: Layout | None = None
    method: str = "ccoeff"
    grayscale: bool = False
    mask: "str | Template | None" = None
    scale_x: float | None = None
    scale_y: float | None = None
    offset: tuple[float, float] | None = None
    offset_in_pixels: bool = False
    threshold: float = 0.0
    rotation: float = 0.0

    def __post_init__(self):
        if not isinstance(self.resource, str) or not self.resource:
            raise ValueError("A Template requires an owned image resource key")
        _finite(self.similarity, "Similarity", 0, 1, exclusive_minimum=True)
        _finite(self.scale, "Template scale", 0, math.inf, exclusive_minimum=True)
        for name, value in (("scale_x", self.scale_x), ("scale_y", self.scale_y)):
            if value is not None:
                _finite(value, name, 0, math.inf, exclusive_minimum=True)
        if self.color_tolerance is not None:
            _finite(self.color_tolerance, "Color tolerance", 0, 100)
        if self.layout is not None and not isinstance(self.layout, Layout):
            raise ValueError("Use a Layout for template coordinate mapping")
        if not isinstance(self.method, str) or self.method not in ("ccoeff", "ccorr", "sqdiff"):
            raise ValueError("Choose ccoeff, ccorr or sqdiff for image matching")
        if type(self.grayscale) is not bool:
            raise ValueError("Grayscale must be a boolean")
        if self.mask is not None and not (isinstance(self.mask, Template) or isinstance(self.mask, str) and self.mask):
            raise ValueError("Use an owned image key or configured Template for a mask")
        if self.offset is not None:
            if not isinstance(self.offset, (tuple, list)) or len(self.offset) != 2:
                raise ValueError("A click offset needs (dx, dy)")
            object.__setattr__(self, "offset", tuple(_finite(value, "Click offset", -math.inf, math.inf) for value in self.offset))
        if type(self.offset_in_pixels) is not bool:
            raise ValueError("offset_in_pixels must be a boolean")
        _finite(self.threshold, "Template threshold", 0, 255)
        _finite(self.rotation, "Template rotation (radians)", -math.inf, math.inf)

    def with_options(self, *, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET,
                     grayscale=_UNSET, mask=_UNSET, scale_x=_UNSET, scale_y=_UNSET, offset=_UNSET, offset_in_pixels=_UNSET,
                     threshold=_UNSET, rotation=_UNSET):
        """Create a variant; scale resets both axes unless explicitly overridden here."""
        values = {key: value for key, value in (
            ("similarity", similarity), ("scale", scale), ("color_tolerance", color_tolerance), ("layout", layout),
            ("method", method), ("grayscale", grayscale), ("mask", mask),
            ("scale_x", scale_x), ("scale_y", scale_y), ("offset", offset),
            ("offset_in_pixels", offset_in_pixels), ("threshold", threshold), ("rotation", rotation)) if value is not _UNSET}
        if scale is not _UNSET:
            # Like Macrorify's scale(s), setting uniform scale resets both axes.
            # Explicit axes in this same call override the uniform value.
            values.setdefault("scale_x", None)
            values.setdefault("scale_y", None)
        return replace(self, **values)


@dataclass(frozen=True, slots=True)
class Match:
    """A fixed image or text search observation; clicking uses this recorded position."""
    score: float
    bounds: Bounds
    _click: object = field(repr=False, compare=False)
    _click_point: Point | None = field(default=None, repr=False)

    @property
    def center(self):
        return self.bounds.center

    @property
    def click_point(self):
        """The frozen actual-pixel destination, including the Template's click offset."""
        return self.center if self._click_point is None else self._click_point

    def click(self, duration=None, *, repeat=1, delay_before=0, delay_after=0.1, jitter=0):
        """Click the recorded destination; repeats/delays use the normal gesture lane."""
        return self._click(self.click_point, duration, repeat=repeat, delay_before=delay_before, delay_after=delay_after, jitter=jitter)


def _match_click_point(template, bounds, width, height, default_layout):
    if template.offset is None or template.offset == (0, 0):
        return None
    mapping = None
    if not template.offset_in_pixels:
        mapping = template.layout
        if mapping is None and default_layout is not None:
            mapping = default_layout()
    if mapping is not None and (mapping.device_width, mapping.device_height) != (width, height):
        raise CapabilityError("Click offset Layout differs from the observed screen dimensions")
    factor = mapping.scale if mapping is not None else 1.0
    # The vector is independent of template axis scaling. Saturate before
    # rounding so even huge finite authored offsets clamp without overflow.
    dx, dy = (math.floor(max(-limit, min(limit, amount * factor)) + 0.5)
              for amount, limit in zip(template.offset, (width, height)))
    center = bounds.center
    return Point(max(0, min(width - 1, center.x + dx)), max(0, min(height - 1, center.y + dy)))


def _image_template(image, similarity, scale, color_tolerance, layout, method=_UNSET, grayscale=_UNSET):
    # Match Macrorify: a configured Template's settings take precedence over
    # per-search matching options, including its defaults. Regions/limits still
    # belong to the search. Use with_options() to create a changed Template.
    return image if isinstance(image, Template) else Template(image).with_options(
        similarity=similarity, scale=scale, color_tolerance=color_tolerance, layout=layout, method=method, grayscale=grayscale)


def _image_options(capabilities, template, region, limit, dimensions, default_layout, *, include_mask=True):
    capabilities.require_owned_target(template.resource)
    if region is not None and not isinstance(region, Bounds):
        raise ValueError("Use Bounds for an explicit region in actual screen pixels")
    if type(limit) is not int or not 1 <= limit <= 256:
        raise ValueError("Image result limit must be an integer from 1 to 256")
    mapping = template.layout
    if mapping is None and default_layout is not None:
        mapping = default_layout()
    if mapping is not None and dimensions is not None and (mapping.device_width, mapping.device_height) != dimensions:
        raise ValueError("This Layout was created for different Frame dimensions")
    options = dict(target=template.resource, similarity=float(template.similarity), scale=float(template.scale),
        method=template.method, grayscale=template.grayscale,
        color_tolerance=None if template.color_tolerance is None else float(template.color_tolerance),
        region=None if region is None else dict(left=region.left, top=region.top, right=region.right, bottom=region.bottom),
        limit=limit, layout=None if mapping is None else mapping._screen_options())
    for key in ("scale_x", "scale_y"):
        value = getattr(template, key)
        if value is not None:
            options[key] = float(value)
    if template.threshold != 0:
        options["threshold"] = float(template.threshold)
    if template.rotation != 0:
        options["rotation"] = float(template.rotation)
    if include_mask and template.mask is not None:
        mask = template.mask if isinstance(template.mask, Template) else Template(template.mask)
        geometry = _image_options(capabilities, mask, None, 1, dimensions, default_layout, include_mask=False)
        options["mask"] = {key: geometry[key] for key in ("target", "scale", "layout") if geometry[key] is not None}
        options["mask"].update({key: geometry[key] for key in ("scale_x", "scale_y", "rotation", "threshold") if key in geometry})
        options["mask"]["grayscale"] = mask.grayscale
    return options


def _image_matches(capabilities, result, template, region, limit, dimensions, default_layout=None):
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
        matches.append(Match(score, bounds, capabilities.click_point,
                             _match_click_point(template, bounds, width, height, default_layout)))
    return matches


def _find(capabilities, image, region, similarity, scale, color_tolerance, limit, frame=None, dimensions=None,
          layout=_UNSET, default_layout=None, method=_UNSET, grayscale=_UNSET):
    template = _image_template(image, similarity, scale, color_tolerance, layout, method, grayscale)
    options = _image_options(capabilities, template, region, limit, dimensions, default_layout)
    result = capabilities.find_images(**options, frame=frame)
    return _image_matches(capabilities, result, template, region, limit, dimensions, default_layout)


def _template_size(capabilities, image, scale, layout, *, frame=None, dimensions=None, default_layout=None):
    template = _image_template(image, _UNSET, scale, _UNSET, layout)
    options = _image_options(capabilities, template, None, 1, dimensions, default_layout)
    result = capabilities.template_size(options["target"], scale=options["scale"], layout=options["layout"], frame=frame,
                                        mask=options.get("mask"), scale_x=options.get("scale_x"), scale_y=options.get("scale_y"),
                                        rotation=options.get("rotation", 0))
    if (not isinstance(result, dict) or set(result) != {"width", "height", "frameWidth", "frameHeight"}
            or any(type(value) is not int or not 0 < value <= 2_147_483_647 for value in result.values())):
        raise CapabilityError("Template inspection returned invalid dimensions")
    if (dimensions is not None and dimensions != (result["frameWidth"], result["frameHeight"])
            or result["width"] > result["frameWidth"] or result["height"] > result["frameHeight"]
            or result["width"] * result["height"] > 4 * 1024 * 1024):
        raise CapabilityError("Template inspection returned inconsistent dimensions")
    return result["width"], result["height"]


def _capture_template(capabilities, name, region, *, frame=None, dimensions=None):
    if region is not None and not isinstance(region, Bounds):
        raise ValueError("Use Bounds for the capture region in actual pixels")
    capabilities.capture_template(name, region, frame=frame, dimensions=dimensions)
    return Template(name)


def _image_set_options(capabilities, images, region, similarity, scale, color_tolerance, layout,
                       dimensions=None, default_layout=None, method=_UNSET, grayscale=_UNSET):
    if not isinstance(images, (list, tuple)) or not 1 <= len(images) <= 64:
        raise ValueError("Search from 1 to 64 image keys or Templates in a list or tuple")
    # Freeze the whole query before waiting: no mutable author list or partial
    # key validation can change a later scan or cause an early screen capture.
    templates = tuple(_image_template(image, similarity, scale, color_tolerance, layout, method, grayscale) for image in images)
    for template in templates:
        capabilities.require_owned_target(template.resource)
    specifications = tuple({key: value for key, value in _image_options(
        capabilities, template, region, 1, dimensions, default_layout).items() if value is not None or key == "color_tolerance"}
        for template in templates)
    return templates, specifications


def _find_set(capabilities, query, region, *, frame=None, dimensions=None, default_layout=None):
    templates, specifications = query
    result = capabilities.find_image_set(specifications, frame)
    if not isinstance(result, dict) or set(result) != {"width", "height", "matches"}:
        raise CapabilityError("Multi-template search returned invalid observation metadata")
    entries = result["matches"]
    if not isinstance(entries, list) or len(entries) != len(templates):
        raise CapabilityError("Multi-template search lost its input image positions")
    matches = []
    for template, entry in zip(templates, entries):
        parsed = _image_matches(capabilities, dict(width=result["width"], height=result["height"],
            matches=[] if entry is None else [entry]), template, region, 1, dimensions, default_layout)
        matches.append(parsed[0] if parsed else None)
    return matches


def _pixel_positions(points, dimensions=None):
    if not isinstance(points, (list, tuple)) or not 1 <= len(points) <= 1024:
        raise ValueError("Read from 1 to 1024 pixel positions at a time")
    width, height = dimensions or (2_147_483_647, 2_147_483_647)
    detached = []
    for point in points:
        if isinstance(point, Point):
            point = (math.floor(point.x), math.floor(point.y))
        if not isinstance(point, (list, tuple)) or len(point) != 2:
            raise ValueError("A pixel position needs x and y")
        x, y = point
        if type(x) is not int or type(y) is not int or not (0 <= x < width and 0 <= y < height):
            raise ValueError("Pixel indices must be whole numbers inside the picture")
        detached.append([x, y])
    return detached


class _TextReader:
    def _click_search(self, search, value, options, duration, repeat, delay_before, delay_after, jitter):
        repeat, delay_before, delay_after, jitter = self._capabilities.click_options(duration, repeat, delay_before, delay_after, jitter)
        found = search(value, **options)
        if found:
            matches = (found,) if isinstance(found, Match) else found
            self._capabilities.click_matches(matches, duration, repeat, delay_before, delay_after, jitter)
        return found

    def click(self, image, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Find an image then click its recorded destination; return the Match or None."""
        return self._click_search(self.find, image, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_multi(self, image, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Find image occurrences then click each in order; return the matches or an empty list."""
        return self._click_search(self.find_multi, image, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_all(self, images, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Click only when all images are observed together; return input-aligned matches or None."""
        return self._click_search(self.find_all, images, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_any(self, images, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Click every present image in input order; preserve None slots in the returned results."""
        return self._click_search(self.find_any, images, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_text(self, text, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Find text then click its recorded position; return the scored Match or None."""
        return self._click_search(self.find_text, text, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_multi_text(self, text, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Click accepted text occurrences in search order; return their matches or an empty list."""
        return self._click_search(self.find_multi_text, text, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_all_text(self, texts, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Click only when all texts are observed together; return input-aligned matches or None."""
        return self._click_search(self.find_all_text, texts, search_options, duration, repeat, delay_before, delay_after, jitter)

    def click_any_text(self, texts, *, duration=None, repeat=1, delay_before=0, delay_after=0.1, jitter=0, **search_options):
        """Click every present text in input order; preserve absent slots in the returned results."""
        return self._click_search(self.find_any_text, texts, search_options, duration, repeat, delay_before, delay_after, jitter)

    def find_text(self, text, *, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                  region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Return the highest-scoring text match from this picture, or None."""
        return self._text_search("best", text, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale))

    def find_multi_text(self, text, *, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                        region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Return accepted occurrences in OCR traversal order, without another picture."""
        return self._text_search("multi", text, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale))

    def find_all_text(self, texts, *, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                      region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Return input-aligned best matches only when every text is present together."""
        return self._text_search("all", texts, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale))

    def find_any_text(self, texts, *, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                      region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Return input-aligned best matches with None slots, or None if all are absent."""
        return self._text_search("any", texts, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale))

    def read_text(self, target=None, *, region=None, alphabet=None, min_confidence=None, layout=None, scale=1,
                  whitelist=None, blacklist=None):
        """Read positioned OCR blocks. Optional literal filters retain bounds and omit emptied blocks."""
        from macrion_ocr import _filtered_blocks
        blocks, _, _ = self._ocr(target, region, alphabet, min_confidence, layout, scale,
                                 whitelist=whitelist, blacklist=blacklist)
        return _filtered_blocks(blocks, whitelist, blacklist, self._capabilities.checkpoint)

    def read_string(self, target=None, *, region=None, alphabet=None, min_confidence=None, layout=None, scale=1,
                    whitelist=None, blacklist=None):
        """Read a filtered string: None means no OCR, while an empty string can mean all text was removed."""
        blocks, text, _ = self._ocr(target, region, alphabet, min_confidence, layout, scale,
                                   whitelist=whitelist, blacklist=blacklist)
        return text if blocks else None

    def read_number(self, target=None, *, region=None, alphabet=None, min_confidence=None, layout=None, number_format=None,
                    scale=1, whitelist=None, blacklist=None):
        """Read a numeric field. An ambiguous reading retains text with value=None."""
        from macrion_ocr import number_format as validate_format, numeric_reading
        if number_format is not None:
            validate_format(number_format)
        return numeric_reading(self._ocr(target, region, alphabet, min_confidence, layout, scale,
                                        whitelist=whitelist, blacklist=blacklist), number_format)


class Frame(_TextReader):
    """One host-owned screenshot. Pixel indices address its actual raster.

    No operation on this object reacquires the screen. Retaining a Frame does
    not reserve an execution turn or stop other routines from capturing.
    """

    def __init__(self, capabilities, frame_id, width, height, reference=None):
        self._capabilities = capabilities
        self._id = frame_id
        self._width, self._height = width, height
        self._lock = threading.RLock()
        self._closed = False
        self._entered = False
        self._reference = None if reference is None else dict(reference)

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

    def capture_template(self, name, *, region=None):
        """Copy this fixed picture into a run-local name; a later capture replaces it."""
        with self._lock:
            self._require_open()
            return _capture_template(self._capabilities, name, region, frame=self._id, dimensions=(self.width, self.height))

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

    def _ocr(self, target, region, alphabet, min_confidence, layout, scale=1, *, whitelist=None, blacklist=None):
        from macrion_ocr import read
        with self._lock:
            self._require_open()
            return read(self._capabilities, target, region, alphabet, min_confidence, layout,
                        frame=self._id, dimensions=(self.width, self.height), scale=scale,
                        whitelist=whitelist, blacklist=blacklist)

    def _text_search(self, mode, values, options):
        from macrion_text_search import query, scan
        with self._lock:
            self._require_open()
            request = query(mode, values, **options)
            return scan(self._capabilities, request, frame=self._id, dimensions=(self.width, self.height))

    def layout(self, reference_width=None, reference_height=None, *, policy=_UNSET, anchor=_UNSET, viewport=None):
        """Create a mapping for this picture's dimensions without another capture."""
        with self._lock:
            self._require_open()
            return _make_layout(self._reference, self.width, self.height, reference_width, reference_height, policy, anchor, viewport)

    def pixels(self, points):
        """Read 1–1024 actual pixel positions from this same captured picture."""
        with self._lock:
            self._require_open()
            detached = _pixel_positions(points, (self.width, self.height))
            colors = self._capabilities.frame_pixels(self._id, detached)
            return [PixelColor((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255) for rgb in colors]

    def find(self, image, *, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Find the best image in this picture. Template settings take precedence."""
        hits = self.find_multi(image, region=region, similarity=similarity, scale=scale,
                             color_tolerance=color_tolerance, limit=1, layout=layout, method=method, grayscale=grayscale)
        return hits[0] if hits else None

    def template_size(self, image, *, scale=_UNSET, layout=_UNSET):
        """Inspect matcher width/height in this Frame's actual pixels, without another capture."""
        with self._lock:
            self._require_open()
            return _template_size(self._capabilities, image, scale, layout, frame=self._id,
                dimensions=(self.width, self.height),
                default_layout=(lambda: self.layout()) if self._reference is not None else None)

    def find_multi(self, image, *, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, limit=256, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Find separate, non-overlapping image occurrences, best score first."""
        with self._lock:
            self._require_open()
            return _find(self._capabilities, image, region, similarity, scale, color_tolerance, limit,
                         frame=self._id, dimensions=(self.width, self.height), layout=layout,
                         default_layout=(lambda: self.layout()) if self._reference is not None else None,
                         method=method, grayscale=grayscale)

    def _image_set(self, images, region, similarity, scale, color_tolerance, layout, method=_UNSET, grayscale=_UNSET):
        with self._lock:
            self._require_open()
            query = _image_set_options(self._capabilities, images, region, similarity, scale, color_tolerance, layout,
                dimensions=(self.width, self.height), default_layout=(lambda: self.layout()) if self._reference is not None else None,
                method=method, grayscale=grayscale)
            return _find_set(self._capabilities, query, region, frame=self._id, dimensions=(self.width, self.height),
                default_layout=(lambda: self.layout()) if self._reference is not None else None)

    def find_all(self, images, *, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Return one match per input when all images occur in this picture, otherwise None."""
        hits = self._image_set(images, region, similarity, scale, color_tolerance, layout, method, grayscale)
        return hits if all(hit is not None for hit in hits) else None

    def find_any(self, images, *, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Return input-aligned matches/None when any image occurs in this picture."""
        hits = self._image_set(images, region, similarity, scale, color_tolerance, layout, method, grayscale)
        return hits if any(hit is not None for hit in hits) else None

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


class Screen(_TextReader):
    """The live screen capture source for this macro run."""

    def __init__(self, capabilities, reference=None):
        self._capabilities = capabilities
        self._reference = None if reference is None else dict(reference)
        self._cached_layout = None

    def pixel(self, x, y=None):
        """Read a current RGB pixel. Use layout.point(...) for reference coordinates."""
        return self.pixels([x if isinstance(x, Point) and y is None else (x, y)])[0]

    def capture_template(self, name, *, region=None):
        """Capture a current region as a run-local named image, returning a normal Template."""
        return _capture_template(self._capabilities, name, region)

    def clear_template(self, name):
        """Release a run-local capture; a shadowed saved image becomes visible again."""
        return self._capabilities.clear_template(name.resource if isinstance(name, Template) else name)

    def pixels(self, points):
        """Read 1–1024 actual pixel positions from one current screenshot, in input order."""
        colors = self._capabilities.screen_pixels(_pixel_positions(points))
        return [PixelColor((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255) for rgb in colors]

    def info(self):
        """Read immutable display dimensions, rotation, density and reported cutout insets, without capture."""
        result = self._capabilities.screen_details()
        try:
            if not isinstance(result, dict) or set(result) != {"width", "height", "rotation", "densityDpi", "cutoutInsets"}:
                raise ValueError("Invalid display metadata fields")
            insets = result["cutoutInsets"]
            if insets is not None:
                if not isinstance(insets, dict) or set(insets) != {"left", "top", "right", "bottom"}:
                    raise ValueError("Invalid cutout inset fields")
                insets = Insets(**insets)
            return ScreenInfo(result["width"], result["height"], result["rotation"], result["densityDpi"], insets)
        except (ValueError, TypeError, OverflowError) as error:
            raise CapabilityError("Host returned invalid display metadata") from error

    def layout(self, reference_width=None, reference_height=None, *, policy=_UNSET, anchor=_UNSET, viewport=None):
        """Create a mapping from the loaded display's metadata, without capturing pixels."""
        width, height = self._capabilities.screen_dimensions()
        return _make_layout(self._reference, width, height, reference_width, reference_height, policy, anchor, viewport)

    def _image_layout(self):
        if self._reference is None:
            return None
        if self._cached_layout is None:
            self._cached_layout = self.layout()
        return self._cached_layout

    def _ocr(self, target, region, alphabet, min_confidence, layout, scale=1, *, whitelist=None, blacklist=None):
        from macrion_ocr import read
        return read(self._capabilities, target, region, alphabet, min_confidence, layout, scale=scale,
                    whitelist=whitelist, blacklist=blacklist)

    def text_template(self, text, *, similarity=0.7, segment="word", case_sensitive=False):
        """Configure expected text; optional auto phrases or Python regex patterns share the same searches."""
        from macrion_text_search import TextTemplate
        return TextTemplate(text, similarity, segment, case_sensitive)

    def _text_search(self, mode, values, options, timeout=0, scan_rate=3):
        from macrion_text_search import query, scan
        request = query(mode, values, **options)
        result = self._capabilities.wait_for_scans(lambda: scan(self._capabilities, request), timeout, scan_rate)
        return (result or []) if mode == "multi" else result

    def find_text(self, text, *, timeout=0, scan_rate=3, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                  region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Find the highest-scoring current text match. Template matching settings take precedence."""
        return self._text_search("best", text, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale), timeout, scan_rate)

    def find_multi_text(self, text, *, timeout=0, scan_rate=3, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                        region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Return all accepted occurrences from the first successful picture, in OCR traversal order."""
        return self._text_search("multi", text, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale), timeout, scan_rate)

    def find_all_text(self, texts, *, timeout=0, scan_rate=3, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                      region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Wait for every input text on one picture. One timeout bounds the whole set."""
        return self._text_search("all", texts, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale), timeout, scan_rate)

    def find_any_text(self, texts, *, timeout=0, scan_rate=3, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                      region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Wait for one or more input texts; retain None slots for missing inputs."""
        return self._text_search("any", texts, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale), timeout, scan_rate)

    def wait_text(self, text, *, timeout=0, scan_rate=3, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                  region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Wait for text to disappear. Successful OCR with no text means absence; engine failures remain errors."""
        return bool(self._text_search("absent", text, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale), timeout, scan_rate))

    def wait_all_text(self, texts, *, timeout=0, scan_rate=3, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
                      region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
        """Wait until every input text is absent together; a negative timeout waits until Stop."""
        return bool(self._text_search("absent_all", texts, dict(similarity=similarity, segment=segment, case_sensitive=case_sensitive,
            region=region, alphabet=alphabet, layout=layout, whitelist=whitelist, blacklist=blacklist, scale=scale), timeout, scan_rate))

    def template(self, resource, *, similarity=0.7, scale=1.0, color_tolerance=None, layout=None, method="ccoeff",
                 grayscale=False, mask=None, scale_x=None, scale_y=None, offset=None, offset_in_pixels=False, threshold=0, rotation=0):
        """Configure reusable image defaults: ccoeff/ccorr/sqdiff and optional grayscale.

        Color-preserving CCOEFF is the default. Every accepted score is higher
        for better matches; SQDIFF uses (1 - normalized difference)**3.
        Scale multiplies automatic display scaling. scale_x/scale_y override
        scale on that axis; they do not multiply it. mask accepts an image key
        or a separately configured Template of matching final dimensions.
        Black mask pixels are fully ignored, including during HSV verification.
        offset=(dx, dy) changes only the result's click_point; distances use the
        chosen Layout or macro reference unless offset_in_pixels=True.
        threshold=0 disables binary preprocessing. A positive cutoff up to 255
        applies after resizing and optional grayscale, to template pixels only.
        rotation is radians, positive counterclockwise, after sizing and before
        grayscale/threshold. Inspect the actual padded canvas with template_size.
        """
        self._capabilities.require_owned_target(resource)
        return Template(resource, similarity, scale, color_tolerance, layout, method, grayscale, mask, scale_x, scale_y,
                        offset, offset_in_pixels, threshold, rotation)

    def template_size(self, image, *, scale=_UNSET, layout=_UNSET):
        """Inspect matcher width/height in actual pixels, including layout and scale, without capture."""
        return _template_size(self._capabilities, image, scale, layout, default_layout=self._image_layout)

    def find(self, image, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Find the best current match using color-preserving CCOEFF by default.

        method can be ccoeff, ccorr or sqdiff; grayscale=True ignores color.
        A configured Template takes precedence. Waiting times are seconds.
        """
        hits = self.find_multi(image, region=region, similarity=similarity, scale=scale,
                             color_tolerance=color_tolerance, limit=1, timeout=timeout, scan_rate=scan_rate, layout=layout,
                             method=method, grayscale=grayscale)
        return hits[0] if hits else None

    def find_multi(self, image, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, limit=256, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Return separate occurrences from the first successful current picture."""
        return self._capabilities.wait_for_scans(
            lambda: _find(self._capabilities, image, region, similarity, scale, color_tolerance, limit,
                          layout=layout, default_layout=self._image_layout, method=method, grayscale=grayscale),
            timeout, scan_rate) or []

    def wait(self, image, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Wait for disappearance, matching Macrorify Region.wait; return a boolean."""
        return bool(self._capabilities.wait_for_scans(
            lambda: not _find(self._capabilities, image, region, similarity, scale, color_tolerance, 1,
                              layout=layout, default_layout=self._image_layout, method=method, grayscale=grayscale),
            timeout, scan_rate))

    def _scan_image_set(self, images, timeout, scan_rate, region, similarity, scale, color_tolerance, layout, accept,
                        method=_UNSET, grayscale=_UNSET):
        query = _image_set_options(self._capabilities, images, region, similarity, scale, color_tolerance, layout,
                                   default_layout=self._image_layout, method=method, grayscale=grayscale)

        def scan():
            hits = _find_set(self._capabilities, query, region, default_layout=self._image_layout)
            return accept(hits)

        return self._capabilities.wait_for_scans(scan, timeout, scan_rate)

    def find_all(self, images, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Wait for all templates together; a single timeout bounds the whole search."""
        return self._scan_image_set(images, timeout, scan_rate, region, similarity, scale, color_tolerance, layout,
            lambda hits: hits if all(hit is not None for hit in hits) else None, method, grayscale)

    def find_any(self, images, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Wait for one or more templates; keep None slots for missing inputs."""
        return self._scan_image_set(images, timeout, scan_rate, region, similarity, scale, color_tolerance, layout,
            lambda hits: hits if any(hit is not None for hit in hits) else None, method, grayscale)

    def wait_all(self, images, *, timeout=0, scan_rate=3, region=None, similarity=_UNSET, scale=_UNSET, color_tolerance=_UNSET, layout=_UNSET, method=_UNSET, grayscale=_UNSET):
        """Wait until all input images are absent from the same current picture."""
        return bool(self._scan_image_set(images, timeout, scan_rate, region, similarity, scale, color_tolerance, layout,
            lambda hits: all(hit is None for hit in hits), method, grayscale))

    def capture(self):
        """Retain a current screenshot. Prefer `with macro.screen.capture() as frame:`."""
        # Knowing the ID before submission allows cleanup even if cancellation
        # wins over the host's successful capture reply.
        frame_id = uuid.uuid4().hex
        width, height = self._capabilities.capture_frame(frame_id)
        return Frame(self._capabilities, frame_id, width, height, self._reference)
