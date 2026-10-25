# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
from dataclasses import FrozenInstanceError
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
from macrion_capabilities import Capabilities, CapabilityError
from macrion_runtime import Runtime, MacroStopped
from macrion_screen import Bounds, Frame, Layout, Screen
from macrion_ocr import parse_number
from test_macrion_capabilities import Bridge, envelope


def block(text="1,234", left=10, top=20, confidence=0.9):
    return dict(text=text, left=left, top=top, right=left + 20, bottom=top + 10, confidence=confidence)


class OcrTests(unittest.TestCase):
    def setUp(self):
        self.runtime = Runtime()
        self.addCleanup(lambda: (self.runtime.stop_macro(), self.runtime.run(timeout=3)))
        self.blocks = [block()]
        self.saved_format = "auto"
        self.alphabet = "latin"
        self.bridge = Bridge(self.reply)
        self.capabilities = Capabilities(self.runtime, self.bridge)
        self.screen = Screen(self.capabilities)

    def reply(self, operation, payload):
        if operation == "read_text":
            return envelope(dict(width=100, height=100, blocks=self.blocks,
                                 numberFormat=self.saved_format, alphabet=self.alphabet))
        if operation == "gesture" or operation == "tap":
            return envelope(dict(completed=True))
        if operation == "release_frame":
            return envelope(dict(released=True))
        self.fail(operation)

    def test_raw_blocks_are_typed_fixed_actual_observations_and_clicks_use_normal_input(self):
        found = self.screen.read_text()[0]
        self.assertEqual("1,234", found.text)
        self.assertEqual(0.9, found.confidence)
        self.assertEqual(Bounds(10, 20, 30, 30), found.bounds)
        with self.assertRaises(FrozenInstanceError):
            found.text = "changed"
        self.blocks[0]["text"] = "999"
        self.assertEqual("1,234", found.text)
        self.runtime.start_routine("Observed text", lambda: found.click(delay_after=0))
        self.assertEqual("completed", self.runtime.run(timeout=3)["status"])
        self.assertEqual((20, 25), (self.bridge.requests[-1][2]["x"], self.bridge.requests[-1][2]["y"]))

    def test_word_observations_keep_model_geometry_confidence_and_fixed_capture_ownership(self):
        first = dict(text="Start", left=10, top=20, right=18, bottom=30, confidence=0.6)
        second = dict(text="battle", left=19, top=20, right=30, bottom=30, confidence=0.95)
        self.blocks = [dict(block("Start battle", confidence=0.95), words=[first, second])]
        with Frame(self.capabilities, "a" * 32, 100, 100) as frame:
            found = frame.read_text(min_confidence=0.9)[0]
            self.assertEqual(("Start", "battle"), tuple(word.text for word in found.words))
            self.assertEqual(Bounds(10, 20, 18, 30), found.words[0].bounds)
            self.assertEqual(0.6, found.words[0].confidence)  # The cutoff applies to parent blocks.
            self.assertEqual(0.95, found.confidence)
            with self.assertRaises(FrozenInstanceError):
                found.words = ()
        first["text"] = "changed"
        self.assertEqual("Start", found.words[0].text)
        self.runtime.start_routine("Click the observed word", lambda: found.words[0].click(delay_after=0))
        self.assertEqual("completed", self.runtime.run(timeout=3)["status"])
        self.assertEqual((14, 25), (self.bridge.requests[-1][2]["x"], self.bridge.requests[-1][2]["y"]))
        self.assertEqual(["read_text", "release_frame", "tap"], [op for _, op, _ in self.bridge.requests])

    def test_malformed_word_payloads_are_errors_instead_of_invented_positions(self):
        valid = dict(text="Start", left=10, top=20, right=18, bottom=30, confidence=0.9)
        invalid = (None, "word", [dict(valid, left=0)], [dict(valid, right=31)], [dict(valid, confidence=2)],
                   [dict(valid, text=" ")], [dict(valid, words=[valid])], [valid] * 4097,
                   [dict(valid, text="x" * 128_001)])
        for words in invalid:
            self.blocks = [dict(block("Start battle"), words=words)]
            with self.subTest(type=type(words).__name__), self.assertRaises(CapabilityError):
                self.screen.read_text()
        self.blocks = [block("legacy block without alignment")]
        self.assertEqual((), self.screen.read_text()[0].words)

    def test_absence_ambiguous_text_and_zero_are_distinct(self):
        reading = self.screen.read_number()
        self.assertEqual("1,234", reading.text)
        self.assertIsNone(reading.value)
        self.assertEqual(1234.0, self.screen.read_number(number_format="dot_decimal").value)
        self.assertEqual(1.234, self.screen.read_number(number_format="comma_decimal").value)
        self.blocks = [block("0")]
        self.assertEqual(0.0, self.screen.read_number().value)
        self.blocks = [block("Gold: 100")]
        self.assertIsNone(self.screen.read_number().value)
        self.assertEqual("Gold: 100", self.screen.read_string())
        self.blocks = []
        self.assertEqual([], self.screen.read_text())
        self.assertIsNone(self.screen.read_string())
        self.assertIsNone(self.screen.read_number())

    def test_raw_character_filters_are_literal_case_sensitive_and_blacklist_wins(self):
        self.blocks = [block("A.a1!b[]")]
        self.assertEqual("Aab", self.screen.read_text(blacklist=".1![]")[0].text)
        self.assertEqual("ab", self.screen.read_text(whitelist="Aab1", blacklist="A1")[0].text)
        self.assertEqual("Aa", self.screen.read_string(whitelist="Aa"))
        self.assertEqual("A.a1!b[]", self.screen.read_string())
        self.blocks = [block("٣,٤٥٦")]
        self.assertEqual("٣٤٥٦", self.screen.read_string(whitelist="٣٤٥٦"))

    def test_filters_preserve_word_geometry_confidence_and_observation_ownership(self):
        words = [dict(text="Gold:", left=10, top=20, right=18, bottom=30, confidence=.4),
                 dict(text="100!", left=19, top=20, right=30, bottom=30, confidence=.95)]
        self.blocks = [dict(block("Gold: 100!", confidence=.9), words=words)]
        with Frame(self.capabilities, "d" * 32, 100, 100) as frame:
            filtered = frame.read_text(whitelist="0123456789", scale=2)[0]
            self.assertEqual("100", filtered.text)
            self.assertEqual(Bounds(10, 20, 30, 30), filtered.bounds)
            self.assertEqual(.9, filtered.confidence)
            self.assertEqual(1, len(filtered.words))
            self.assertEqual("100", filtered.words[0].text)
            self.assertEqual(Bounds(19, 20, 30, 30), filtered.words[0].bounds)
            self.assertEqual(.95, filtered.words[0].confidence)
            self.assertEqual(dict(frame="d" * 32, scale=2), self.bridge.requests[-1][2])
            with self.assertRaises(FrozenInstanceError):
                filtered.text = "changed"
        self.assertEqual("Gold: 100!", self.blocks[0]["text"])
        self.assertEqual("100!", words[1]["text"])
        words[1]["text"] = "changed"
        self.assertEqual("100", filtered.words[0].text)
        self.runtime.start_routine("Click the surviving OCR word", lambda: filtered.words[0].click(delay_after=0))
        self.assertEqual("completed", self.runtime.run(timeout=3)["status"])
        self.assertEqual((24, 25), (self.bridge.requests[-1][2]["x"], self.bridge.requests[-1][2]["y"]))
        self.assertEqual(["read_text", "release_frame", "tap"], [op for _, op, _ in self.bridge.requests])

    def test_string_filters_cover_joined_separators_and_distinguish_filtered_empty_from_no_ocr(self):
        self.blocks = [block("34", left=40), block("12"), block("56", top=50)]
        self.assertEqual("12 34\n56", self.screen.read_string())
        self.assertEqual("123456", self.screen.read_string(whitelist="0123456789"))
        self.assertEqual("12 3456", self.screen.read_string(blacklist="\n"))
        self.assertEqual(["12", "34", "56"], [b.text for b in self.screen.read_text(whitelist="0123456789")])
        self.assertEqual("", self.screen.read_string(whitelist=""))
        self.assertEqual([], self.screen.read_text(whitelist=""))
        self.assertEqual(" \n", self.screen.read_string(whitelist=" \n"))
        self.assertEqual([], self.screen.read_text(whitelist=" \n"))
        self.blocks = []
        self.assertIsNone(self.screen.read_string(whitelist=""))
        self.assertEqual([], self.screen.read_text(whitelist=""))

    def test_numeric_filters_parse_cleaned_text_but_retain_original_diagnostics(self):
        self.blocks = [block("Gold:", confidence=.8), block("1,234!", left=40, confidence=.95)]
        self.assertIsNone(self.screen.read_number().value)
        reading = self.screen.read_number(whitelist="0123456789,")
        self.assertEqual("1,234", reading.text)
        self.assertIsNone(reading.value)
        self.assertEqual(["Gold:", "1,234!"], [b.text for b in reading.blocks])
        self.assertEqual(Bounds(10, 20, 60, 30), reading.bounds)
        self.assertEqual(.8, reading.confidence)
        self.assertEqual(1234, self.screen.read_number(whitelist="0123456789,", number_format="dot_decimal").value)
        self.assertEqual(1234, self.screen.read_number(whitelist="0123456789").value)
        empty = self.screen.read_number(whitelist="")
        self.assertEqual("", empty.text)
        self.assertIsNone(empty.value)
        self.assertEqual(reading.blocks, empty.blocks)
        self.blocks = [block("0!")]
        self.assertEqual(0, self.screen.read_number(whitelist="0123456789").value)
        self.blocks = []
        self.assertIsNone(self.screen.read_number(whitelist=""))

    def test_invalid_raw_filters_fail_before_requests_and_never_hide_malformed_observations(self):
        for reader in (self.screen.read_text, self.screen.read_string, self.screen.read_number):
            for option in ("whitelist", "blacklist"):
                for value in (True, 1, ["a"], {"a"}, b"a"):
                    with self.subTest(reader=reader.__name__, option=option, value=value), self.assertRaises(ValueError):
                        reader(**{option: value})
        self.assertEqual([], self.bridge.requests)
        self.blocks = [dict(block(), words=[dict(text="bad", left=0, top=20, right=30, bottom=30, confidence=.9)])]
        with self.assertRaises(CapabilityError):
            self.screen.read_text(whitelist="")
        self.bridge.reply = lambda operation, payload: envelope(status="error", message="OCR unavailable")
        with self.assertRaisesRegex(CapabilityError, "OCR unavailable"):
            self.screen.read_string(whitelist="")

    def test_stop_during_raw_filtering_releases_the_retained_frame(self):
        from macrion_ocr import _filter_characters

        self.blocks = [dict(block("Gold: 100!"), words=[
            dict(text="Gold:", left=10, top=20, right=18, bottom=30, confidence=.9),
            dict(text="100!", left=19, top=20, right=30, bottom=30, confidence=.9)])]

        def stop_on_word(text, whitelist, blacklist):
            result = _filter_characters(text, whitelist, blacklist)
            if text == "Gold:":
                self.runtime.stop_macro()
            return result

        with patch("macrion_ocr._filter_characters", side_effect=stop_on_word):
            with self.assertRaises(MacroStopped), Frame(self.capabilities, "e" * 32, 100, 100) as frame:
                frame.read_text(whitelist="0123456789")
        self.assertEqual(["read_text", "release_frame"], [op for _, op, _ in self.bridge.requests])
        self.assertEqual({}, self.bridge._pending)

    def test_saved_format_and_override_are_applied_without_changing_recognized_text(self):
        self.saved_format = "dot_decimal"
        reading = self.screen.read_number("gold")
        self.assertEqual(1234.0, reading.value)
        self.assertEqual("1,234", reading.text)
        self.assertEqual("gold", self.bridge.requests[-1][2]["target"])
        self.assertEqual(1.234, self.screen.read_number("gold", number_format="comma_decimal").value)

    def test_screen_lines_are_sorted_without_merging_separate_numeric_fields(self):
        # Native DB detection can deliver the right-hand word first.
        self.blocks = [block("OVER", 60, 20), block("ROUND", 10, 21)]
        self.assertEqual("ROUND OVER", self.screen.read_string())
        self.blocks = [block("third", 10, 60), block("second", 40, 21), block("first", 10, 20)]
        self.assertEqual("first second\nthird", self.screen.read_string())
        self.blocks = [block("12", 10, 20), block("34", 40, 20)]
        self.assertIsNone(self.screen.read_number().value)
        self.alphabet = "arabic"
        self.assertEqual("34 12", self.screen.read_string())

    def test_frame_reads_keep_the_owned_picture_id_and_reject_reads_after_close(self):
        frame_id = "a" * 32
        frame = Frame(self.capabilities, frame_id, 100, 100)
        area = Bounds(0, 0, 60, 60)
        layout = Layout(50, 50, 100, 100)
        with frame:
            self.assertEqual("1,234", frame.read_string(region=area, layout=layout, alphabet="latin", min_confidence=.8))
            self.assertEqual("read_text", self.bridge.requests[-1][1])
            payload = self.bridge.requests[-1][2]
            self.assertEqual(frame_id, payload["frame"])
            self.assertEqual("LATIN", payload["alphabet"])
            self.assertEqual(layout._screen_options(), payload["layout"])
        count = len(self.bridge.requests)
        for operation in (frame.read_text, frame.read_string, frame.read_number):
            with self.assertRaises(RuntimeError):
                operation()
        self.assertEqual(count, len(self.bridge.requests))

    def test_bad_arguments_fail_before_any_host_request(self):
        for kwargs in (dict(target="../bad"), dict(alphabet="unknown"), dict(alphabet=True),
                       dict(min_confidence=True), dict(min_confidence=1.01), dict(min_confidence=float("nan")),
                       dict(layout="fit"), dict(region={"left": 0})):
            with self.subTest(kwargs=kwargs), self.assertRaises((ValueError, KeyError)):
                self.screen.read_text(**kwargs)
        with self.assertRaises(ValueError):
            self.screen.read_number(number_format="guess")
        self.assertEqual([], self.bridge.requests)

    def test_ocr_input_scaling_preserves_observed_coordinates_and_default_payloads(self):
        reading = self.screen.read_text(scale=2.5)[0]
        self.assertEqual(Bounds(10, 20, 30, 30), reading.bounds)
        self.assertEqual(2.5, self.bridge.requests[-1][2]["scale"])
        self.assertEqual("1,234", self.screen.read_string(scale=.5))
        self.assertEqual(.5, self.bridge.requests[-1][2]["scale"])
        self.blocks = [block("0")]
        self.assertEqual(0, self.screen.read_number(scale=3).value)
        self.assertEqual(3, self.bridge.requests[-1][2]["scale"])
        with Frame(self.capabilities, "c" * 32, 100, 100) as frame:
            fixed = frame.read_text(scale=.75)[0]
            self.assertEqual(reading.bounds, fixed.bounds)
            self.assertEqual("c" * 32, self.bridge.requests[-1][2]["frame"])
            self.assertEqual(.75, self.bridge.requests[-1][2]["scale"])
        self.screen.read_text(scale=1)
        self.assertNotIn("scale", self.bridge.requests[-1][2])
        self.assertNotIn("capture_frame", [op for _, op, _ in self.bridge.requests])
        self.runtime.start_routine("Click text found with scaled OCR", lambda: reading.click(delay_after=0))
        self.assertEqual("completed", self.runtime.run(timeout=3)["status"])
        self.assertEqual((20, 25), (self.bridge.requests[-1][2]["x"], self.bridge.requests[-1][2]["y"]))

    def test_invalid_ocr_scales_fail_before_host_requests(self):
        for reader in (self.screen.read_text, self.screen.read_string, self.screen.read_number):
            for scale in (True, False, None, "2", 0, -1, float("inf"), float("nan"), 10 ** 400):
                with self.subTest(reader=reader.__name__, scale=scale), self.assertRaises(ValueError):
                    reader(scale=scale)
        self.assertEqual([], self.bridge.requests)

    def test_bad_host_results_are_errors_instead_of_false_absence(self):
        for item in (block(confidence=float("nan")), block(confidence=2), block(left=95), block(text=""), block(text=" \n\t"),
                     dict(block(), left=True)):
            self.blocks = [item]
            with self.subTest(item=item), self.assertRaises(CapabilityError):
                self.screen.read_text()
        self.blocks = [block()]
        frame = Frame(self.capabilities, "a" * 32, 101, 100)
        with self.assertRaises(CapabilityError):
            frame.read_text()
        with self.assertRaises(CapabilityError):
            self.screen.read_text(region=Bounds(0, 0, 15, 30))

    def test_stopped_runtime_prevents_ocr_work(self):
        self.runtime.stop_macro()
        with self.assertRaises(MacroStopped):
            self.screen.read_text()
        self.assertEqual([], self.bridge.requests)

    def test_number_formats_handle_grouping_signs_unicode_and_ambiguity(self):
        for text, expected in {"0": 0, "-12.5": -12.5, "1,234.50": 1234.5, "1.234,50": 1234.5,
                               "1 234": 1234, "1\u202f234,50": 1234.5, "1,234,567": 1234567,
                               "０.５": .5, "−12": -12, ".25": .25, "1234.567": 1234.567}.items():
            with self.subTest(text=text):
                self.assertEqual(expected, parse_number(text, "auto"))
        for text in ("1,234", "1.234", "12 34", "1\n234", "gold 12", "1,23,456", "1,234.5.6", "--1", "12%", "NaN", "", "9" * 400):
            with self.subTest(text=text):
                self.assertIsNone(parse_number(text, "auto"))
        self.assertEqual(1234, parse_number("1,234", "dot_decimal"))
        self.assertEqual(1.234, parse_number("1,234", "comma_decimal"))
        self.assertIsNone(parse_number("12,34", "dot_decimal"))

    def test_raw_number_parsing_follows_the_shared_native_ascii_grammar(self):
        fixture = Path(__file__).resolve().parents[5] / "smart/detection/src/test/fixtures/number_formats.tsv"
        cases = 0
        for row in fixture.read_text(encoding="utf-8").splitlines():
            if not row or row.startswith("#"):
                continue
            format, encoded, expected = row.split("\t")
            text = encoded.replace(r"\n", "\n").replace(r"\r", "\r").replace(r"\t", "\t")
            with self.subTest(format=format, text=encoded):
                actual = parse_number(text, format)
                if expected == "None":
                    self.assertIsNone(actual)
                else:
                    self.assertEqual(float(expected), actual)
            cases += 1
        self.assertGreaterEqual(cases, 60)
