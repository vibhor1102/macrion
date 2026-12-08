# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later
"""Screen observation, template matching, and explicitly owned Frame handles."""

from dataclasses import dataclass
import json
import math
import time

from .errors import CapabilityError, MacroStopped
from .geometry import Bounds, Insets, Layout, PixelColor, Point, ScreenInfo, finite_number


def _call_bridge(runtime, fn, *args):
    runtime.checkpoint()
    raw = fn(*args)
    runtime.checkpoint()
    try:
        envelope = json.loads(raw)
    except Exception as error:
        raise CapabilityError(f"Host returned invalid response: {error}") from error
    if not isinstance(envelope, dict) or "ok" not in envelope:
        raise CapabilityError("Host returned malformed envelope")
    if envelope["ok"] is True:
        return envelope.get("data")
    status = envelope.get("status", "error")
    message = str(envelope.get("message") or "Host operation failed")
    if status == "stopped":
        runtime.stop_macro(message)
        raise MacroStopped(message)
    if envelope.get("code") == "invalid_argument":
        raise ValueError(message)
    raise CapabilityError(message)


@dataclass(frozen=True, slots=True)
class Template:
    """Reusable image matching specification."""

    source: str
    similarity: float = 0.85
    scale: float = 1.0
    color_tolerance: int = 20
    region: Bounds | None = None
    layout: Layout | None = None
    offset: tuple[int, int] = (0, 0)

    def __post_init__(self):
        if not isinstance(self.source, str) or not self.source.strip():
            raise ValueError("Template source must be a non-empty template ID or file path")
        finite_number(self.similarity, "Template similarity", 0.01, 1.0)
        finite_number(self.scale, "Template scale", 0.1, 10.0)
        if type(self.color_tolerance) is not int or not 0 <= self.color_tolerance <= 100:
            raise ValueError("Template color_tolerance must be an integer in 0..100")
        if self.region is not None and not isinstance(self.region, Bounds):
            raise ValueError("Template region must be Bounds or None")
        if self.layout is not None and not isinstance(self.layout, Layout):
            raise ValueError("Template layout must be Layout or None")
        if (
            not isinstance(self.offset, tuple)
            or len(self.offset) != 2
            or any(type(v) is not int for v in self.offset)
        ):
            raise ValueError("Template offset must be an (x, y) tuple of integers")


@dataclass(frozen=True, slots=True)
class Match:
    """One detected screen occurrence with immutable geometry and ergonomic tap()."""

    score: float
    bounds: Bounds
    click_point: Point
    template: str = ""
    _tap_fn: object = None
    _geometry_gen: int | None = None

    @property
    def center(self) -> Point:
        return self.bounds.center

    def tap(
        self,
        *,
        duration: float = 0.05,
        repeat: int = 1,
        delay_before: float = 0.0,
        delay_after: float = 0.0,
        jitter: float = 0.0,
    ) -> bool:
        if self._tap_fn is None:
            raise RuntimeError("This Match is not bound to an active Touch controller")
        return self._tap_fn(
            self,
            duration=duration,
            repeat=repeat,
            delay_before=delay_before,
            delay_after=delay_after,
            jitter=jitter,
        )


def _resolve_template(
    target: str | Template,
    *,
    similarity: float | None = None,
    scale: float | None = None,
    color_tolerance: int | None = None,
    region: Bounds | None = None,
    layout: Layout | None = None,
) -> Template:
    if isinstance(target, str):
        base = Template(target)
    elif isinstance(target, Template):
        base = target
    else:
        raise ValueError("Target must be a template name/path string or Template instance")

    resolved_similarity = base.similarity if similarity is None else similarity
    resolved_scale = base.scale if scale is None else scale
    resolved_tolerance = base.color_tolerance if color_tolerance is None else color_tolerance
    resolved_region = base.region if region is None else region
    resolved_layout = base.layout if layout is None else layout

    return Template(
        source=base.source,
        similarity=resolved_similarity,
        scale=resolved_scale,
        color_tolerance=resolved_tolerance,
        region=resolved_region,
        layout=resolved_layout,
        offset=base.offset,
    )


