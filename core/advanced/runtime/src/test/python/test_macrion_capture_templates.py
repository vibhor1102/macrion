# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Run-local image names through the real Python API and a simulated host."""
from copy import deepcopy
import json
from pathlib import Path
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_authored_program import _Macro, run_source
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import GroupCancelled, Runtime
from macrion_screen import Bounds, Template
from test_macrion_authored_program import Output
from test_macrion_capabilities import Bridge, envelope


class CaptureTemplateTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(lambda: (self.runtime.stop_macro(), self.runtime.run(timeout=3)))
        self.current = [[row * 8 + column for column in range(8)] for row in range(6)]
        self.saved = {"ready": [[999]]}
        self.learned = {}
        self.frames = {}
        self.observed = []
        self.host_lock = threading.RLock()
        self.capture_generation = 0
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge, targets=self.saved)
        self.macro = _Macro(self.runtime, self.capabilities, {}, Output())
        self.screen = self.macro.screen

    def reply(self, operation, payload):
        with self.host_lock:
            if operation == "template_catalog":
                return envelope(self.catalog())
            if operation == "capture_frame":
                self.frames[payload["frame"]] = deepcopy(self.current)
                return envelope(dict(frame=payload["frame"], width=8, height=6))
            if operation == "release_frame":
                self.frames.pop(payload["frame"], None)
                return envelope(dict(released=True))
            if operation == "clear_template":
                cleared = self.learned.pop(payload["target"], None) is not None
                if cleared:
                    self.capture_generation += 1
                return envelope(dict(cleared=cleared, **self.catalog()))
            if operation == "capture_template":
                frame = self.frames[payload["frame"]] if "frame" in payload else self.current
                area = payload.get("region", dict(left=0, top=0, right=8, bottom=6))
                if area["right"] > 8 or area["bottom"] > 6:
                    return envelope(status="error", message="Region outside the screen")
                self.learned[payload["target"]] = [row[area["left"]:area["right"]]
                    for row in frame[area["top"]:area["bottom"]]]
                self.capture_generation += 1
                return envelope(dict(target=payload["target"], width=area["right"] - area["left"],
                    height=area["bottom"] - area["top"], frameWidth=8, frameHeight=6, **self.catalog()))
            if operation in ("find_images", "template_size", "detect_image") and payload["target"] not in (self.saved.keys() | self.learned.keys()):
                return envelope(status="error", message="Unknown owned or captured image")
            if operation == "find_image_set":
                return envelope(dict(width=8, height=6, matches=[self.hit(query) for query in payload["images"]]))
            if operation == "find_images":
                return envelope(dict(width=8, height=6, matches=[self.hit(payload)]))
            if operation == "template_size":
                pixels = self.pixels(payload["target"])
                return envelope(dict(width=len(pixels[0]), height=len(pixels), frameWidth=8, frameHeight=6))
            if operation in ("detect_image", "detect_images", "detect_screen"):
                def check(query):
                    hit = self.hit(query)
                    return dict(x=hit["right"] // 2, y=hit["bottom"] // 2, frameWidth=8, frameHeight=6, threshold=5)
                result = dict(match=check(payload)) if operation == "detect_image" else dict(matches={
                    name: check(query) for name, query in payload.get("images", payload.get("checks")).items()})
                return envelope(result)
            if operation == "tap":
                return envelope(dict(completed=True))
            self.fail(operation)

    def pixels(self, name):
        return self.learned[name] if name in self.learned else self.saved[name]

    def catalog(self):
        return dict(captureGeneration=self.capture_generation, capturedNames=list(self.learned))

    def hit(self, query):
        pixels = self.pixels(query["target"])
        mask = query.get("mask")
        if mask is not None:
            self.assertEqual((len(pixels[0]), len(pixels)),
                             (len(self.pixels(mask["target"])[0]), len(self.pixels(mask["target"]))))
        self.observed.append((query["target"], deepcopy(pixels)))
        return dict(left=0, top=0, right=len(pixels[0]), bottom=len(pixels), score=.95)

    def cancel_host_mutation(self, operation, *, commit=True, terminal_status="cancelled", after_recovery=None):
        """Cancel a real group while its dispatched mutation awaits a host reply."""
        applied, handled, recovered = threading.Event(), threading.Event(), threading.Event()
        held = []
        original_reply, original_submit = self.bridge.reply, self.bridge.submit
        self.bridge.reply = None

        def submit(op, payload):
            request = original_submit(op, payload)
            if op == operation and not applied.is_set():
                value = original_reply(op, json.loads(payload)) if commit else envelope(None)
                held.append((request, value))
                applied.set()
            else:
                self.bridge.complete(request, original_reply(op, json.loads(payload)))
            return request

        def mutate():
            try:
                with self.runtime.execution_group("Learn screen"):
                    if operation == "capture_template":
                        self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
                    else:
                        self.screen.clear_template("portrait")
                    self.fail("The cancelled mutation returned to its group body")
            except GroupCancelled:
                handled.set()

        def recover():
            with self.runtime.execution_group("Recover", policy="cancel"):
                if after_recovery is not None:
                    after_recovery()
                recovered.set()

        self.bridge.submit = submit
        self.runtime.start_routine("Learning", mutate)
        try:
            self.assertTrue(applied.wait(1))
            self.runtime.start_routine("Recovery", recover)
            self.assertTrue(self.bridge.cancel_received.wait(1))
            self.assertFalse(handled.is_set())
            self.assertFalse(recovered.is_set(), "Recovery overtook an undrained host operation")
        finally:
            for request, value in held:
                self.bridge.complete(request, value if terminal_status == "ok" else envelope(status="cancelled"))
        try:
            result = self.runtime.run(timeout=3)
            self.assertEqual("completed", result["status"], result)
            self.assertTrue(handled.is_set())
            self.assertTrue(recovered.is_set())
            self.assertEqual({}, self.bridge._pending)
        finally:
            self.bridge.submit, self.bridge.reply = original_submit, original_reply

    def test_cancelled_capture_with_a_committed_host_image_refreshes_before_searching(self):
        observed = []
        self.cancel_host_mutation("capture_template", after_recovery=lambda:
            observed.append(self.screen.find(Template("portrait"))))
        self.assertEqual(Bounds(0, 0, 2, 2), observed[0].bounds)
        self.assertEqual((2, 2), self.screen.template_size("portrait"))
        self.assertEqual(["capture_template", "template_catalog", "find_images", "template_size"],
                         [op for _, op, _ in self.bridge.requests])

    def test_cancelled_clear_with_a_success_reply_cannot_keep_authorizing_the_removed_image(self):
        self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.cancel_host_mutation("clear_template", terminal_status="ok")
        before = len(self.bridge.requests)
        with self.assertRaisesRegex(ValueError, "Unknown owned"):
            self.capabilities.detect_images({"learned": dict(target="portrait")})
        self.assertEqual(["template_catalog"], [op for _, op, _ in self.bridge.requests[before:]])
        self.assertEqual((1, 1), self.screen.template_size("ready"))

    def test_cancelled_capture_before_host_commit_does_not_publish_a_phantom_image(self):
        self.cancel_host_mutation("capture_template", commit=False)
        before = len(self.bridge.requests)
        with self.assertRaisesRegex(ValueError, "Unknown owned"):
            self.capabilities.detect_screen({"learned": dict(kind="image", target="portrait")})
        self.assertEqual(["template_catalog"], [op for _, op, _ in self.bridge.requests[before:]])
        self.assertEqual({}, self.learned)

    def test_failed_catalog_refresh_remains_retryable_instead_of_hiding_a_committed_capture(self):
        self.cancel_host_mutation("capture_template")
        original_reply = self.bridge.reply

        def invalid_catalog(op, args):
            if op == "template_catalog":
                return envelope(dict(captureGeneration=True, capturedNames=["portrait"]))
            return original_reply(op, args)

        self.bridge.reply = invalid_catalog
        with self.assertRaisesRegex(CapabilityError, "invalid captured-image catalog"):
            self.screen.find("portrait")
        self.bridge.reply = original_reply
        self.assertIsNotNone(self.macro.detect_image("portrait"))
        self.assertEqual(2, sum(op == "template_catalog" for _, op, _ in self.bridge.requests))

    def test_live_capture_returns_normal_template_and_names_and_variants_resolve_the_latest_image(self):
        earlier_settings = Template("portrait", similarity=.8)
        captured = self.screen.capture_template("portrait", region=Bounds(1, 1, 3, 3))
        self.assertIsInstance(captured, Template)
        self.assertEqual("portrait", captured.resource)
        old_match = self.screen.find(earlier_settings)
        self.assertEqual((2, 2), self.screen.template_size(captured))
        self.current = [[200] * 8 for _ in range(6)]
        self.screen.capture_template("portrait", region=Bounds(0, 0, 3, 2))
        current = self.screen.find(captured)
        self.assertEqual(Bounds(0, 0, 3, 2), current.bounds)
        self.assertEqual(Bounds(0, 0, 2, 2), old_match.bounds)
        self.assertEqual(current.bounds, self.screen.find(earlier_settings.with_options(similarity=.9)).bounds)
        self.assertEqual(current.bounds, self.screen.find("portrait").bounds)
        self.assertEqual([("portrait", [[9, 10], [17, 18]])], self.observed[:1])
        self.assertEqual([[200] * 3] * 2, self.observed[-1][1])
        self.assertFalse(any(op == "capture_frame" for _, op, _ in self.bridge.requests))

    def test_full_and_partial_captures_from_a_retained_frame_remain_usable_after_its_release(self):
        with self.screen.capture() as frame:
            self.current = [[200] * 8 for _ in range(6)]
            captured = frame.capture_template("whole")
            piece = frame.capture_template("piece", region=Bounds(1, 1, 3, 3))
        self.assertEqual({}, self.frames)
        self.assertEqual((8, 6), self.screen.template_size(captured))
        self.assertEqual((2, 2), self.screen.template_size(piece))
        self.assertEqual([[9, 10], [17, 18]], self.learned["piece"])
        self.assertEqual(0, self.learned["whole"][0][0])
        self.screen.find(piece)
        before = len(self.bridge.requests)
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.capture_template("closed")
        self.assertEqual(before, len(self.bridge.requests))
        self.assertEqual(1, sum(op == "capture_frame" for _, op, _ in self.bridge.requests))
        self.assertEqual(1, sum(op == "release_frame" for _, op, _ in self.bridge.requests))

    def test_runtime_names_join_single_combined_mask_and_search_click_paths(self):
        self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.screen.capture_template("selection", region=Bounds(0, 0, 2, 2))
        configured = self.screen.template("portrait", mask="selection")

        def play():
            self.assertEqual(2, len(self.screen.find_all([configured, "portrait"])))
            self.assertIsNotNone(self.macro.detect_image("portrait"))
            self.assertIsNotNone(self.macro.check_images({"learned": dict(target="portrait")}, lambda found: found["learned"]))
            self.assertIsNotNone(self.macro.check_screen({"learned": dict(kind="image", target="portrait")}, lambda found: found["learned"]))
            self.assertIsNotNone(self.screen.click(configured, repeat=2, delay_after=0))

        self.runtime.start_routine("Use learned image", play)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual([dict(x=1, y=1)] * 2, [payload for _, op, payload in self.bridge.requests if op == "tap"])

    def test_shadowing_a_saved_name_does_not_change_saved_pixels_or_a_new_run(self):
        original = self.screen.find("ready")
        self.screen.capture_template("ready", region=Bounds(1, 1, 3, 3))
        self.assertEqual((2, 2), self.screen.template_size("ready"))
        self.assertEqual(Bounds(0, 0, 1, 1), original.bounds)
        self.assertEqual([[999]], self.saved["ready"])
        next_runtime = Runtime()
        next_capabilities = Capabilities(next_runtime, Bridge(lambda *_: envelope(dict(width=8, height=6,
            matches=[dict(left=0, top=0, right=1, bottom=1, score=.95)]))), targets=self.saved)
        from macrion_screen import Screen
        self.assertEqual(original.bounds, Screen(next_capabilities).find("ready").bounds)
        with self.assertRaises(ValueError):
            Screen(next_capabilities).find("portrait")
        next_runtime.run()

    def test_clear_restores_saved_images_and_releases_runtime_only_names_without_changing_matches(self):
        self.assertFalse(self.screen.clear_template("ready"))
        self.assertFalse(self.screen.clear_template("missing"))
        configured = self.screen.capture_template("ready", region=Bounds(0, 0, 2, 2))
        old_match = self.screen.find(configured)
        before = len(self.bridge.requests)
        self.assertTrue(self.screen.clear_template(configured))
        self.assertEqual(["clear_template"], [op for _, op, _ in self.bridge.requests[before:]])
        self.assertEqual((1, 1), self.screen.template_size(configured))
        self.assertEqual(Bounds(0, 0, 2, 2), old_match.bounds)
        self.assertEqual([[999]], self.saved["ready"])
        learned = self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.assertTrue(self.screen.clear_template("portrait"))
        self.assertFalse(self.screen.clear_template("portrait"))
        with self.assertRaisesRegex(ValueError, "Unknown owned"):
            self.screen.find(learned)
        self.screen.capture_template("portrait", region=Bounds(0, 0, 3, 2))
        self.assertEqual((3, 2), self.screen.template_size(learned))

    def test_clear_validates_names_and_requires_an_explicit_boolean_host_reply(self):
        for name in (None, "", "  ", "x" * 161, "bad\0name", "bad\ud800name"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.screen.clear_template(name)
        self.assertEqual([], self.bridge.requests)
        for result in (None, {}, dict(cleared=1, **self.catalog()), dict(cleared="true", **self.catalog()),
                       dict(cleared=True, extra=1, **self.catalog()),
                       dict(cleared=True, captureGeneration=2, capturedNames=["portrait"])):
            self.bridge.reply = lambda *_: envelope(result)
            with self.subTest(result=result), self.assertRaises(CapabilityError):
                self.screen.clear_template("portrait")

    def test_clear_discards_name_history_while_saved_resources_stay_available(self):
        for index in range(80):
            captured = self.screen.capture_template(f"temporary_{index}", region=Bounds(0, 0, 2, 2))
            self.assertTrue(self.screen.clear_template(captured))
        self.assertEqual({}, self.learned)
        self.assertEqual(frozenset(self.saved), self.capabilities._targets)
        self.assertEqual(frozenset(), self.capabilities._captured_names)
        with self.assertRaises(ValueError):
            self.capabilities.require_owned_target("temporary_0")
        self.assertEqual((1, 1), self.screen.template_size("ready"))

    def test_conflicting_same_revision_catalogs_do_not_replace_successful_names(self):
        self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.bridge.reply = lambda *_: envelope(dict(cleared=False, captureGeneration=1, capturedNames=["other"]))
        with self.assertRaisesRegex(CapabilityError, "without a new revision"):
            self.screen.clear_template("absent")
        self.capabilities.require_owned_target("portrait")
        with self.assertRaises(ValueError):
            self.capabilities.require_owned_target("other")

    def test_delayed_clear_reply_cannot_forget_a_newer_capture_from_another_routine(self):
        self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        applied = threading.Event()
        held = []
        original_reply, original_submit = self.bridge.reply, self.bridge.submit
        self.bridge.reply = None

        def submit(operation, payload):
            request = original_submit(operation, payload)
            result = original_reply(operation, json.loads(payload))
            if operation == "clear_template":
                held.append((request, result))
                applied.set()
            else:
                self.bridge.complete(request, result)
            return request

        self.bridge.submit = submit
        outcomes = []
        self.runtime.start_routine("Clear older image", lambda: outcomes.append(self.screen.clear_template("portrait")))
        try:
            self.assertTrue(applied.wait(1))
            self.screen.capture_template("portrait", region=Bounds(0, 0, 3, 2))
        finally:
            for request, result in held:
                self.bridge.complete(request, result)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual([True], outcomes)
        self.assertEqual((3, 2), self.screen.template_size("portrait"))
        self.assertEqual({}, self.bridge._pending)

    def test_delayed_capture_reply_cannot_restore_pixels_cleared_by_another_routine(self):
        applied = threading.Event()
        held, returned = [], []
        original_reply, original_submit = self.bridge.reply, self.bridge.submit
        self.bridge.reply = None

        def submit(operation, payload):
            request = original_submit(operation, payload)
            result = original_reply(operation, json.loads(payload))
            if operation == "capture_template":
                held.append((request, result))
                applied.set()
            else:
                self.bridge.complete(request, result)
            return request

        self.bridge.submit = submit
        self.runtime.start_routine("Earlier capture", lambda: returned.append(self.screen.capture_template("portrait")))
        try:
            self.assertTrue(applied.wait(1))
            self.assertTrue(self.screen.clear_template("portrait"))
        finally:
            for request, result in held:
                self.bridge.complete(request, result)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual(1, len(returned))
        with self.assertRaisesRegex(ValueError, "Unknown owned"):
            self.screen.find(returned[0])
        self.assertEqual({}, self.bridge._pending)

    def test_bad_names_and_regions_are_rejected_before_any_host_request(self):
        for name in (None, 1, "", "  ", "x" * 161, "bad\0name", "bad\ud800name"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.screen.capture_template(name)
        with self.assertRaises(ValueError):
            self.screen.capture_template("portrait", region=dict(left=0, top=0, right=1, bottom=1))
        with self.assertRaises(ValueError):
            self.screen.capture_template("portrait", region=Bounds(0, 0, 4096, 4096))
        self.assertEqual([], self.bridge.requests)
        with self.screen.capture() as frame:
            before = len(self.bridge.requests)
            with self.assertRaises(ValueError):
                frame.capture_template("portrait", region=Bounds(0, 0, 9, 6))
            self.assertEqual(before, len(self.bridge.requests))

    def test_failed_host_capture_does_not_promote_a_new_name_and_preserves_prior_settings(self):
        original_reply = self.bridge.reply
        old = self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
        self.bridge.reply = lambda op, payload: envelope(status="error", message="Capture unavailable") if op == "capture_template" else original_reply(op, payload)
        for name in ("portrait", "unknown"):
            with self.assertRaisesRegex(CapabilityError, "Capture unavailable"):
                self.screen.capture_template(name)
        self.assertEqual((2, 2), self.screen.template_size(old))
        with self.assertRaisesRegex(ValueError, "Unknown owned"):
            self.screen.find("unknown")

    def test_malformed_host_metadata_cannot_publish_a_new_resource_name(self):
        valid = dict(target="portrait", width=2, height=2, frameWidth=8, frameHeight=6,
                     captureGeneration=1, capturedNames=["portrait"])
        for reply in (None, True, {}, dict(valid, target="foreign"), dict(valid, width=True), dict(valid, width=3),
                      dict(valid, frameWidth=1), dict(valid, height=0), dict(valid, extra=1),
                      dict(valid, captureGeneration=True), dict(valid, captureGeneration=0),
                      dict(valid, capturedNames=["portrait", "portrait"]), dict(valid, capturedNames=[]),
                      dict(valid, capturedNames=[str(index) for index in range(65)])):
            self.bridge.reply = lambda *_: envelope(reply)
            with self.subTest(reply=reply), self.assertRaises(CapabilityError):
                self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
            with self.assertRaises(ValueError):
                self.capabilities.require_owned_target("portrait")

    def test_capture_metadata_must_preserve_the_retained_frames_actual_dimensions(self):
        original_reply = self.bridge.reply
        with self.screen.capture() as frame:
            self.bridge.reply = lambda op, payload: envelope(dict(target="portrait", width=2, height=2,
                frameWidth=9, frameHeight=6, captureGeneration=1, capturedNames=["portrait"])) if op == "capture_template" else original_reply(op, payload)
            with self.assertRaisesRegex(CapabilityError, "inconsistent"):
                frame.capture_template("portrait", region=Bounds(0, 0, 2, 2))
            with self.assertRaises(ValueError):
                self.capabilities.require_owned_target("portrait")
        self.assertEqual({}, self.frames)

    def test_parallel_routines_share_successful_names_and_old_template_objects_follow_replacement(self):
        first_captured, replaced = threading.Event(), threading.Event()
        old_settings = Template("portrait")

        def first():
            self.screen.capture_template("portrait", region=Bounds(0, 0, 2, 2))
            first_captured.set()
            self.assertTrue(replaced.wait(1))
            self.assertEqual((3, 2), self.screen.template_size(old_settings))
            self.screen.find("other")

        def second():
            self.assertTrue(first_captured.wait(1))
            self.screen.capture_template("other", region=Bounds(1, 1, 2, 2))
            self.screen.capture_template("portrait", region=Bounds(0, 0, 3, 2))
            replaced.set()

        self.runtime.start_routine("Original", first)
        self.runtime.start_routine("Replacement", second)
        result = self.runtime.run(timeout=3)
        self.assertEqual("completed", result["status"], result)
        self.assertEqual({"portrait", "other"}, set(self.learned))

    def test_authored_code_receives_normal_templates_through_the_builtin_macro(self):
        output = Output()
        source = '''from macrion import Bounds, Template
learned = macro.screen.capture_template("portrait", region=Bounds(1, 1, 3, 3))
assert isinstance(learned, Template)
def play():
    with macro.screen.capture() as frame:
        frame.capture_template("portrait", region=Bounds(0, 0, 3, 2))
    assert macro.screen.template_size(learned) == (3, 2)
    assert macro.screen.find(learned) is not None
    assert macro.screen.clear_template(learned) is True
    assert macro.screen.clear_template("portrait") is False
    assert macro.screen.template_size("ready") == (1, 1)
macro.start_routine("Use learned template", play)
'''
        result = run_source(source, json.dumps(dict(id="learned", name="Learned", revision=1, targets=["ready"], settings={})), output, self.bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual({}, self.learned)
        self.assertEqual({}, self.frames)
        self.assertEqual({}, self.bridge._pending)
