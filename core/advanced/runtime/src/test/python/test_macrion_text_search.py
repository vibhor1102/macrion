# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Authored text search contracts through the real runtime and capability adapter."""
from dataclasses import FrozenInstanceError
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import MacroStopped, Runtime
from macrion_screen import Bounds, Frame, Screen
from macrion_text_search import TextTemplate
from test_macrion_capabilities import Bridge, envelope


def block(text, left=10, top=20, right=30, bottom=30, confidence=.9, words=None):
    result = dict(text=text, left=left, top=top, right=right, bottom=bottom, confidence=confidence)
    if words is not None:
        result["words"] = words
    return result


def aligned_line(*texts, left=2, top=20):
    words = [block(text, left=left + index * 12, right=left + index * 12 + 10, top=top, bottom=top + 10)
             for index, text in enumerate(texts)]
    return block(" ".join(texts), left=left, right=words[-1]["right"], top=top, bottom=top + 10, words=words)


class TextSearchTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(lambda: (self.runtime.stop_macro(), self.runtime.run(timeout=3)))
        self.blocks = [block("Continue")]
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.screen = Screen(self.capabilities)

    def reply(self, operation, payload):
        if operation == "read_text":
            return envelope(dict(width=100, height=100, blocks=self.blocks, numberFormat="auto",
                                 alphabet=payload.get("alphabet", "LATIN").lower()))
        if operation == "release_frame":
            return envelope(dict(released=True))
        if operation == "tap":
            return envelope(dict(completed=True))
        self.fail(operation)

    def test_defaults_match_whole_words_case_insensitively_and_confidence_is_not_similarity(self):
        self.blocks = [block("CONTINUE", confidence=.1)]
        found = self.screen.find_text("Continue")
        self.assertEqual(1, found.score)
        self.assertFalse(hasattr(found, "text"))  # Raw read_text supplies recognized text separately.
        self.assertIsNone(self.screen.find_text("Continue", case_sensitive=True, similarity=1))
        self.blocks = [block("prefixContinueSuffix")]
        self.assertIsNone(self.screen.find_text("Continue"))
        self.blocks = [block("Straße")]
        self.assertEqual(1, self.screen.find_text("STRASSE").score)

    def test_single_search_chooses_best_but_multiple_results_keep_ocr_order_and_ties(self):
        self.blocks = [block("cats", left=60, right=80), block("cat", left=10, right=30)]
        found = self.screen.find_multi_text("cat")
        self.assertEqual([.75, 1], [hit.score for hit in found])
        self.assertEqual([60, 10], [hit.bounds.left for hit in found])
        self.assertEqual(2, len(self.screen.find_multi_text("cat", similarity=.75)))
        self.assertEqual(1, len(self.screen.find_multi_text("cat", similarity=.751)))
        self.assertEqual(10, self.screen.find_text("cat").bounds.left)
        self.blocks[0]["text"] = "CAT"
        self.assertEqual(60, self.screen.find_text("cat").bounds.left)
        self.assertEqual(2, len(self.screen.find_multi_text("cat", similarity=.75)))

    def test_model_word_bounds_survive_frame_release_and_clicks_share_the_action_path(self):
        words = [block("Start", right=20), block("battle", left=25, right=55)]
        self.blocks = [block("Start battle", right=55, words=words)]
        with Frame(self.capabilities, "a" * 32, 100, 100) as frame:
            match = frame.find_text("battle", similarity=1)
            self.assertEqual(Bounds(25, 20, 55, 30), match.bounds)
            self.assertEqual("a" * 32, self.bridge.requests[-1][2]["frame"])
            with self.assertRaises(TypeError):
                frame.find_text("battle", timeout=1)
        self.runtime.start_routine("Click the observed word", lambda: match.click(delay_after=0))
        self.assertEqual("completed", self.runtime.run(timeout=3)["status"])
        self.assertEqual((40, 25), (self.bridge.requests[-1][2]["x"], self.bridge.requests[-1][2]["y"]))
        self.assertEqual(["read_text", "release_frame", "tap"], [op for _, op, _ in self.bridge.requests])
        count = len(self.bridge.requests)
        with self.assertRaisesRegex(RuntimeError, "closed"):
            frame.find_multi_text("battle")
        self.assertEqual(count, len(self.bridge.requests))

    def test_unaligned_multiword_blocks_do_not_invent_word_positions(self):
        self.blocks = [block("Start battle", right=60)]
        self.assertIsNone(self.screen.find_text("battle", similarity=1))
        self.assertEqual(Bounds(10, 20, 60, 30), self.screen.find_text("Start battle", segment="line").bounds)

    def test_template_variants_are_independent_and_own_matching_defaults(self):
        self.blocks = [block("Start Battle", right=60)]
        template = self.screen.text_template("Start Battle", similarity=1, segment="line", case_sensitive=True)
        with self.assertRaises(FrozenInstanceError):
            template.segment = "word"
        self.assertEqual(1, self.screen.find_text(template, similarity=0, segment="word", case_sensitive=False).score)
        self.blocks[0]["text"] = "START BATTLE"
        self.assertIsNone(self.screen.find_text(template, case_sensitive=False))
        variant = template.with_options(case_sensitive=False)
        self.assertEqual(1, self.screen.find_text(variant).score)
        self.assertTrue(template.case_sensitive)
        self.assertEqual("line", variant.segment)

    def test_character_filters_are_literal_case_sensitive_and_blacklist_wins(self):
        self.blocks = [block("cA1t!")]
        self.assertEqual(1, self.screen.find_text("cat", similarity=1, blacklist="1!").score)
        self.assertEqual(1, self.screen.find_text("cat", similarity=1, whitelist="cAt1", blacklist="1").score)
        self.assertIsNone(self.screen.find_text("cat", similarity=1, whitelist="cat"))
        self.assertIsNone(self.screen.find_text("cat", whitelist=""))
        self.assertEqual("cA1t!", self.screen.read_string())

    def test_ocr_scale_is_a_shared_search_control_instead_of_a_template_transform(self):
        template = self.screen.text_template("Continue", similarity=1)
        matches = self.screen.find_all_text([template, "CONTINUE"], scale=2.5)
        self.assertEqual([Bounds(10, 20, 30, 30)] * 2, [match.bounds for match in matches])
        self.assertEqual(1, len(self.bridge.requests))
        self.assertEqual(2.5, self.bridge.requests[-1][2]["scale"])
        with Frame(self.capabilities, "d" * 32, 100, 100) as frame:
            self.assertEqual(matches[0].bounds, frame.find_text(template, scale=.5).bounds)
            self.assertEqual("d" * 32, self.bridge.requests[-1][2]["frame"])
            self.assertEqual(.5, self.bridge.requests[-1][2]["scale"])
        with self.assertRaises(TypeError):
            template.with_options(scale=2)
        count = len(self.bridge.requests)
        for scale in (True, None, "2", 0, -1, float("inf"), float("nan"), 10 ** 400):
            with self.subTest(scale=scale), self.assertRaises(ValueError):
                self.screen.find_text(template, scale=scale)
        self.assertEqual(count, len(self.bridge.requests))

    def test_line_and_paragraph_candidates_respect_rows_and_column_gaps(self):
        self.blocks = [block("Start", right=30), block("battle", left=35, right=65),
                       block("Now", top=35, bottom=45), block("Cancel", left=80, right=100)]
        line = self.screen.find_text("Start battle", similarity=1, segment="line")
        self.assertEqual(Bounds(10, 20, 65, 30), line.bounds)
        self.assertIsNone(self.screen.find_text("Start battle Cancel", similarity=1, segment="line"))
        paragraph = self.screen.find_text("Start battle\nNow", similarity=1, segment="paragraph")
        self.assertEqual(Bounds(10, 20, 65, 45), paragraph.bounds)
        self.assertIsNone(self.screen.find_text("Start battle Now", similarity=1, segment="line"))

    def test_auto_finds_word_aligned_phrases_without_requiring_the_whole_line(self):
        self.blocks = [aligned_line("Please", "Start", "battle", "now")]
        match = self.screen.find_text("Start battle", segment="auto", similarity=1)
        self.assertEqual(Bounds(14, 20, 36, 30), match.bounds)
        self.assertEqual(1, match.score)
        self.assertEqual(match.bounds, self.screen.find_text("START BATTLE", segment="auto", similarity=1).bounds)
        self.assertIsNone(self.screen.find_text("START BATTLE", segment="auto", case_sensitive=True, similarity=1))
        self.assertEqual(Bounds(26, 20, 36, 30), self.screen.find_text("battle", segment="auto", similarity=1).bounds)
        self.assertIsNone(self.screen.find_text("Start battle", segment="line", similarity=1))
        self.assertIsNone(self.screen.find_text("Start  battle", segment="auto", similarity=1))
        self.assertIsNone(self.screen.find_text("Start\nbattle", segment="auto", similarity=1))
        self.blocks = [aligned_line("Start", "battle!")]
        self.assertEqual(1, self.screen.find_text("Start battle!", segment="auto", similarity=1).score)
        self.assertIsNone(self.screen.find_text("Start battle", segment="auto", similarity=1))
        self.blocks = [block("battle")]
        self.assertEqual(.5, self.screen.find_text("Start battle", segment="auto", similarity=.5).score)

    def test_auto_plural_results_prefer_stronger_phrases_without_reusing_words_within_a_line(self):
        self.blocks = [aligned_line("Start", "battlx", "Start", "battle"), aligned_line("Start", "battle", top=50)]
        found = self.screen.find_multi_text("Start battle", segment="auto")
        self.assertEqual([Bounds(26, 20, 48, 30), Bounds(2, 20, 24, 30), Bounds(2, 50, 24, 60)],
                         [match.bounds for match in found])
        self.assertEqual([1, 11 / 12, 1], [match.score for match in found])
        self.assertEqual(found[0].bounds, self.screen.find_text("Start battle", segment="auto").bounds)
        self.blocks = [aligned_line("aa", "aa", "aa")]
        self.assertEqual(1, len(self.screen.find_multi_text("aa aa", segment="auto", similarity=1)))

    def test_phrase_and_pattern_searches_stay_on_one_line_and_require_observed_bounds(self):
        words = [block("Start"), block("battle", top=40, bottom=50)]
        self.blocks = [block("Start\nbattle", bottom=50, words=words)]
        for text, segment in (("Start battle", "auto"), (r"(?s)Start.*battle", "regex")):
            with self.subTest(segment=segment):
                self.assertIsNone(self.screen.find_text(text, segment=segment, similarity=1))
        self.blocks = [block("Please Start battle now", right=95)]
        self.assertIsNone(self.screen.find_text("Start battle", segment="auto", similarity=1))
        self.assertIsNone(self.screen.find_text("Start battle", segment="regex"))
        self.assertEqual(Bounds(10, 20, 95, 30),
                         self.screen.find_text("Please Start battle now", segment="auto", similarity=1).bounds)
        self.assertEqual(Bounds(10, 20, 95, 30),
                         self.screen.find_text("Please Start battle now", segment="regex").bounds)

    def test_regex_uses_python_patterns_with_exact_success_scores_and_observed_word_boxes(self):
        self.blocks = [aligned_line("Collect", "120", "gold", "30")]
        found = self.screen.find_multi_text(r"\d+", segment="regex", similarity=1)
        self.assertEqual([Bounds(14, 20, 24, 30), Bounds(38, 20, 48, 30)], [match.bounds for match in found])
        self.assertEqual([1, 1], [match.score for match in found])
        self.assertEqual(found[0].bounds, self.screen.find_text(r"(?P<amount>\d+)", segment="regex").bounds)
        self.assertIsNone(self.screen.find_text("COLLECT", segment="regex", case_sensitive=True))
        self.assertEqual(Bounds(2, 20, 12, 30), self.screen.find_text("COLLECT", segment="regex").bounds)
        self.assertFalse(hasattr(found[0], "text"))

    def test_regex_prefixes_suffixes_and_single_result_geometry_follow_the_baseline(self):
        self.blocks = [aligned_line("Collect", "gold")]
        for pattern in ("Col", "ect"):
            self.assertEqual(Bounds(2, 20, 12, 30), self.screen.find_text(pattern, segment="regex").bounds)
        self.assertIsNone(self.screen.find_text("oll", segment="regex"))
        # The single-result path considers only a line's first pattern occurrence.
        self.assertIsNone(self.screen.find_text("oll|gold", segment="regex"))
        found = self.screen.find_multi_text("oll|gold", segment="regex")
        self.assertEqual([Bounds(14, 20, 24, 30)], [match.bounds for match in found])
        self.blocks = [block("aaaa")]
        found = self.screen.find_multi_text("aa", segment="regex")
        self.assertEqual([Bounds(10, 20, 30, 30)] * 2, [match.bounds for match in found])

    def test_regex_invalid_patterns_and_zero_length_occurrences_are_not_matches(self):
        for pattern in ("[", "(?P<missing>", r"(?=Continue)", r"\b"):
            with self.subTest(pattern=pattern):
                self.assertIsNone(self.screen.find_text(pattern, segment="regex"))
                self.assertEqual([], self.screen.find_multi_text(pattern, segment="regex"))
                self.assertTrue(self.screen.wait_text(pattern, segment="regex"))
        self.blocks = [aligned_line("Start", "battle")]
        self.assertEqual([], self.screen.find_multi_text(r"\s+", segment="regex"))

    def test_character_filters_apply_consistently_to_auto_phrases_and_regex_geometry(self):
        self.blocks = [aligned_line("Start!", "battle!")]
        self.assertEqual(1, self.screen.find_text("Start battle", segment="auto", similarity=1, blacklist="!").score)
        self.blocks = [aligned_line("Gold", "1,234")]
        match = self.screen.find_text(r"\d+", segment="regex", blacklist=",")
        self.assertEqual(Bounds(14, 20, 24, 30), match.bounds)
        self.assertEqual(1, match.score)
        self.assertIsNone(self.screen.find_text(r"\d+", segment="regex", whitelist="Gold"))
        self.blocks = [block("1,234")]
        self.assertEqual(Bounds(10, 20, 30, 30), self.screen.find_text(r"\d+", segment="regex", blacklist=",").bounds)

    def test_specialist_templates_share_one_read_on_a_frame_and_retain_their_matching_options(self):
        self.blocks = [aligned_line("Start", "battle", "120")]
        phrase = self.screen.text_template("Start battle", segment="auto", similarity=1)
        pattern = TextTemplate(r"\d+", segment="regex")
        with Frame(self.capabilities, "e" * 32, 100, 100) as frame:
            found = frame.find_all_text([phrase, pattern], scale=2, segment="word", similarity=0)
            self.assertEqual([Bounds(2, 20, 24, 30), Bounds(26, 20, 36, 30)], [match.bounds for match in found])
            self.assertEqual(1, len(self.bridge.requests))
            self.assertEqual("e" * 32, self.bridge.requests[-1][2]["frame"])
            self.assertEqual(2, self.bridge.requests[-1][2]["scale"])
        self.assertEqual("auto", phrase.segment)
        self.assertEqual("regex", pattern.segment)
        self.assertEqual("word", pattern.with_options(segment="word").segment)
        self.runtime.start_routine("Click the pattern observation", lambda: found[1].click(delay_after=0))
        self.assertEqual("completed", self.runtime.run(timeout=3)["status"])
        self.assertEqual((31, 25), (self.bridge.requests[-1][2]["x"], self.bridge.requests[-1][2]["y"]))
        self.assertEqual(["read_text", "release_frame", "tap"], [operation for _, operation, _ in self.bridge.requests])

    def test_auto_and_regex_follow_rtl_line_order_and_unicode_word_boundaries(self):
        self.blocks = [block("العالم", left=10, right=35), block("مرحبا", left=40, right=65)]
        for text, segment in (("مرحبا العالم", "auto"), (r"مرحبا\s+العالم", "regex")):
            self.assertEqual(Bounds(10, 20, 65, 30),
                             self.screen.find_text(text, segment=segment, alphabet="arabic", similarity=1).bounds)
        self.blocks = [aligned_line("Start", "battle")]
        self.blocks[0]["text"] = "Start\u00a0battle"
        self.assertEqual(Bounds(2, 20, 24, 30), self.screen.find_text("Start battle", segment="auto", similarity=1).bounds)
        self.assertEqual(Bounds(2, 20, 24, 30), self.screen.find_text(r"Start\s+battle", segment="regex").bounds)

    def test_text_sets_keep_input_slots_and_one_picture_without_accumulating_observations(self):
        self.blocks = [block("Start")]
        found = self.screen.find_any_text(["Missing", "start", "START"])
        self.assertEqual([None, 1, 1], [None if hit is None else hit.score for hit in found])
        self.assertEqual(1, len(self.bridge.requests))
        self.assertIsNone(self.screen.find_all_text(["Start", "Ready"]))
        self.blocks = [block("Ready")]
        self.assertIsNone(self.screen.find_all_text(["Start", "Ready"]))
        self.assertIsNone(self.screen.find_any_text(["Missing", "Absent"]))
        self.blocks = [block("Start"), block("Ready", top=40, bottom=50)]
        self.assertEqual([20, 40], [hit.bounds.top for hit in self.screen.find_all_text(["Start", "Ready"])])

    def test_arabic_lines_follow_spatial_rtl_order_without_changing_word_bounds(self):
        self.blocks = [block("العالم", right=35), block("مرحبا", left=40, right=65)]
        found = self.screen.find_text("مرحبا العالم", segment="line", alphabet="arabic", similarity=1)
        self.assertEqual(Bounds(10, 20, 65, 30), found.bounds)
        word = self.screen.find_text("مرحبا", alphabet="arabic", similarity=1)
        self.assertEqual(Bounds(40, 20, 65, 30), word.bounds)

    def test_live_retry_has_one_shared_timeout_and_disappearance_treats_empty_ocr_as_absence(self):
        attempts = 0
        expected = ["Start", "Ready"]

        def changing(operation, payload):
            nonlocal attempts
            attempts += 1
            expected[:] = ["Changed while waiting"]
            self.blocks = [block("Start")] + ([block("Ready", top=40, bottom=50)] if attempts > 1 else [])
            return self.reply(operation, payload)

        self.bridge.reply = changing
        self.assertEqual(2, len(self.screen.find_all_text(expected, timeout=60, scan_rate=1000)))
        self.assertEqual(2, attempts)
        self.bridge.reply = self.reply
        self.assertFalse(self.screen.wait_text("Start"))
        self.assertFalse(self.screen.wait_all_text(["Missing", "Ready"]))
        self.blocks = []
        self.assertTrue(self.screen.wait_text("Start"))
        self.assertTrue(self.screen.wait_all_text(["Start", "Ready"]))
        self.assertEqual([], self.screen.find_multi_text("Start"))
        self.bridge.reply = lambda operation, payload: envelope(status="error", message="OCR failed")
        with self.assertRaisesRegex(CapabilityError, "OCR failed"):
            self.screen.wait_text("Start")

    def test_invalid_queries_and_wait_options_fail_before_capturing(self):
        invalid = ((None, {}), ("", {}), (" ", {}), ("x" * 4097, {}), ("Start", dict(similarity=True)),
                   ("Start", dict(similarity=-.1)), ("Start", dict(segment="unknown")), ("Start", dict(case_sensitive=1)),
                   ("Start", dict(whitelist=[])), ("Start", dict(blacklist=1)), ("Start", dict(alphabet="unknown")),
                   ("Start", dict(region={})), ("Start", dict(layout={})), ("Start", dict(scan_rate=0)),
                   ("Start", dict(timeout=float("nan"))))
        for value, options in invalid:
            with self.subTest(value=repr(value)[:30], options=options), self.assertRaises(ValueError):
                self.screen.find_text(value, **options)
        for values in ([], ["Start"] * 65, "Start", ["Start", None]):
            with self.subTest(values=repr(values)[:30]), self.assertRaises(ValueError):
                self.screen.find_all_text(values)
        self.assertEqual([], self.bridge.requests)

    def test_stop_interrupts_python_similarity_work_and_releases_the_frame(self):
        from macrion_text_search import _similarity

        self.blocks = [block("a" * 200 + "x")]

        def stop_during_matching(actual, expected, checkpoint):
            def stop_on_row():
                self.runtime.stop_macro()
                checkpoint()
            return _similarity(actual, expected, stop_on_row)

        with patch("macrion_text_search._similarity", side_effect=stop_during_matching):
            with self.assertRaises(MacroStopped), Frame(self.capabilities, "b" * 32, 100, 100) as frame:
                frame.find_text("a" * 201)
        self.assertEqual(["read_text", "release_frame"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual({}, self.bridge._pending)

    def _assert_specialist_search_stop_releases_frame(self, text, segment):
        from macrion_text_search import _auto_matches, _regex_matches

        self.blocks = [aligned_line(*(["Start", "battle"] * 4))]
        original = self.capabilities.checkpoint
        matching, checks = False, 0

        def stop_during_search():
            nonlocal checks
            if matching:
                checks += 1
                if checks == 3:
                    self.runtime.stop_macro()
            original()

        operation = _auto_matches if segment == "auto" else _regex_matches

        def begin_matching(*args):
            nonlocal matching
            matching = True
            return operation(*args)

        with patch("macrion_text_search." + operation.__name__, side_effect=begin_matching), \
                patch.object(self.capabilities, "checkpoint", side_effect=stop_during_search):
            with self.assertRaises(MacroStopped), Frame(self.capabilities, "f" * 32, 100, 100) as frame:
                frame.find_multi_text(text, segment=segment)
        self.assertEqual(["read_text", "release_frame"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual({}, self.bridge._pending)

    def test_stop_during_auto_search_releases_the_retained_picture(self):
        self._assert_specialist_search_stop_releases_frame("Start battle", "auto")

    def test_stop_during_regex_search_releases_the_retained_picture(self):
        self._assert_specialist_search_stop_releases_frame("Start|battle", "regex")

    def test_authored_program_imports_text_templates_and_uses_implicit_macro_with_normal_clicks(self):
        from macrion_authored_program import run_source

        class Output:
            def __init__(self):
                self.messages, self.errors = [], []

            def write(self, message):
                self.messages.append(message)

            def error(self, message):
                self.errors.append(message)

        source = """from macrion import TextTemplate
def main():
    template = TextTemplate('Continue')
    matches = macro.screen.find_all_text([template, template.with_options(case_sensitive=True)])
    assert matches is not None and len(matches) == 2
    assert matches[0].score == 1
    matches[0].click(delay_after=0)
    macro.report('text search complete')
macro.start_routine('Main', main)
"""
        output = Output()
        snapshot = dict(id="text-search", name="Text search", revision=1, targets=[], settings={})
        result = run_source(source, json.dumps(snapshot), output, self.bridge)
        self.assertEqual("completed", result["status"], output.errors)
        self.assertEqual([], output.errors)
        self.assertIn("text search complete", output.messages)
        self.assertEqual(["read_text", "tap"], [op for _, op, _ in self.bridge.requests])


if __name__ == "__main__":
    unittest.main()