def _match_from_data(data, tap_fn, *, template: str = "") -> Match | None:
    if not isinstance(data, dict):
        raise CapabilityError("Host image search returned invalid payload")
    if data.get("found") is not True:
        return None
    try:
        score = float(data["score"])
        bounds = Bounds(int(data["left"]), int(data["top"]), int(data["right"]), int(data["bottom"]))
        click_point = Point(float(data.get("clickX", bounds.center.x)), float(data.get("clickY", bounds.center.y)))
    except (KeyError, TypeError, ValueError) as error:
        raise CapabilityError(f"Host image search returned invalid match fields: {error}") from error
    if not math.isfinite(score):
        raise CapabilityError("Host image search returned non-finite score")
    geometry_gen = data.get("geometryGen")
    if geometry_gen is not None:
        geometry_gen = int(geometry_gen)
    resolved_template = str(data.get("template") or template or "")
    return Match(
        score=score,
        bounds=bounds,
        click_point=click_point,
        template=resolved_template,
        _tap_fn=tap_fn,
        _geometry_gen=geometry_gen,
    )


def _resolve_targets(
    targets,
    *,
    similarity: float | None = None,
    scale: float | None = None,
    color_tolerance: int | None = None,
    region: Bounds | None = None,
    layout: Layout | None = None,
) -> list[Template]:
    if isinstance(targets, (str, bytes)):
        raise ValueError("Pass a sequence of template names or Template objects, not a single string")
    try:
        items = list(targets)
    except TypeError as error:
        raise ValueError("targets must be an iterable of template names or Template objects") from error
    if not 1 <= len(items) <= 32:
        raise ValueError("Pass between 1 and 32 templates per query")
    return [
        _resolve_template(
            item,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        for item in items
    ]


def _template_request(template: Template, *, frame_id: str | None = None) -> dict:
    effective_region = template.region
    effective_scale = template.scale
    if template.layout is not None:
        effective_scale = template.scale * template.layout.scale
        if effective_region is None:
            effective_region = template.layout.area

    payload: dict = {
        "template": template.source,
        "similarity": float(template.similarity),
        "scale": float(effective_scale),
        "colorTolerance": int(template.color_tolerance),
        "offsetX": int(template.offset[0]),
        "offsetY": int(template.offset[1]),
    }
    if effective_region is not None:
        payload["region"] = {
            "left": effective_region.left,
            "top": effective_region.top,
            "right": effective_region.right,
            "bottom": effective_region.bottom,
        }
    if frame_id is not None:
        payload["frameId"] = frame_id
    return payload


class Frame:
    """Explicitly retained screen snapshot. Use with `with macro.screen.capture() as frame:`."""

    def __init__(self, screen: "Screen", frame_id: str, width: int, height: int):
        self._screen = screen
        self._frame_id = frame_id
        self.width = width
        self.height = height
        self._closed = False

    @property
    def bounds(self) -> Bounds:
        return Bounds(0, 0, self.width, self.height)

    @property
    def is_closed(self) -> bool:
        return self._closed

    def _require_open(self):
        self._screen._runtime.checkpoint()
        if self._closed:
            raise RuntimeError("This Frame has already been closed")

    def find(
        self,
        template: str | Template,
        *,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> Match | None:
        self._require_open()
        resolved = _resolve_template(
            template,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        return self._screen._find_with_template(resolved, frame_id=self._frame_id)

    def exists(self, template: str | Template, **kwargs) -> bool:
        return self.find(template, **kwargs) is not None

    def find_any(
        self,
        targets,
        *,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> Match | None:
        self._require_open()
        resolved = _resolve_targets(
            targets,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        results = self._screen._find_batch(resolved, frame_id=self._frame_id, stop_on_first=True)
        return next((match for match in results if match is not None), None)

    def find_all(
        self,
        targets,
        *,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> list[Match | None]:
        self._require_open()
        resolved = _resolve_targets(
            targets,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        return self._screen._find_batch(resolved, frame_id=self._frame_id, stop_on_first=False)

    def pixel(self, point_or_x, y: int | None = None) -> PixelColor:
        self._require_open()
        return self._screen._read_pixel(point_or_x, y, frame_id=self._frame_id)

    def close(self):
        if self._closed:
            return
        self._closed = True
        try:
            self._screen._bridge.releaseFrame(self._frame_id)
        except Exception:
            pass

    def __enter__(self) -> "Frame":
        self._require_open()
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


class Screen:
    """High-level screen observation API backed by Kotlin DisplayRecorder & NativeDetector."""

    def __init__(self, runtime, bridge, tap_fn):
        self._runtime = runtime
        self._bridge = bridge
        self._tap_fn = tap_fn

    def info(self) -> ScreenInfo:
        data = _call_bridge(self._runtime, self._bridge.getScreenInfoJson)
        if not isinstance(data, dict):
            raise CapabilityError("Host returned invalid ScreenInfo")
        insets = None
        if isinstance(data.get("cutoutInsets"), dict):
            raw_insets = data["cutoutInsets"]
            insets = Insets(
                int(raw_insets["left"]),
                int(raw_insets["top"]),
                int(raw_insets["right"]),
                int(raw_insets["bottom"]),
            )
        return ScreenInfo(
            width=int(data["width"]),
            height=int(data["height"]),
            rotation=data.get("rotation"),
            density_dpi=data.get("densityDpi"),
            cutout_insets=insets,
        )

    def layout(
        self,
        reference_width: int | None = None,
        reference_height: int | None = None,
        *,
        policy: str = "shorter_edge",
        anchor: str = "center",
        viewport: Bounds | None = None,
    ) -> Layout:
        info = self.info()
        if (reference_width is None) != (reference_height is None):
            raise ValueError("Supply both reference_width and reference_height, or omit both")
        ref_w = info.width if reference_width is None else reference_width
        ref_h = info.height if reference_height is None else reference_height
        return Layout(ref_w, ref_h, info.width, info.height, policy=policy, anchor=anchor, viewport=viewport)

    def capture(self) -> Frame:
        data = _call_bridge(self._runtime, self._bridge.captureFrameJson)
        if not isinstance(data, dict) or "frameId" not in data:
            raise CapabilityError("Host capture did not return a frameId")
        return Frame(self, str(data["frameId"]), int(data["width"]), int(data["height"]))

    def _find_with_template(self, resolved: Template, *, frame_id: str | None) -> Match | None:
        payload = _template_request(resolved, frame_id=frame_id)
        data = _call_bridge(self._runtime, self._bridge.findImageJson, json.dumps(payload))
        return _match_from_data(data, self._tap_fn, template=resolved.source)

    def _find_batch(
        self,
        resolved: list[Template],
        *,
        frame_id: str | None,
        stop_on_first: bool,
    ) -> list[Match | None]:
        payload: dict = {
            "stopOnFirst": bool(stop_on_first),
            "requests": [_template_request(item) for item in resolved],
        }
        if frame_id is not None:
            payload["frameId"] = frame_id
        data = _call_bridge(self._runtime, self._bridge.findImagesJson, json.dumps(payload))
        if not isinstance(data, dict) or not isinstance(data.get("results"), list):
            raise CapabilityError("Host batch search returned invalid payload")
        outputs: list[Match | None] = [None] * len(resolved)
        for fallback_idx, item in enumerate(data["results"]):
            if not isinstance(item, dict):
                raise CapabilityError("Host batch search returned malformed item")
            idx = item.get("index", fallback_idx)
            if type(idx) is not int or not 0 <= idx < len(resolved):
                raise CapabilityError(f"Host batch search returned out-of-range index: {idx!r}")
            outputs[idx] = _match_from_data(item, self._tap_fn, template=resolved[idx].source)
        return outputs

    def find(
        self,
        template: str | Template,
        *,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> Match | None:
        resolved = _resolve_template(
            template,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        return self._find_with_template(resolved, frame_id=None)

    def exists(self, template: str | Template, **kwargs) -> bool:
        return self.find(template, **kwargs) is not None

    def find_any(
        self,
        targets,
        *,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> Match | None:
        resolved = _resolve_targets(
            targets,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        results = self._find_batch(resolved, frame_id=None, stop_on_first=True)
        return next((match for match in results if match is not None), None)

    def find_all(
        self,
        targets,
        *,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> list[Match | None]:
        resolved = _resolve_targets(
            targets,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        return self._find_batch(resolved, frame_id=None, stop_on_first=False)

    def _wait_until(self, timeout: float, interval: float, probe):
        timeout_s = finite_number(timeout, "Wait timeout", 0.0, 86_400.0)
        interval_s = finite_number(interval, "Wait interval", 0.01, 60.0)
        deadline = time.monotonic() + timeout_s
        while True:
            self._runtime.checkpoint()
            found = probe()
            if found is not None:
                return found
            remaining = deadline - time.monotonic()
            if remaining <= 0.0:
                return None
            self._runtime.sleep(min(interval_s, remaining))

    def wait(
        self,
        template: str | Template,
        *,
        timeout: float = 10.0,
        interval: float = 0.1,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> Match | None:
        resolved = _resolve_template(
            template,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        return self._wait_until(timeout, interval, lambda: self._find_with_template(resolved, frame_id=None))

    def wait_any(
        self,
        targets,
        *,
        timeout: float = 10.0,
        interval: float = 0.1,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> Match | None:
        resolved = _resolve_targets(
            targets,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )

        def probe():
            results = self._find_batch(resolved, frame_id=None, stop_on_first=True)
            return next((match for match in results if match is not None), None)

        return self._wait_until(timeout, interval, probe)

    def wait_gone(
        self,
        template: str | Template,
        *,
        timeout: float = 10.0,
        interval: float = 0.1,
        similarity: float | None = None,
        scale: float | None = None,
        color_tolerance: int | None = None,
        region: Bounds | None = None,
        layout: Layout | None = None,
    ) -> bool:
        resolved = _resolve_template(
            template,
            similarity=similarity,
            scale=scale,
            color_tolerance=color_tolerance,
            region=region,
            layout=layout,
        )
        return self._wait_until(
            timeout,
            interval,
            lambda: True if self._find_with_template(resolved, frame_id=None) is None else None,
        ) is True

    def _read_pixel(self, point_or_x, y: int | None, *, frame_id: str | None) -> PixelColor:
        if isinstance(point_or_x, Point):
            if y is not None:
                raise ValueError("Pass either a Point or (x, y) coordinates, not both")
            px, py = int(round(point_or_x.x)), int(round(point_or_x.y))
        elif type(point_or_x) in (int, float) and type(y) in (int, float):
            px = int(round(finite_number(point_or_x, "Pixel x", 0, 2_147_483_647)))
            py = int(round(finite_number(y, "Pixel y", 0, 2_147_483_647)))
        else:
            raise ValueError("Pass a Point or integer (x, y) pixel coordinates")
        payload: dict = {"x": px, "y": py}
        if frame_id is not None:
            payload["frameId"] = frame_id
        data = _call_bridge(self._runtime, self._bridge.readPixelJson, json.dumps(payload))
        if not isinstance(data, dict):
            raise CapabilityError("Host pixel read returned invalid data")
        return PixelColor(int(data["r"]), int(data["g"]), int(data["b"]))

    def pixel(self, point_or_x, y: int | None = None) -> PixelColor:
        return self._read_pixel(point_or_x, y, frame_id=None)
