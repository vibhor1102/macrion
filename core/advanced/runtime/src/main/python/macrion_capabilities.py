# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Internal synchronous Python adapter over the worker's asynchronous transport.

Android capability work belongs to the host. Cancellation drains that work's
terminal reply before a Python execution group can release its turn.
"""

import json
import math
import time

from macrion_runtime import GroupCancelled, MacroStopped


_MAX_IMAGE_BATCH_SIZE = 64
_MAX_REGION_COORDINATE = 2_147_483_647


class CapabilityError(Exception):
    """An unavailable or failed host operation, distinct from an absent target."""


class Capabilities:
    def __init__(self, runtime, bridge, targets=("ready", "done")):
        self._runtime = runtime
        self._bridge = bridge
        self._targets = frozenset(targets)

    def detect_image(self, target, *, threshold=None, region=None):
        if not isinstance(target, str) or target not in self._targets:
            raise ValueError(f"Unknown owned image target: {target}")
        payload = {"target": target}
        if threshold is not None:
            if type(threshold) is not int or not 1 <= threshold <= 20:
                raise ValueError("Image threshold must be an integer from 1 to 20")
            payload["threshold"] = threshold
        if region is not None:
            payload["region"] = self._region(region)
        # An omitted override leaves the fixed run snapshot's target default to
        # the host. Python only needs to know which target IDs this macro owns.
        result = self._request("detect_image", payload)
        if not isinstance(result, dict) or "match" not in result:
            raise CapabilityError("Host detection did not return a match outcome")
        return self._match(result["match"])

    def detect_images(self, images):
        """Observe every aliased image against one host-owned screen capture."""
        if not isinstance(images, dict) or not images:
            raise ValueError("A screen condition requires a nonempty image alias dictionary")
        if len(images) > _MAX_IMAGE_BATCH_SIZE:
            raise ValueError(f"A screen condition supports at most {_MAX_IMAGE_BATCH_SIZE} image aliases")
        validated = {}
        for alias, spec in images.items():
            if not isinstance(alias, str) or not alias:
                raise ValueError("An image alias must be a nonempty string")
            if not isinstance(spec, dict) or not {"target"} <= spec.keys() <= {"target", "threshold", "region"}:
                raise ValueError("An image specification requires target and only optional threshold and region overrides")
            target = spec["target"]
            if not isinstance(target, str) or target not in self._targets:
                raise ValueError(f"Unknown owned image target: {target}")
            validated[alias] = {"target": target}
            if "threshold" in spec:
                threshold = spec["threshold"]
                if type(threshold) is not int or not 1 <= threshold <= 20:
                    raise ValueError("Image threshold must be an integer from 1 to 20")
                validated[alias]["threshold"] = threshold
            if spec.get("region") is not None:
                validated[alias]["region"] = self._region(spec["region"])
        # Validate the entire batch before submitting any Android work.
        result = self._request("detect_images", {"images": validated})
        if not isinstance(result, dict) or set(result) != {"matches"}:
            raise CapabilityError("Host batch detection did not return match outcomes")
        matches = result["matches"]
        if not isinstance(matches, dict) or matches.keys() != validated.keys():
            raise CapabilityError("Host batch detection returned different image aliases")
        observations = {alias: self._match(matches[alias]) for alias in validated}
        frame_dimensions = {
            (match["frameWidth"], match["frameHeight"])
            for match in observations.values() if match is not None
        }
        if len(frame_dimensions) > 1:
            raise CapabilityError("Host batch detection returned inconsistent captured screen dimensions")
        return observations

    def tap(self, x, y):
        x = self._number(x)
        y = self._number(y)
        if x < 0 or y < 0:
            raise ValueError("Tap coordinates must be nonnegative")
        result = self._request("tap", {"x": x, "y": y})
        if not isinstance(result, dict) or result.get("completed") is not True:
            raise CapabilityError("The host gesture did not complete successfully")
        return True

    def read_setting(self, key):
        if not isinstance(key, str) or not key:
            raise ValueError("A setting key must be a nonempty string")
        result = self._request("read_setting", {"key": key})
        if not isinstance(result, dict) or "value" not in result:
            raise CapabilityError("The host did not return a setting value")
        return result["value"]

    def _match(self, match):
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
        # Each observation remains an independent ordinary Python value.
        return dict(match)

    @staticmethod
    def _region(region):
        if not isinstance(region, dict) or region.keys() != {"left", "top", "right", "bottom"}:
            raise ValueError("An image search region requires exactly left, top, right and bottom")
        if any(type(value) is not int or not 0 <= value <= _MAX_REGION_COORDINATE for value in region.values()):
            raise ValueError("Image search region coordinates must be nonnegative 32-bit integers")
        if region["left"] >= region["right"] or region["top"] >= region["bottom"]:
            raise ValueError("An image search region must have positive width and height")
        # The submitted observation owns its coordinates even if the author's
        # original region dictionary changes before the host request completes.
        return dict(region)

    def _request(self, operation, payload):
        runtime = self._runtime
        bridge = self._bridge
        runtime.checkpoint()
        request_id = bridge.submit(operation, json.dumps(payload, allow_nan=False))
        try:
            while True:
                runtime.checkpoint()
                envelope_text = bridge.poll(request_id, 20)
                if envelope_text is not None:
                    # Cancellation takes precedence over a concurrently delivered success.
                    runtime.checkpoint()
                    return self._decode(envelope_text)
                # Also yield Python execution if the Java polling bridge returned immediately.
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
