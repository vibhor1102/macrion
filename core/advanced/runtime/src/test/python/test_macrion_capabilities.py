# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted adapter contracts over a simulated asynchronous Android boundary.

The production Python runtime and capability adapter are exercised directly.
Only Android capture/gesture replies are simulated; no device is operated.
"""

from contextlib import nullcontext
import json
from pathlib import Path
import sys
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import GroupCancelled, MacroStopped, Runtime
import macrion_screen_proof


def envelope(value=None, status="ok", message=None):
    if message is None:
        message = json.dumps(value)
    return json.dumps({"status": status, "message": message})


def match(x=12, y=34):
    return {"x": x, "y": y, "frameWidth": 100, "frameHeight": 200}


def text_match(x=12, y=34, minimum=90, similarity=95):
    return dict(match(x, y), minSimilarity=minimum, similarity=similarity)


class Bridge:
    """Host boundary which independently acknowledges work and cancellation."""

    def __init__(self, reply=None):
        self.reply = reply
        self.requests = []
        self.cancelled = []
        self.forgotten = []
        self.submitted = threading.Event()
        self.cancel_received = threading.Event()
        self._lock = threading.Lock()
        self._pending = {}

    def submit(self, operation, payload):
        with self._lock:
            request_id = len(self.requests) + 1
            self.requests.append((request_id, operation, json.loads(payload)))
            self._pending[request_id] = [threading.Event(), None]
        if self.reply is not None:
            self.complete(request_id, self.reply(operation, json.loads(payload)))
        self.submitted.set()
        return request_id

    def poll(self, request_id, wait_ms):
        with self._lock:
            pending = self._pending[request_id]
        pending[0].wait(wait_ms / 1000)
        with self._lock:
            return pending[1]

    def complete(self, request_id, result):
        with self._lock:
            pending = self._pending[request_id]
            if pending[1] is None:
                pending[1] = result
                pending[0].set()

    def cancel(self, request_id):
        with self._lock:
            self.cancelled.append(request_id)
        # Cancellation is acknowledged separately by complete(), just as a
        # dispatched Android gesture must finish its callback before draining.
        self.cancel_received.set()

    def forget(self, request_id):
        with self._lock:
            self.forgotten.append(request_id)
            del self._pending[request_id]


class Output:
    def __init__(self):
        self.messages = []

    def write(self, message):
        self.messages.append(message)


class FastProofRuntime(Runtime):
    """Keep negative fixed-sample tests bounded without replacing its logic."""

    def wait_for(self, predicate, timeout, poll_interval=0.02):
        return super().wait_for(predicate, min(timeout, 0.04), poll_interval)


class CapabilityTests(unittest.TestCase):
    def test_named_gesture_sends_only_owned_key_to_host(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capabilities = Capabilities(runtime, bridge)
        runtime.start_routine("touch", lambda: capabilities.gesture("collect_reward"))
        self.finish(runtime)
        self.assertEqual("gesture", bridge.requests[0][1])
        self.assertEqual({"resource": "collect_reward"}, bridge.requests[0][2])
        with self.assertRaises(ValueError): capabilities.gesture("../outside")


    def runtime(self, on_event=None):
        runtime = Runtime(on_event=on_event)
        self.addCleanup(self.stop_and_join, runtime)
        return runtime

    @staticmethod
    def stop_and_join(runtime):
        runtime.stop_macro()
        runtime.run(timeout=2)

    def finish(self, runtime, expected="completed"):
        result = runtime.run(timeout=3)
        self.assertEqual(expected, result["status"], result)
        return result

    def test_number_zero_and_mixed_observations_preserve_numeric_values(self):
        runtime = self.runtime()
        numeric = dict(match(), number=0.0, confidence=90.0)
        bridge = Bridge(lambda operation, payload: envelope(
            {"matches": {"balance": numeric, "ready": match()}} if operation == "detect_screen" else {"match": numeric}))
        capabilities = Capabilities(runtime, bridge, targets=("balance", "ready"))
        observed = []
        def routine():
            observed.append(capabilities.detect_number("balance"))
            observed.append(capabilities.detect_screen({"balance": {"kind": "number", "target": "balance"},
                                                       "ready": {"kind": "image", "target": "ready"}}))
        runtime.start_routine("Observe", routine)
        self.finish(runtime)
        self.assertEqual(0.0, observed[0]["number"])
        self.assertTrue(observed[0])
        self.assertEqual(0.0, observed[1]["balance"]["number"])

    def test_number_observation_rejects_nonfinite_values_and_invalid_confidence(self):
        for invalid in ({"number": True, "confidence": 90}, {"number": "0", "confidence": 90},
                        {"number": float("inf"), "confidence": 90}, {"number": 0, "confidence": 101},
                        {"number": 0}, {"confidence": 90}):
            runtime = self.runtime()
            bridge = Bridge(lambda *_: envelope({"match": dict(match(), **invalid)}))
            capabilities = Capabilities(runtime, bridge, targets=("balance",))
            errors = []
            def routine():
                try:
                    capabilities.detect_number("balance")
                except CapabilityError as error:
                    errors.append(str(error))
            runtime.start_routine("Observe", routine)
            self.finish(runtime)
            self.assertEqual(1, len(errors))

    def test_recorded_gesture_preserves_strokes_and_converts_timing_before_host_submission(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capability = Capabilities(runtime, bridge)
        strokes = [{"path": {"nodes": [{"position": {"x": 12, "y": 34}}]}, "duration": .08, "start": .2}]
        runtime.start_routine("touch", lambda: capability.gesture(strokes))
        self.finish(runtime)
        self.assertEqual("gesture", bridge.requests[0][1])
        sent = bridge.requests[0][2]["strokes"][0]
        self.assertEqual(80, sent["durationMs"])
        self.assertEqual(200, sent["startMs"])
        self.assertEqual(strokes[0]["path"], sent["path"])

    def test_malformed_recordings_are_rejected_without_touching_host(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capability = Capabilities(runtime, bridge)
        for strokes in ([], [{"path": {"nodes": []}, "duration": 1, "start": 0}],
                        [{"path": {"nodes": [{"position": {"x": -1, "y": 2}}]}, "duration": .1, "start": 0}]):
            with self.assertRaises(ValueError): capability.gesture(strokes)
        self.assertEqual([], bridge.requests)

    def test_absent_target_is_none_and_does_not_stop_a_routine(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": None}))
        capabilities = Capabilities(runtime, bridge)
        observed = []

        def routine():
            observed.append(capabilities.detect_image("ready"))
            observed.append("continued")

        runtime.start_routine("detect", routine)
        self.finish(runtime)
        self.assertEqual([None, "continued"], observed)
        self.assertEqual([1], bridge.forgotten)
        self.assertEqual([], bridge.cancelled)

    def test_matches_are_independent_python_values_and_operations_stay_sequential(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": match()}))
        capabilities = Capabilities(runtime, bridge)
        first = capabilities.detect_image("ready")
        second = capabilities.detect_image("done")
        first["x"] = 99
        self.assertEqual(12, second["x"])
        self.assertEqual(["ready", "done"], [item[2]["target"] for item in bridge.requests])
        self.assertEqual([1, 2], bridge.forgotten)

    def test_omitted_or_none_image_threshold_preserves_the_legacy_host_payload(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": None}))
        capabilities = Capabilities(runtime, bridge)
        self.assertIsNone(capabilities.detect_image("ready"))
        self.assertIsNone(capabilities.detect_image("done", threshold=None))
        self.assertEqual([
            (1, "detect_image", {"target": "ready"}),
            (2, "detect_image", {"target": "done"}),
        ], bridge.requests)

    def test_image_threshold_override_is_sent_as_an_integer(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": match()}))
        capabilities = Capabilities(runtime, bridge)
        for threshold in (1, 8, 20):
            self.assertEqual(match(), capabilities.detect_image("ready", threshold=threshold))
        self.assertEqual([
            (index, "detect_image", {"target": "ready", "threshold": threshold})
            for index, threshold in enumerate((1, 8, 20), start=1)
        ], bridge.requests)

    def test_invalid_or_positional_image_threshold_never_reaches_the_host(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        for threshold in (0, 21, -1, True, False, 8.0, "8", float("nan"), float("inf"), [], {}):
            with self.subTest(threshold=threshold), self.assertRaisesRegex(ValueError, "integer from 1 to 20"):
                capabilities.detect_image("ready", threshold=threshold)
        with self.assertRaises(TypeError):
            capabilities.detect_image("ready", 8)
        self.assertEqual([], bridge.requests)

    def test_omitted_or_none_image_region_preserves_the_host_default(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": None}))
        capabilities = Capabilities(runtime, bridge)
        self.assertIsNone(capabilities.detect_image("ready"))
        self.assertIsNone(capabilities.detect_image("done", region=None))
        self.assertEqual([
            (1, "detect_image", {"target": "ready"}),
            (2, "detect_image", {"target": "done"}),
        ], bridge.requests)

    def test_image_region_override_is_sent_with_its_exact_integer_bounds(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": match()}))
        capabilities = Capabilities(runtime, bridge)
        region = {"left": 0, "top": 15, "right": 80, "bottom": 150}
        self.assertEqual(match(), capabilities.detect_image("ready", threshold=8, region=region))
        limit_region = {"left": 0, "top": 0, "right": 2_147_483_647, "bottom": 2_147_483_647}
        self.assertEqual(match(), capabilities.detect_image("done", region=limit_region))
        self.assertEqual([
            (1, "detect_image", {"target": "ready", "threshold": 8, "region": region}),
            (2, "detect_image", {"target": "done", "region": limit_region}),
        ], bridge.requests)

    @staticmethod
    def invalid_regions():
        region = {"left": 0, "top": 0, "right": 80, "bottom": 150}
        yield from ([], "region", {}, {"left": 0}, {**region, "extra": 1})
        for key in region:
            yield {field: value for field, value in region.items() if field != key}
            for value in (True, False, 1.0, "1", None, float("nan"), float("inf"), -1, 2_147_483_648):
                yield {**region, key: value}
        yield from (
            {**region, "right": 0}, {**region, "left": 81},
            {**region, "bottom": 0}, {**region, "top": 151},
        )

    def test_invalid_or_positional_region_never_reaches_the_host(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        for region in self.invalid_regions():
            with self.subTest(region=region), self.assertRaises(ValueError):
                capabilities.detect_image("ready", region=region)
        with self.assertRaises(TypeError):
            capabilities.detect_image("ready", {"left": 0, "top": 0, "right": 80, "bottom": 150})
        self.assertEqual([], bridge.requests)

    def test_single_region_payload_is_detached_before_request_checkpoint(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": None}))
        capabilities = Capabilities(runtime, bridge)
        region = {"left": 0, "top": 15, "right": 80, "bottom": 150}
        expected_region = dict(region)
        checkpoint = runtime.checkpoint

        def mutate_original():
            region["left"] = 90
            region["extra"] = True
            checkpoint()

        with patch.object(runtime, "checkpoint", side_effect=mutate_original):
            self.assertIsNone(capabilities.detect_image("ready", region=region))
        self.assertEqual([(1, "detect_image", {"target": "ready", "region": expected_region})], bridge.requests)

    def test_image_batch_is_one_request_with_owned_defaults_and_alias_specific_overrides(self):
        runtime = self.runtime()
        host_matches = {"inherited": match(), "strict": dict(match(), threshold=1), "absent": None}
        bridge = Bridge(lambda *_: envelope({"matches": host_matches}))
        capabilities = Capabilities(runtime, bridge)
        images = {
            "inherited": {"target": "ready"},
            "strict": {"target": "ready", "threshold": 1},
            "absent": {"target": "done", "threshold": 20},
        }
        observed = capabilities.detect_images(images)
        self.assertEqual(host_matches, observed)
        self.assertEqual([(1, "detect_images", {"images": images})], bridge.requests)
        self.assertEqual([1], bridge.forgotten)
        self.assertEqual([], bridge.cancelled)
        self.assertIsNone(observed["absent"])

    def test_batch_region_defaults_and_alias_specific_overrides_use_one_request(self):
        runtime = self.runtime()
        observed = {"inherited": None, "none": None, "bounded": match()}
        bridge = Bridge(lambda *_: envelope({"matches": observed}))
        capabilities = Capabilities(runtime, bridge)
        region = {"left": 5, "top": 10, "right": 90, "bottom": 150}
        images = {
            "inherited": {"target": "ready"},
            "none": {"target": "ready", "region": None},
            "bounded": {"target": "done", "threshold": 1, "region": region},
        }
        self.assertEqual(observed, capabilities.detect_images(images))
        self.assertEqual([(1, "detect_images", {"images": {
            "inherited": {"target": "ready"},
            "none": {"target": "ready"},
            "bounded": {"target": "done", "threshold": 1, "region": region},
        }})], bridge.requests)

    def test_invalid_batch_region_never_submits_partial_host_work(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        for region in self.invalid_regions():
            with self.subTest(region=region), self.assertRaises(ValueError):
                capabilities.detect_images({
                    "valid": {"target": "ready", "region": {"left": 0, "top": 0, "right": 50, "bottom": 50}},
                    "invalid": {"target": "done", "region": region},
                })
        self.assertEqual([], bridge.requests)

    def test_batch_region_payload_is_deeply_detached_before_request_checkpoint(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"matches": {"first": None, "second": None}}))
        capabilities = Capabilities(runtime, bridge)
        region = {"left": 0, "top": 0, "right": 80, "bottom": 150}
        images = {
            "first": {"target": "ready", "region": region},
            "second": {"target": "done", "region": region},
        }
        expected = {
            alias: {"target": spec["target"], "region": dict(region)}
            for alias, spec in images.items()
        }
        checkpoint = runtime.checkpoint

        def mutate_original():
            region.clear()
            images["first"]["target"] = "done"
            images["second"]["region"] = None
            checkpoint()

        with patch.object(runtime, "checkpoint", side_effect=mutate_original):
            self.assertEqual({"first": None, "second": None}, capabilities.detect_images(images))
        self.assertEqual([(1, "detect_images", {"images": expected})], bridge.requests)

    def test_batch_observations_are_detached_between_aliases_and_later_captures(self):
        runtime = self.runtime()
        shared = dict(match(), detail={"samples": [1, 2]})
        bridge = Bridge(lambda *_: envelope({"matches": {"first": shared, "second": shared}}))
        capabilities = Capabilities(runtime, bridge)
        images = {"first": {"target": "ready"}, "second": {"target": "ready"}}
        earlier = capabilities.detect_images(images)
        later = capabilities.detect_images(images)
        earlier["first"]["x"] = 99
        earlier["first"]["detail"]["samples"].append(3)
        self.assertEqual(shared, earlier["second"])
        self.assertEqual({"first": shared, "second": shared}, later)
        self.assertEqual([1, 2], bridge.forgotten)

    def test_invalid_batch_specification_never_submits_partial_host_work(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        invalid = (
            None, [], "ready", {},
            {"": {"target": "ready"}}, {1: {"target": "ready"}},
            {"invalid": None}, {"invalid": "ready"}, {"invalid": {}},
            {"invalid": {"threshold": 5}},
            {"invalid": {"target": "foreign"}},
            {"invalid": {"target": None}},
            {"invalid": {"target": "ready", "extra": True}},
            {f"image_{index}": {"target": "ready"} for index in range(65)},
        )
        for images in invalid:
            with self.subTest(images=images), self.assertRaises(ValueError):
                capabilities.detect_images(images)
        for threshold in (None, 0, 21, -1, True, False, 8.0, "8", float("nan"), float("inf"), [], {}):
            # The later invalid item must prevent the earlier valid one from
            # being submitted, so detection never partially observes a group.
            with self.subTest(threshold=threshold), self.assertRaisesRegex(ValueError, "integer from 1 to 20"):
                capabilities.detect_images({
                    "valid": {"target": "ready"},
                    "invalid": {"target": "done", "threshold": threshold},
                })
        self.assertEqual([], bridge.requests)

    def test_maximum_batch_can_report_all_aliases_absent(self):
        runtime = self.runtime()
        images = {f"image_{index}": {"target": "ready"} for index in range(64)}
        expected = dict.fromkeys(images)
        bridge = Bridge(lambda *_: envelope({"matches": expected}))
        self.assertEqual(expected, Capabilities(runtime, bridge).detect_images(images))
        self.assertEqual(1, len(bridge.requests))

    def test_invalid_batch_result_shapes_aliases_and_matches_are_errors(self):
        runtime = self.runtime()
        images = {"ready": {"target": "ready"}, "done": {"target": "done"}}
        invalid = (
            None, [], {}, {"match": match()}, {"matches": None}, {"matches": []},
            {"matches": {"ready": match()}},
            {"matches": {"ready": None, "done": None, "extra": None}},
            {"matches": {"ready": None, "wrong": None}},
            {"matches": {"ready": match(), "done": None}, "extra": True},
            {"matches": {"ready": "match", "done": None}},
            {"matches": {"ready": {}, "done": None}},
            {"matches": {"ready": match(x=True), "done": None}},
            {"matches": {"ready": match(x=float("nan")), "done": None}},
            {"matches": {"ready": match(x=10 ** 400), "done": None}},
            {"matches": {"ready": match(x=100), "done": None}},
            {"matches": {"ready": match(), "done": dict(match(), frameHeight=201)}},
        )
        for result in invalid:
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge).detect_images(images)
                self.assertEqual([1], bridge.forgotten)

    def test_batch_host_failure_does_not_become_a_false_condition_or_retry(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope(status="error", message="Second image asset unavailable"))
        capabilities = Capabilities(runtime, bridge)
        with self.assertRaisesRegex(CapabilityError, "Second image asset unavailable"):
            runtime.wait_for(lambda: capabilities.detect_images({
                "ready": {"target": "ready"}, "done": {"target": "done"},
            }), timeout=1)
        self.assertEqual(1, len(bridge.requests))
        self.assertEqual([1], bridge.forgotten)

    def test_color_detection_uses_owned_defaults_and_detached_overrides(self):
        runtime = self.runtime()
        outcomes = [None, dict(match(), threshold=8)]
        bridge = Bridge(lambda *_: envelope({"match": outcomes.pop(0)}))
        capabilities = Capabilities(runtime, bridge, targets=("alert",))
        self.assertIsNone(capabilities.detect_color("alert", threshold=None, region=None))
        region = {"left": 0, "top": 10, "right": 90, "bottom": 180}
        expected_region = dict(region)
        checkpoint = runtime.checkpoint

        def mutate_original():
            region.clear()
            checkpoint()

        with patch.object(runtime, "checkpoint", side_effect=mutate_original):
            observed = capabilities.detect_color("alert", threshold=8, region=region)
        self.assertEqual(dict(match(), threshold=8), observed)
        self.assertEqual([
            (1, "detect_color", {"target": "alert"}),
            (2, "detect_color", {"target": "alert", "threshold": 8, "region": expected_region}),
        ], bridge.requests)
        self.assertEqual([1, 2], bridge.forgotten)

    def test_invalid_color_options_never_submit_host_work(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge, targets=("alert",))
        for target in ("unknown", None, 1, [], {}):
            with self.subTest(target=target), self.assertRaises(ValueError):
                capabilities.detect_color(target)
        for threshold in (0, 21, True, False, 8.0, "8", float("nan"), float("inf"), [], {}):
            with self.subTest(threshold=threshold), self.assertRaisesRegex(ValueError, "integer from 1 to 20"):
                capabilities.detect_color("alert", threshold=threshold)
        for region in self.invalid_regions():
            with self.subTest(region=region), self.assertRaises(ValueError):
                capabilities.detect_color("alert", region=region)
        with self.assertRaises(TypeError):
            capabilities.detect_color("alert", 8)
        self.assertEqual([], bridge.requests)

    def test_color_absence_is_normal_but_malformed_matches_and_failed_capture_are_errors(self):
        runtime = self.runtime()
        malformed = (
            None, [], {}, {"match": []}, {"match": {}},
            {"match": match(x=True)}, {"match": match(x=float("nan"))},
            {"match": match(y=float("inf"))}, {"match": match(x=10 ** 400)},
            {"match": match(x=100)}, {"match": dict(match(), frameHeight=0)},
            {"match": dict(match(), threshold=True)}, {"match": dict(match(), threshold=float("nan"))},
            {"match": dict(match(), threshold=21)},
        )
        for result in malformed:
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge, targets=("alert",)).detect_color("alert")
                self.assertEqual([1], bridge.forgotten)
        failed = Bridge(lambda *_: envelope(status="error", message="Screen capture was revoked"))
        with self.assertRaisesRegex(CapabilityError, "capture was revoked"):
            runtime.wait_for(lambda: Capabilities(runtime, failed, targets=("alert",)).detect_color("alert"), timeout=1)
        self.assertEqual(1, len(failed.requests), "A failed capture must not be retried as color absence")

    def test_text_detection_preserves_owned_defaults_and_absence_without_inventing_recognized_text(self):
        runtime = self.runtime()
        outcomes = [None, text_match()]
        bridge = Bridge(lambda *_: envelope({"match": outcomes.pop(0)}))
        capabilities = Capabilities(runtime, bridge, targets=("title",))
        self.assertIsNone(capabilities.detect_text("title"))
        observed = capabilities.detect_text("title", min_similarity=None, region=None)
        self.assertEqual(text_match(), observed)
        self.assertEqual({"x", "y", "frameWidth", "frameHeight", "minSimilarity", "similarity"}, set(observed))
        self.assertEqual([
            (1, "detect_text", {"target": "title"}),
            (2, "detect_text", {"target": "title"}),
        ], bridge.requests)
        self.assertEqual([1, 2], bridge.forgotten)
        self.assertEqual([], bridge.cancelled)

    def test_text_similarity_overrides_accept_only_supported_integer_boundaries(self):
        runtime = self.runtime()
        bridge = Bridge(lambda _, payload: envelope({
            "match": text_match(minimum=payload["min_similarity"], similarity=payload["min_similarity"]),
        }))
        capabilities = Capabilities(runtime, bridge, targets=("title",))
        for minimum in (80, 90, 95):
            with self.subTest(minimum=minimum):
                self.assertEqual(text_match(minimum=minimum, similarity=minimum),
                                 capabilities.detect_text("title", min_similarity=minimum))
        self.assertEqual([
            (index, "detect_text", {"target": "title", "min_similarity": minimum})
            for index, minimum in enumerate((80, 90, 95), start=1)
        ], bridge.requests)

        invalid_bridge = Bridge()
        invalid = Capabilities(runtime, invalid_bridge, targets=("title",))
        for minimum in (79, 96, 100, -1, True, False, 90.0, "90", float("nan"), float("inf"), [], {}):
            with self.subTest(minimum=minimum), self.assertRaisesRegex(ValueError, "integer from 80 to 95"):
                invalid.detect_text("title", min_similarity=minimum)
        for target in ("unknown", None, 1, [], {}):
            with self.subTest(target=target), self.assertRaises(ValueError):
                invalid.detect_text(target)
        with self.assertRaises(TypeError):
            invalid.detect_text("title", 90)
        with self.assertRaises(TypeError):
            invalid.detect_text("title", threshold=8)
        self.assertEqual([], invalid_bridge.requests)

    def test_text_region_is_validated_and_detached_before_the_request_checkpoint(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"match": text_match()}))
        capabilities = Capabilities(runtime, bridge, targets=("title",))
        for region in self.invalid_regions():
            with self.subTest(region=region), self.assertRaises(ValueError):
                capabilities.detect_text("title", region=region)
        self.assertEqual([], bridge.requests)
        region = {"left": 0, "top": 10, "right": 90, "bottom": 180}
        expected_region = dict(region)
        checkpoint = runtime.checkpoint

        def mutate_original():
            region.clear()
            checkpoint()

        with patch.object(runtime, "checkpoint", side_effect=mutate_original):
            self.assertEqual(text_match(), capabilities.detect_text("title", min_similarity=90, region=region))
        self.assertEqual([(1, "detect_text", {
            "target": "title", "min_similarity": 90, "region": expected_region,
        })], bridge.requests)

    def test_text_results_require_valid_screen_coordinates_minimum_and_finite_similarity(self):
        runtime = self.runtime()
        malformed = [None, [], {}, {"match": []}, {"match": {}}, {"match": match()}]
        valid = text_match()
        for field in ("x", "y", "frameWidth", "frameHeight", "minSimilarity", "similarity"):
            malformed.append({"match": {key: value for key, value in valid.items() if key != field}})
        malformed.extend({"match": dict(valid, minSimilarity=minimum)}
                         for minimum in (None, True, False, 90.0, "90", 79, 96, 100, float("nan"), float("inf")))
        malformed.extend({"match": dict(valid, similarity=similarity)}
                         for similarity in (None, True, False, "95", 89.999, 100.001, float("nan"), float("inf"),
                                            float("-inf"), 10 ** 400))
        malformed.extend((
            {"match": text_match(x=True)}, {"match": text_match(x=float("nan"))},
            {"match": text_match(y=float("inf"))}, {"match": text_match(x=-1)},
            {"match": text_match(x=100)}, {"match": text_match(y=200)},
            {"match": dict(valid, frameWidth=0)}, {"match": dict(valid, frameHeight=float("inf"))},
        ))
        for result in malformed:
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge, targets=("title",)).detect_text("title")
                self.assertEqual([1], bridge.forgotten)
        # A valid host reply may equal its chosen minimum or reach 100; the
        # author-facing minimum setting still remains bounded to 80..95.
        for minimum, similarity in ((80, 80), (90, 90.5), (95, 95), (95, 100)):
            with self.subTest(minimum=minimum, similarity=similarity):
                result = text_match(minimum=minimum, similarity=similarity)
                bridge = Bridge(lambda *_, result=result: envelope({"match": result}))
                self.assertEqual(result, Capabilities(runtime, bridge, targets=("title",)).detect_text("title"))

    def test_missing_text_model_is_an_error_instead_of_absence_or_wait_retry(self):
        runtime = self.runtime()
        for operation in ("detect_text", "detect_screen"):
            with self.subTest(operation=operation):
                bridge = Bridge(lambda *_: envelope(status="error", message="Selected OCR model is unavailable"))
                capabilities = Capabilities(runtime, bridge, targets=("ready", "alert", "title"))
                detect = (lambda: capabilities.detect_text("title")) if operation == "detect_text" else (
                    lambda: capabilities.detect_screen({
                        "ready": {"kind": "image", "target": "ready"},
                        "alert": {"kind": "color", "target": "alert"},
                        "title": {"kind": "text", "target": "title"},
                    })
                )
                with self.assertRaisesRegex(CapabilityError, "OCR model is unavailable"):
                    runtime.wait_for(detect, timeout=1)
                self.assertEqual([operation], [request[1] for request in bridge.requests])
                self.assertEqual([1], bridge.forgotten)

    def test_mixed_screen_batch_submits_once_with_alias_defaults_and_overrides(self):
        runtime = self.runtime()
        outcomes = {"ready": match(), "alert": dict(match(x=44), threshold=8),
                    "title": text_match(x=55, minimum=95, similarity=96), "missing": None, "text_default": None}
        bridge = Bridge(lambda *_: envelope({"matches": outcomes}))
        checks = {
            "ready": {"kind": "image", "target": "ready"},
            "alert": {"kind": "color", "target": "alert", "threshold": 8,
                      "region": {"left": 5, "top": 10, "right": 90, "bottom": 150}},
            "title": {"kind": "text", "target": "title", "min_similarity": 95,
                      "region": {"left": 0, "top": 0, "right": 100, "bottom": 200}},
            "missing": {"kind": "color", "target": "alert", "region": None},
            "text_default": {"kind": "text", "target": "title", "region": None},
        }
        observed = Capabilities(runtime, bridge, targets=("ready", "alert", "title")).detect_screen(checks)
        self.assertEqual(outcomes, observed)
        self.assertEqual([(1, "detect_screen", {"checks": {
            "ready": checks["ready"], "alert": checks["alert"], "title": checks["title"],
            "missing": {"kind": "color", "target": "alert"},
            "text_default": {"kind": "text", "target": "title"},
        }})], bridge.requests)
        self.assertEqual([1], bridge.forgotten)
        self.assertEqual([], bridge.cancelled)

    def test_mixed_screen_batch_validates_every_specification_before_capture(self):
        runtime = self.runtime()
        def unexpected_request(*_):
            self.fail("Invalid screen specifications must not submit host work")

        bridge = Bridge(unexpected_request)
        capabilities = Capabilities(runtime, bridge, targets=("ready", "alert", "title"))
        invalid_batches = (
            None, [], "ready", {},
            {"": {"kind": "image", "target": "ready"}},
            {1: {"kind": "image", "target": "ready"}},
            {f"check_{index}": {"kind": ("image", "color", "text")[index % 3], "target": "ready"}
             for index in range(65)},
        )
        for checks in invalid_batches:
            with self.subTest(checks=checks), self.assertRaises(ValueError):
                capabilities.detect_screen(checks)
        invalid_specs = [
            None, [], "alert", {}, {"kind": "color"}, {"target": "alert"},
            {"kind": "color", "target": "foreign"}, {"kind": "color", "target": None},
            {"kind": "color", "target": "alert", "extra": True},
        ]
        invalid_specs.extend({"kind": kind, "target": "alert"} for kind in (None, [], {}, True, 1, "unknown", "Color", ""))
        invalid_specs.extend({"kind": "color", "target": "alert", "threshold": threshold}
                             for threshold in (None, 0, 21, True, False, 8.0, "8", float("nan"), float("inf")))
        invalid_specs.extend({"kind": "color", "target": "alert", "region": region} for region in self.invalid_regions())
        invalid_specs.extend({"kind": "text", "target": "title", "min_similarity": minimum}
                             for minimum in (None, 79, 96, 100, True, False, 90.0, "90", float("nan"), float("inf")))
        invalid_specs.extend({"kind": "text", "target": "title", "region": region} for region in self.invalid_regions())
        invalid_specs.extend((
            {"kind": "text", "target": "title", "threshold": 8},
            {"kind": "text", "target": "title", "min_similarity": 90, "threshold": 8},
            {"kind": "text", "target": "title", "extra": True},
            {"kind": "image", "target": "ready", "min_similarity": 90},
            {"kind": "color", "target": "alert", "min_similarity": 90},
        ))
        for invalid in invalid_specs:
            with self.subTest(spec=invalid), self.assertRaises(ValueError):
                capabilities.detect_screen({
                    "image": {"kind": "image", "target": "ready"},
                    "color": {"kind": "color", "target": "alert"},
                    "text": {"kind": "text", "target": "title"},
                    "invalid": invalid,
                })
        self.assertEqual([], bridge.requests)

    def test_mixed_screen_request_is_deeply_detached_before_the_first_checkpoint(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"matches": {"ready": None, "alert": None, "title": None}}))
        region = {"left": 0, "top": 0, "right": 80, "bottom": 150}
        checks = {
            "ready": {"kind": "image", "target": "ready", "region": region},
            "alert": {"kind": "color", "target": "alert", "threshold": 1, "region": region},
            "title": {"kind": "text", "target": "title", "min_similarity": 80, "region": region},
        }
        expected = json.loads(json.dumps(checks))
        checkpoint = runtime.checkpoint

        def mutate_original():
            if checks:
                region.clear()
                checks["alert"]["threshold"] = 21
                checks["title"]["min_similarity"] = 100
                checks.clear()
            checkpoint()

        with patch.object(runtime, "checkpoint", side_effect=mutate_original):
            observed = Capabilities(runtime, bridge, targets=("ready", "alert", "title")).detect_screen(checks)
        self.assertEqual({"ready": None, "alert": None, "title": None}, observed)
        self.assertEqual([(1, "detect_screen", {"checks": expected})], bridge.requests)

    def test_mixed_screen_replies_require_exact_aliases_valid_matches_and_one_frame(self):
        runtime = self.runtime()
        checks = {"ready": {"kind": "image", "target": "ready"}, "alert": {"kind": "color", "target": "alert"},
                  "title": {"kind": "text", "target": "title"}}
        valid = {"ready": match(), "alert": dict(match(), threshold=5), "title": text_match()}
        malformed = (
            None, [], {}, {"matches": None}, {"matches": []},
            {"matches": {"ready": None}}, {"matches": {"ready": None, "other": None}},
            {"matches": {"ready": None, "alert": None, "title": None, "extra": None}},
            {"matches": {"ready": None, "alert": None, "title": None}, "extra": True},
            {"matches": {"ready": match(), "alert": "match", "title": None}},
            {"matches": {"ready": match(), "alert": match(x=float("nan")), "title": None}},
            {"matches": {"ready": match(), "alert": dict(match(), frameWidth=float("inf")), "title": None}},
            {"matches": {"ready": match(), "alert": dict(match(), threshold=False), "title": None}},
            {"matches": {"ready": match(), "alert": dict(match(), frameWidth=101), "title": None}},
            {"matches": {"ready": match(), "alert": dict(match(), frameHeight=201), "title": None}},
            {"matches": {**valid, "extra": None}},
            {"matches": valid, "extra": True},
            {"matches": {**valid, "title": match()}},
            {"matches": {**valid, "title": dict(text_match(), minSimilarity=96)}},
            {"matches": {**valid, "title": dict(text_match(), similarity=float("nan"))}},
            {"matches": {**valid, "title": dict(text_match(), similarity=89)}},
            {"matches": {**valid, "title": dict(text_match(), frameWidth=101)}},
            {"matches": {**valid, "title": dict(text_match(), frameHeight=201)}},
        )
        for result in malformed:
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge, targets=("ready", "alert", "title")).detect_screen(checks)
                self.assertEqual([1], bridge.forgotten)

    def test_mixed_screen_batches_keep_only_each_current_capture(self):
        runtime = self.runtime()
        checks = {"ready": {"kind": "image", "target": "ready"}, "alert": {"kind": "color", "target": "alert"},
                  "title": {"kind": "text", "target": "title"}}
        captures = [{"ready": match(), "alert": None, "title": text_match(x=55)},
                    {"ready": None, "alert": dict(match(x=44), threshold=1), "title": None},
                    {"ready": None, "alert": None, "title": text_match(x=55)}]
        bridge = Bridge(lambda *_: envelope({"matches": captures.pop(0)}))
        capabilities = Capabilities(runtime, bridge, targets=("ready", "alert", "title"))
        earlier = capabilities.detect_screen(checks)
        later = capabilities.detect_screen(checks)
        latest = capabilities.detect_screen(checks)
        earlier["ready"]["x"] = 99
        earlier["title"]["x"] = 99
        self.assertEqual({"ready": None, "alert": dict(match(x=44), threshold=1), "title": None}, later)
        self.assertEqual({"ready": None, "alert": None, "title": text_match(x=55)}, latest)
        self.assertIsNone(earlier["alert"])
        self.assertEqual(["detect_screen"] * 3, [item[1] for item in bridge.requests])

    def test_maximum_mixed_batch_can_report_all_sixty_four_aliases_absent(self):
        runtime = self.runtime()
        checks = {f"check_{index}": {"kind": ("image", "color", "text")[index % 3], "target": "owned"} for index in range(64)}
        expected = dict.fromkeys(checks)
        bridge = Bridge(lambda *_: envelope({"matches": expected}))
        self.assertEqual(expected, Capabilities(runtime, bridge, targets=("owned",)).detect_screen(checks))
        self.assertEqual([(1, "detect_screen", {"checks": checks})], bridge.requests)

    def test_host_failure_is_an_error_rather_than_absence(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope(status="error", message="Screen capture was revoked"))
        capabilities = Capabilities(runtime, bridge)
        with self.assertRaisesRegex(CapabilityError, "capture was revoked"):
            runtime.wait_for(lambda: capabilities.detect_image("ready"), timeout=1)
        self.assertEqual(1, len(bridge.requests), "A failed capture must not be polled as an absent target")
        self.assertEqual([1], bridge.forgotten)

    def test_authored_error_handler_can_continue_and_clear_unhandled_error_ends_run(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope(status="error", message="target asset missing"))
        capabilities = Capabilities(runtime, bridge)
        handled = []

        def author():
            try:
                capabilities.detect_image("ready")
            except CapabilityError as error:
                handled.append(str(error))
            handled.append("next step")

        runtime.start_routine("handler", author)
        self.finish(runtime)
        self.assertEqual(["target asset missing", "next step"], handled)

        failing_runtime = self.runtime()
        failing = Capabilities(failing_runtime, Bridge(lambda *_: envelope(status="error", message="capture unavailable")))
        failing_runtime.start_routine("unhandled", lambda: failing.detect_image("ready"))
        self.assertIn("CapabilityError: capture unavailable", self.finish(failing_runtime, "error")["error"])

    def test_unexpected_host_cancellation_does_not_become_an_absent_target(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope(status="cancelled", message="host no longer owns capture"))
        with self.assertRaisesRegex(CapabilityError, "host no longer owns capture"):
            Capabilities(runtime, bridge).detect_image("ready")
        self.assertEqual([1], bridge.forgotten)

    def test_invalid_envelopes_and_result_json_raise_capability_errors(self):
        runtime = self.runtime()
        invalid = (
            "not JSON", "null", "[]", "{}",
            json.dumps({"status": "ok", "message": 1}),
            json.dumps({"status": "unknown", "message": "{}"}),
            json.dumps({"status": "ok", "message": "not JSON"}),
        )
        for reply in invalid:
            with self.subTest(reply=reply):
                bridge = Bridge(lambda *_, reply=reply: reply)
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge).detect_image("ready")
                self.assertEqual([1], bridge.forgotten)

    def test_invalid_match_shapes_and_coordinates_are_errors(self):
        runtime = self.runtime()
        invalid = (
            {}, [], None, {"match": "ready"}, {"match": {}},
            {"match": match(x=True)}, {"match": match(x="12")},
            {"match": match(x=float("nan"))}, {"match": match(y=float("inf"))},
            {"match": match(x=-1)}, {"match": match(x=100)}, {"match": match(y=200)},
            {"match": {**match(), "frameWidth": 0}},
            {"match": {**match(), "frameHeight": -1}},
        )
        for result in invalid:
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge).detect_image("ready")
                self.assertEqual([1], bridge.forgotten)

    def test_tap_success_requires_explicit_completed_true(self):
        runtime = self.runtime()
        for result in (None, [], {}, {"completed": False}, {"completed": 1}, {"completed": "true"}):
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge).tap(12, 34)
                self.assertEqual([1], bridge.forgotten)
        valid_bridge = Bridge(lambda *_: envelope({"completed": True}))
        self.assertIs(True, Capabilities(runtime, valid_bridge).tap(12, 34))
        self.assertEqual({"x": 12.0, "y": 34.0}, valid_bridge.requests[0][2])

    def test_swipe_success_requires_explicit_completed_true(self):
        runtime = self.runtime()
        for result in (None, [], {}, {"completed": False}, {"completed": 1}, {"completed": "true"}):
            with self.subTest(result=result):
                bridge = Bridge(lambda *_, result=result: envelope(result))
                with self.assertRaises(CapabilityError):
                    Capabilities(runtime, bridge).swipe(12, 34, 56, 78)
                self.assertEqual([1], bridge.forgotten)
        valid_bridge = Bridge(lambda *_: envelope({"completed": True}))
        self.assertIs(True, Capabilities(runtime, valid_bridge).swipe(12.0, 34.0, 56, 78))
        self.assertEqual((1, "swipe", {
            "startX": 12.0, "startY": 34.0, "endX": 56.0, "endY": 78.0,
        }), valid_bridge.requests[0])

    def test_omitted_or_none_gesture_duration_preserves_host_defaults(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capabilities = Capabilities(runtime, bridge)
        self.assertIs(True, capabilities.tap(12, 34))
        self.assertIs(True, capabilities.tap(12.0, 34.0, duration=None))
        self.assertIs(True, capabilities.swipe(12, 34, 56, 78))
        self.assertIs(True, capabilities.swipe(12, 34, 56, 78, duration=None))
        self.assertEqual([
            (1, "tap", {"x": 12.0, "y": 34.0}),
            (2, "tap", {"x": 12.0, "y": 34.0}),
            (3, "swipe", {"startX": 12.0, "startY": 34.0, "endX": 56.0, "endY": 78.0}),
            (4, "swipe", {"startX": 12.0, "startY": 34.0, "endX": 56.0, "endY": 78.0}),
        ], bridge.requests)

    def test_explicit_gesture_seconds_convert_once_to_nearest_millisecond_with_half_up_ties(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capabilities = Capabilities(runtime, bridge)
        durations = ((0.001, 1), (0.0014, 1), (0.0015, 2), (0.080, 80), (0.300, 300), (1, 1000), (60, 60000))
        for seconds, milliseconds in durations:
            with self.subTest(seconds=seconds):
                self.assertIs(True, capabilities.tap(0, 2_147_483_647, duration=seconds))
                self.assertEqual({"x": 0.0, "y": 2_147_483_647.0, "durationMs": milliseconds}, bridge.requests[-1][2])
                self.assertIs(True, capabilities.swipe(0, 1, 2, 3, seconds))
                self.assertEqual({
                    "startX": 0.0, "startY": 1.0, "endX": 2.0, "endY": 3.0,
                    "durationMs": milliseconds,
                }, bridge.requests[-1][2])

    def test_invalid_gesture_durations_do_not_submit_any_android_work(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        for duration in (0, -1, 0.0009, 60.001, 10 ** 400, True, False, "0.3", [], {}, float("nan"), float("inf"), float("-inf")):
            with self.subTest(duration=duration):
                with self.assertRaises(ValueError):
                    capabilities.tap(12, 34, duration=duration)
                with self.assertRaises(ValueError):
                    capabilities.swipe(12, 34, 56, 78, duration=duration)
        self.assertEqual([], bridge.requests)

    def test_gesture_parameters_are_detached_and_converted_once_before_request_checkpoint(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capabilities = Capabilities(runtime, bridge)
        values = {"start_x": 12.0, "start_y": 34.0, "end_x": 56.0, "end_y": 78.0, "duration": 0.0015}
        conversions = {key: 0 for key in values}

        class MutableNumber(float):
            def __new__(cls, key):
                instance = super().__new__(cls, 0)
                instance.key = key
                return instance

            def __float__(self):
                conversions[self.key] += 1
                return values[self.key]

        original_checkpoint = runtime.checkpoint

        def mutate_original():
            for key in values:
                values[key] = float("nan")
            original_checkpoint()

        with patch.object(runtime, "checkpoint", side_effect=mutate_original):
            self.assertIs(True, capabilities.swipe(
                MutableNumber("start_x"), MutableNumber("start_y"),
                MutableNumber("end_x"), MutableNumber("end_y"), MutableNumber("duration"),
            ))
        self.assertEqual({key: 1 for key in conversions}, conversions)
        self.assertEqual([(1, "swipe", {
            "startX": 12.0, "startY": 34.0, "endX": 56.0, "endY": 78.0, "durationMs": 2,
        })], bridge.requests)

    def test_invalid_tap_coordinates_and_target_never_reach_the_host(self):
        runtime = self.runtime()
        bridge = Bridge(lambda *_: envelope({"completed": True}))
        capabilities = Capabilities(runtime, bridge)
        for x, y in ((-1, 2), (1, -2), (True, 2), (1, False), ("1", 2), (float("nan"), 2), (1, float("inf")), (1.5, 2), (1, 2.5), (2_147_483_648, 2), (1, 10 ** 400)):
            with self.subTest(x=x, y=y), self.assertRaises(ValueError):
                capabilities.tap(x, y)
        with self.assertRaises(ValueError):
            capabilities.detect_image("unknown")
        self.assertEqual([], bridge.requests)

    def test_whole_swipe_coordinates_and_distinct_endpoints_are_validated_before_submission(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        for index in range(4):
            for invalid in (-1, True, False, "1", None, 1.5, 2_147_483_648, 10 ** 400, float("nan"), float("inf"), float("-inf")):
                coordinates = [12, 34, 56, 78]
                coordinates[index] = invalid
                with self.subTest(index=index, invalid=invalid), self.assertRaises(ValueError):
                    capabilities.swipe(*coordinates)
        for start_x, start_y, end_x, end_y in ((12, 34, 12, 34), (0, 0, 0.0, 0.0)):
            with self.subTest(start_x=start_x, start_y=start_y), self.assertRaisesRegex(ValueError, "different start and end"):
                capabilities.swipe(start_x, start_y, end_x, end_y)
        self.assertEqual([], bridge.requests)

    def test_stop_before_submission_does_not_create_host_work(self):
        runtime = self.runtime()
        bridge = Bridge()
        runtime.stop_macro()
        with self.assertRaises(MacroStopped):
            Capabilities(runtime, bridge).detect_image("ready")
        with self.assertRaises(MacroStopped):
            Capabilities(runtime, bridge).detect_images({"ready": {"target": "ready"}})
        with self.assertRaises(MacroStopped):
            Capabilities(runtime, bridge).detect_color("ready")
        with self.assertRaises(MacroStopped):
            Capabilities(runtime, bridge).detect_text("ready")
        with self.assertRaises(MacroStopped):
            Capabilities(runtime, bridge).detect_screen({"ready": {"kind": "color", "target": "ready"}})
        with self.assertRaises(MacroStopped):
            Capabilities(runtime, bridge).detect_screen({
                "ready": {"kind": "image", "target": "ready"},
                "done": {"kind": "color", "target": "done"},
                "title": {"kind": "text", "target": "ready"},
            })
        self.assertEqual([], bridge.requests)

    def test_cancelled_text_and_mixed_screen_entry_checks_drain_before_recovery_or_false_admission(self):
        checks = {
            "ready": {"kind": "image", "target": "ready"},
            "alert": {"kind": "color", "target": "alert"},
            "title": {"kind": "text", "target": "title"},
        }
        for operation in ("detect_text", "detect_screen"):
            with self.subTest(operation=operation):
                runtime = self.runtime()
                bridge = Bridge()
                capabilities = Capabilities(runtime, bridge, targets=("ready", "alert", "title"))
                recovery_entered = threading.Event()
                original_exited = threading.Event()
                outcomes = []
                detect = (lambda: capabilities.detect_text("title")) if operation == "detect_text" else (
                    lambda: capabilities.detect_screen(checks)
                )

                def original():
                    try:
                        with runtime.execution_group("original", entry_check=detect):
                            outcomes.append("stale admission")
                    except GroupCancelled:
                        outcomes.append("cancelled")
                    finally:
                        original_exited.set()

                def recovery():
                    with runtime.execution_group("recovery", policy="cancel") as group:
                        self.assertTrue(group.allowed)
                        self.assertEqual([1], bridge.forgotten)
                        recovery_entered.set()

                runtime.start_routine("original", original)
                self.assertTrue(bridge.submitted.wait(2))
                runtime.start_routine("recovery", recovery)
                try:
                    self.assertTrue(bridge.cancel_received.wait(2))
                    self.assertFalse(recovery_entered.is_set())
                    self.assertFalse(original_exited.is_set(), "Cancelled screen check bypassed the frame drain")
                    self.assertEqual([], bridge.forgotten)
                finally:
                    # A successful OCR or mixed-frame reply racing with
                    # cancellation must drain without admitting stale work.
                    result = {"match": text_match()} if operation == "detect_text" else {
                        "matches": {"ready": match(), "alert": dict(match(), threshold=8), "title": text_match()},
                    }
                    bridge.complete(1, envelope(result))
                self.finish(runtime)
                self.assertEqual(["cancelled"], outcomes)
                self.assertTrue(recovery_entered.is_set())
                payload = {"target": "title"} if operation == "detect_text" else {"checks": checks}
                self.assertEqual([(1, operation, payload)], bridge.requests)
                self.assertEqual([1], bridge.cancelled)
                self.assertEqual([1], bridge.forgotten)

    def test_cancelled_batch_entry_check_drains_host_before_recovery_gets_the_turn(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        recovery_entered = threading.Event()
        original_exited = threading.Event()
        outcomes = []
        images = {"ready": {"target": "ready"}, "done": {"target": "done"}}

        def original():
            try:
                with runtime.execution_group("original", entry_check=lambda: capabilities.detect_images(images)):
                    outcomes.append("stale admission")
            except GroupCancelled:
                outcomes.append("cancelled")
            finally:
                original_exited.set()

        def recovery():
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertEqual([1], bridge.forgotten)
                recovery_entered.set()

        runtime.start_routine("original", original)
        self.assertTrue(bridge.submitted.wait(2))
        runtime.start_routine("recovery", recovery)
        try:
            self.assertTrue(bridge.cancel_received.wait(2))
            self.assertFalse(recovery_entered.is_set())
            self.assertFalse(original_exited.is_set(), "Cancelled admission bypassed the batch drain")
            self.assertEqual([], bridge.forgotten)
        finally:
            bridge.complete(1, envelope(status="cancelled", message="Captured frame released"))
        self.finish(runtime)
        self.assertEqual(["cancelled"], outcomes)
        self.assertTrue(recovery_entered.is_set())
        self.assertEqual([(1, "detect_images", {"images": images})], bridge.requests)
        self.assertEqual([1], bridge.cancelled)

    def test_cancelled_gesture_drains_host_before_group_turn_and_action_lock_release(self):
        self.assert_cancelled_gesture_drains_host(grouped=True)

    def test_cancelled_standalone_gesture_drains_host_before_recovery_and_action_lock_release(self):
        self.assert_cancelled_gesture_drains_host(grouped=False)

    def assert_cancelled_gesture_drains_host(self, grouped):
        recovery_entered = threading.Event()
        original_group_exited = threading.Event()
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        outcomes = []

        def nested_python_function():
            return capabilities.tap(12, 34)

        def original():
            try:
                with runtime.execution_group("original") if grouped else nullcontext():
                    try:
                        if runtime.action("old tap", fn=nested_python_function):
                            outcomes.append("success")
                        else:
                            outcomes.append("false")
                    except Exception:
                        outcomes.append("ordinary exception")
            except GroupCancelled:
                outcomes.append("authored cancellation handler")
            finally:
                original_group_exited.set()

        def recovery():
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertEqual([1], bridge.forgotten, "Recovery started before host request cleanup")
                recovery_entered.set()
                runtime.action("recovery can use the action lock")

        runtime.start_routine("original", original)
        self.assertTrue(bridge.submitted.wait(2))
        runtime.start_routine("recovery", recovery)
        try:
            self.assertTrue(bridge.cancel_received.wait(2), "Python did not cancel host work")
            self.assertFalse(recovery_entered.is_set(), "Recovery ran while Android work was still pending")
            self.assertFalse(original_group_exited.is_set(), "Group released its execution turn before host drain")
            self.assertEqual([], bridge.forgotten)
        finally:
            bridge.complete(1, envelope(status="cancelled", message="Android callback drained"))
        self.finish(runtime)
        self.assertTrue(recovery_entered.is_set())
        self.assertEqual(["authored cancellation handler"], outcomes)

    def test_cancelled_submitted_swipe_drains_callback_before_recovery_or_success(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        recovery_entered = threading.Event()
        outcomes = []

        def original():
            try:
                with runtime.execution_group("long swipe"):
                    runtime.action("swipe", fn=lambda: capabilities.swipe(12, 34, 56, 78, duration=60))
                    outcomes.append("success")
            except GroupCancelled:
                outcomes.append("cancelled")

        def recovery():
            with runtime.execution_group("recovery", policy="cancel"):
                self.assertEqual([1], bridge.forgotten)
                recovery_entered.set()
                runtime.action("action lock is free after callback")

        original_handle = runtime.start_routine("original", original)
        self.assertTrue(bridge.submitted.wait(2))
        self.assertEqual([(1, "swipe", {
            "startX": 12.0, "startY": 34.0, "endX": 56.0, "endY": 78.0, "durationMs": 60000,
        })], bridge.requests)
        runtime.start_routine("recovery", recovery)
        try:
            self.assertTrue(bridge.cancel_received.wait(2))
            self.assertFalse(recovery_entered.is_set())
            self.assertFalse(original_handle.done.is_set())
            self.assertEqual([], bridge.forgotten)
        finally:
            # Even a concurrently delivered completed callback cannot turn an
            # already-cancelled authored swipe into successful control flow.
            bridge.complete(1, envelope({"completed": True}))
        self.finish(runtime)
        self.assertEqual(["cancelled"], outcomes)
        self.assertTrue(recovery_entered.is_set())
        self.assertEqual([1], bridge.cancelled)
        self.assertEqual([1], bridge.forgotten)

    def test_cancelled_owned_child_drains_host_before_its_owner_releases_the_turn(self):
        recovery_entered = threading.Event()
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        children = []

        def owner():
            with runtime.execution_group("owner") as group:
                self.assertTrue(group.allowed)
                children.append(runtime.parallel("owned request", lambda: runtime.action("tap", fn=lambda: capabilities.tap(12, 34))))
                runtime.sleep(5)

        def recovery():
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)
                self.assertEqual("cancelled", children[0].status)
                self.assertEqual([1], bridge.forgotten)
                recovery_entered.set()

        owner_handle = runtime.start_routine("owner", owner)
        self.assertTrue(bridge.submitted.wait(2))
        runtime.start_routine("recovery", recovery)
        try:
            self.assertTrue(bridge.cancel_received.wait(2))
            self.assertFalse(recovery_entered.is_set())
            self.assertFalse(owner_handle.done.is_set(), "Owner finished before its request child drained")
        finally:
            bridge.complete(1, envelope(status="cancelled", message="Android callback drained"))
        self.finish(runtime)
        self.assertEqual("cancelled", owner_handle.status)
        self.assertTrue(recovery_entered.is_set())

    def test_cancellation_wins_over_success_returned_by_the_same_poll(self):
        recovery_queued = threading.Event()

        def events(event):
            if event["type"] == "group_waiting" and event.get("group") == "recovery":
                recovery_queued.set()

        runtime = self.runtime(events)
        outcomes = []

        def recovery():
            with runtime.execution_group("recovery", policy="cancel") as group:
                self.assertTrue(group.allowed)

        class RacingBridge(Bridge):
            def __init__(self):
                super().__init__(lambda *_: envelope({"match": match()}))
                self.first_poll = True

            def poll(inner_self, request_id, wait_ms):
                result = super(RacingBridge, inner_self).poll(request_id, wait_ms)
                if inner_self.first_poll:
                    inner_self.first_poll = False
                    runtime.start_routine("recovery", recovery)
                    self.assertTrue(recovery_queued.wait(2), "Recovery did not cancel the observing group")
                return result

        bridge = RacingBridge()
        capabilities = Capabilities(runtime, bridge)

        def observer():
            try:
                with runtime.execution_group("observer") as group:
                    self.assertTrue(group.allowed)
                    if capabilities.detect_image("ready"):
                        outcomes.append("stale success")
                    else:
                        outcomes.append("false")
            except GroupCancelled:
                outcomes.append("cancelled")

        runtime.start_routine("observer", observer)
        self.finish(runtime)
        self.assertEqual(["cancelled"], outcomes)
        self.assertEqual([1], bridge.cancelled)
        self.assertEqual([1], bridge.forgotten)

    def test_whole_macro_stop_drains_pending_host_operation_and_preserves_stop_control_flow(self):
        runtime = self.runtime()
        bridge = Bridge()
        capabilities = Capabilities(runtime, bridge)
        outcomes = []

        def observer():
            try:
                capabilities.detect_image("ready")
                outcomes.append("success")
            except Exception:
                outcomes.append("ordinary error")
            finally:
                outcomes.append("request unwound")

        handle = runtime.start_routine("observer", observer)
        self.assertTrue(bridge.submitted.wait(2))
        runtime.stop_macro()
        try:
            self.assertTrue(bridge.cancel_received.wait(2))
            self.assertFalse(handle.done.is_set(), "Cooperative Stop skipped the pending host drain")
        finally:
            bridge.complete(1, envelope(status="cancelled", message="Host work drained"))
        self.finish(runtime, "stopped")
        self.assertEqual("stopped", handle.status)
        self.assertEqual(["request unwound"], outcomes)
        self.assertEqual([1], bridge.forgotten)

    def test_fixed_screen_proof_uses_fresh_match_and_confirms_changed_screen_before_pass(self):
        output = Output()
        state = {"ready_checks": 0, "done": False}

        def reply(operation, payload):
            if operation == "detect_image":
                if payload["target"] == "ready":
                    state["ready_checks"] += 1
                    return envelope({"match": match(x=10 if state["ready_checks"] == 1 else 20)})
                return envelope({"match": match(x=30) if state["done"] else None})
            self.assertEqual({"x": 20.0, "y": 34.0}, payload, "Tap used the first observation instead of the entry recheck")
            state["done"] = True
            return envelope({"completed": True})

        bridge = Bridge(reply)
        macrion_screen_proof.run_sample("screen_roundtrip", output, bridge)
        self.assertEqual(["detect_image", "detect_image", "tap", "detect_image"], [item[1] for item in bridge.requests])
        self.assertEqual(2, state["ready_checks"])
        self.assertEqual(1, sum(item.startswith("PROOF PASSED:") for item in output.messages))
        self.assertTrue(output.messages[-1].startswith("PROOF PASSED:"))

    def test_completed_gesture_without_changed_screen_cannot_report_proof_passed(self):
        output = Output()

        def reply(operation, payload):
            if operation == "tap":
                return envelope({"completed": True})
            return envelope({"match": match() if payload["target"] == "ready" else None})

        with patch.object(macrion_screen_proof, "Runtime", FastProofRuntime):
            with self.assertRaisesRegex(RuntimeError, "did not reveal the Done image"):
                macrion_screen_proof.run_sample("screen_roundtrip", output, Bridge(reply))
        self.assertFalse(any(item.startswith("PROOF PASSED:") for item in output.messages))

    def test_missing_ready_or_failed_capture_cannot_report_proof_passed_or_dispatch_tap(self):
        for reply, reason in (
            (lambda *_: envelope({"match": None}), "Ready image was not found"),
            (lambda *_: envelope(status="error", message="capture failed"), "capture failed"),
        ):
            with self.subTest(reason=reason):
                output = Output()
                bridge = Bridge(reply)
                with patch.object(macrion_screen_proof, "Runtime", FastProofRuntime):
                    with self.assertRaisesRegex(RuntimeError, reason):
                        macrion_screen_proof.run_sample("screen_roundtrip", output, bridge)
                self.assertTrue(all(item[1] == "detect_image" for item in bridge.requests))
                self.assertFalse(any(item.startswith("PROOF PASSED:") for item in output.messages))


if __name__ == "__main__":
    print(f"CPython {sys.version_info.major}.{sys.version_info.minor}", flush=True)
    unittest.main(verbosity=2)
