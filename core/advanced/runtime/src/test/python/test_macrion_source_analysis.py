# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted tests of source projection and edits; authored snippets are never run."""

import json
from pathlib import Path
import sys
import tempfile
import unittest

# Gradle launches this file in isolated mode. Only the checked-in production parser is added.
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main" / "python"))
import macrion_source_analysis as analyzer


def statements_in(statements):
    for statement in statements:
        yield statement
        for block in statement["blocks"]:
            yield from statements_in(block["statements"])


def fields_in(analysis):
    for statement in statements_in(analysis["statements"]):
        yield from statement["fields"]


def utf16_length(text):
    return len(text.encode("utf-16-le")) // 2


def source_at(source, span):
    encoded = source.encode("utf-16-le")
    return encoded[span["start"] * 2:span["end"] * 2].decode("utf-16-le")


class SourceAnalysisTests(unittest.TestCase):
    def analyze(self, source):
        result = json.loads(analyzer.analyze_source(source))
        self.assertEqual(source, result["source"])
        return result

    def field(self, analysis, text):
        matches = [field for field in fields_in(analysis) if field["source_text"] == text]
        self.assertEqual(1, len(matches), f"Expected one editable literal {text!r}, found {matches!r}")
        return matches[0]

    def patch(self, source, analysis, field, replacement, **overrides):
        request = {
            "revision": analysis["revision"],
            "field_id": field["id"],
            "span": field["span"],
            "expected_text": field["source_text"],
            "replacement_text": replacement,
        }
        request.update(overrides)
        return json.loads(analyzer.apply_patch(source, json.dumps(request)))

    def assert_rejected(self, source, result):
        self.assertFalse(result["applied"])
        self.assertTrue(result["rejection"])
        self.assertEqual(source, result["analysis"]["source"])

    def test_nested_functions_conditions_and_loop_branches_are_projected(self):
        source = (
            "# The complete program remains authoritative.\n"
            "def battle(ready):\n"
            "    if ready:\n"
            "        for index in range(3):\n"
            "            if index == 1:\n"
            "                return 'reward'\n"
            "            else:\n"
            "                continue\n"
            "        else:\n"
            "            return None\n"
            "    else:\n"
            "        return 'wait'\n"
        )
        analysis = self.analyze(source)
        self.assertTrue(analysis["valid"], analysis["diagnostics"])
        function = analysis["statements"][0]
        self.assertEqual("FunctionDef", function["kind"])
        condition = function["blocks"][0]["statements"][0]
        self.assertEqual("If", condition["kind"])
        self.assertEqual(["Body", "Else"], [block["label"] for block in condition["blocks"]])
        loop = condition["blocks"][0]["statements"][0]
        self.assertEqual("For", loop["kind"])
        self.assertEqual(["Body", "Else"], [block["label"] for block in loop["blocks"]])
        nested_if = loop["blocks"][0]["statements"][0]
        self.assertEqual("If", nested_if["kind"])
        self.assertEqual(["Body", "Else"], [block["label"] for block in nested_if["blocks"]])
        self.assertEqual("'reward'", source_at(source, self.field(analysis, "'reward'")["span"]))

    def test_literal_patch_preserves_crlf_comments_spacing_and_the_rest_of_source(self):
        source = "# custom format\r\ndef battle():\r\n    delay  =  3  # seconds\r\n    return 'keep'\r\n"
        analysis = self.analyze(source)
        result = self.patch(source, analysis, self.field(analysis, "3"), "8")
        self.assertTrue(result["applied"], result["rejection"])
        self.assertEqual(source.replace("  3  #", "  8  #"), result["analysis"]["source"])
        self.assertTrue(result["analysis"]["valid"])
        self.assertNotEqual(analysis["revision"], result["analysis"]["revision"])

    def test_utf8_ast_offsets_become_utf16_spans_after_emoji_and_non_ascii(self):
        source = "résumé = '😀 café'; delay = 7  # α\n"
        analysis = self.analyze(source)
        field = self.field(analysis, "7")
        index = source.index("7")
        self.assertEqual({"start": utf16_length(source[:index]), "end": utf16_length(source[:index + 1])}, field["span"])
        self.assertEqual("7", source_at(source, field["span"]))
        result = self.patch(source, analysis, field, "12")
        self.assertTrue(result["applied"], result["rejection"])
        self.assertEqual(source.replace("delay = 7", "delay = 12"), result["analysis"]["source"])

    def test_invalid_draft_remains_exactly_as_authored(self):
        source = "# unfinished\r\ndef battle():\r\n    if ready:\r\n"
        analysis = self.analyze(source)
        self.assertFalse(analysis["valid"])
        self.assertTrue(analysis["diagnostics"])
        self.assertEqual([], analysis["statements"])

    def test_stale_revision_cannot_patch_a_newer_draft(self):
        original = "delay = 3\n"
        analysis = self.analyze(original)
        source = "# edited in code\ndelay = 3\n"
        self.assert_rejected(source, self.patch(source, analysis, self.field(analysis, "3"), "4"))

    def test_tampered_span_cannot_patch_another_piece_of_source(self):
        source = "delay = 3\nlimit = 4\n"
        analysis = self.analyze(source)
        field = self.field(analysis, "3")
        other = self.field(analysis, "4")
        self.assert_rejected(source, self.patch(source, analysis, field, "9", span=other["span"], expected_text="4"))

    def test_tampered_field_identity_and_expected_text_are_rejected(self):
        source = "delay = 3\n"
        analysis = self.analyze(source)
        field = self.field(analysis, "3")
        with self.subTest("identity"):
            self.assert_rejected(source, self.patch(source, analysis, field, "9", field_id="missing-field"))
        with self.subTest("expected text"):
            self.assert_rejected(source, self.patch(source, analysis, field, "9", expected_text="4"))

    def test_compile_validation_rejects_return_and_break_outside_their_scopes(self):
        for source in ("return 3\n", "break\n", "if True:\n    continue\n"):
            with self.subTest(source=source):
                analysis = self.analyze(source)
                self.assertFalse(analysis["valid"])
                self.assertTrue(analysis["diagnostics"])

    def test_authored_imports_calls_raise_and_infinite_loop_are_never_executed(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            source = (
                "import pathlib\n"
                f"pathlib.Path({str(marker)!r}).write_text('executed')\n"
                "eval('1 / 0')\n"
                "raise RuntimeError('must not run')\n"
                "while True:\n    pass\n"
            )
            analysis = self.analyze(source)
            self.assertTrue(analysis["valid"], analysis["diagnostics"])
            self.assertFalse(marker.exists())
            self.assertIn("Import", {statement["kind"] for statement in analysis["statements"]})
            self.assertIn("While", {statement["kind"] for statement in analysis["statements"]})

    def test_negative_numbers_patch_the_whole_unary_expression(self):
        source = "offset = -12  # screen adjustment\n"
        analysis = self.analyze(source)
        field = self.field(analysis, "-12")
        self.assertEqual("-12", source_at(source, field["span"]))
        result = self.patch(source, analysis, field, "4")
        self.assertTrue(result["applied"], result["rejection"])
        self.assertEqual("offset = 4  # screen adjustment\n", result["analysis"]["source"])

    def test_multiline_string_patch_preserves_surrounding_lines(self):
        source = '# title\r\nmessage = """first\r\n😀 second"""  # text\r\ndelay = 2\r\n'
        literal = '"""first\r\n😀 second"""'
        analysis = self.analyze(source)
        result = self.patch(source, analysis, self.field(analysis, literal), "'new text'")
        self.assertTrue(result["applied"], result["rejection"])
        self.assertEqual(source.replace(literal, "'new text'"), result["analysis"]["source"])

    def test_adjacent_string_literals_patch_as_one_expression(self):
        source = "message = ('first'  'second')  # preserve parentheses\n"
        analysis = self.analyze(source)
        literal = "'first'  'second'"
        field = self.field(analysis, literal)
        self.assertEqual(literal, source_at(source, field["span"]))
        result = self.patch(source, analysis, field, "'replacement'")
        self.assertTrue(result["applied"], result["rejection"])
        self.assertEqual("message = ('replacement')  # preserve parentheses\n", result["analysis"]["source"])

    def test_interior_comments_are_not_deleted_by_a_literal_edit(self):
        source = "message = ('first'  # keep this explanation\n           'second')\n"
        analysis = self.analyze(source)
        self.assertTrue(analysis["valid"], analysis["diagnostics"])
        self.assertFalse(any("# keep this" in field["source_text"] for field in fields_in(analysis)))

    def test_replacement_comment_cannot_remove_a_sibling_statement(self):
        source = "x = 1; print('keep')\n"
        analysis = self.analyze(source)
        result = self.patch(source, analysis, self.field(analysis, "1"), "2 # comment")
        self.assert_rejected(source, result)
        self.assertEqual(["Assign", "Expr"], [statement["kind"] for statement in result["analysis"]["statements"]])

    def test_unparenthesized_negative_replacement_cannot_change_power_precedence(self):
        source = "x = 1 ** 2\n"
        analysis = self.analyze(source)
        # `-1 ** 2` negates the power; the requested field edit needs `(-1) ** 2`.
        result = self.patch(source, analysis, self.field(analysis, "1"), "-1")
        self.assert_rejected(source, result)

    def test_parenthesized_negative_replacement_preserves_power_structure(self):
        source = "x = 1 ** 2\n"
        analysis = self.analyze(source)
        result = self.patch(source, analysis, self.field(analysis, "1"), "(-1)")
        self.assertTrue(result["applied"], result["rejection"])
        self.assertEqual("x = (-1) ** 2\n", result["analysis"]["source"])
        self.assertTrue(result["analysis"]["valid"])

    def test_invalid_or_nonliteral_replacement_leaves_the_original_program_intact(self):
        source = "delay = 3\n"
        analysis = self.analyze(source)
        field = self.field(analysis, "3")
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            replacements = (
                "'unterminated",
                f"__import__('pathlib').Path({str(marker)!r}).write_text('executed')",
                "4\nraise RuntimeError('injected statement')",
            )
            for replacement in replacements:
                with self.subTest(replacement=replacement):
                    self.assert_rejected(source, self.patch(source, analysis, field, replacement))
            self.assertFalse(marker.exists())


if __name__ == "__main__":
    print(f"CPython {sys.version_info.major}.{sys.version_info.minor}", flush=True)
    unittest.main(verbosity=2)
