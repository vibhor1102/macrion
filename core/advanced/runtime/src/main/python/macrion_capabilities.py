# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Internal synchronous Python adapter over the worker's asynchronous transport.

Android capability work belongs to the host. Cancellation drains that work's
terminal reply before a Python execution group can release its turn.
"""

import json
import math
import random
import threading
import time

from macrion_gestures import validate_recorded_strokes
from macrion_runtime import GroupCancelled, MacroStopped


_MAX_IMAGE_BATCH_SIZE = 64
_MAX_REGION_COORDINATE = 2_147_483_647
_MAX_GESTURE_DURATION_SECONDS = 60
_SYSTEM_ACTIONS = frozenset(("back", "home", "recent_apps", "notifications", "quick_settings", "power_dialog", "lock_screen", "screenshot"))


class CapabilityError(Exception):
    """An unavailable or failed host operation, distinct from an absent target."""


class Capabilities:
    def __init__(self, runtime, bridge, targets=("ready", "done")):
        self._runtime = runtime
        self._bridge = bridge
        self._saved_targets = frozenset(targets)
        self._targets = self._saved_targets
        self._targets_lock = threading.Lock()
        self._captured_names = frozenset()
        self._capture_generation = 0
        self._capture_invalidation = 0
        self._capture_reconciled = 0

    def detect_image(self, target, *, threshold=None, region=None, layout=None, _rich=False):
        return self._detect_target("image", target, threshold=threshold, region=region, layout=layout, rich=_rich)

    def require_owned_target(self, target):
        self._reconcile_capture_catalog()
        if not isinstance(target, str) or target not in self._targets:
            raise ValueError(f"Unknown owned image target: {target}")

    def find_images(self, target, *, similarity, scale, color_tolerance, region, limit, frame, layout=None,
                    method="ccoeff", grayscale=False, mask=None, scale_x=None, scale_y=None, threshold=0, rotation=0):
        self.require_owned_target(target)
        payload = dict(target=target, similarity=similarity, scale=scale, color_tolerance=color_tolerance, limit=limit,
                       method=method, grayscale=grayscale)
        if region is not None:
            payload["region"] = region
        if frame is not None:
            payload["frame"] = frame
        if layout is not None:
            payload["layout"] = layout
        if mask is not None:
            payload["mask"] = mask
        for key, value in (("scale_x", scale_x), ("scale_y", scale_y)):
            if value is not None:
                payload[key] = value
        if threshold != 0:
            payload["threshold"] = threshold
        if rotation != 0:
            payload["rotation"] = rotation
        return self._request("find_images", payload)

    def template_size(self, target, *, scale, layout, frame, mask=None, scale_x=None, scale_y=None, rotation=0):
        self.require_owned_target(target)
        payload = dict(target=target, scale=scale)
        if layout is not None:
            payload["layout"] = layout
        if frame is not None:
            payload["frame"] = frame
        if mask is not None:
            payload["mask"] = mask
        for key, value in (("scale_x", scale_x), ("scale_y", scale_y)):
            if value is not None:
                payload[key] = value
        if rotation != 0:
            payload["rotation"] = rotation
        return self._request("template_size", payload)

    def click_point(self, point, duration=None, *, repeat=1, delay_before=0, delay_after=0.1, jitter=0):
        return self.perform_tap(point.x, point.y, duration, repeat=repeat,
                                delay_before=delay_before, delay_after=delay_after, jitter=jitter)

    def find_image_set(self, images, frame=None):
        payload = dict(images=images)
        if frame is not None:
            payload["frame"] = frame
        return self._request("find_image_set", payload)

    def read_text(self, payload):
        return self._request("read_text", payload)

    def wait_for_scans(self, predicate, timeout=0, scan_rate=3):
        return self._runtime.wait_for_scans(predicate, timeout, scan_rate)

    def checkpoint(self):
        self._runtime.checkpoint()

    def screen_dimensions(self):
        result = self._request("screen_info", {})
        if (not isinstance(result, dict) or set(result) != {"width", "height"} or
                any(type(result[k]) is not int or not 0 < result[k] <= _MAX_REGION_COORDINATE for k in ("width", "height"))):
            raise CapabilityError("Host returned invalid screen dimensions")
        return result["width"], result["height"]

    def screen_details(self):
        return self._request("screen_details", {})

    @staticmethod
    def _template_name(name):
        if not isinstance(name, str) or not name.strip() or len(name) > 160 or "\0" in name:
            raise ValueError("A captured image needs a nonblank name of at most 160 characters without NUL")
        try:
            name.encode("utf-8")
        except UnicodeError as error:
            raise ValueError("A captured image name must be valid Unicode") from error

    def clear_template(self, name):
        self._template_name(name)
        result = self._mutate_capture("clear_template", dict(target=name))
        if (not isinstance(result, dict) or set(result) != {"cleared", "captureGeneration", "capturedNames"}
                or type(result["cleared"]) is not bool):
            raise CapabilityError("Host image cleanup returned invalid metadata")
        names = self._capture_catalog(result)
        if name in names:
            raise CapabilityError("Host image cleanup did not remove its named capture")
        self._publish_capture_catalog(result["captureGeneration"], names)
        return result["cleared"]

    def _capture_catalog(self, result):
        generation, names = result["captureGeneration"], result["capturedNames"]
        if (type(generation) is not int or not 0 <= generation <= 9_223_372_036_854_775_807
                or not isinstance(names, list) or len(names) > 64):
            raise CapabilityError("Host returned an invalid captured-image catalog")
        try:
            for name in names:
                self._template_name(name)
        except ValueError as error:
            raise CapabilityError("Host returned an invalid captured-image name") from error
        owned = frozenset(names)
        if len(owned) != len(names) or len(owned) > generation:
            raise CapabilityError("Host returned an inconsistent captured-image catalog")
        return owned

    def _publish_capture_catalog(self, generation, names):
        # Every reply describes the complete bounded set at its host commit.
        # Delayed replies may finish normally, but never overwrite newer names
        # or retain an unbounded history of captures that have been cleared.
        with self._targets_lock:
            if generation == self._capture_generation and names != self._captured_names:
                raise CapabilityError("Host changed a captured-image catalog without a new revision")
            if generation > self._capture_generation:
                self._capture_generation, self._captured_names = generation, names
                self._targets = self._saved_targets | names

    def _mutate_capture(self, operation, payload):
        try:
            return self._request(operation, payload)
        except GroupCancelled:
            # The request has drained, but cancellation can conceal a host
            # commit. Other routines must refresh before trusting local names.
            # Whole-run Stop needs no refresh: it discards all captured pixels.
            with self._targets_lock:
                self._capture_invalidation += 1
            raise

    def _reconcile_capture_catalog(self):
        with self._targets_lock:
            invalidation = self._capture_invalidation
            if invalidation == self._capture_reconciled:
                return
        result = self._request("template_catalog", {})
        if not isinstance(result, dict) or set(result) != {"captureGeneration", "capturedNames"}:
            raise CapabilityError("Host returned invalid captured-image catalog metadata")
        names = self._capture_catalog(result)
        self._publish_capture_catalog(result["captureGeneration"], names)
        with self._targets_lock:
            # An older refresh cannot acknowledge a cancellation which drained
            # after that refresh began. A failed/cancelled refresh stays dirty.
            self._capture_reconciled = max(self._capture_reconciled, invalidation)

    def capture_template(self, name, region=None, *, frame=None, dimensions=None):
        self._template_name(name)
        payload = dict(target=name)
        if region is not None:
            region = self._region(region)
            if (region["right"] - region["left"]) * (region["bottom"] - region["top"]) > 4 * 1024 * 1024:
                raise ValueError("The captured image exceeds its pixel budget")
            if dimensions is not None and (region["right"] > dimensions[0] or region["bottom"] > dimensions[1]):
                raise ValueError("The capture region must be inside the Frame")
            payload["region"] = region
        if frame is not None:
            payload["frame"] = frame
        result = self._mutate_capture("capture_template", payload)
        if (not isinstance(result, dict) or set(result) != {"target", "width", "height", "frameWidth", "frameHeight", "captureGeneration", "capturedNames"}
                or result["target"] != name or any(type(result[key]) is not int or not 0 < result[key] <= _MAX_REGION_COORDINATE
                    for key in ("width", "height", "frameWidth", "frameHeight"))):
            raise CapabilityError("Host image capture returned invalid metadata")
        frame_size = result["frameWidth"], result["frameHeight"]
        expected_size = frame_size if region is None else (region["right"] - region["left"], region["bottom"] - region["top"])
        if ((result["width"], result["height"]) != expected_size
                or dimensions is not None and dimensions != frame_size
                or region is not None and (region["right"] > frame_size[0] or region["bottom"] > frame_size[1])
                or result["width"] * result["height"] > 4 * 1024 * 1024):
            raise CapabilityError("Host image capture returned inconsistent dimensions")
        names = self._capture_catalog(result)
        if name not in names:
            raise CapabilityError("Host did not publish the captured image name")
        self._publish_capture_catalog(result["captureGeneration"], names)

    def capture_frame(self, frame_id):
        try:
            result = self._request("capture_frame", {"frame": frame_id})
            if (not isinstance(result, dict) or set(result) != {"frame", "width", "height"}
                    or result["frame"] != frame_id
                    or any(type(result[key]) is not int or not 0 < result[key] <= _MAX_REGION_COORDINATE
                           for key in ("width", "height"))):
                raise CapabilityError("Host capture returned invalid Frame metadata")
            return result["width"], result["height"]
        except BaseException:
            try:
                self.release_frame(frame_id)
            except Exception:
                pass  # Preserve the primary error; session teardown releases all retained frames.
            raise

    def release_frame(self, frame_id):
        result = self._request("release_frame", {"frame": frame_id}, cleanup=True)
        if not isinstance(result, dict) or result != {"released": True} or result["released"] is not True:
            raise CapabilityError("Host did not release the Frame")

    def frame_pixels(self, frame_id, points):
        result = self._request("frame_pixels", {"frame": frame_id, "points": points})
        if not isinstance(result, dict) or set(result) != {"colors"}:
            raise CapabilityError("Host pixel read did not return colors")
        return self._pixel_colors(result["colors"], len(points))

    def screen_pixels(self, points):
        result = self._request("screen_pixels", {"points": points})
        if (not isinstance(result, dict) or set(result) != {"width", "height", "colors"}
                or any(type(result[key]) is not int or not 0 < result[key] <= _MAX_REGION_COORDINATE
                       for key in ("width", "height"))):
            raise CapabilityError("Host pixel read returned invalid screen metadata")
        if any(not (0 <= x < result["width"] and 0 <= y < result["height"]) for x, y in points):
            raise CapabilityError("Host pixel read returned positions outside its picture")
        return self._pixel_colors(result["colors"], len(points))

    @staticmethod
    def _pixel_colors(colors, count):
        if (not isinstance(colors, list) or len(colors) != count
                or any(type(rgb) is not int or not 0 <= rgb <= 0xFFFFFF for rgb in colors)):
            raise CapabilityError("Host pixel read returned invalid RGB values")
        return colors

    def detect_color(self, target, *, threshold=None, region=None, layout=None, _rich=False):
        return self._detect_target("color", target, threshold=threshold, region=region, layout=layout, rich=_rich)

    def detect_text(self, target, *, min_similarity=None, region=None, layout=None, _rich=False):
        return self._detect_target("text", target, min_similarity=min_similarity, region=region, layout=layout, rich=_rich)

    def detect_number(self, target, *, region=None, layout=None, _rich=False):
        """Return a matching numeric observation, or None (zero itself is a valid value)."""
        return self._detect_target("number", target, region=region, layout=layout, rich=_rich)

    def _detect_target(self, kind, target, *, threshold=None, min_similarity=None, region=None, layout=None, rich=False):
        if kind == "image":
            self.require_owned_target(target)
        if not isinstance(target, str) or target not in self._targets:
            raise ValueError(f"Unknown owned {kind} target: {target}")
        payload = {"target": target}
        if threshold is not None:
            if type(threshold) is not int or not 1 <= threshold <= 20:
                raise ValueError(f"{kind.capitalize()} threshold must be an integer from 1 to 20")
            payload["threshold"] = threshold
        if min_similarity is not None:
            payload["min_similarity"] = self._minimum_similarity(min_similarity)
        if region is not None:
            payload["region"] = self._region(region)
        if layout is not None:
            payload["layout"] = self._layout(layout)
        # An omitted override leaves the fixed run snapshot's target default to
        # the host. Python only needs to know which target IDs this macro owns.
        result = self._request(f"detect_{kind}", payload)
        if not isinstance(result, dict) or "match" not in result:
            raise CapabilityError("Host detection did not return a match outcome")
        return self._match(result["match"], kind=kind, rich=rich)

    def detect_images(self, images, *, _rich=False):
        """Observe every aliased image against one host-owned screen capture."""
        if not isinstance(images, dict) or not images:
            raise ValueError("A screen condition requires a nonempty image alias dictionary")
        if len(images) > _MAX_IMAGE_BATCH_SIZE:
            raise ValueError(f"A screen condition supports at most {_MAX_IMAGE_BATCH_SIZE} image aliases")
        validated = {}
        for alias, spec in images.items():
            if not isinstance(alias, str) or not alias:
                raise ValueError("An image alias must be a nonempty string")
            if not isinstance(spec, dict) or not {"target"} <= spec.keys() <= {"target", "threshold", "region", "layout"}:
                raise ValueError("An image specification requires target and optional threshold, region and layout")
            target = spec["target"]
            self.require_owned_target(target)
            validated[alias] = {"target": target}
            if "threshold" in spec:
                threshold = spec["threshold"]
                if type(threshold) is not int or not 1 <= threshold <= 20:
                    raise ValueError("Image threshold must be an integer from 1 to 20")
                validated[alias]["threshold"] = threshold
            if spec.get("region") is not None:
                validated[alias]["region"] = self._region(spec["region"])
            if spec.get("layout") is not None:
                validated[alias]["layout"] = self._layout(spec["layout"])
        # Validate the entire batch before submitting any Android work.
        result = self._request("detect_images", {"images": validated})
        return self._batch_matches(result, validated, "image", rich=_rich)

    def detect_screen(self, checks, *, _rich=False):
        """Observe aliased image/color/text/number checks against one screen capture."""
        if not isinstance(checks, dict) or not checks:
            raise ValueError("A screen condition requires a nonempty check alias dictionary")
        if len(checks) > _MAX_IMAGE_BATCH_SIZE:
            raise ValueError(f"A screen condition supports at most {_MAX_IMAGE_BATCH_SIZE} check aliases")
        validated = {}
        for alias, spec in checks.items():
            if not isinstance(alias, str) or not alias:
                raise ValueError("A screen check alias must be a nonempty string")
            if not isinstance(spec, dict):
                raise ValueError("A screen check requires kind and target and only optional threshold and region overrides")
            kind = spec.get("kind")
            allowed = {"kind", "target", "region", "layout"}
            if kind != "number":
                allowed |= {"min_similarity", "region"} if kind == "text" else {"threshold", "region"}
            if not {"kind", "target"} <= spec.keys() <= allowed:
                if kind == "number":
                    raise ValueError("A number screen check requires kind, target and optional region/layout; configure its owned comparison")
                if kind == "text":
                    raise ValueError("A text screen check requires kind and target and only optional min_similarity and region overrides")
                raise ValueError("A screen check requires kind and target and only optional threshold and region overrides")
            if not isinstance(kind, str) or kind not in ("image", "color", "text", "number"):
                raise ValueError("A screen check kind must be image, color, text or number")
            target = spec["target"]
            if kind == "image":
                self.require_owned_target(target)
            if not isinstance(target, str) or target not in self._targets:
                raise ValueError(f"Unknown owned {kind} target: {target}")
            validated[alias] = {"kind": kind, "target": target}
            if "threshold" in spec:
                threshold = spec["threshold"]
                if type(threshold) is not int or not 1 <= threshold <= 20:
                    raise ValueError(f"{kind.capitalize()} threshold must be an integer from 1 to 20")
                validated[alias]["threshold"] = threshold
            if "min_similarity" in spec:
                validated[alias]["min_similarity"] = self._minimum_similarity(spec["min_similarity"])
            if spec.get("region") is not None:
                validated[alias]["region"] = self._region(spec["region"])
            if spec.get("layout") is not None:
                validated[alias]["layout"] = self._layout(spec["layout"])
        # No partial captures: the entire mixed batch is detached and validated
        # before its one request crosses into Android.
        result = self._request("detect_screen", {"checks": validated})
        return self._batch_matches(result, validated, "screen check", rich=_rich)

    def _batch_matches(self, result, validated, alias_kind, *, rich=False):
        if not isinstance(result, dict) or set(result) != {"matches"}:
            raise CapabilityError("Host batch detection did not return match outcomes")
        matches = result["matches"]
        if not isinstance(matches, dict) or matches.keys() != validated.keys():
            raise CapabilityError(f"Host batch detection returned different {alias_kind} aliases")
        observations = {alias: self._match(matches[alias], kind=validated[alias].get("kind", "image"), rich=rich)
                        for alias in validated}
        frame_dimensions = {
            (match["frameWidth"], match["frameHeight"])
            for match in observations.values() if match is not None
        }
        if len(frame_dimensions) > 1:
            raise CapabilityError("Host batch detection returned inconsistent captured screen dimensions")
        return observations

    def tap(self, x, y, duration=None):
        return self._gesture_completed(self._request("tap", self._tap_payload(x, y, duration)))

    def _tap_payload(self, x, y, duration):
        payload = {"x": self._coordinate(x), "y": self._coordinate(y)}
        if duration is not None:
            payload["durationMs"] = self._duration_ms(duration)
        # Omission retains the host's default tap duration. All parameters are
        # validated and detached before the request's cancellation checkpoint.
        return payload

    def swipe(self, start_x, start_y, end_x, end_y, duration=None):
        payload = self._swipe_payload(start_x, start_y, end_x, end_y, duration)
        return self._gesture_completed(self._request("swipe", payload))

    def _swipe_payload(self, start_x, start_y, end_x, end_y, duration):
        payload = {
            "startX": self._coordinate(start_x),
            "startY": self._coordinate(start_y),
            "endX": self._coordinate(end_x),
            "endY": self._coordinate(end_y),
        }
        if payload["startX"] == payload["endX"] and payload["startY"] == payload["endY"]:
            raise ValueError("A swipe requires different start and end coordinates")
        if duration is not None:
            payload["durationMs"] = self._duration_ms(duration)
        return payload

    def gesture(self, strokes, *, layout=None):
        """One faithful recorded gesture; strokes share the existing gesture lane."""
        return self._gesture_completed(self._request("gesture", self._recorded_payload(strokes, layout)))

    def _recorded_payload(self, strokes, layout=None):
        options = {}
        if layout is not None:
            options = dict(layout=self._layout(layout), referenceWidth=layout.reference_width,
                           referenceHeight=layout.reference_height)
        if isinstance(strokes, str):
            if not 1 <= len(strokes) <= 64 or any(not c.isascii() or not (c.isalnum() or c in "_-") for c in strokes):
                raise ValueError("Invalid gesture resource key")
            return dict(resource=strokes, **options)
        detached = validate_recorded_strokes(strokes)
        payload = []
        for stroke in detached:
            if not isinstance(stroke, dict) or set(stroke) != {"path", "duration", "start"}:
                raise ValueError("A stroke requires path, duration and start")
            duration = self._duration_ms(stroke["duration"])
            start = self._number(stroke["start"])
            if start < 0 or start * 1000 + duration > 60000:
                raise ValueError("Gesture timing must fit within sixty seconds")
            payload.append({"path": stroke["path"], "durationMs": duration, "startMs": round(start * 1000)})
        return dict(strokes=payload, **options)

    def perform_tap(self, x, y, duration=None, *, repeat=1, delay_before=0, delay_after=0.1, jitter=0):
        return self._perform_gesture("Tap", "tap", self._tap_payload(x, y, duration),
                                     repeat, delay_before, delay_after, jitter=jitter)

    def perform_swipe(self, start_x, start_y, end_x, end_y, duration=None, *, repeat=1, delay_before=0, delay_after=0.1):
        return self._perform_gesture("Swipe", "swipe", self._swipe_payload(start_x, start_y, end_x, end_y, duration),
                                     repeat, delay_before, delay_after)

    def perform_gesture(self, strokes, *, layout=None, repeat=1, delay_before=0, delay_after=0.1):
        return self._perform_gesture("Recorded gesture", "gesture", self._recorded_payload(strokes, layout),
                                     repeat, delay_before, delay_after)

    def perform_timed_swipe(self, paths, *, repeat=1, delay_before=0, delay_after=0.1):
        return self._perform_gesture("Waypoint swipe", "timed_swipe", dict(paths=paths),
                                     repeat, delay_before, delay_after)

    def _perform_gesture(self, name, operation, payload, repeat, delay_before, delay_after, *, jitter=0):
        return self._perform_gestures(name, operation, (payload,), repeat, delay_before, delay_after, jitter=jitter)

    def click_options(self, duration, repeat, delay_before, delay_after, jitter=0):
        """Validate before a search so invalid input cannot wait or capture first."""
        self._tap_payload(0, 0, duration)
        return (*self._gesture_options(repeat, delay_before, delay_after), self._click_jitter(jitter))

    def click_matches(self, matches, duration, repeat, delay_before, delay_after, jitter=0):
        # Detach all recorded destinations before waiting for their action turn.
        # Keep duplicates and the search order, including all repeats of each
        # match before continuing to the next. No recapture is implicit.
        payloads = tuple(self._tap_payload(match.click_point.x, match.click_point.y, duration)
                         for match in matches if match is not None)
        if payloads and repeat:
            self._perform_gestures("Click search results", "tap", payloads, repeat, delay_before, delay_after, jitter=jitter)

    @staticmethod
    def _click_jitter(value):
        if type(value) not in (int, float) or not 0 <= value <= _MAX_REGION_COORDINATE:
            raise ValueError("Click jitter must be a finite nonnegative amount in actual pixels")
        return float(value)

    @classmethod
    def _gesture_options(cls, repeat, delay_before, delay_after):
        if type(repeat) is not int or not 0 <= repeat <= 2_147_483_647:
            raise ValueError("Gesture repeat must be a nonnegative 32-bit integer")
        return repeat, cls._gesture_delay(delay_before), cls._gesture_delay(delay_after)

    def _perform_gestures(self, name, operation, payloads, repeat, delay_before, delay_after, *, jitter=0):
        # Detach and validate every argument before acquiring a turn or sending
        # the first repetition. The host's request/cancel/drain path is shared
        # with single gestures; repetitions never queue ahead of completion.
        repeat, delay_before, delay_after = self._gesture_options(repeat, delay_before, delay_after)
        jitter = self._click_jitter(jitter)

        def perform():
            if jitter and repeat and payloads:
                # Read geometry once, within the action turn, without capturing
                # pixels. Do not turn an invalid base point into a valid click
                # merely because its random displacement happens to point inward.
                width, height = self.screen_dimensions()
                if any(not (0 <= payload["x"] < width and 0 <= payload["y"] < height) for payload in payloads):
                    raise ValueError("The base click position must be inside the screen")
            for payload in payloads:
                for _ in range(repeat):
                    self._runtime.sleep(delay_before)
                    destination = payload
                    if jitter:
                        # Each axis/repeat starts at the immutable observation;
                        # offsets have already resolved. Clamp only the final
                        # randomized destination, not the stored match or path.
                        destination = dict(payload,
                            x=min(width - 1, max(0, math.floor(payload["x"] + random.uniform(-jitter, jitter) + 0.5))),
                            y=min(height - 1, max(0, math.floor(payload["y"] + random.uniform(-jitter, jitter) + 0.5))))
                    self._gesture_completed(self._request(operation, destination))
                    self._runtime.sleep(delay_after)
            return True

        # One authored call, including its repeats and settling delays, owns
        # one action turn. Concurrent groups still share the physical lane.
        return self._runtime.action(name, fn=perform)

    @staticmethod
    def _gesture_delay(value):
        if type(value) not in (int, float):
            raise ValueError("Gesture delays must be finite nonnegative seconds")
        try:
            seconds = float(value)
        except OverflowError as error:
            raise ValueError("Gesture delays must be finite nonnegative seconds") from error
        if not math.isfinite(seconds) or seconds < 0:
            raise ValueError("Gesture delays must be finite nonnegative seconds")
        return seconds

    @staticmethod
    def _gesture_completed(result):
        if not isinstance(result, dict) or result.get("completed") is not True:
            raise CapabilityError("The host gesture did not complete successfully")
        return True

    @classmethod
    def _coordinate(cls, value):
        try:
            coordinate = cls._number(value)
        except OverflowError as error:
            raise ValueError("Gesture coordinates must be nonnegative 32-bit whole numbers") from error
        if not coordinate.is_integer() or not 0 <= coordinate <= _MAX_REGION_COORDINATE:
            raise ValueError("Gesture coordinates must be nonnegative 32-bit whole numbers")
        # Preserve the adapter's existing tap payload representation, including
        # callers passing whole-valued floats such as detected match positions.
        return coordinate

    @staticmethod
    def _duration_ms(duration):
        if isinstance(duration, bool) or not isinstance(duration, (int, float)):
            raise ValueError("Gesture duration must be a finite number of seconds from 0.001 to 60")
        try:
            seconds = float(duration)
        except OverflowError as error:
            raise ValueError("Gesture duration must be a finite number of seconds from 0.001 to 60") from error
        if not math.isfinite(seconds) or not 0.001 <= seconds <= _MAX_GESTURE_DURATION_SECONDS:
            raise ValueError("Gesture duration must be a finite number of seconds from 0.001 to 60")
        # Round once at the Python boundary, to the nearest Android millisecond;
        # exact half-millisecond ties round up rather than Python's even rule.
        return math.floor(seconds * 1000 + 0.5)

    def device_action(self, operation, **options):
        """Validate device inputs before dispatching to Smart's shared Android executor."""
        schemas = {
            "write_text": {"text", "validate"},
            "clipboard_copy": {"text"},
            "clipboard_clear": set(),
            "clipboard_paste": {"text"},
            "system_action": {"action"},
            "external_action": {"name"},
            "notify": {"title", "message", "importance"},
            "toast": {"message"},
            "play_sound": {"uri"},
            "capture_screenshot": {"folder_uri", "folder_name"},
            "send_intent": {"action", "broadcast", "component", "data", "flags", "extras"},
        }
        if operation not in schemas or set(options) != schemas[operation]:
            raise ValueError("Invalid device action fields")
        for key, value in options.items():
            if key in ("validate", "broadcast"):
                if type(value) is not bool:
                    raise TypeError(f"{key} must be a boolean")
            elif key in ("importance", "flags"):
                if type(value) is not int or not 0 <= value <= 2_147_483_647:
                    raise ValueError(f"{key} must be a nonnegative Android integer")
            elif key == "extras":
                if not isinstance(value, dict) or len(value) > 64 or any(
                    not isinstance(k, str) or not k or type(v) not in (bool, int, float, str)
                    or type(v) is float and not math.isfinite(v)
                    or type(v) is int and not -(2 ** 63) <= v < 2 ** 63
                    for k, v in value.items()
                ):
                    raise ValueError("Intent extras must be named finite primitive values")
            elif value is None and key in ("folder_uri", "folder_name", "component", "data"):
                continue
            elif value is None and operation == "clipboard_paste" and key == "text":
                continue
            elif not isinstance(value, str) or len(value) > 64_000:
                raise ValueError(f"{key} must be bounded text")
        if operation == "system_action" and options["action"] not in _SYSTEM_ACTIONS:
            raise ValueError("Unsupported system action; choose " + ", ".join(sorted(_SYSTEM_ACTIONS)))
        if operation == "notify" and options["importance"] not in (2, 3, 4):
            raise ValueError("Notification importance must be 2, 3 or 4")
        if operation in ("external_action", "play_sound", "send_intent"):
            key = {"external_action": "name", "play_sound": "uri", "send_intent": "action"}[operation]
            if not options[key].strip():
                raise ValueError(f"{key} must not be empty")
        result = self._request(operation, options)
        if not isinstance(result, dict) or type(result.get("completed")) is not bool:
            raise CapabilityError("Host device action did not return a completion outcome")
        return result["completed"]

    def read_setting(self, key):
        if not isinstance(key, str) or not key:
            raise ValueError("A setting key must be a nonempty string")
        result = self._request("read_setting", {"key": key})
        if not isinstance(result, dict) or "value" not in result:
            raise CapabilityError("The host did not return a setting value")
        return result["value"]

    @staticmethod
    def _minimum_similarity(value):
        if type(value) is not int or not 80 <= value <= 95:
            raise ValueError("Text minimum similarity must be an integer from 80 to 95")
        return value

    def _match(self, match, *, kind=None, rich=False):
        if match is None:
            return None
        if not isinstance(match, dict):
            raise CapabilityError("Host detection returned an invalid match")
        try:
            x = self._number(match["x"])
            y = self._number(match["y"])
            width = self._number(match["frameWidth"])
            height = self._number(match["frameHeight"])
        except (KeyError, TypeError, ValueError, OverflowError) as error:
            raise CapabilityError("Host detection returned invalid screen coordinates") from error
        if width <= 0 or height <= 0 or not (0 <= x < width and 0 <= y < height):
            raise CapabilityError("Host detection coordinates lie outside the captured screen")
        if "threshold" in match and (type(match["threshold"]) is not int or not 1 <= match["threshold"] <= 20):
            raise CapabilityError("Host detection returned an invalid threshold")
        if kind == "text":
            minimum = match.get("minSimilarity")
            if type(minimum) is not int or not 80 <= minimum <= 95:
                raise CapabilityError("Host text detection returned an invalid minimum similarity")
            try:
                similarity = self._number(match["similarity"])
            except (KeyError, TypeError, ValueError, OverflowError) as error:
                raise CapabilityError("Host text detection returned an invalid similarity") from error
            if not minimum <= similarity <= 100:
                raise CapabilityError("Host text detection returned a similarity below its minimum or above 100")
        if kind == "number":
            try:
                self._number(match["number"])
                confidence = self._number(match["confidence"])
            except (KeyError, TypeError, ValueError, OverflowError) as error:
                raise CapabilityError("Host number detection returned an invalid numeric observation") from error
            if not 0 <= confidence <= 100:
                raise CapabilityError("Host number detection returned invalid confidence")
        if rich:
            from macrion_target_match import target_match
            return target_match(match, kind, self.click_point)
        # Internal transport callers may still request ordinary detached data.
        return dict(match)

    @staticmethod
    def _layout(layout):
        # Lazy import avoids the Screen/Capabilities module dependency cycle.
        from macrion_screen import Layout
        if not isinstance(layout, Layout):
            raise ValueError("Use a Layout for screen coordinate mapping")
        return layout._screen_options()

    @staticmethod
    def _region(region):
        from macrion_screen import Bounds
        if isinstance(region, Bounds):
            return dict(left=region.left, top=region.top, right=region.right, bottom=region.bottom)
        if not isinstance(region, dict) or region.keys() != {"left", "top", "right", "bottom"}:
            raise ValueError("An image search region requires exactly left, top, right and bottom")
        if any(type(value) is not int or not 0 <= value <= _MAX_REGION_COORDINATE for value in region.values()):
            raise ValueError("Image search region coordinates must be nonnegative 32-bit integers")
        if region["left"] >= region["right"] or region["top"] >= region["bottom"]:
            raise ValueError("An image search region must have positive width and height")
        # The submitted observation owns its coordinates even if the author's
        # original region dictionary changes before the host request completes.
        return dict(region)

    def _request(self, operation, payload, *, cleanup=False):
        runtime = self._runtime
        bridge = self._bridge
        if not cleanup:
            runtime.checkpoint()
        request_id = bridge.submit(operation, json.dumps(payload, allow_nan=False))
        try:
            while True:
                if not cleanup:
                    runtime.checkpoint()
                envelope_text = bridge.poll(request_id, 20)
                if envelope_text is not None:
                    # Cancellation takes precedence over a concurrently delivered success.
                    if not cleanup:
                        runtime.checkpoint()
                    return self._decode(envelope_text)
                # Also yield Python execution if the Java polling bridge returned immediately.
                if cleanup:
                    time.sleep(0.002)
                else:
                    runtime.sleep(0.002)
        except (GroupCancelled, MacroStopped):
            bridge.cancel(request_id)
            # Rechecking the cancelled token here would bypass the host drain.
            # A stuck runner can still be terminated by the host's whole-run Stop.
            while bridge.poll(request_id, 20) is None:
                time.sleep(0.002)
            raise
        finally:
            bridge.forget(request_id)

    @staticmethod
    def _decode(envelope_text):
        try:
            envelope = json.loads(envelope_text)
            status = envelope["status"]
            message = envelope["message"]
            if not isinstance(message, str):
                raise ValueError("The capability message is not text")
        except (TypeError, ValueError, KeyError) as error:
            raise CapabilityError("Invalid host capability reply") from error
        if status == "error":
            raise CapabilityError(message or "The host capability failed")
        if status == "cancelled":
            # An authored cancellation has already unwound through the exception
            # path above. Unexpected host cancellation is an execution failure.
            raise CapabilityError(message or "The host unexpectedly cancelled the capability")
        if status != "ok":
            raise CapabilityError(f"Unknown host capability status: {status}")
        try:
            return json.loads(message)
        except (TypeError, ValueError) as error:
            raise CapabilityError("The host capability returned invalid result data") from error

    @staticmethod
    def _number(value):
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ValueError("Coordinates and frame dimensions must be numbers")
        result = float(value)
        if not math.isfinite(result):
            raise ValueError("Coordinates and frame dimensions must be finite")
        return result
