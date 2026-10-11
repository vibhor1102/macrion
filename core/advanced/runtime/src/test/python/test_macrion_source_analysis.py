# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted tests of source projection and edits; authored snippets are never run."""

import ast
import copy
import json
import math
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


def expressions_in(analysis):
    for statement in statements_in(analysis["statements"]):
        yield from statement["expressions"]


def utf16_length(text):
    return len(text.encode("utf-16-le")) // 2


def source_at(source, span):
    encoded = source.encode("utf-16-le")
    return encoded[span["start"] * 2:span["end"] * 2].decode("utf-16-le")


class SourceAnalysisTests(unittest.TestCase):
    def test_named_gesture_is_editable_without_inline_geometry(self):
        result = self.insert("", template={"kind": "gesture_resource", "id": "collect_reward"})
        self.assertTrue(result["applied"], result)
        self.assertIn("macro.gesture('collect_reward')", result["analysis"]["source"])
        statement = next(item for item in statements_in(result["analysis"]["statements"]) if item["gesture"])
        self.assertEqual("collect_reward", statement["gesture"]["resourceId"])
        self.assertEqual("", statement["gesture"]["strokes"])


    def test_number_forms_and_combined_conditions_roundtrip_without_running_source(self):
        check = {"kind": "number_check", "target_id": "balance"}
        wait = {"kind": "number_wait", "target_id": "balance", "timeout_seconds": 5}
        for value, expected in ((check, "macro.detect_number('balance')"),
                                (wait, "macro.wait_for(lambda: macro.detect_number('balance'), timeout=5)")):
            result = self.insert("", template={"kind": "assign", "name": "seen", "value": value})
            self.assertTrue(result["applied"], result)
            source = result["analysis"]["source"]
            self.assertIn(expected, source)
            expression = self.expression(self.analyze(source), expected)
            self.assertEqual(value, expression["value"])
        condition = {"kind": "all", "children": [{"kind": "number", "alias": "gold", "target_id": "balance"},
                                                   {"kind": "image", "alias": "ready", "target_id": "ready"}]}
        result = self.insert("", template={"kind": "assign", "name": "seen", "value": {
            "kind": "images_check", "condition": condition}})
        self.assertTrue(result["applied"], result)
        source = result["analysis"]["source"]
        expressions = list(expressions_in(self.analyze(source)))
        self.assertIn({"kind": "images_check", "condition": condition}, [item["value"] for item in expressions])
        invalid = dict(check, threshold=5)
        self.assertFalse(self.insert("", template={"kind": "assign", "name": "seen", "value": invalid})["applied"])

    def test_recorded_gesture_roundtrip_preserves_curve_timing_and_comments(self):
        strokes = [{"path": {"nodes": [{"position": {"x": 10, "y": 20}, "controlOut": {"x": 20, "y": 30}},
                                       {"position": {"x": 40, "y": 50}, "controlIn": {"x": 30, "y": 40}}]},
                    "duration": .5, "start": .1}]
        source = "# Keep me\nmacro.gesture(" + repr(strokes) + ")  # Tail\n"
        result = analyzer.analyze_source(source)
        if isinstance(result, str): result = json.loads(result)
        self.assertTrue(result["valid"])
        step = result["statements"][0]
        self.assertEqual(strokes, json.loads(step["gesture"]["strokes"]))
        self.assertEqual("macro.gesture(" + repr(strokes) + ")", source_at(source, step["gesture"]["span"]))
        self.assertEqual(source, result["source"])

    def test_invalid_recorded_gesture_stays_in_python_without_native_projection(self):
        for strokes in ([], [{"path": {"nodes": []}, "duration": .2, "start": 0}],
                        [{"path": {"nodes": [{"position": {"x": 1, "y": 1}}]}, "duration": -1, "start": 0}]):
            result = analyzer.analyze_source("macro.gesture(" + repr(strokes) + ")\n")
            if isinstance(result, str): result = json.loads(result)
            self.assertTrue(result["valid"])
            self.assertIsNone(result["statements"][0]["gesture"])

    def test_flow_docstring_is_a_label_without_executing_function(self):
        result = analyzer.analyze_source('def collect():\n    "Collect rewards"\n    raise RuntimeError("Never run")\n')
        if isinstance(result, str): result = json.loads(result)
        self.assertEqual("Collect rewards", result["statements"][0]["flow_label"])

    def expression(self, analysis, text):
        matches = [field for field in expressions_in(analysis) if field["source_text"] == text]
        self.assertEqual(1, len(matches), f"Expected one supported expression {text!r}, found {matches!r}")
        return matches[0]

    def replace_expression(self, source, field, value, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "replace_expression",
                   "field_id": field["id"], "value": value}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def function_parameters(self, analysis, identity="statement/0"):
        matches = [statement["function_parameters"] for statement in statements_in(analysis["statements"])
                   if statement["id"] == identity and statement["function_parameters"] is not None]
        self.assertEqual(1, len(matches), f"Expected supported function parameters at {identity!r}, found {matches!r}")
        return matches[0]

    def replace_parameters(self, source, field, parameters, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "replace_parameters",
                   "field_id": field["id"], "parameters": parameters}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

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

    def insert(self, source, block_id="statement", template=None, before=None, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "insert", "block_id": block_id,
                   "before_statement_id": before, "template": template or {"kind": "report", "text": "Added"}}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def delete(self, source, statement_id, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "delete", "statement_id": statement_id}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def move(self, source, statement_id, direction, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "move",
                   "statement_id": statement_id, "direction": direction}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def rename(self, source, statement_id, name, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "rename",
                   "statement_id": statement_id, "name": name}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def test_names_preserve_code_and_user_comments_through_move_and_remove(self):
        source = "macro.tap(10, 20, duration=.5)  # timing matters\r\nmacro.sleep(1)\r\n"
        named = self.rename(source, "statement/0", 'Collect "reward" 🎁')
        self.assert_structure_applied(source, named)
        changed = named["analysis"]["source"]
        self.assertIn("# timing matters", changed)
        self.assertEqual('Collect "reward" 🎁', named["analysis"]["statements"][0]["name"])
        moved = self.move(changed, "statement/0", 1)
        self.assert_structure_applied(changed, moved)
        self.assertEqual('Collect "reward" 🎁', moved["analysis"]["statements"][1]["name"])
        removed = self.rename(changed, "statement/0", "")
        self.assert_structure_applied(changed, removed)
        self.assertEqual(source, removed["analysis"]["source"])

    def test_names_survive_compound_children_edits_and_delete_with_the_owner(self):
        source = "if macro.find_image('start'):\n    macro.tap(10, 20)\nelse:\n    macro.sleep(1)\nmacro.report('done')\n"
        named = self.rename(source, "statement/0", "Start battle")
        self.assert_structure_applied(source, named)
        changed = named["analysis"]["source"]
        self.assertTrue(named["analysis"]["statements"][0]["can_delete"])
        child = self.rename(changed, "statement/0/body/0", "Confirm")
        self.assert_structure_applied(changed, child)
        deleted = self.delete(child["analysis"]["source"], "statement/0")
        self.assert_structure_applied(child["analysis"]["source"], deleted)
        self.assertNotIn("macrion-name", deleted["analysis"]["source"])
        self.assertIn("macro.report('done')", deleted["analysis"]["source"])
        tail = self.rename(changed, "statement/0/orelse/0", "Wait")
        deleted_tail = self.delete(tail["analysis"]["source"], "statement/0")
        self.assert_structure_applied(tail["analysis"]["source"], deleted_tail)
        self.assertNotIn("macrion-name", deleted_tail["analysis"]["source"])
        leaf = self.rename("macro.tap(10, 20)\n", "statement/0", "Tap reward")
        deleted_leaf = self.delete(leaf["analysis"]["source"], "statement/0")
        self.assert_structure_applied(leaf["analysis"]["source"], deleted_leaf)
        self.assertNotIn("macrion-name", deleted_leaf["analysis"]["source"])

    def test_naming_rejects_shared_lines_stale_edits_and_multiline_names(self):
        source = "macro.tap(1, 2)\n"
        for name in ("a\nb", "a" * 161):
            self.assertFalse(self.rename(source, "statement/0", name)["applied"])
        self.assertFalse(self.rename(source, "statement/0", "New", revision="stale")["applied"])
        shared = "macro.tap(1, 2); macro.sleep(1)\n"
        self.assertFalse(self.rename(shared, "statement/0", "New")["applied"])
        self.assertFalse(self.rename("if True: macro.tap(1, 2)\n", "statement/0", "New")["applied"])

    def test_multiline_gesture_name_and_nested_user_comments_are_preserved(self):
        source = "macro.tap(\n    10,  # coordinate\n    20,\n)\n"
        named = self.rename(source, "statement/0", "Target")
        self.assert_structure_applied(source, named)
        self.assertIn("# coordinate", named["analysis"]["source"])
        self.assertEqual("Target", named["analysis"]["statements"][0]["name"])
        self.assertFalse(named["analysis"]["statements"][0]["can_delete"])

    def replace_group_options(self, source, statement_id="statement/0", name="Updated", policy="cancel", **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "replace_execution_group_options",
                   "statement_id": statement_id, "name": name, "policy": policy}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def replace_matched_tap(self, source, statement_id, binding, alias=None, **overrides):
        request = {"revision": self.analyze(source)["revision"], "operation": "replace_tap_group_result",
                   "statement_id": statement_id, "binding": binding, "alias": alias}
        request.update(overrides)
        return json.loads(analyzer.apply_structure(source, json.dumps(request)))

    def assert_structure_applied(self, source, result):
        self.assertTrue(result["applied"], result["rejection"])
        self.assertTrue(result["analysis"]["valid"], result["analysis"]["diagnostics"])
        patch = result["source_patch"]
        self.assertEqual(patch["expected_text"], source_at(source, patch["span"]))
        encoded = source.encode("utf-16-le")
        reconstructed = (encoded[:patch["span"]["start"] * 2] + patch["replacement_text"].encode("utf-16-le") +
                         encoded[patch["span"]["end"] * 2:]).decode("utf-16-le")
        self.assertEqual(reconstructed, result["analysis"]["source"])

    def test_empty_and_comment_only_programs_support_visual_creation(self):
        for source in ("", "# 😀 keep this note", "# retained\r\n"):
            with self.subTest(source=source):
                analysis = self.analyze(source)
                self.assertTrue(analysis["root_block"]["can_insert"])
                self.assertEqual("statement", analysis["root_block"]["id"])
                self.assertNotIn("statements", analysis["root_block"])
                result = self.insert(source)
                self.assert_structure_applied(source, result)
                self.assertTrue(result["analysis"]["source"].startswith(source))
                self.assertEqual("Expr", result["analysis"]["statements"][0]["kind"])

    def test_nested_block_ids_allow_body_and_else_appends_without_reformatting(self):
        source = "if True:\n  pass  # body\nelse:\n  pass  # else\n# end\n"
        analysis = self.analyze(source)
        blocks = analysis["statements"][0]["blocks"]
        self.assertEqual(["statement/0/body", "statement/0/orelse"], [block["id"] for block in blocks])
        result = self.insert(source, "statement/0/body", {"kind": "delay", "seconds": 0.5})
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("  pass  # body\n", "  pass  # body\n  macro.sleep(0.5)\n"), result["analysis"]["source"])
        result = self.insert(source, "statement/0/orelse")
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("  pass  # else\n", "  pass  # else\n  macro.report('Added')\n"), result["analysis"]["source"])

    def test_typed_templates_create_conditions_repeat_function_call_and_routine(self):
        templates = (
            ({"kind": "if", "condition": {"kind": "boolean", "value": True}, "include_else": True}, "If"),
            ({"kind": "image_if", "target_id": "Ready button", "timeout_seconds": 3, "include_else": False}, "If"),
            ({"kind": "repeat", "count": 4}, "For"),
            ({"kind": "function", "name": "battle"}, "FunctionDef"),
            ({"kind": "call", "name": "battle"}, "Expr"),
            ({"kind": "start_routine", "name": "battle", "label": "Battle"}, "Expr"),
        )
        for template, kind in templates:
            with self.subTest(template=template):
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual(kind, result["analysis"]["statements"][0]["kind"])
        image = self.insert("", template=templates[1][0])["analysis"]["source"]
        self.assertEqual("if macro.wait_for(lambda: macro.detect_image('Ready button'), timeout=3):\n    pass\n", image)

    def test_image_execution_group_template_uses_one_with_and_a_fresh_match_guard(self):
        for policy in ("wait", "cancel", "concurrent"):
            with self.subTest(policy=policy):
                template = {"kind": "image_execution_group", "label": "Ready action", "policy": policy,
                            "target_id": "Ready button"}
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual(
                    "with macro.execution_group('Ready action', policy=" + repr(policy) +
                    ", entry_check=lambda: macro.detect_image('Ready button')) as _macrion_group_1:\n"
                    "    if _macrion_group_1.allowed:\n        pass\n",
                    result["analysis"]["source"],
                )
                self.assertEqual(["With"], [statement["kind"] for statement in result["analysis"]["statements"]])

    def test_execution_group_options_project_literal_names_policies_and_exact_call_only(self):
        fixtures = (
            ("with macro.execution_group('Battle'):\n    pass\n", "Battle", "wait"),
            ("with macro.execution_group(name='Battle', policy='cancel') as group:\n    pass\n", "Battle", "cancel"),
            ("with macro.execution_group('Battle', policy='concurrent', entry_check=lambda: ready(3)) as group:\n"
             "    if group.allowed:\n        pass\n", "Battle", "concurrent"),
            ("with macro.execution_group('Battle', entry_check=ready):\n    pass\n", "Battle", "wait"),
            ("with macro.execution_group('Battle', entry_check=None):\n    pass\n", "Battle", "wait"),
        )
        for source, name, policy in fixtures:
            with self.subTest(source=source):
                group = self.analyze(source)["statements"][0]["execution_group"]
                self.assertEqual(name, group["name"])
                self.assertEqual(policy, group["policy"])
                self.assertEqual(group["source_text"], source_at(source, group["span"]))
                self.assertTrue(group["source_text"].startswith("macro.execution_group("))
                self.assertNotIn(" as group", group["source_text"])
                self.assertNotIn("pass", group["source_text"])

    def test_execution_group_option_edit_preserves_binding_condition_comments_and_nested_body(self):
        source = ("# 😀 untouched\r\ndef battle():\r\n\twith macro.execution_group(\r\n"
                  "\t\tname = 'Battle',  # group name\r\n"
                  "\t\tentry_check=lambda: ready(points=3),  # fresh condition\r\n"
                  "\t\tpolicy = 'wait',  # admission\r\n\t) as group:  # binding\r\n"
                  "\t\tif group.allowed:\r\n\t\t\tmacro.report('go')  # retained\r\n"
                  "\t\telse:\r\n\t\t\tmacro.report('skip')\r\n")
        result = self.replace_group_options(source, "statement/0/body/0", "Popup ' 🙂", "concurrent")
        self.assert_structure_applied(source, result)
        expected = source.replace("'Battle'", repr("Popup ' 🙂")).replace("'wait'", "'concurrent'")
        self.assertEqual(expected, result["analysis"]["source"])
        group = result["analysis"]["statements"][0]["blocks"][0]["statements"][0]["execution_group"]
        self.assertEqual("Popup ' 🙂", group["name"])
        self.assertEqual("concurrent", group["policy"])

    def test_execution_group_edit_adds_omitted_policy_without_rebuilding_parentheses_or_comments(self):
        fixtures = (
            "with macro.execution_group(('Battle')) as group:\n    pass\n",
            "with macro.execution_group(name=('Battle'), entry_check=ready,) as group:\n    pass\n",
            "with macro.execution_group(\n    'Battle',  # name\n    entry_check=ready,  # fresh\n) as group:\n    pass\n",
            "with macro.execution_group(\n    'Battle'  # name\n) as group:\n    pass\n",
        )
        for source in fixtures:
            with self.subTest(source=source):
                result = self.replace_group_options(source, name="Battle")
                self.assert_structure_applied(source, result)
                changed = result["analysis"]["source"]
                self.assertEqual(source, changed.replace("policy='cancel'", "").replace(", )", ")"))
                self.assertEqual("cancel", result["analysis"]["statements"][0]["execution_group"]["policy"])

    def test_execution_group_unchanged_values_leave_all_original_spelling_and_default_policy_intact(self):
        fixtures = (
            "with macro.execution_group(\"Battle\") as group:\n    pass  # keep\n",
            "with macro.execution_group(name = ('Bat' 'tle'), policy = (\"wait\")):\n    pass\n",
        )
        for source in fixtures:
            with self.subTest(source=source):
                result = self.replace_group_options(source, name="Battle", policy="wait")
                self.assert_structure_applied(source, result)
                self.assertEqual(source, result["analysis"]["source"])
                self.assertEqual(result["source_patch"]["expected_text"], result["source_patch"]["replacement_text"])

    def test_execution_group_edit_refuses_dynamic_or_exotic_options_and_bindings(self):
        headers = (
            "macro.execution_group(label)", "macro.execution_group(f'Battle {count}')",
            "macro.execution_group('Battle', policy=policy)", "macro.execution_group('Battle', policy='priority')",
            "macro.execution_group('Battle', unknown=True)", "macro.execution_group(*names)",
            "macro.execution_group('Battle', **options)", "macro.execution_group('Battle', name='Duplicate')",
            "macro.execution_group()", "macro.execution_group('   ')",
            "macro.execution_group('Battle', entry_check=build_check())",
            "macro.execution_group('Battle', entry_check=lambda argument: argument)",
            "macro.execution_group('Battle'), another_context()",
            "macro.execution_group('Battle') as (first, second)",
            "macro.execution_group('Battle') as macro",
            "macro.execution_group(('Bat'  # keep name comment\n 'tle'))",
        )
        for header in headers:
            with self.subTest(header=header):
                source = "with " + header + ":\n    pass\n"
                self.assertIsNone(self.analyze(source)["statements"][0]["execution_group"])
                self.assert_rejected(source, self.replace_group_options(source))

    def test_execution_group_edits_reject_stale_ids_revision_and_invalid_options(self):
        source = "with macro.execution_group('Battle'):\n    pass\n"
        cases = (
            self.replace_group_options(source, revision="stale"),
            self.replace_group_options(source, statement_id="statement/0/body/0"),
            self.replace_group_options(source, name=""), self.replace_group_options(source, name="  \n"),
            self.replace_group_options(source, name=3), self.replace_group_options(source, policy="pause"),
            self.replace_group_options(source, policy=True),
        )
        for result in cases:
            self.assert_rejected(source, result)
            self.assertIsNone(result["source_patch"])

    def test_matched_tap_projection_requires_both_coordinates_from_one_guaranteed_current_match(self):
        header = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        ")
        call = "macro.tap(group.entry_result['x'], group.entry_result['y'], duration=0.2)"
        source = header + call + "\n"
        statement = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]["statements"][0]
        tap = statement["matched_tap"]
        self.assertEqual("group", tap["binding"])
        self.assertIsNone(tap["alias"])
        self.assertEqual(call, tap["source_text"])
        self.assertEqual(call, source_at(source, tap["span"]))
        calls = (
            "macro.tap(10, 20)", "macro.tap(group.entry_result['x'], group.entry_result['x'])",
            "macro.tap(group.entry_result['x'] + 1, group.entry_result['y'])",
            "macro.tap(group.entry_result['x'], other.entry_result['y'])",
            "macro.tap(group.entry_result['missing']['x'], group.entry_result['missing']['y'])",
            "macro.tap(group.entry_result['x'], group.entry_result['y'], *args)",
            "macro.tap(group.entry_result['x'], group.entry_result['y'], **options)",
        )
        for call in calls:
            with self.subTest(call=call):
                invalid = header + call + "\n"
                selected = list(statements_in(self.analyze(invalid)["statements"]))[-1]
                self.assertIsNone(selected["matched_tap"])
                self.assert_rejected(invalid, self.replace_matched_tap(invalid, selected["id"], "group"))

    def test_matched_tap_retarget_is_atomic_and_preserves_comments_duration_other_keywords_and_body(self):
        source = ("# 🙂 retain\r\nwith macro.execution_group('Together', entry_check=lambda: macro.check_images(\r\n"
                  "    {'a': {'target': 'ready'}, 'b': {'target': 'other'}}, lambda found: found['a'] and found['b'])) as group:\r\n"
                  "    if group.allowed:\r\n        macro.tap(\r\n"
                  "            (group.entry_result['a']['x']),  # x match\r\n"
                  "            group.entry_result['a']['y'],  # y match\r\n"
                  "            duration=macro.setting('hold'), extra=3,  # retained options\r\n"
                  "        )  # step\r\n        macro.report('finished')\r\n")
        identity = "statement/0/body/0/body/0"
        result = self.replace_matched_tap(source, identity, "group", "b")
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("group.entry_result['a']['x']", "group.entry_result['b']['x']").replace(
            "group.entry_result['a']['y']", "group.entry_result['b']['y']"), result["analysis"]["source"])
        selected = next(statement for statement in statements_in(result["analysis"]["statements"]) if statement["id"] == identity)
        self.assertEqual("b", selected["matched_tap"]["alias"])
        self.assertEqual(selected["matched_tap"]["span"], result["source_patch"]["span"])

    def test_matched_tap_retarget_can_switch_between_nested_bindings_and_single_or_batch_matches(self):
        source = ("with macro.execution_group('Outer', entry_check=lambda: macro.check_images(\n"
                  "    {'a': {'target': 'ready'}}, lambda found: found['a'])) as outer:\n"
                  "    if outer.allowed:\n"
                  "        with macro.execution_group('Inner', entry_check=lambda: macro.detect_text('start')) as inner:\n"
                  "            if inner.allowed:\n"
                  "                macro.tap(outer.entry_result['a']['x'], outer.entry_result['a']['y'], duration=0.2)\n")
        identity = "statement/0/body/0/body/0/body/0/body/0"
        result = self.replace_matched_tap(source, identity, "inner")
        self.assert_structure_applied(source, result)
        expected = source.replace("outer.entry_result['a']['x']", "inner.entry_result['x']").replace(
            "outer.entry_result['a']['y']", "inner.entry_result['y']")
        self.assertEqual(expected, result["analysis"]["source"])
        restored = self.replace_matched_tap(expected, identity, "outer", "a")
        self.assert_structure_applied(expected, restored)
        self.assertEqual(source, restored["analysis"]["source"])

    def test_matched_tap_unchanged_match_preserves_exact_authored_quotes_and_parentheses(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        macro.tap((group.entry_result)[\"x\"], ((group.entry_result))[\"y\"], duration = .2)\n")
        result = self.replace_matched_tap(source, "statement/0/body/0/body/0", "group")
        self.assert_structure_applied(source, result)
        self.assertEqual(source, result["analysis"]["source"])

    def test_matched_tap_rejects_unavailable_matches_comments_inside_coordinates_and_stale_authority(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        macro.tap(group.entry_result['x'], group.entry_result['y'])\n")
        identity = "statement/0/body/0/body/0"
        fixtures = (
            self.replace_matched_tap(source, identity, "other"), self.replace_matched_tap(source, identity, "group", "missing"),
            self.replace_matched_tap(source, identity, "group", ""), self.replace_matched_tap(source, identity, "group", 3),
            self.replace_matched_tap(source, identity, "group", revision="stale"),
            self.replace_matched_tap(source, "statement/0/body/0", "group"),
        )
        for result in fixtures:
            self.assert_rejected(source, result)
        commented = source.replace("group.entry_result['x']", "group.entry_result[\n            'x'  # interior\n        ]")
        self.assertIsNone(list(statements_in(self.analyze(commented)["statements"]))[-1]["matched_tap"])
        self.assert_rejected(commented, self.replace_matched_tap(commented, identity, "group"))
        for changed in (source.replace("if group.allowed:", "if other_condition:"),
                        source.replace("if group.allowed:", "if group.allowed:").replace(
                            "        macro.tap", "        group = other\n        macro.tap")):
            with self.subTest(source=changed):
                selected = list(statements_in(self.analyze(changed)["statements"]))[-1]
                self.assertIsNone(selected["matched_tap"])
                self.assert_rejected(changed, self.replace_matched_tap(changed, selected["id"], "group"))

    def test_value_execution_group_template_accepts_immediate_conditions_and_parameterized_helpers(self):
        fixtures = (
            ({"kind": "image_check", "target_id": "ready"}, "macro.detect_image('ready')"),
            ({"kind": "color_check", "target_id": "green"}, "macro.detect_color('green')"),
            ({"kind": "text_check", "target_id": "start"}, "macro.detect_text('start')"),
            ({"kind": "function_call", "name": "ready", "arguments": [
                {"value": {"kind": "setting", "key": "points"}},
                {"name": "limit", "value": {"kind": "int", "value": 2}}]}, "ready(macro.setting('points'), limit=2)"),
        )
        for condition, predicate in fixtures:
            with self.subTest(condition=condition):
                template = {"kind": "value_execution_group", "label": "Ready", "policy": "cancel", "condition": condition}
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual("with macro.execution_group('Ready', policy='cancel', entry_check=lambda: " +
                    predicate + ") as _macrion_group_1:\n    if _macrion_group_1.allowed:\n        pass\n", result["analysis"]["source"])

    def test_value_execution_group_template_plain_none_and_batch_conditions_share_existing_behavior(self):
        for condition in (None, {"kind": "none"}):
            result = self.insert("", template={"kind": "value_execution_group", "label": "Battle", "policy": "wait",
                                              "condition": condition})
            self.assert_structure_applied("", result)
            self.assertEqual("with macro.execution_group('Battle', policy='wait') as _macrion_group_1:\n    pass\n",
                             result["analysis"]["source"])
        condition = {"kind": "images_check", "condition": {"kind": "image", "alias": "button", "target_id": "ready"}}
        result = self.insert("", template={"kind": "value_execution_group", "label": "Battle", "policy": "wait",
                                          "condition": condition})
        self.assert_structure_applied("", result)
        group = result["analysis"]["statements"][0]
        self.assertEqual("images_check", self.expression(result["analysis"],
            source_at(result["analysis"]["source"], group["expressions"][0]["span"]))["value"]["kind"])

    def test_value_execution_group_template_rejects_bounded_waits_arbitrary_expressions_and_malformed_none(self):
        conditions = (
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 3},
            {"kind": "bool", "value": True}, {"kind": "reference", "name": "ready"},
            {"kind": "none", "unexpected": 3}, {"kind": "function_call", "name": "macro"},
        )
        for condition in conditions:
            with self.subTest(condition=condition):
                self.assert_rejected("", self.insert("", template={"kind": "value_execution_group", "label": "Battle",
                                                                    "policy": "wait", "condition": condition}))

    def test_execution_group_templates_do_not_require_a_screen_condition_or_guard(self):
        for policy in ("wait", "cancel", "concurrent"):
            with self.subTest(policy=policy):
                template = {"kind": "execution_group", "label": "Battle actions", "policy": policy}
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual("with macro.execution_group('Battle actions', policy=" + repr(policy) +
                                 ") as _macrion_group_1:\n    pass\n", result["analysis"]["source"])
                group = result["analysis"]["statements"][0]
                self.assertEqual("With", group["kind"])
                self.assertEqual(["Pass"], [child["kind"] for child in group["blocks"][0]["statements"]])
                self.assertEqual([], group["blocks"][0]["image_results"])
                self.assert_rejected(result["analysis"]["source"], self.insert(
                    result["analysis"]["source"], "statement/0/body",
                    {"kind": "tap_group_result", "binding": "_macrion_group_1"}))

    def test_plain_and_screen_groups_share_fresh_names_without_overwriting_authored_identifiers(self):
        source = ("_macrion_group_1 = 99\n"
                  "def existing(_ｍａｃｒｉｏｎ_ｇｒｏｕｐ_２):\n    pass\n")
        plain = self.insert(source, template={"kind": "execution_group", "label": "Outer", "policy": "wait"})
        self.assert_structure_applied(source, plain)
        self.assertIn("as _macrion_group_3:", plain["analysis"]["source"])
        nested = self.insert(plain["analysis"]["source"], "statement/2/body", {
            "kind": "image_execution_group", "label": "Inner", "policy": "wait", "target_id": "ready"})
        self.assert_structure_applied(plain["analysis"]["source"], nested)
        self.assertIn("as _macrion_group_4:", nested["analysis"]["source"])
        next_group = self.insert(nested["analysis"]["source"], template={
            "kind": "execution_group", "label": "Next", "policy": "concurrent"})
        self.assert_structure_applied(nested["analysis"]["source"], next_group)
        self.assertIn("as _macrion_group_5:", next_group["analysis"]["source"])

    def test_cancellation_handler_projects_nested_try_and_only_the_group_cancellation_exception(self):
        source = "def battle():\n    if True:\n        pass  # retained\n"
        result = self.insert(source, "statement/0/body/0/body", {"kind": "cancellation_handler"})
        self.assert_structure_applied(source, result)
        expected = source + "        try:\n            pass\n        except macro.GroupCancelled:\n            pass\n"
        self.assertEqual(expected, result["analysis"]["source"])
        branch = result["analysis"]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        handler = branch["statements"][1]
        self.assertEqual("Try", handler["kind"])
        self.assertEqual(["Body", "Except macro.GroupCancelled"], [block["label"] for block in handler["blocks"]])
        self.assertEqual(["statement/0/body/0/body/1/body", "statement/0/body/0/body/1/handler/0"],
                         [block["id"] for block in handler["blocks"]])
        for block in handler["blocks"]:
            with self.subTest(block=block["id"]):
                inserted = self.insert(expected, block["id"], {"kind": "report", "text": "Recovery"})
                self.assert_structure_applied(expected, inserted)
                self.assertEqual(1, inserted["analysis"]["source"].count("macro.report('Recovery')"))
        nested = self.insert(expected, handler["blocks"][0]["id"], {"kind": "cancellation_handler"})
        self.assert_structure_applied(expected, nested)
        self.assertEqual(2, nested["analysis"]["source"].count("except macro.GroupCancelled:"))

    def test_parallel_template_uses_a_function_reference_with_normalized_identifier_and_literal_label(self):
        source = "# Keep the author's function and formatting.\ndef K():\n    pass\n"
        label = "Attack ' loop\n🙂; evil()"
        result = self.insert(source, template={"kind": "parallel", "name": "Ｋ", "label": label})
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "macro.parallel(" + repr(label) + ", K)\n", result["analysis"]["source"])
        self.assertEqual(label, result["analysis"]["statements"][-1]["fields"][0]["display_value"])
        # Like Call and Start routine, insertion does not speculate about runtime scope or function lookup.
        missing = self.insert("", template={"kind": "parallel", "name": "later_function", "label": "Owned work"})
        self.assert_structure_applied("", missing)
        self.assertEqual("macro.parallel('Owned work', later_function)\n", missing["analysis"]["source"])

    def test_stop_macro_template_can_be_inserted_in_nested_control_flow_without_return_or_exit(self):
        source = "def watcher():\n    if True:\n        pass\n    else:\n        pass\n"
        result = self.insert(source, "statement/0/body/0/orelse", {"kind": "stop_macro"})
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "        macro.stop_macro()\n", result["analysis"]["source"])
        stop = result["analysis"]["statements"][0]["blocks"][0]["statements"][0]["blocks"][1]["statements"][-1]
        self.assertEqual("Expr", stop["kind"])
        self.assertEqual([], stop["fields"])
        global_stop = self.insert("", template={"kind": "stop_macro"})
        self.assert_structure_applied("", global_stop)
        self.assertEqual("macro.stop_macro()\n", global_stop["analysis"]["source"])

    def test_lifecycle_templates_preserve_surrounding_comments_crlf_tabs_and_unicode(self):
        source = "# 😀 café\r\ndef battle():\r\n\tmacro.report('keep')"
        templates = (
            ({"kind": "execution_group", "label": "'); evil(); # 😀", "policy": "wait"},
             "with macro.execution_group(\"'); evil(); # 😀\", policy='wait') as _macrion_group_1:\n    pass"),
            ({"kind": "cancellation_handler"}, "try:\n    pass\nexcept macro.GroupCancelled:\n    pass"),
            ({"kind": "parallel", "name": "battle", "label": "Attack"}, "macro.parallel('Attack', battle)"),
            ({"kind": "stop_macro"}, "macro.stop_macro()"),
        )
        for template, generated in templates:
            with self.subTest(template=template):
                result = self.insert(source, "statement/0/body", template)
                self.assert_structure_applied(source, result)
                indented = "\r\n".join("\t" + line.replace("    ", "\t", 1) for line in generated.split("\n"))
                self.assertEqual(source + "\r\n" + indented + "\r\n", result["analysis"]["source"])
                self.assertEqual(utf16_length(source), result["source_patch"]["span"]["start"])

    def test_lifecycle_templates_reject_unexpected_fields_invalid_policy_and_identifier_injection(self):
        templates = (
            {"kind": "execution_group", "label": "Battle", "policy": "priority"},
            {"kind": "execution_group", "label": "Battle", "policy": "wait'); evil(); #"},
            {"kind": "execution_group", "label": "Battle", "policy": True},
            {"kind": "execution_group", "label": "", "policy": "wait"},
            {"kind": "execution_group", "label": 3, "policy": "wait"},
            {"kind": "execution_group", "label": "Battle", "policy": "wait", "target_id": "ready"},
            {"kind": "execution_group", "label": "Battle"},
            {"kind": "cancellation_handler", "exception": "BaseException"},
            {"kind": "cancellation_handler", "source": "evil()"},
            {"kind": "stop_macro", "target": "other"},
            {"kind": "parallel", "name": "battle(); evil()", "label": "Attack"},
            {"kind": "parallel", "name": "macro", "label": "Attack"},
            {"kind": "parallel", "name": "ｍａｃｒｏ", "label": "Attack"},
            {"kind": "parallel", "name": "if", "label": "Attack"},
            {"kind": "parallel", "name": "battle", "label": ""},
            {"kind": "parallel", "name": "battle", "label": False},
            {"kind": "parallel", "name": "battle", "label": "Attack", "detached": True},
        )
        source = "# Remains exact.\nraise RuntimeError('must never execute')\n"
        for template in templates:
            with self.subTest(template=template):
                self.assert_rejected(source, self.insert(source, template=template))

    def test_fresh_group_names_do_not_overwrite_authored_normalized_identifiers(self):
        source = ("_macrion_group_1 = 99\nfrom package import thing as _macrion_group_2\n"
                  "def existing(_ｍａｃｒｉｏｎ_ｇｒｏｕｐ_３):\n    pass\n")
        template = {"kind": "image_execution_group", "label": "Ready", "policy": "wait", "target_id": "ready"}
        result = self.insert(source, template=template)
        self.assert_structure_applied(source, result)
        self.assertIn("as _macrion_group_4:", result["analysis"]["source"])
        second = self.insert(result["analysis"]["source"], template=template)
        self.assert_structure_applied(result["analysis"]["source"], second)
        self.assertIn("as _macrion_group_5:", second["analysis"]["source"])

    def test_shared_visual_values_generate_signed_literals_without_changing_python_types(self):
        cases = (
            ({"kind": "bool", "value": False}, "False"),
            ({"kind": "int", "value": -9223372036854775808}, "-9223372036854775808"),
            ({"kind": "int", "value": 9223372036854775807}, "9223372036854775807"),
            ({"kind": "decimal", "value": -2.5}, "-2.5"),
            ({"kind": "decimal", "value": 2}, "2.0"),
            ({"kind": "text", "value": ""}, "''"),
            ({"kind": "text", "value": "😀 café\n'quoted'"}, repr("😀 café\n'quoted'")),
        )
        for value, expression in cases:
            with self.subTest(value=value):
                result = self.insert("", template={"kind": "assign", "name": "value", "value": value})
                self.assert_structure_applied("", result)
                self.assertEqual("value = " + expression + "\n", result["analysis"]["source"])

    def test_function_parameters_and_literal_defaults_preserve_source_and_normalize_identifiers(self):
        source = "# 😀 unchanged\r\nvalue  =  3  # retain\r\n"
        parameters = [
            {"name": "K"}, {"name": "empty", "default": {"kind": "none"}},
            {"name": "enabled", "default": {"kind": "bool", "value": False}},
            {"name": "count", "default": {"kind": "int", "value": -7}},
            {"name": "ratio", "default": {"kind": "decimal", "value": 2}},
            {"name": "text", "default": {"kind": "text", "value": "'); evil(); #\n🙂"}},
        ]
        result = self.insert(source, template={"kind": "function", "name": "battle", "parameters": parameters})
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "def battle(K, empty=None, enabled=False, count=-7, ratio=2.0, text=" +
                         repr(parameters[-1]["default"]["value"]) + "):\r\n    pass\r\n", result["analysis"]["source"])
        self.assertTrue(result["analysis"]["statements"][1]["blocks"][0]["can_return"])

    def test_function_defaults_are_ordinary_expressions_and_analysis_never_evaluates_them(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "never-run"
            source = "def create_marker():\n    __import__('pathlib').Path(" + repr(str(marker)) + ").touch()\n"
            template = {"kind": "function", "name": "battle", "parameters": [
                {"name": "chosen", "default": {"kind": "setting", "key": "battle_count"}},
                {"name": "result", "default": {"kind": "function_call", "name": "create_marker"}},
            ]}
            result = self.insert(source, template=template)
            self.assert_structure_applied(source, result)
            self.assertEqual(source + "def battle(chosen=macro.setting('battle_count'), result=create_marker()):\n    pass\n",
                             result["analysis"]["source"])
            self.assertFalse(marker.exists())

    def test_function_calls_nested_values_and_launch_arguments_generate_regular_python(self):
        arguments = [
            {"value": {"kind": "function_call", "name": "choose", "arguments": [
                {"value": {"kind": "setting", "key": "count"}},
                {"name": "fallback", "value": {"kind": "none"}},
            ]}},
            {"name": "K", "value": {"kind": "reference", "name": "observed"}},
            {"name": "name", "value": {"kind": "text", "value": "'); evil(); #\n🙂"}},
            {"name": "function", "value": {"kind": "bool", "value": True}},
        ]
        expected = "choose(macro.setting('count'), fallback=None), K=observed, name=" + repr(arguments[2]["value"]["value"]) + ", function=True"
        value = {"kind": "function_call", "name": "battle", "arguments": arguments}
        cases = (
            ({"kind": "call", "name": "battle", "arguments": arguments}, "battle(" + expected + ")"),
            ({"kind": "assign", "name": "result", "value": value}, "result = battle(" + expected + ")"),
            ({"kind": "report_value", "value": value}, "macro.report(battle(" + expected + "))"),
            ({"kind": "value_if", "value": value, "include_else": False}, "if battle(" + expected + "):\n    pass"),
            ({"kind": "start_routine", "name": "battle", "label": "Battle", "arguments": arguments},
             "macro.start_routine('Battle', battle, " + expected + ")"),
            ({"kind": "parallel", "name": "battle", "label": "Attack", "arguments": arguments},
             "macro.parallel('Attack', battle, " + expected + ")"),
        )
        for template, generated in cases:
            with self.subTest(template=template):
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual(generated + "\n", result["analysis"]["source"])

    def test_function_argument_validation_rejects_ambiguous_order_names_and_unknown_fields(self):
        literal = {"kind": "int", "value": 7}
        invalid = (
            None, "arguments", {}, [None], [{"value": literal, "name": None}],
            [{"value": literal, "name": "x"}, {"value": literal}],
            [{"value": literal, "name": "K"}, {"value": literal, "name": "K"}],
            [{"value": literal, "name": "if"}], [{"value": literal, "name": "ｍａｃｒｏ"}],
            [{"value": literal, "name": "x); evil(); #"}], [{"name": "x"}],
            [{"value": literal, "source": "evil()"}], [{"value": {"kind": "none", "value": None}}],
            [{"value": {"kind": "function_call", "name": "obj.method"}}],
            [{"value": {"kind": "function_call", "name": "macro"}}],
        )
        source = "# exact\nvalue  =  3\n"
        for arguments in invalid:
            for kind in ("call", "start_routine", "parallel"):
                template = {"kind": kind, "name": "battle", "arguments": arguments}
                if kind != "call":
                    template["label"] = "Battle"
                with self.subTest(arguments=arguments, kind=kind):
                    self.assert_rejected(source, self.insert(source, template=template))

    def test_function_parameter_validation_rejects_duplicate_names_misordered_defaults_and_code(self):
        invalid = (
            None, "parameters", {}, [None], [{"name": "x", "default": None}],
            [{"name": "K"}, {"name": "K"}],
            [{"name": "x", "default": {"kind": "none"}}, {"name": "required"}],
            [{"name": "if"}], [{"name": "ｍａｃｒｏ"}], [{"name": "x); evil(); #"}],
            [{"name": "x", "type": "int"}], [{"default": {"kind": "int", "value": 7}}],
            [{"name": "x", "default": {"kind": "code", "source": "evil()"}}],
        )
        source = "# retained\npass\n"
        for parameters in invalid:
            with self.subTest(parameters=parameters):
                self.assert_rejected(source, self.insert(source, template={"kind": "function", "name": "battle", "parameters": parameters}))

    def test_return_context_follows_sync_functions_and_resets_for_nested_classes_and_async_functions(self):
        source = ("def battle():\n"
                  "    if True:\n        pass\n    else:\n        pass\n"
                  "    try:\n        pass\n    except Exception:\n        pass\n    finally:\n        pass\n"
                  "    class Nested:\n        if True:\n            pass\n        def method(self):\n            pass\n"
                  "    async def async_nested():\n        pass\n"
                  "    match 1:\n        case 1:\n            pass\n")
        analysis = self.analyze(source)
        body = analysis["statements"][0]["blocks"][0]
        self.assertFalse(analysis["root_block"]["can_return"])
        self.assertTrue(body["can_return"])
        for statement in body["statements"][:2]:
            for block in statement["blocks"]:
                self.assertTrue(block["can_return"])
                self.assert_structure_applied(source, self.insert(source, block["id"], {"kind": "return"}))
        nested_class = body["statements"][2]["blocks"][0]
        self.assertFalse(nested_class["can_return"])
        self.assertFalse(nested_class["statements"][0]["blocks"][0]["can_return"])
        self.assertTrue(nested_class["statements"][1]["blocks"][0]["can_return"])
        async_body = body["statements"][3]["blocks"][0]
        self.assertFalse(async_body["can_return"])
        self.assertTrue(body["statements"][4]["blocks"][0]["can_return"])
        for block in (analysis["root_block"], nested_class, nested_class["statements"][0]["blocks"][0], async_body):
            self.assert_rejected(source, self.insert(source, block["id"], {"kind": "return", "value": {"kind": "none"}}))

    def test_return_supports_bare_none_and_nested_call_values_without_reformatting(self):
        source = "# 😀 keep\r\ndef battle():\r\n\tpass  # unchanged\r\n"
        cases = (
            ({"kind": "return"}, "return"),
            ({"kind": "return", "value": {"kind": "none"}}, "return None"),
            ({"kind": "return", "value": {"kind": "function_call", "name": "choose", "arguments": [
                {"value": {"kind": "setting", "key": "count"}}]}}, "return choose(macro.setting('count'))"),
        )
        for template, generated in cases:
            with self.subTest(template=template):
                result = self.insert(source, "statement/0/body", template)
                self.assert_structure_applied(source, result)
                self.assertEqual(source + "\t" + generated + "\r\n", result["analysis"]["source"])
        self.assert_rejected(source, self.insert(source, "statement/0/body", {"kind": "return", "value": None}))

    def test_function_values_and_lists_enforce_exact_bounded_input_limits(self):
        leaf = {"kind": "none"}
        valid_depth = leaf
        for _ in range(7):
            valid_depth = {"kind": "function_call", "name": "choose", "arguments": [{"value": valid_depth}]}
        self.assert_structure_applied("", self.insert("", template={"kind": "assign", "name": "result", "value": valid_depth}))
        too_deep = {"kind": "function_call", "name": "choose", "arguments": [{"value": valid_depth}]}
        self.assert_rejected("", self.insert("", template={"kind": "assign", "name": "result", "value": too_deep}))
        for count in (63, 64, 65):
            arguments = [{"value": leaf} for _ in range(count)]
            result = self.insert("", template={"kind": "call", "name": "choose", "arguments": arguments})
            if count == 63:
                self.assert_structure_applied("", result)
            else:
                self.assert_rejected("", result)
            launched = self.insert("", template={"kind": "parallel", "name": "choose", "label": "Choose", "arguments": arguments})
            if count <= 64:
                self.assert_structure_applied("", launched)
            else:
                self.assert_rejected("", launched)
        for count in (64, 65):
            parameters = [{"name": "p" + str(index), "default": leaf} for index in range(count)]
            result = self.insert("", template={"kind": "function", "name": "choose", "parameters": parameters})
            if count == 64:
                self.assert_structure_applied("", result)
            else:
                self.assert_rejected("", result)

    def test_existing_zero_argument_source_and_unrestricted_handwritten_python_remain_preserved(self):
        for template, generated in (
            ({"kind": "function", "name": "battle", "parameters": []}, "def battle():\n    pass\n"),
            ({"kind": "call", "name": "battle", "arguments": []}, "battle()\n"),
            ({"kind": "start_routine", "name": "battle", "label": "Battle", "arguments": []}, "macro.start_routine('Battle', battle)\n"),
            ({"kind": "parallel", "name": "battle", "label": "Battle", "arguments": []}, "macro.parallel('Battle', battle)\n"),
            ({"kind": "assign", "name": "result", "value": {"kind": "function_call", "name": "battle"}}, "result = battle()\n"),
        ):
            result = self.insert("", template=template)
            self.assert_structure_applied("", result)
            self.assertEqual(generated, result["analysis"]["source"])
        source = ("class Gameplay:\n    def run(self, /, *args, chosen=None, **kwargs):\n"
                  "        return lambda x: (x, args, kwargs)\n"
                  "async def watcher():\n    return 7\n")
        result = self.insert(source)
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "macro.report('Added')\n", result["analysis"]["source"])

    def test_shared_detection_values_keep_immediate_and_waited_checks_on_the_existing_api(self):
        cases = (
            ({"kind": "image_check", "target_id": "ready"}, "macro.detect_image('ready')"),
            ({"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5.5},
             "macro.wait_for(lambda: macro.detect_image('ready'), timeout=5.5)"),
            ({"kind": "image_wait", "target_id": "ready", "timeout_seconds": 0},
             "macro.wait_for(lambda: macro.detect_image('ready'), timeout=0)"),
            ({"kind": "setting", "key": "reward_toggle"}, "macro.setting('reward_toggle')"),
        )
        for value, expression in cases:
            with self.subTest(value=value):
                result = self.insert("", template={"kind": "assign", "name": "observed", "value": value})
                self.assert_structure_applied("", result)
                self.assertEqual("observed = " + expression + "\n", result["analysis"]["source"])

    def test_combined_conditions_generate_nested_python_with_one_group_timeout(self):
        image = lambda alias, target: {"kind": "image", "alias": alias, "target_id": target}
        condition = {"kind": "all", "children": [image("ready", "ready target"),
                     {"kind": "any", "children": [image("start", "start target"),
                      {"kind": "not", "child": {**image("done", "done target"), "threshold": 7}}]}]}
        check = ("macro.check_images({'ready': {'target': 'ready target'}, 'start': {'target': 'start target'}, "
                 "'done': {'target': 'done target', 'threshold': 7}}, "
                 "lambda found: (found['ready'] and (found['start'] or (not found['done']))))")
        cases = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_check", "condition": condition}},
             "observed = " + check + "\n"),
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_wait", "condition": condition, "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: " + check + ", timeout=5)\n"),
            ({"kind": "images_if", "condition": condition, "timeout_seconds": 0.5, "include_else": True},
             "if macro.wait_for(lambda: " + check + ", timeout=0.5):\n    pass\nelse:\n    pass\n"),
        )
        for template, expected in cases:
            with self.subTest(template=template):
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual(expected, result["analysis"]["source"])
                self.assertLessEqual(result["analysis"]["source"].count("timeout="), 1)

    def test_combined_insert_preserves_source_and_quotes_aliases_targets_and_labels(self):
        alias, target = "'); evil(); #\n😀", 'quoted "target"\n🙂'
        condition = {"kind": "image", "alias": alias, "target_id": target}
        source = "# 😀 exact formatting\r\ndef battle():\r\n\tpass  # keep\r\n"
        template = {"kind": "images_execution_group", "label": "'); evil(); #\n🙂", "policy": "cancel", "condition": condition}
        result = self.insert(source, "statement/0/body", template)
        self.assert_structure_applied(source, result)
        generated = result["analysis"]["source"]
        self.assertTrue(generated.startswith(source))
        self.assertIn("macro.check_images(" + repr({alias: {"target": target}}), generated)
        allowed = result["analysis"]["statements"][0]["blocks"][0]["statements"][1]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual(alias, allowed["image_results"][0]["alias"])
        tapped = self.insert(generated, allowed["id"], {"kind": "tap_group_result", "binding": "_macrion_group_1", "alias": alias})
        self.assert_structure_applied(generated, tapped)
        self.assertIn("_macrion_group_1.entry_result[" + repr(alias) + "]['x']", tapped["analysis"]["source"])

    def test_combined_condition_validation_rejects_unknown_empty_duplicate_and_oversized_trees(self):
        image = {"kind": "image", "alias": "ready", "target_id": "ready"}
        deep = image
        for _ in range(8):
            deep = {"kind": "not", "child": deep}
        invalid = (
            None, [], {}, {"kind": "code", "source": "evil()"},
            {"kind": "all", "children": []}, {"kind": "any", "children": []},
            {"kind": "all", "children": "ready"}, {"kind": "not"},
            {"kind": "not", "child": image, "timeout_seconds": 5},
            {"kind": "all", "children": [image, image]},
            {**image, "alias": ""}, {**image, "alias": False}, {**image, "target_id": ""},
            {**image, "threshold": True}, {**image, "threshold": 1.0}, {**image, "threshold": 0},
            {**image, "threshold": 21}, {**image, "threshold": None}, {**image, "source": "evil()"},
            deep, {"kind": "all", "children": [{**image, "alias": str(index)} for index in range(64)]},
        )
        source = "# preserve\nvalue  =  3\n"
        for condition in invalid:
            with self.subTest(condition=condition):
                self.assert_rejected(source, self.insert(source, template={"kind": "images_if", "condition": condition,
                                                                         "timeout_seconds": 5, "include_else": True}))

    def test_combined_condition_limits_accept_exact_depth_and_node_boundaries(self):
        image = {"kind": "image", "alias": "ready", "target_id": "ready"}
        deep = image
        for _ in range(7):
            deep = {"kind": "not", "child": deep}
        for condition in (deep, {"kind": "all", "children": [{**image, "alias": str(index)} for index in range(63)]}):
            result = self.insert("", template={"kind": "assign", "name": "observed", "value": {
                "kind": "images_check", "condition": condition}})
            self.assert_structure_applied("", result)

    def test_color_forms_use_normal_python_detection_with_safe_optional_overrides(self):
        target = "color ' target\n🙂; evil()"
        region = {"left": 2, "top": 3, "right": 20, "bottom": 30}
        source = "# 😀 exact\r\ndef routine():\r\n\tpass  # retain\r\n"
        for options in ({}, {"threshold": 7, "region": region}):
            check = "macro.detect_color(" + repr(target)
            if options:
                check += ", threshold=7, region=" + repr(region)
            check += ")"
            cases = (
                ({"kind": "assign", "name": "observed", "value": {"kind": "color_check", "target_id": target, **options}},
                 "observed = " + check),
                ({"kind": "assign", "name": "observed", "value": {"kind": "color_wait", "target_id": target,
                                                                         "timeout_seconds": 5, **options}},
                 "observed = macro.wait_for(lambda: " + check + ", timeout=5)"),
                ({"kind": "color_if", "target_id": target, "timeout_seconds": 0, "include_else": False, **options},
                 "if macro.wait_for(lambda: " + check + ", timeout=0):"),
                ({"kind": "color_execution_group", "target_id": target, "label": "Color action", "policy": "wait", **options},
                 "with macro.execution_group('Color action', policy='wait', entry_check=lambda: " + check + ") as _macrion_group_1:"),
            )
            for template, expected in cases:
                with self.subTest(template=template):
                    result = self.insert(source, "statement/0/body", template)
                    self.assert_structure_applied(source, result)
                    generated = result["analysis"]["source"]
                    self.assertTrue(generated.startswith(source))
                    self.assertIn("\t" + expected + "\r\n", generated)
                    self.assertEqual(1, generated.count("macro.detect_color("))

    def test_text_forms_quote_owned_ids_and_preserve_surrounding_exact_source(self):
        target = "text ' target\n🙂; evil()"
        region = {"left": 2, "top": 3, "right": 20, "bottom": 30}
        source = "# 😀 exact\r\ndef routine():\r\n\tpass  # retain\r\n"
        for options in ({}, {"min_similarity": 90, "region": region}):
            check = "macro.detect_text(" + repr(target)
            if options:
                check += ", min_similarity=90, region=" + repr(region)
            check += ")"
            cases = (
                ({"kind": "assign", "name": "observed", "value": {"kind": "text_check", "target_id": target, **options}},
                 "observed = " + check),
                ({"kind": "assign", "name": "observed", "value": {"kind": "text_wait", "target_id": target,
                                                                         "timeout_seconds": 5, **options}},
                 "observed = macro.wait_for(lambda: " + check + ", timeout=5)"),
                ({"kind": "text_if", "target_id": target, "timeout_seconds": 0, "include_else": False, **options},
                 "if macro.wait_for(lambda: " + check + ", timeout=0):"),
                ({"kind": "text_execution_group", "target_id": target, "label": "Text action", "policy": "wait", **options},
                 "with macro.execution_group('Text action', policy='wait', entry_check=lambda: " + check + ") as _macrion_group_1:"),
            )
            for template, expected in cases:
                with self.subTest(template=template):
                    result = self.insert(source, "statement/0/body", template)
                    self.assert_structure_applied(source, result)
                    generated = result["analysis"]["source"]
                    self.assertTrue(generated.startswith(source))
                    self.assertIn("\t" + expected + "\r\n", generated)
                    self.assertEqual(1, generated.count("macro.detect_text("))
                    self.assertNotIn("threshold=", generated)

    def test_text_mixed_conditions_and_function_arguments_render_one_screen_observation(self):
        region = {"left": 2, "top": 3, "right": 20, "bottom": 30}
        condition = {"kind": "all", "children": [
            {"kind": "image", "alias": "ready", "target_id": "ready image", "threshold": 7},
            {"kind": "any", "children": [
                {"kind": "text", "alias": "label", "target_id": "start label", "min_similarity": 90, "region": region},
                {"kind": "not", "child": {"kind": "color", "alias": "red", "target_id": "red pixel"}},
            ]},
        ]}
        check = ("macro.check_screen({'ready': {'kind': 'image', 'target': 'ready image', 'threshold': 7}, "
                 "'label': {'kind': 'text', 'target': 'start label', 'min_similarity': 90, 'region': " + repr(region) +
                 "}, 'red': {'kind': 'color', 'target': 'red pixel'}}, "
                 "lambda found: (found['ready'] and (found['label'] or (not found['red']))))")
        cases = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_check", "condition": condition}},
             "observed = " + check + "\n"),
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_wait", "condition": condition, "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: " + check + ", timeout=5)\n"),
            ({"kind": "images_if", "condition": condition, "timeout_seconds": 0.5, "include_else": True},
             "if macro.wait_for(lambda: " + check + ", timeout=0.5):\n    pass\nelse:\n    pass\n"),
            ({"kind": "images_execution_group", "condition": condition, "label": "Together", "policy": "cancel"},
             "with macro.execution_group('Together', policy='cancel', entry_check=lambda: " + check +
             ") as _macrion_group_1:\n    if _macrion_group_1.allowed:\n        pass\n"),
            ({"kind": "call", "name": "decide", "arguments": [{"value": {"kind": "images_check", "condition": condition}}]},
             "decide(" + check + ")\n"),
        )
        for template, expected in cases:
            with self.subTest(template=template):
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual(expected, result["analysis"]["source"])
                self.assertEqual(1, expected.count("macro.check_screen("))
                self.assertLessEqual(expected.count("timeout="), 1)
        text = {"kind": "text_check", "target_id": "start", "min_similarity": 80}
        wait = {"kind": "text_wait", "target_id": "done", "timeout_seconds": 5, "min_similarity": 95}
        result = self.insert("", template={"kind": "assign", "name": "answer", "value": {"kind": "function_call", "name": "decide",
                                                                                             "arguments": [{"value": text}, {"name": "next", "value": wait}]}})
        self.assert_structure_applied("", result)
        self.assertEqual("answer = decide(macro.detect_text('start', min_similarity=80), "
                         "next=macro.wait_for(lambda: macro.detect_text('done', min_similarity=95), timeout=5))\n",
                         result["analysis"]["source"])

    def test_text_options_are_kind_specific_and_bound_visual_values_without_executing_source(self):
        text = {"kind": "text", "alias": "label", "target_id": "start"}
        for similarity in (True, False, 80.0, 79, 96, None, "90", "90); evil(); #"):
            for template in (
                {"kind": "assign", "name": "seen", "value": {"kind": "text_check", "target_id": "start", "min_similarity": similarity}},
                {"kind": "assign", "name": "seen", "value": {"kind": "text_wait", "target_id": "start", "timeout_seconds": 5, "min_similarity": similarity}},
                {"kind": "text_if", "target_id": "start", "timeout_seconds": 5, "include_else": True, "min_similarity": similarity},
                {"kind": "text_execution_group", "target_id": "start", "label": "Text", "policy": "wait", "min_similarity": similarity},
                {"kind": "images_if", "condition": {**text, "min_similarity": similarity}, "timeout_seconds": 5, "include_else": True},
            ):
                with self.subTest(template=template):
                    self.assert_rejected("", self.insert("", template=template))
        for condition in ({**text, "threshold": 5}, {"kind": "image", "alias": "a", "target_id": "image", "min_similarity": 90},
                          {"kind": "color", "alias": "a", "target_id": "green", "min_similarity": 90},
                          {**text, "region": {"left": 0, "top": 0, "right": 0, "bottom": 10}}):
            self.assert_rejected("", self.insert("", template={"kind": "images_if", "condition": condition,
                                                                "timeout_seconds": 5, "include_else": False}))
        for kind, option in (("text_check", "threshold"), ("image_check", "min_similarity"), ("color_check", "min_similarity")):
            self.assert_rejected("", self.insert("", template={"kind": "assign", "name": "seen",
                                                                "value": {"kind": kind, "target_id": "id", option: 90}}))
        leaf = {"kind": "text_check", "target_id": "start"}
        depth_eight = leaf
        for _ in range(7):
            depth_eight = {"kind": "function_call", "name": "choose", "arguments": [{"value": depth_eight}]}
        self.assert_structure_applied("", self.insert("", template={"kind": "assign", "name": "seen", "value": depth_eight}))
        self.assert_rejected("", self.insert("", template={"kind": "assign", "name": "seen", "value": {
            "kind": "function_call", "name": "choose", "arguments": [{"value": depth_eight}]}}))
        for count in (63, 64):
            result = self.insert("", template={"kind": "assign", "name": "seen", "value": {
                "kind": "function_call", "name": "choose", "arguments": [{"value": leaf} for _ in range(count)]}})
            if count == 63:
                self.assert_structure_applied("", result)
            else:
                self.assert_rejected("", result)
        depth_eight = text
        for _ in range(7):
            depth_eight = {"kind": "not", "child": depth_eight}
        for condition, accepted in ((depth_eight, True), ({"kind": "not", "child": depth_eight}, False),
                                    ({"kind": "all", "children": [{**text, "alias": str(i)} for i in range(63)]}, True),
                                    ({"kind": "all", "children": [{**text, "alias": str(i)} for i in range(64)]}, False)):
            result = self.insert("", template={"kind": "images_if", "condition": condition, "timeout_seconds": 5, "include_else": False})
            if accepted:
                self.assert_structure_applied("", result)
            else:
                self.assert_rejected("", result)

    def test_mixed_conditions_generate_one_screen_check_and_one_whole_group_timeout(self):
        region = {"left": 2, "top": 3, "right": 20, "bottom": 30}
        condition = {"kind": "all", "children": [
            {"kind": "image", "alias": "ready", "target_id": "ready image", "region": region},
            {"kind": "any", "children": [
                {"kind": "color", "alias": "green", "target_id": "green pixel", "threshold": 7},
                {"kind": "not", "child": {"kind": "color", "alias": "red", "target_id": "red pixel"}},
            ]},
        ]}
        check = ("macro.check_screen({'ready': {'kind': 'image', 'target': 'ready image', 'region': " + repr(region) +
                 "}, 'green': {'kind': 'color', 'target': 'green pixel', 'threshold': 7}, "
                 "'red': {'kind': 'color', 'target': 'red pixel'}}, "
                 "lambda found: (found['ready'] and (found['green'] or (not found['red']))))")
        cases = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_check", "condition": condition}},
             "observed = " + check + "\n"),
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_wait", "condition": condition, "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: " + check + ", timeout=5)\n"),
            ({"kind": "images_if", "condition": condition, "timeout_seconds": 0.5, "include_else": True},
             "if macro.wait_for(lambda: " + check + ", timeout=0.5):\n    pass\nelse:\n    pass\n"),
            ({"kind": "images_execution_group", "condition": condition, "label": "Together", "policy": "cancel"},
             "with macro.execution_group('Together', policy='cancel', entry_check=lambda: " + check +
             ") as _macrion_group_1:\n    if _macrion_group_1.allowed:\n        pass\n"),
        )
        for template, expected in cases:
            with self.subTest(template=template):
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                self.assertEqual(expected, result["analysis"]["source"])
                self.assertLessEqual(expected.count("timeout="), 1)
                self.assertEqual(1, expected.count("macro.check_screen("))
                self.assertNotIn("macro.check_images(", expected)
                self.assertNotIn("macro.detect_color(", expected)

    def test_color_aliases_targets_and_group_labels_are_literals_in_both_editors(self):
        alias = "'); evil(); #\n😀"
        target = 'quoted "green"\n🙂'
        label = "'); evil(); # color"
        condition = {"kind": "color", "alias": alias, "target_id": target}
        source = "# retained\r\ndef routine():\r\n\tpass  # retain\r\n"
        result = self.insert(source, "statement/0/body", {"kind": "images_execution_group", "label": label,
                                                        "policy": "wait", "condition": condition})
        self.assert_structure_applied(source, result)
        generated = result["analysis"]["source"]
        self.assertTrue(generated.startswith(source))
        self.assertIn("macro.check_screen(" + repr({alias: {"kind": "color", "target": target}}), generated)
        allowed = result["analysis"]["statements"][0]["blocks"][0]["statements"][1]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([{"alias": alias, "target_id": target, "binding": "_macrion_group_1", "label": label}],
                         allowed["image_results"])
        tapped = self.insert(generated, allowed["id"], {"kind": "tap_group_result", "binding": "_macrion_group_1", "alias": alias})
        self.assert_structure_applied(generated, tapped)
        self.assertIn("_macrion_group_1.entry_result[" + repr(alias) + "]['x']", tapped["analysis"]["source"])

    def test_color_validation_and_mixed_limits_match_the_existing_image_contract(self):
        color = {"kind": "color", "alias": "green", "target_id": "green"}
        invalid_options = (
            {"threshold": True}, {"threshold": 1.0}, {"threshold": 0}, {"threshold": 21},
            {"region": {"left": 0, "top": 0, "right": 0, "bottom": 10}},
            {"region": {"left": 0, "top": 0, "right": 10, "bottom": 2147483648}},
            {"extra": "evil()"},
        )
        for options in invalid_options:
            for template in (
                {"kind": "assign", "name": "seen", "value": {"kind": "color_check", "target_id": "green", **options}},
                {"kind": "assign", "name": "seen", "value": {"kind": "color_wait", "target_id": "green", "timeout_seconds": 5, **options}},
                {"kind": "color_if", "target_id": "green", "timeout_seconds": 5, "include_else": True, **options},
                {"kind": "color_execution_group", "target_id": "green", "label": "Color", "policy": "wait", **options},
                {"kind": "images_if", "condition": {**color, **options}, "timeout_seconds": 5, "include_else": True},
            ):
                with self.subTest(template=template):
                    self.assert_rejected("# retain\n", self.insert("# retain\n", template=template))
        depth_eight = color
        for _ in range(7):
            depth_eight = {"kind": "not", "child": depth_eight}
        for condition in (depth_eight, {"kind": "all", "children": [{**color, "alias": str(index)} for index in range(63)]}):
            self.assert_structure_applied("", self.insert("", template={"kind": "images_if", "condition": condition,
                                                                         "timeout_seconds": 5, "include_else": False}))
        for condition in (
            {"kind": "not", "child": depth_eight},
            {"kind": "all", "children": [{**color, "alias": str(index)} for index in range(64)]},
            {"kind": "all", "children": [color, {"kind": "image", "alias": "green", "target_id": "image"}]},
            {**color, "kind": "unknown"},
        ):
            self.assert_rejected("", self.insert("", template={"kind": "images_if", "condition": condition,
                                                                "timeout_seconds": 5, "include_else": False}))

    def test_combined_forms_reject_unbounded_or_individual_timeout_and_invalid_policy_fields(self):
        condition = {"kind": "image", "alias": "ready", "target_id": "ready"}
        forms = (
            {"kind": "images_if", "condition": condition, "timeout_seconds": 5, "include_else": False},
            {"kind": "assign", "name": "observed", "value": {"kind": "images_wait", "condition": condition, "timeout_seconds": 5}},
        )
        for template in forms:
            for timeout in (True, -1, float("inf"), "5; evil()", None):
                updated = json.loads(json.dumps(template))
                updated.get("value", updated)["timeout_seconds"] = timeout
                self.assert_rejected("", self.insert("", template=updated))
            updated = json.loads(json.dumps(template))
            updated.get("value", updated)["threshold"] = 7
            self.assert_rejected("", self.insert("", template=updated))
        self.assert_rejected("", self.insert("", template={"kind": "images_execution_group", "condition": condition,
                                                           "label": "Ready", "policy": "priority"}))

    def test_per_use_image_thresholds_preserve_existing_source_and_cover_all_four_forms(self):
        source = "# 😀 keep this comment\r\ndef routine():\r\n\tpass  # retained\r\n"
        forms = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "image_check", "target_id": "ready"}},
             "observed = macro.detect_image('ready'{threshold})\r\n"),
            ({"kind": "assign", "name": "observed", "value": {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: macro.detect_image('ready'{threshold}), timeout=5)\r\n"),
            ({"kind": "image_if", "target_id": "ready", "timeout_seconds": 5, "include_else": True},
             "if macro.wait_for(lambda: macro.detect_image('ready'{threshold}), timeout=5):\r\n"
             "\t\tpass\r\n\telse:\r\n\t\tpass\r\n"),
            ({"kind": "image_execution_group", "label": "Ready", "policy": "wait", "target_id": "ready"},
             "with macro.execution_group('Ready', policy='wait', entry_check=lambda: macro.detect_image('ready'{threshold})) as _macrion_group_1:\r\n"
             "\t\tif _macrion_group_1.allowed:\r\n\t\t\tpass\r\n"),
        )
        for template, expected in forms:
            for threshold in (None, 1, 7, 20):
                with self.subTest(template=template, threshold=threshold):
                    updated = json.loads(json.dumps(template))
                    fields = updated.get("value", updated)
                    if threshold is not None:
                        fields["threshold"] = threshold
                    result = self.insert(source, "statement/0/body", updated)
                    self.assert_structure_applied(source, result)
                    suffix = "" if threshold is None else ", threshold=" + str(threshold)
                    self.assertEqual(source + "\t" + expected.format(threshold=suffix), result["analysis"]["source"])

    def test_per_use_image_thresholds_reject_malformed_values_and_unrelated_keywords_without_changing_source(self):
        source = "# unchanged\nvalue  =  3  # retained\n"
        forms = (
            {"kind": "assign", "name": "observed", "value": {"kind": "image_check", "target_id": "ready"}},
            {"kind": "assign", "name": "observed", "value": {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5}},
            {"kind": "image_if", "target_id": "ready", "timeout_seconds": 5, "include_else": False},
            {"kind": "image_execution_group", "label": "Ready", "policy": "wait", "target_id": "ready"},
        )
        for template in forms:
            for threshold in (None, False, True, 1.0, 0, -1, 21, 10 ** 100, "7", "7); evil(); #", [], {}):
                with self.subTest(template=template, threshold=threshold):
                    updated = json.loads(json.dumps(template))
                    updated.get("value", updated)["threshold"] = threshold
                    self.assert_rejected(source, self.insert(source, template=updated))
            for unexpected in ("confidence", "threshold_source"):
                with self.subTest(template=template, unexpected=unexpected):
                    updated = json.loads(json.dumps(template))
                    updated.get("value", updated).update({"threshold": 7, unexpected: "evil()"})
                    self.assert_rejected(source, self.insert(source, template=updated))
        # Threshold is an image-use option, never an arbitrary argument on other visual steps.
        for template in ({"kind": "execution_group", "label": "Actions", "policy": "wait", "threshold": 7},
                         {"kind": "report_value", "value": {"kind": "setting", "key": "count", "threshold": 7}}):
            with self.subTest(template=template):
                self.assert_rejected(source, self.insert(source, template=template))

    def test_image_region_overrides_preserve_source_and_generate_all_four_image_forms(self):
        source = "# 😀 keep exact formatting\r\ndef routine():\r\n\tpass  # retained\r\n"
        target = "'); evil(); #\n🙂"
        # Transport field order must not alter generated Python or expose raw source.
        region = {"bottom": 2147483647, "right": 2147483647, "top": 0, "left": 0}
        literal = "{'left': 0, 'top': 0, 'right': 2147483647, 'bottom': 2147483647}"
        forms = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "image_check", "target_id": target}},
             "observed = {check}\r\n"),
            ({"kind": "assign", "name": "observed", "value": {"kind": "image_wait", "target_id": target, "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: {check}, timeout=5)\r\n"),
            ({"kind": "image_if", "target_id": target, "timeout_seconds": 5, "include_else": False},
             "if macro.wait_for(lambda: {check}, timeout=5):\r\n\t\tpass\r\n"),
            ({"kind": "image_execution_group", "label": "Ready", "policy": "wait", "target_id": target},
             "with macro.execution_group('Ready', policy='wait', entry_check=lambda: {check}) as _macrion_group_1:\r\n"
             "\t\tif _macrion_group_1.allowed:\r\n\t\t\tpass\r\n"),
        )
        for template, expected in forms:
            for threshold in (None, 7):
                with self.subTest(template=template, threshold=threshold):
                    updated = json.loads(json.dumps(template))
                    fields = updated.get("value", updated)
                    fields["region"] = region
                    if threshold is not None:
                        fields["threshold"] = threshold
                    result = self.insert(source, "statement/0/body", updated)
                    self.assert_structure_applied(source, result)
                    check = "macro.detect_image(" + repr(target) + ("" if threshold is None else ", threshold=7") + ", region=" + literal + ")"
                    self.assertEqual(source + "\t" + expected.format(check=check), result["analysis"]["source"])

    def test_combined_region_overrides_remain_per_alias_in_each_generated_form(self):
        alias, target = "'); evil(); #\n😀", 'quoted "target"\n🙂'
        region = {"left": 2, "top": 3, "right": 4, "bottom": 5}
        condition = {"kind": "all", "children": [
            {"kind": "image", "alias": alias, "target_id": target, "threshold": 7, "region": region},
            {"kind": "not", "child": {"kind": "image", "alias": "missing", "target_id": target}},
        ]}
        check = "macro.check_images(" + repr({alias: {"target": target, "threshold": 7, "region": region},
                                               "missing": {"target": target}}) + ", lambda found: (found[" + repr(alias) + "] and (not found['missing'])))"
        forms = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_check", "condition": condition}},
             "observed = " + check + "\n"),
            ({"kind": "assign", "name": "observed", "value": {"kind": "images_wait", "condition": condition, "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: " + check + ", timeout=5)\n"),
            ({"kind": "images_if", "condition": condition, "timeout_seconds": 5, "include_else": False},
             "if macro.wait_for(lambda: " + check + ", timeout=5):\n    pass\n"),
            ({"kind": "images_execution_group", "label": "Together", "policy": "cancel", "condition": condition},
             "with macro.execution_group('Together', policy='cancel', entry_check=lambda: " + check + ") as _macrion_group_1:\n"
             "    if _macrion_group_1.allowed:\n        pass\n"),
        )
        source = "# untouched 😀\n"
        for template, expected in forms:
            with self.subTest(template=template):
                result = self.insert(source, template=template)
                self.assert_structure_applied(source, result)
                self.assertEqual(source + expected, result["analysis"]["source"])

    def test_region_templates_reject_malformed_rectangles_without_modifying_source(self):
        rectangle = {"left": 0, "top": 0, "right": 10, "bottom": 10}
        invalid = [None, [], "screen", {}, {"left": 0, "top": 0, "right": 10},
                   {**rectangle, "extra": 1}, {**rectangle, "right": 0}, {**rectangle, "bottom": 0},
                   {**rectangle, "left": 11}, {**rectangle, "top": 11}]
        for field in rectangle:
            invalid.extend({**rectangle, field: value} for value in (True, False, 1.0, -1, 2147483648, "1", None))
        source = "# unchanged 😀\r\nvalue  =  3  # keep\r\n"
        forms = (
            {"kind": "assign", "name": "observed", "value": {"kind": "image_check", "target_id": "ready"}},
            {"kind": "assign", "name": "observed", "value": {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5}},
            {"kind": "image_if", "target_id": "ready", "timeout_seconds": 5, "include_else": False},
            {"kind": "image_execution_group", "label": "Ready", "policy": "wait", "target_id": "ready"},
        )
        for region in invalid:
            for template in forms:
                with self.subTest(region=region, template=template):
                    updated = json.loads(json.dumps(template))
                    updated.get("value", updated)["region"] = region
                    self.assert_rejected(source, self.insert(source, template=updated))
            condition = {"kind": "image", "alias": "ready", "target_id": "ready", "region": region}
            self.assert_rejected(source, self.insert(source, template={"kind": "images_if", "condition": condition,
                                                                      "timeout_seconds": 5, "include_else": False}))
        # A region is an image-use option, not an option on the logical group itself.
        for template in ({"kind": "execution_group", "label": "Actions", "policy": "wait", "region": rectangle},
                         {"kind": "images_if", "condition": {"kind": "image", "alias": "ready", "target_id": "ready"},
                          "timeout_seconds": 5, "include_else": False, "region": rectangle}):
            self.assert_rejected(source, self.insert(source, template=template))

    def test_shared_values_can_be_reused_as_condition_report_and_standalone_assignment(self):
        value = {"kind": "reference", "name": "observed"}
        source = "observed = None\n"
        condition = self.insert(source, template={"kind": "value_if", "value": value, "include_else": True})
        self.assert_structure_applied(source, condition)
        self.assertEqual(source + "if observed:\n    pass\nelse:\n    pass\n", condition["analysis"]["source"])
        changed = condition["analysis"]["source"]
        reported = self.insert(changed, "statement/1/body", {"kind": "report_value", "value": value})
        self.assert_structure_applied(changed, reported)
        self.assertEqual(changed.replace("    pass\nelse:", "    pass\n    macro.report(observed)\nelse:", 1),
                         reported["analysis"]["source"])
        wait = {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5}
        condition = self.insert("", template={"kind": "value_if", "value": wait, "include_else": False})
        self.assert_structure_applied("", condition)
        self.assertEqual("if macro.wait_for(lambda: macro.detect_image('ready'), timeout=5):\n    pass\n",
                         condition["analysis"]["source"])

    def test_assignment_and_reference_names_normalize_but_preserve_normal_python_reassignment(self):
        source = "K  =  7  # keep earlier value\n"
        assigned = self.insert(source, template={"kind": "assign", "name": "K",
                                                "value": {"kind": "int", "value": 8}})
        self.assert_structure_applied(source, assigned)
        self.assertEqual(source + "K = 8\n", assigned["analysis"]["source"])
        reported = self.insert(source, template={"kind": "report_value",
                                                "value": {"kind": "reference", "name": "Ｋ"}})
        self.assert_structure_applied(source, reported)
        self.assertEqual(source + "macro.report(K)\n", reported["analysis"]["source"])
        # A reference is ordinary Python: source editing does not pretend that its
        # definition or runtime type is provable from the selected insertion block.
        unbound = self.insert("", template={"kind": "value_if",
                                             "value": {"kind": "reference", "name": "later"}, "include_else": False})
        self.assert_structure_applied("", unbound)
        self.assertEqual("if later:\n    pass\n", unbound["analysis"]["source"])

    def test_tap_observed_result_explicitly_uses_a_named_original_without_an_implicit_recheck(self):
        source = ("def routine():\n"
                  "    observed = macro.wait_for(lambda: macro.detect_image('ready'), timeout=5)\n"
                  "    with macro.execution_group('Historical response'):\n        pass\n")
        template = {"kind": "tap_observed_result", "name": "observed"}
        result = self.insert(source, "statement/0/body/1/body", template)
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "        macro.tap(observed['x'], observed['y'])\n", result["analysis"]["source"])
        self.assertEqual(1, result["analysis"]["source"].count("macro.detect_image"))
        self.assertEqual([], result["analysis"]["statements"][0]["blocks"][0]["statements"][1]["blocks"][0]["image_results"])
        normalized = self.insert("", template={"kind": "tap_observed_result", "name": "K"})
        self.assert_structure_applied("", normalized)
        self.assertEqual("macro.tap(K['x'], K['y'])\n", normalized["analysis"]["source"])

    def test_device_templates_roundtrip_as_focused_action_inputs_without_execution(self):
        specs = {
            "write_text": ("text", {"kind": "text", "value": "User's text\nsecond line"}),
            "system_action": ("action", {"kind": "text", "value": "home"}),
            "external_action": ("name", {"kind": "setting", "key": "event_name"}),
            "notify": ("title", {"kind": "text", "value": "Done"}),
            "play_sound": ("uri", {"kind": "text", "value": "content://sounds/1"}),
            "capture_screenshot": ("folder_uri", {"kind": "none"}),
            "send_intent": ("action", {"kind": "text", "value": "example.ACTION"}),
        }
        for method, (field, value) in specs.items():
            with self.subTest(method=method):
                result = self.insert("", template={"kind": "device_action", "method": method,
                    "arguments": [{"name": field, "value": value}]})
                self.assert_structure_applied("", result)
                source = result["analysis"]["source"]
                self.assertTrue(source.startswith("macro." + method + "("))
                step = result["analysis"]["statements"][0]
                self.assertEqual(1, len(step["expressions"]))
                self.assertTrue(step["expressions"][0]["id"].endswith("/keyword/" + field))

    def test_device_template_rejects_non_action_methods(self):
        result = self.insert("", template={"kind": "device_action", "method": "stop_macro", "arguments": []})
        self.assertFalse(result["applied"])
        self.assertEqual("", result["analysis"]["source"])

    def test_gesture_values_generate_ordinary_calls_and_leave_runtime_type_validation_to_execution(self):
        cases = (
            ({"kind": "tap", "x": {"kind": "int", "value": 24}, "y": {"kind": "decimal", "value": 80.5}},
             "macro.tap(24, 80.5)"),
            ({"kind": "tap", "x": {"kind": "reference", "name": "K"},
              "y": {"kind": "setting", "key": "tap_y"}, "duration": {"kind": "decimal", "value": 1.2}},
             "macro.tap(K, macro.setting('tap_y'), duration=1.2)"),
            ({"kind": "swipe", "start_x": {"kind": "setting", "key": "left"},
              "start_y": {"kind": "reference", "name": "top"}, "end_x": {"kind": "int", "value": 240},
              "end_y": {"kind": "function_call", "name": "bottom", "arguments": [
                  {"value": {"kind": "reference", "name": "page"}}]},
              "duration": {"kind": "function_call", "name": "hold_time", "arguments": [
                  {"value": {"kind": "setting", "key": "speed"}}]}},
             "macro.swipe(macro.setting('left'), top, 240, bottom(page), duration=hold_time(macro.setting('speed')))"),
            ({"kind": "swipe", "start_x": {"kind": "int", "value": 0}, "start_y": {"kind": "int", "value": 10},
              "end_x": {"kind": "int", "value": 20}, "end_y": {"kind": "int", "value": 30}},
             "macro.swipe(0, 10, 20, 30)"),
            # These expressions are valid Python. Their resulting value types and
            # screen bounds are checked at execution, just as handwritten calls are.
            ({"kind": "tap", "x": {"kind": "int", "value": -1}, "y": {"kind": "bool", "value": True},
              "duration": {"kind": "none"}}, "macro.tap(-1, True, duration=None)"),
        )
        source = "raise RuntimeError('analysis must never execute this')\n"
        for template, generated in cases:
            with self.subTest(template=template):
                result = self.insert(source, template=template)
                self.assert_structure_applied(source, result)
                self.assertEqual(source + generated + "\n", result["analysis"]["source"])

    def test_gesture_templates_reject_untyped_expressions_and_identifiers_instead_of_injecting_arguments(self):
        value = {"kind": "int", "value": 10}
        tap = {"kind": "tap", "x": value, "y": value}
        swipe = {"kind": "swipe", "start_x": value, "start_y": value, "end_x": value, "end_y": value}
        invalid = (
            {"kind": "tap", "x": value}, {**tap, "z": value}, {**tap, "duration": None},
            {**tap, "x": "10); evil(); #"}, {**tap, "duration": 0.8},
            {**tap, "duration": {"kind": "expression", "value": "evil()"}},
            {**tap, "x": {"kind": "reference", "name": "x, evil()"}},
            {**swipe, "start_x": {"kind": "function_call", "name": "x); evil(); #"}},
            {**swipe, "duration": {"kind": "reference", "name": "__import__('os').system('evil')"}},
            {"kind": "swipe", "start_x": value, "start_y": value, "end_x": value},
            {**swipe, "duration_seconds": value},
            {"kind": "tap_observed_result", "name": "observed", "duration": "1; evil()"},
        )
        source = "# exact\nvalue  =  3\n"
        for template in invalid:
            with self.subTest(template=template):
                self.assert_rejected(source, self.insert(source, template=template))
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            payload = "'); __import__('pathlib').Path(" + repr(str(marker)) + ").write_text('ran'); #\n"
            result = self.insert(source, template={**tap, "x": {"kind": "text", "value": payload},
                "duration": {"kind": "setting", "key": payload}})
            self.assert_structure_applied(source, result)
            self.assertEqual(source + "macro.tap(" + repr(payload) + ", 10, duration=macro.setting(" + repr(payload) + "))\n",
                             result["analysis"]["source"])
            self.assertFalse(marker.exists())

    def test_gesture_values_share_one_node_budget_across_coordinates_and_optional_duration(self):
        leaf = {"kind": "int", "value": 1}
        def expression(nodes):
            return {"kind": "function_call", "name": "choose", "arguments": [{"value": leaf} for _ in range(nodes - 1)]}
        templates = (
            {"kind": "tap", "x": expression(32), "y": expression(32)},
            {"kind": "swipe", "start_x": expression(16), "start_y": expression(16),
             "end_x": expression(16), "end_y": expression(16)},
        )
        for template in templates:
            with self.subTest(kind=template["kind"]):
                self.assert_structure_applied("", self.insert("", template=template))
                self.assert_rejected("", self.insert("", template={**template, "duration": leaf}))
        depth_eight = leaf
        for _ in range(7):
            depth_eight = {"kind": "function_call", "name": "choose", "arguments": [{"value": depth_eight}]}
        valid = {"kind": "tap", "x": depth_eight, "y": leaf, "duration": depth_eight}
        self.assert_structure_applied("", self.insert("", template=valid))
        depth_nine = {"kind": "function_call", "name": "choose", "arguments": [{"value": depth_eight}]}
        for field in ("x", "y", "duration"):
            with self.subTest(field=field):
                self.assert_rejected("", self.insert("", template={**valid, field: depth_nine}))

    def test_gesture_insertions_preserve_handwritten_calls_comments_crlf_and_nested_tabs(self):
        source = ("# 😀 keep formatting\r\ndef routine():\r\n"
                  "\twith macro.execution_group('response'):\r\n"
                  "\t\tmacro.tap( 12, compute_y(), **options )  # hand written\r\n")
        result = self.insert(source, "statement/0/body/0/body", {
            "kind": "swipe", "start_x": {"kind": "int", "value": 12}, "start_y": {"kind": "int", "value": 20},
            "end_x": {"kind": "reference", "name": "right"}, "end_y": {"kind": "reference", "name": "bottom"},
            "duration": {"kind": "setting", "key": "swipe_duration"}})
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "\t\tmacro.swipe(12, 20, right, bottom, duration=macro.setting('swipe_duration'))\r\n",
                         result["analysis"]["source"])

    def test_long_observed_and_fresh_taps_keep_match_coordinates_and_do_not_repeat_detection(self):
        source = ("observed = macro.detect_image('ready')\n"
                  "with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        pass\n    else:\n        pass\n")
        allowed = "statement/1/body/0/body"
        cases = (
            ({"kind": "tap_observed_result", "name": "observed", "duration": {"kind": "decimal", "value": 1.5}},
             "macro.tap(observed['x'], observed['y'], duration=1.5)"),
            ({"kind": "tap_group_result", "binding": "group", "duration": {"kind": "setting", "key": "hold"}},
             "macro.tap(group.entry_result['x'], group.entry_result['y'], duration=macro.setting('hold'))"),
        )
        expected_result = [{"binding": "group", "target_id": "ready", "label": "Ready"}]
        for template, generated in cases:
            with self.subTest(template=template):
                result = self.insert(source, allowed, template)
                self.assert_structure_applied(source, result)
                self.assertEqual(source.replace("        pass\n", "        pass\n        " + generated + "\n", 1),
                                 result["analysis"]["source"])
                self.assertEqual(2, result["analysis"]["source"].count("macro.detect_image"))
                block = result["analysis"]["statements"][1]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual(expected_result, block["image_results"])
                # Duration support does not weaken the fresh-result scope guard.
                self.assert_rejected(source, self.insert(source, "statement/1/body/0/orelse", {
                    "kind": "tap_group_result", "binding": "group", "duration": template["duration"]}))

    def test_shared_value_validation_rejects_wrong_types_unknown_fields_nonfinite_numbers_and_code(self):
        values = (
            None, [], {}, {"kind": []}, {"kind": "expression", "value": "evil()"},
            {"kind": "bool", "value": 1}, {"kind": "int", "value": True}, {"kind": "int", "value": 1.5},
            {"kind": "decimal", "value": True}, {"kind": "decimal", "value": "1; evil()"},
            {"kind": "decimal", "value": float("nan")}, {"kind": "decimal", "value": float("inf")},
            {"kind": "decimal", "value": 10 ** 400}, {"kind": "text", "value": 42},
            {"kind": "reference", "name": "observed['x']"}, {"kind": "reference", "name": "evil()"},
            {"kind": "reference", "name": "ｍａｃｒｏ"}, {"kind": "reference", "name": "if"},
            {"kind": "reference", "name": "good", "source": "evil()"},
            {"kind": "setting", "key": ""}, {"kind": "setting", "key": False},
            {"kind": "image_check", "target_id": ""}, {"kind": "image_check", "target_id": "ready", "timeout_seconds": 5},
            {"kind": "image_wait", "target_id": "ready"},
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": -1},
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": True},
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": float("inf")},
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": "5; evil()"},
        )
        source = "# untouched\nvalue  =  3\n"
        for value in values:
            with self.subTest(value=value):
                self.assert_rejected(source, self.insert(source, template={"kind": "assign", "name": "value", "value": value}))

    def test_shared_value_templates_reject_identifier_injection_and_extra_fields(self):
        value = {"kind": "int", "value": 1}
        templates = (
            {"kind": "assign", "name": "macro", "value": value},
            {"kind": "assign", "name": "ｍａｃｒｏ", "value": value},
            {"kind": "assign", "name": "value; evil()", "value": value},
            {"kind": "assign", "name": "item.value", "value": value},
            {"kind": "assign", "name": "value", "value": value, "source": "evil()"},
            {"kind": "value_if", "value": value, "include_else": 1},
            {"kind": "value_if", "value": value},
            {"kind": "report_value", "value": value, "text": "ignored"},
            {"kind": "tap_observed_result", "name": "observed); evil(); #"},
            {"kind": "tap_observed_result", "name": "macro"},
            {"kind": "tap_observed_result", "name": "observed", "recheck": True},
        )
        for template in templates:
            with self.subTest(template=template):
                self.assert_rejected("", self.insert("", template=template))

    def test_shared_values_escape_text_setting_and_target_data_without_executing_authored_source(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            text = "'); __import__('pathlib').Path(" + repr(str(marker)) + ").write_text('ran'); # 😀\n"
            values = (
                ({"kind": "text", "value": text}, repr(text)),
                ({"kind": "setting", "key": text}, "macro.setting(" + repr(text) + ")"),
                ({"kind": "image_check", "target_id": text}, "macro.detect_image(" + repr(text) + ")"),
                ({"kind": "image_wait", "target_id": text, "timeout_seconds": 1},
                 "macro.wait_for(lambda: macro.detect_image(" + repr(text) + "), timeout=1)"),
            )
            source = "raise RuntimeError('never execute')\n"
            for value, expression in values:
                with self.subTest(value=value):
                    result = self.insert(source, template={"kind": "assign", "name": "observed", "value": value})
                    self.assert_structure_applied(source, result)
                    self.assertEqual(source + "observed = " + expression + "\n", result["analysis"]["source"])
                    self.assertEqual(2, len(result["analysis"]["statements"]))
                    self.assertFalse(marker.exists())

    def test_shared_value_steps_preserve_nested_crlf_tabs_comments_and_unaffected_source(self):
        source = "# 😀 café\r\ndef routine():\r\n\twith macro.execution_group('response'):\r\n\t\tpass  # retained\r\n"
        cases = (
            ({"kind": "assign", "name": "observed", "value": {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5}},
             "observed = macro.wait_for(lambda: macro.detect_image('ready'), timeout=5)\r\n"),
            ({"kind": "value_if", "value": {"kind": "reference", "name": "observed"}, "include_else": True},
             "if observed:\r\n\t\t\tpass\r\n\t\telse:\r\n\t\t\tpass\r\n"),
            ({"kind": "report_value", "value": {"kind": "reference", "name": "observed"}}, "macro.report(observed)\r\n"),
            ({"kind": "tap_observed_result", "name": "observed"}, "macro.tap(observed['x'], observed['y'])\r\n"),
        )
        for template, generated in cases:
            with self.subTest(template=template):
                result = self.insert(source, "statement/0/body/0/body", template)
                self.assert_structure_applied(source, result)
                self.assertEqual(source + "\t\t" + generated, result["analysis"]["source"])

    def test_group_image_result_is_exposed_only_under_allowed_body_and_inherits_normal_blocks(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n"
                  "        for index in range(2):\n"
                  "            if macro.detect_image('extra'):\n                pass\n"
                  "            else:\n                pass\n"
                  "    else:\n        pass\n")
        analysis = self.analyze(source)
        expected = [{"binding": "group", "target_id": "ready", "label": "Ready"}]
        self.assertEqual([], analysis["root_block"]["image_results"])
        group_body = analysis["statements"][0]["blocks"][0]
        self.assertEqual([], group_body["image_results"])
        condition = group_body["statements"][0]
        allowed, denied = condition["blocks"]
        self.assertEqual(expected, allowed["image_results"])
        self.assertEqual([], denied["image_results"])
        loop_body = allowed["statements"][0]["blocks"][0]
        self.assertEqual(expected, loop_body["image_results"])
        for child in loop_body["statements"][0]["blocks"]:
            self.assertEqual(expected, child["image_results"])

    def test_group_matches_do_not_cross_function_async_function_or_class_definition_scopes(self):
        source = ("with macro.execution_group(name='Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n"
                  "        def nested():\n            if group.allowed:\n                pass\n"
                  "        async def async_nested():\n            if group.allowed:\n                pass\n"
                  "        class Nested:\n            if group.allowed:\n                pass\n")
        allowed = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([{"binding": "group", "target_id": "ready", "label": "Ready"}], allowed["image_results"])
        for definition in allowed["statements"]:
            definition_body = definition["blocks"][0]
            self.assertEqual([], definition_body["image_results"])
            self.assertEqual([], definition_body["statements"][0]["blocks"][0]["image_results"])

    def test_nested_image_groups_offer_both_active_results_and_optional_labels(self):
        source = ("with macro.execution_group('Outer', entry_check=lambda: macro.detect_image('ready')) as outer:\n"
                  "    if outer.allowed:\n"
                  "        with macro.execution_group(label, entry_check=lambda: macro.detect_image('popup')) as inner:\n"
                  "            if inner.allowed:\n                pass\n            else:\n                pass\n")
        outer = {"binding": "outer", "target_id": "ready", "label": "Outer"}
        inner = {"binding": "inner", "target_id": "popup", "label": None}
        outer_body = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        inner_with_body = outer_body["statements"][0]["blocks"][0]
        self.assertEqual([outer], inner_with_body["image_results"])
        allowed, denied = inner_with_body["statements"][0]["blocks"]
        self.assertEqual([outer, inner], allowed["image_results"])
        self.assertEqual([outer], denied["image_results"])

    def test_tap_group_result_generates_only_a_reference_to_the_current_entry_match(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        pass\n    else:\n        pass\n")
        block_id = "statement/0/body/0/body"
        result = self.insert(source, block_id, {"kind": "tap_group_result", "binding": "group"})
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("        pass\n", "        pass\n        macro.tap(group.entry_result['x'], group.entry_result['y'])\n", 1),
                         result["analysis"]["source"])
        self.assertEqual(1, result["analysis"]["source"].count("detect_image"))

    def test_tap_group_result_rejects_missing_unguarded_else_and_stale_bindings(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        pass\n    else:\n        pass\n")
        template = {"kind": "tap_group_result", "binding": "group"}
        for block_id in ("statement", "statement/0/body", "statement/0/body/0/orelse"):
            with self.subTest(block_id=block_id):
                self.assert_rejected(source, self.insert(source, block_id, template))
        self.assert_rejected(source, self.insert(source, "statement/0/body/0/body", {**template, "binding": "missing"}))
        self.assert_rejected(source, self.insert(source, "statement/0/body/0/body", template, revision="stale"))
        changed = source.replace("if group.allowed:", "if True:")
        self.assert_rejected(changed, self.insert(changed, "statement/0/body/0/body", template))

    def test_group_result_recognition_rejects_ambiguous_checks_guards_and_overwrites(self):
        expressions = (
            "macro.execution_group('Ready', entry_check=lambda value: macro.detect_image('ready'))",
            "macro.execution_group('Ready', entry_check=lambda: macro.detect_image(target))",
            "macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready', threshold=0.8))",
            "macro.execution_group('Ready', entry_check=lambda: custom.detect_image('ready'))",
            "macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready'), **options)",
            "macro.execution_group('Ready', policy='unknown', entry_check=lambda: macro.detect_image('ready'))",
            "other.execution_group('Ready', entry_check=lambda: macro.detect_image('ready'))",
        )
        template = {"kind": "tap_group_result", "binding": "group"}
        for expression in expressions:
            with self.subTest(expression=expression):
                source = "with " + expression + " as group:\n    if group.allowed:\n        pass\n"
                body = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], body["image_results"])
                self.assert_rejected(source, self.insert(source, body["id"], template))
        for guard in ("not group.allowed", "group.allowed and ready", "group.allowed == True"):
            with self.subTest(guard=guard):
                source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                          "    if " + guard + ":\n        pass\n")
                self.assert_rejected(source, self.insert(source, "statement/0/body/0/body", template))
        for overwrite in ("group = other", "group.entry_result = other", "del group", "import package as group"):
            with self.subTest(overwrite=overwrite):
                source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                          "    " + overwrite + "\n    if group.allowed:\n        pass\n")
                self.assert_rejected(source, self.insert(source, "statement/0/body/1/body", template))

    def test_fresh_group_results_recognize_safe_literal_threshold_overrides(self):
        for threshold in (1, 7, 20):
            with self.subTest(threshold=threshold):
                source = ("# retained\nwith macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready', threshold=" +
                          str(threshold) + ")) as group:\n    if group.allowed:\n        pass  # retained\n")
                allowed = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([{"binding": "group", "target_id": "ready", "label": "Ready"}], allowed["image_results"])
                result = self.insert(source, allowed["id"], {"kind": "tap_group_result", "binding": "group"})
                self.assert_structure_applied(source, result)
                self.assertEqual(source + "        macro.tap(group.entry_result['x'], group.entry_result['y'])\n",
                                 result["analysis"]["source"])
                self.assertEqual(1, result["analysis"]["source"].count("detect_image"))

    def test_fresh_group_result_recognition_keeps_dynamic_and_unknown_detection_arguments_conservative(self):
        arguments = ("threshold=0", "threshold=21", "threshold=-1", "threshold=True", "threshold=None",
                     "threshold=1.0", "threshold='7'", "threshold=value", "threshold=macro.setting('limit')",
                     "threshold=1 + 1", "threshold=+1", "threshold=7, region='screen'", "region='screen'",
                     "**options", "threshold=7, **options")
        for argument in arguments:
            with self.subTest(argument=argument):
                source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready', " + argument +
                          ")) as group:\n    if group.allowed:\n        pass\n")
                allowed = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], allowed["image_results"])
                self.assert_rejected(source, self.insert(source, allowed["id"], {"kind": "tap_group_result", "binding": "group"}))

    def test_fresh_region_matches_keep_positive_alias_guarantees_and_exact_authored_source(self):
        region = "{'bottom': 2147483647, 'left': 0, 'right': 2147483647, 'top': 0}"
        checks = (
            ("macro.detect_image('ready', region=" + region + ")", None),
            ("macro.detect_image('ready', region=" + region + ", threshold=7)", None),
            ("macro.check_images({'a': {'target': 'ready', 'region': " + region + "}, "
             "'b': {'target': 'done', 'threshold': 7, 'region': {'left': 2, 'top': 3, 'right': 4, 'bottom': 5}}}, "
             "lambda found: found['a'] and not found['b'])", "a"),
        )
        for check, alias in checks:
            with self.subTest(check=check):
                source = "# 😀 exact\r\nwith macro.execution_group('Ready', entry_check=lambda: " + check + ") as group:\r\n\tif group.allowed:\r\n\t\tpass  # keep\r\n"
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                expected = {"binding": "group", "target_id": "ready", "label": "Ready"}
                if alias is not None:
                    expected["alias"] = alias
                self.assertEqual([expected], allowed["image_results"])
                template = {"kind": "tap_group_result", "binding": "group"}
                if alias is not None:
                    template["alias"] = alias
                    self.assert_rejected(source, self.insert(source, allowed["id"], {**template, "alias": "b"}))
                result = self.insert(source, allowed["id"], template)
                self.assert_structure_applied(source, result)
                match = "group.entry_result" + ("" if alias is None else "['a']")
                self.assertEqual(source + "\t\tmacro.tap(" + match + "['x'], " + match + "['y'])\r\n", result["analysis"]["source"])

    def test_color_fresh_matches_preserve_entry_observation_scope_and_exact_source(self):
        region = {"left": 0, "top": 1, "right": 20, "bottom": 30}
        checks = (
            ("macro.detect_color('green', region=" + repr(region) + ", threshold=7)", None),
            ("macro.check_screen({'color': {'kind': 'color', 'target': 'green', 'region': " + repr(region) +
             "}, 'image': {'kind': 'image', 'target': 'ready', 'threshold': 7}}, "
             "lambda found: found['color'] and found['image'])", "color"),
        )
        for check, alias in checks:
            with self.subTest(check=check):
                source = ("# 😀 keep\r\nwith macro.execution_group('Color', entry_check=lambda: " + check +
                          ") as group:\r\n\tif group.allowed:\r\n\t\tpass  # retained\r\n\telse:\r\n\t\tpass\r\n")
                analysis = self.analyze(source)
                group_body = analysis["statements"][0]["blocks"][0]
                allowed, denied = group_body["statements"][0]["blocks"]
                self.assertEqual([], group_body["image_results"])
                self.assertEqual([], denied["image_results"])
                expected = {"binding": "group", "target_id": "green", "label": "Color"}
                if alias is not None:
                    expected["alias"] = alias
                self.assertEqual(expected, allowed["image_results"][0])
                template = {"kind": "tap_group_result", "binding": "group", "duration": {"kind": "decimal", "value": 1.0}}
                if alias is not None:
                    template["alias"] = alias
                result = self.insert(source, allowed["id"], template)
                self.assert_structure_applied(source, result)
                match = "group.entry_result" + ("" if alias is None else "['color']")
                self.assertEqual(source.replace("\t\tpass  # retained\r\n",
                                 "\t\tpass  # retained\r\n\t\tmacro.tap(" + match + "['x'], " + match + "['y'], duration=1.0)\r\n"),
                                 result["analysis"]["source"])
                self.assertEqual(1, result["analysis"]["source"].count(check))
                for block in ("statement", group_body["id"], denied["id"]):
                    self.assert_rejected(source, self.insert(source, block, template))
                for write in ("group = other", "group.entry_result = None"):
                    changed = source + "\t" + write + "\r\n"
                    new_allowed = self.analyze(changed)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                    self.assertEqual([], new_allowed["image_results"])
                    self.assert_rejected(changed, self.insert(changed, new_allowed["id"], template))
                nested = source.replace("\t\tpass  # retained\r\n", "\t\tdef later():\r\n\t\t\tpass  # retained\r\n")
                nested_body = self.analyze(nested)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], nested_body["image_results"])
                self.assert_rejected(nested, self.insert(nested, nested_body["id"], template))

    def test_mixed_fresh_matches_follow_boolean_guarantees_without_filtering_by_kind(self):
        checks = {
            "found['a'] and found['b']": ["a", "b"],
            "found['a'] or found['b']": [],
            "found['b'] and not found['a']": ["b"],
            "not not found['a']": ["a"],
            "(found['a'] and found['b']) or (found['a'] and found['c'])": ["a"],
            "not (not found['a'] or found['b'])": ["a"],
        }
        for expression, aliases in checks.items():
            with self.subTest(expression=expression):
                source = ("with macro.execution_group('Mixed', entry_check=lambda: macro.check_screen("
                          "{'a': {'kind': 'color', 'target': 'green'}, 'b': {'kind': 'image', 'target': 'ready'}, "
                          "'c': {'kind': 'color', 'target': 'red'}}, lambda found: " + expression + ")) as group:\n"
                          "    if group.allowed:\n        pass\n    else:\n        pass\n")
                allowed, denied = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"]
                self.assertEqual(aliases, [result["alias"] for result in allowed["image_results"]])
                self.assertEqual([], denied["image_results"])
                for alias in ("a", "b", "c"):
                    template = {"kind": "tap_group_result", "binding": "group", "alias": alias}
                    result = self.insert(source, allowed["id"], template)
                    if alias in aliases:
                        self.assert_structure_applied(source, result)
                        self.assertIn("group.entry_result[" + repr(alias) + "]['x']", result["analysis"]["source"])
                    else:
                        self.assert_rejected(source, result)
                    self.assert_rejected(source, self.insert(source, denied["id"], template))

    def test_text_entry_matches_keep_coordinates_scope_and_exact_crlf_without_repeating_ocr(self):
        alias, target = "'); evil(); #\n😀", 'quoted "text target"\n🙂'
        region = {"left": 0, "top": 1, "right": 20, "bottom": 30}
        checks = (
            ("macro.detect_text(" + repr(target) + ", min_similarity=90, region=" + repr(region) + ")", None),
            ("macro.check_screen(" + repr({alias: {"kind": "text", "target": target, "min_similarity": 95, "region": region},
                                          "image": {"kind": "image", "target": "ready"}}) +
             ", lambda found: found[" + repr(alias) + "] and found['image'])", alias),
        )
        for check, result_alias in checks:
            with self.subTest(check=check):
                source = ("# 😀 keep\r\nwith macro.execution_group('Text', entry_check=lambda: " + check +
                          ") as group:\r\n\tif group.allowed:\r\n\t\tpass  # retained\r\n\telse:\r\n\t\tpass\r\n")
                group_body = self.analyze(source)["statements"][0]["blocks"][0]
                allowed, denied = group_body["statements"][0]["blocks"]
                self.assertEqual([], group_body["image_results"])
                self.assertEqual([], denied["image_results"])
                expected = {"binding": "group", "target_id": target, "label": "Text"}
                template = {"kind": "tap_group_result", "binding": "group"}
                if result_alias is not None:
                    expected["alias"] = result_alias
                    template["alias"] = result_alias
                self.assertEqual(expected, allowed["image_results"][0])
                result = self.insert(source, allowed["id"], template)
                self.assert_structure_applied(source, result)
                match = "group.entry_result" + ("" if result_alias is None else "[" + repr(result_alias) + "]")
                self.assertEqual(source.replace("\t\tpass  # retained\r\n",
                                 "\t\tpass  # retained\r\n\t\tmacro.tap(" + match + "['x'], " + match + "['y'])\r\n"),
                                 result["analysis"]["source"])
                self.assertEqual(1, result["analysis"]["source"].count(check))
                for block in ("statement", group_body["id"], denied["id"]):
                    self.assert_rejected(source, self.insert(source, block, template))
                changed = source + "\tgroup.entry_result = None\r\n"
                new_allowed = self.analyze(changed)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], new_allowed["image_results"])
                self.assert_rejected(changed, self.insert(changed, new_allowed["id"], template))
                nested = source.replace("\t\tpass  # retained\r\n", "\t\tdef later():\r\n\t\t\tpass  # retained\r\n")
                nested_body = self.analyze(nested)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], nested_body["image_results"])
                self.assert_rejected(nested, self.insert(nested, nested_body["id"], template))

    def test_text_mixed_fresh_results_follow_and_or_not_positive_guarantees(self):
        checks = {
            "found['a'] and found['b'] and found['c']": ["a", "b", "c"],
            "found['a'] or found['b']": [],
            "found['b'] and not found['a']": ["b"],
            "not not found['a']": ["a"],
            "(found['a'] and found['b']) or (found['a'] and found['c'])": ["a"],
        }
        for expression, aliases in checks.items():
            with self.subTest(expression=expression):
                source = ("with macro.execution_group('Mixed', entry_check=lambda: macro.check_screen("
                          "{'a': {'kind': 'text', 'target': 'start', 'min_similarity': 80}, 'b': {'kind': 'image', 'target': 'ready'}, "
                          "'c': {'kind': 'color', 'target': 'green'}}, lambda found: " + expression + ")) as group:\n"
                          "    if group.allowed:\n        pass\n    else:\n        pass\n")
                allowed, denied = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"]
                self.assertEqual(aliases, [result["alias"] for result in allowed["image_results"]])
                self.assertEqual([], denied["image_results"])
                for result_alias in ("a", "b", "c"):
                    template = {"kind": "tap_group_result", "binding": "group", "alias": result_alias}
                    result = self.insert(source, allowed["id"], template)
                    if result_alias in aliases:
                        self.assert_structure_applied(source, result)
                        self.assertIn("group.entry_result[" + repr(result_alias) + "]['x']", result["analysis"]["source"])
                    else:
                        self.assert_rejected(source, result)
                    self.assert_rejected(source, self.insert(source, denied["id"], template))

    def test_text_dynamic_or_malformed_specs_preserve_python_without_fresh_tap_projection(self):
        specs = (
            "{'kind': 'text', 'target': 'start', 'threshold': 7}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': similarity}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': True}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': 80.0}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': 79}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': 96}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': None}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': +90}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': 80 + 10}",
            "{'kind': 'text', 'target': 'start', 'min_similarity': 80, 'min_similarity': 90}",
            "{'kind': 'image', 'target': 'ready', 'min_similarity': 90}",
            "{'kind': 'color', 'target': 'green', 'min_similarity': 90}",
            "{'kind': kind, 'target': 'start'}", "{'kind': 'text', 'target': target}",
            "{'kind': 'text', 'target': 'start', 'region': bounds}", "{**options, 'kind': 'text', 'target': 'start'}",
        )
        # A malformed text spec invalidates the whole entry projection, even
        # when its predicate guarantees only a different, valid image alias.
        checks = ["macro.check_screen({'a': " + spec + ", 'image': {'kind': 'image', 'target': 'ready'}}, "
                  "lambda found: found['image'])" for spec in specs]
        checks += ["macro.detect_text('start', min_similarity=" + value + ")" for value in
                   ("True", "80.0", "79", "96", "None", "+90", "80 + 10", "macro.setting('similarity')")]
        checks += [
            "macro.detect_text('start', threshold=7)", "macro.detect_text(target)",
            "macro.detect_text('start', min_similarity=80, min_similarity=90)",
            "macro.detect_text('start', **options)", "macro.detect_image('ready', min_similarity=90)",
            "macro.detect_color('green', min_similarity=90)",
            "macro.check_screen({'a': {'kind': 'text', 'target': 'start'}}, lambda found: found['a']['text'])",
            "macro.check_screen({'a': {'kind': 'text', 'target': 'start'}}, lambda found: 'start' in found['a']['text'])",
        ]
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "not-executed"
            checks.append("macro.detect_text('start', min_similarity=__import__('pathlib').Path(" + repr(str(marker)) +
                          ").write_text('bad'))")
            for check in checks:
                with self.subTest(check=check):
                    source = ("# retain\nwith macro.execution_group('Text', entry_check=lambda: " + check + ") as group:\n"
                              "    if group.allowed:\n        pass  # retained\n")
                    analysis = self.analyze(source)
                    # Duplicate Python keywords are a grammar diagnostic rather
                    # than a recognized entry result; other snippets stay valid.
                    if "min_similarity=80, min_similarity=90" in check:
                        self.assertFalse(analysis["valid"])
                        self.assertEqual(source, analysis["source"])
                        continue
                    self.assertTrue(analysis["valid"], analysis["diagnostics"])
                    allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                    self.assertEqual([], allowed["image_results"])
                    for template in ({"kind": "tap_group_result", "binding": "group"},
                                     {"kind": "tap_group_result", "binding": "group", "alias": "a"},
                                     {"kind": "tap_group_result", "binding": "group", "alias": "image"}):
                        self.assert_rejected(source, self.insert(source, allowed["id"], template))
                    reported = self.insert(source, allowed["id"], {"kind": "report", "text": "Still editable"})
                    self.assert_structure_applied(source, reported)
                    self.assertEqual(source + "        macro.report('Still editable')\n", reported["analysis"]["source"])
            self.assertFalse(marker.exists())

    def test_malformed_or_dynamic_color_checks_remain_source_editable_without_match_projection(self):
        specs = (
            "{'target': 'green'}", "{'kind': kind, 'target': 'green'}",
            "{'kind': 'unknown', 'target': 'green'}", "{'kind': 'color', 'kind': 'image', 'target': 'green'}",
            "{'kind': 'color', 'target': variable}", "{'kind': 'color', 'target': 'green', 'threshold': limit}",
            "{'kind': 'color', 'target': 'green', 'threshold': True}",
            "{'kind': 'color', 'target': 'green', 'region': bounds}",
            "{'kind': 'color', 'target': 'green', 'extra': True}", "{**options, 'kind': 'color', 'target': 'green'}",
        )
        checks = ["macro.check_screen({'a': " + spec + "}, lambda found: found['a'])" for spec in specs]
        checks += [
            "macro.detect_color(variable)", "macro.detect_color('green', threshold=limit)",
            "macro.detect_color('green', region=bounds)", "macro.detect_color('green', kind='color')",
            "macro.check_screen({'a': {'kind': 'color', 'target': 'green'}}, lambda found: helper(found))",
            "macro.check_screen({'a': {'kind': 'color', 'target': 'green'}}, lambda found: found['a'], **options)",
            "macro.check_images({'a': {'kind': 'color', 'target': 'green'}}, lambda found: found['a'])",
        ]
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "not-executed"
            checks.append("macro.detect_color(__import__('pathlib').Path(" + repr(str(marker)) + ").write_text('bad'))")
            for check in checks:
                with self.subTest(check=check):
                    source = ("# retain\nwith macro.execution_group('Color', entry_check=lambda: " + check + ") as group:\n"
                              "    if group.allowed:\n        pass  # retained\n")
                    analysis = self.analyze(source)
                    self.assertTrue(analysis["valid"], analysis["diagnostics"])
                    allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                    self.assertEqual([], allowed["image_results"])
                    for template in ({"kind": "tap_group_result", "binding": "group"},
                                     {"kind": "tap_group_result", "binding": "group", "alias": "a"}):
                        self.assert_rejected(source, self.insert(source, allowed["id"], template))
                    reported = self.insert(source, allowed["id"], {"kind": "report", "text": "Still editable"})
                    self.assert_structure_applied(source, reported)
                    self.assertEqual(source + "        macro.report('Still editable')\n", reported["analysis"]["source"])
            self.assertFalse(marker.exists())

    def test_dynamic_or_malformed_region_literals_remain_valid_python_without_fresh_tap_projection(self):
        rectangles = (
            "bounds", "macro.setting('bounds')", "None", "'screen'", "[]", "{}",
            "{'left': 0, 'top': 0, 'right': 10}",
            "{'left': 0, 'top': 0, 'right': 10, 'bottom': 10, 'extra': 1}",
            "{'left': 0, 'top': 0, 'right': 0, 'bottom': 10}",
            "{'left': 0, 'top': 0, 'right': 10, 'bottom': 0}",
            "{'left': True, 'top': 0, 'right': 10, 'bottom': 10}",
            "{'left': 0.0, 'top': 0, 'right': 10, 'bottom': 10}",
            "{'left': -1, 'top': 0, 'right': 10, 'bottom': 10}",
            "{'left': 0, 'top': 0, 'right': 2147483648, 'bottom': 10}",
            "{'left': 0, 'top': 0, 'right': 5 + 5, 'bottom': 10}",
            "{'left': 0, 'top': 0, 'right': +10, 'bottom': 10}",
            "{'left': 0, 'left': 1, 'top': 0, 'right': 10, 'bottom': 10}",
            "{**bounds, 'left': 0, 'top': 0, 'right': 10, 'bottom': 10}",
        )
        for rectangle in rectangles:
            checks = (
                ("macro.detect_image('ready', region=" + rectangle + ")", None),
                ("macro.check_images({'a': {'target': 'ready', 'region': " + rectangle + "}}, lambda found: found['a'])", "a"),
            )
            for check, alias in checks:
                with self.subTest(check=check):
                    source = "# preserve\nwith macro.execution_group('Ready', entry_check=lambda: " + check + ") as group:\n    if group.allowed:\n        pass  # keep\n"
                    analysis = self.analyze(source)
                    self.assertTrue(analysis["valid"], analysis["diagnostics"])
                    allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                    self.assertEqual([], allowed["image_results"])
                    template = {"kind": "tap_group_result", "binding": "group"}
                    if alias is not None:
                        template["alias"] = alias
                    self.assert_rejected(source, self.insert(source, allowed["id"], template))
                    reported = self.insert(source, allowed["id"], {"kind": "report", "text": "Still editable"})
                    self.assert_structure_applied(source, reported)
                    self.assertEqual(source + "        macro.report('Still editable')\n", reported["analysis"]["source"])

    def test_combined_fresh_matches_offer_only_images_guaranteed_by_the_boolean_condition(self):
        checks = {
            "found['a'] and not found['b']": ["a"],
            "found['a'] and found['b']": ["a", "b"],
            "found['a'] or found['b']": [],
            "not found['a']": [],
            "not not found['a']": ["a"],
            "(found['a'] and found['b']) or (found['a'] and found['c'])": ["a"],
            "not (not found['a'] or found['b'])": ["a"],
        }
        for expression, aliases in checks.items():
            with self.subTest(expression=expression):
                source = ("with macro.execution_group('Ready', entry_check=lambda: macro.check_images("
                          "{'a': {'target': 'ready', 'threshold': 3}, 'b': {'target': 'done'}, 'c': {'target': 'other'}}, "
                          "lambda found: " + expression + ")) as group:\n"
                          "    if group.allowed:\n        pass\n    else:\n        pass\n")
                group_body = self.analyze(source)["statements"][0]["blocks"][0]
                allowed, denied = group_body["statements"][0]["blocks"]
                self.assertEqual([], group_body["image_results"])
                self.assertEqual([], denied["image_results"])
                self.assertEqual(aliases, [result["alias"] for result in allowed["image_results"]])
                # A compound result itself has no coordinates. A positive named
                # observation may be tapped only under the group's allowed branch.
                self.assert_rejected(source, self.insert(source, allowed["id"], {"kind": "tap_group_result", "binding": "group"}))
                for alias in ("a", "b", "c"):
                    template = {"kind": "tap_group_result", "binding": "group", "alias": alias}
                    result = self.insert(source, allowed["id"], template)
                    if alias in aliases:
                        self.assert_structure_applied(source, result)
                        self.assertIn("macro.tap(group.entry_result[" + repr(alias) + "]['x'], group.entry_result[" + repr(alias) + "]['y'])",
                                      result["analysis"]["source"])
                    else:
                        self.assert_rejected(source, result)
                    self.assert_rejected(source, self.insert(source, denied["id"], template))

    def test_combined_fresh_match_recognition_preserves_unknown_handwritten_python_conservatively(self):
        checks = (
            "macro.check_images({'a': {'target': variable}}, lambda found: found['a'])",
            "macro.check_images({'a': {'target': 'ready', 'threshold': limit}}, lambda found: found['a'])",
            "macro.check_images({'a': {'target': 'ready', 'threshold': True}}, lambda found: found['a'])",
            "macro.check_images({'a': {'target': 'ready', 'extra': True}}, lambda found: found['a'])",
            "macro.check_images({'a': {'target': 'ready'}, 'a': {'target': 'done'}}, lambda found: found['a'])",
            "macro.check_images({'a': {'target': 'ready'}}, lambda found: found['unknown'])",
            "macro.check_images({'a': {'target': 'ready'}}, lambda found: helper(found))",
            "macro.check_images({'a': {'target': 'ready'}}, lambda found: found['a'] is not None)",
            "macro.check_images({'a': {'target': 'ready'}}, lambda found=None: found['a'])",
            "macro.check_images({'a': {'target': 'ready'}}, lambda *found: found['a'])",
            "macro.check_images({'a': {'target': 'ready'}}, lambda found: found['a'], **options)",
            "macro.check_images(targets, lambda found: found['a'])",
        )
        for check in checks:
            with self.subTest(check=check):
                source = ("# retain\nwith macro.execution_group('Ready', entry_check=lambda: " + check + ") as group:\n"
                          "    if group.allowed:\n        pass  # retained\n")
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], allowed["image_results"])
                self.assert_rejected(source, self.insert(source, allowed["id"], {"kind": "tap_group_result", "binding": "group", "alias": "a"}))

    def test_combined_fresh_aliases_remain_scoped_and_group_mutation_invalidates_projection(self):
        source = ("with macro.execution_group('Both', entry_check=lambda: macro.check_images("
                  "{'a': {'target': 'ready'}, 'b': {'target': 'done'}}, lambda found: found['a'] and found['b'])) as group:\n"
                  "    if group.allowed:\n        pass\n")
        allowed = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual(["a", "b"], [result["alias"] for result in allowed["image_results"]])
        template = {"kind": "tap_group_result", "binding": "group", "alias": "a"}
        for block in ("statement", "statement/0/body"):
            self.assert_rejected(source, self.insert(source, block, template))
        for write in ("group = other", "group.entry_result['a'] = None", "del group.entry_result['b']"):
            changed = source + "    " + write + "\n"
            allowed = self.analyze(changed)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
            self.assertEqual([], allowed["image_results"])
            self.assert_rejected(changed, self.insert(changed, allowed["id"], template))

    def test_group_and_tap_templates_preserve_unicode_and_reject_identifier_or_policy_injection(self):
        template = {"kind": "image_execution_group", "label": "'); evil(); # 😀", "policy": "wait",
                    "target_id": "'); evil(); # ready"}
        result = self.insert("", template=template)
        self.assert_structure_applied("", result)
        allowed = result["analysis"]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([{"binding": "_macrion_group_1", "target_id": template["target_id"], "label": template["label"]}],
                         allowed["image_results"])
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as K:\n"
                  "    if K.allowed:\n        pass\n")
        normalized = self.insert(source, "statement/0/body/0/body", {"kind": "tap_group_result", "binding": "Ｋ"})
        self.assert_structure_applied(source, normalized)
        self.assertIn("macro.tap(K.entry_result['x'], K.entry_result['y'])", normalized["analysis"]["source"])
        for binding in ("group.entry_result", "K); evil(); #", "macro", "if", "bad name", "Ｋ\nraise RuntimeError()"):
            with self.subTest(binding=binding):
                self.assert_rejected(source, self.insert(source, "statement/0/body/0/body", {"kind": "tap_group_result", "binding": binding}))
        for overrides in ({"policy": "wait'); evil(); #"}, {"label": ""}, {"target_id": ""}, {"binding": "custom"}):
            with self.subTest(overrides=overrides):
                self.assert_rejected("", self.insert("", template={**template, **overrides}))

    def test_source_patch_and_generated_suite_indentation_preserve_crlf_tabs_and_unicode(self):
        source = "# 😀 café\r\ndef battle():\r\n\tmacro.report('keep')"
        result = self.insert(source, "statement/0/body", {"kind": "repeat", "count": 2})
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "\r\n\tfor _macrion_repeat_1 in range(2):\r\n\t\tpass\r\n", result["analysis"]["source"])
        self.assertEqual(utf16_length(source), result["source_patch"]["span"]["start"])

    def test_insert_before_statement_leaves_its_preceding_comment_and_format_exact(self):
        source = "# before\nvalue  =  3  # retained\nnext_value = 4\n"
        result = self.insert(source, before="statement/0")
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("value  =", "macro.report('Added')\nvalue  =", 1), result["analysis"]["source"])

    def test_arbitrary_unrelated_python_is_retained_while_nested_function_is_authored(self):
        source = ("class Result:\n    def __init__(self, value):\n        self.value = value\n\n"
                  "transform = lambda x: x * 2\n"
                  "values = [transform(x) for x in range(4)]  # keep expression\n"
                  "def battle():\n    pass\n")
        result = self.insert(source, "statement/3/body", {"kind": "report", "text": "Run"})
        self.assert_structure_applied(source, result)
        self.assertEqual(source + "    macro.report('Run')\n", result["analysis"]["source"])

    def test_insert_before_decorated_definition_precedes_complete_header(self):
        source = "# retained\n@wrap(3)\ndef battle():\n    pass\n"
        result = self.insert(source, before="statement/0")
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("@wrap", "macro.report('Added')\n@wrap", 1), result["analysis"]["source"])
        self.assert_rejected(source, self.delete(source, "statement/0"))
        self.assertFalse(self.analyze(source)["statements"][0]["can_delete"])

    def test_inline_suite_and_shared_semicolon_line_edits_are_rejected_unchanged(self):
        inline = "if True: macro.report('first')\n"
        self.assertFalse(self.analyze(inline)["statements"][0]["blocks"][0]["can_insert"])
        self.assert_rejected(inline, self.insert(inline, "statement/0/body"))
        self.assert_rejected(inline, self.delete(inline, "statement/0/body/0"))
        semicolon = "value = 3; next_value = 4\n"
        for identity in ("statement/0", "statement/1"):
            with self.subTest(identity=identity):
                self.assert_rejected(semicolon, self.delete(semicolon, identity))
                self.assert_rejected(semicolon, self.insert(semicolon, before=identity))
        # A safe new physical module line remains editable even with authored semicolons elsewhere.
        self.assert_structure_applied(semicolon, self.insert(semicolon))

    def test_elif_is_not_exposed_as_an_ordinary_else_suite_but_its_body_is_editable(self):
        source = "if False:\n    pass\nelif True:\n    pass\n"
        else_block = self.analyze(source)["statements"][0]["blocks"][1]
        self.assertFalse(else_block["can_insert"])
        self.assert_rejected(source, self.insert(source, "statement/0/orelse"))
        self.assert_rejected(source, self.delete(source, "statement/0/orelse/0"))
        result = self.insert(source, "statement/0/orelse/0/body")
        self.assert_structure_applied(source, result)
        self.assertTrue(result["analysis"]["source"].endswith("    pass\n    macro.report('Added')\n"))

    def test_deleting_sole_suite_child_keeps_standalone_and_trailing_comments(self):
        source = "def battle():\n    # 😀 keep why\n    macro.sleep(5)  # keep duration note\n"
        result = self.delete(source, "statement/0/body/0")
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("macro.sleep(5)", "pass"), result["analysis"]["source"])

    def test_deleting_module_statement_retains_comment_and_leaves_valid_empty_program(self):
        source = "# keep\nmacro.report('delete')  # retain\n"
        result = self.delete(source, "statement/0")
        self.assert_structure_applied(source, result)
        self.assertEqual("# keep\n  # retain\n", result["analysis"]["source"])
        self.assertEqual([], result["analysis"]["statements"])

    def test_deleting_one_of_several_suite_children_preserves_every_surrounding_character(self):
        source = "def battle():\r\n    first = 1\r\n    second  =  2  # retain\r\n    third = 3\r\n"
        result = self.delete(source, "statement/0/body/1")
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("second  =  2", ""), result["analysis"]["source"])

    def test_deleting_compound_with_interior_comments_rejects_without_taking_comment(self):
        source = "if True:  # keep header\n    macro.report('child')\n"
        self.assert_rejected(source, self.delete(source, "statement/0"))
        source = "if True:\n    # keep body\n    macro.report('child')\n"
        self.assert_rejected(source, self.delete(source, "statement/0"))

    def test_uncommented_compound_deletion_can_replace_sole_function_child(self):
        source = "def battle():\n    if True:\n        macro.sleep(2)\n    # remains\n"
        result = self.delete(source, "statement/0/body/0")
        self.assert_structure_applied(source, result)
        self.assertEqual("def battle():\n    pass\n    # remains\n", result["analysis"]["source"])

    def test_repeat_iterator_does_not_overwrite_existing_authored_names(self):
        source = "_macrion_repeat_1 = 99\nfrom package import thing as _macrion_repeat_2\n"
        result = self.insert(source, template={"kind": "repeat", "count": 2})
        self.assert_structure_applied(source, result)
        self.assertTrue(result["analysis"]["source"].endswith("for _macrion_repeat_3 in range(2):\n    pass\n"))

    def test_function_name_collision_and_reserved_macro_names_are_rejected(self):
        sources = ("battle = 1\n", "def other(battle):\n    pass\n", "import package as battle\n",
                   "def other():\n    global battle\n", "match 1:\n    case battle:\n        pass\n")
        for source in sources:
            with self.subTest(source=source):
                self.assert_rejected(source, self.insert(source, template={"kind": "function", "name": "battle"}))
        for name in ("macro", "ｍａｃｒｏ", "if", "bad name", "battle(); evil()"):
            with self.subTest(name=name):
                self.assert_rejected("", self.insert("", template={"kind": "function", "name": name}))
        self.assert_rejected("K = 1\n", self.insert("K = 1\n", template={"kind": "function", "name": "K"}))

    def test_large_finite_integer_template_does_not_overflow_float_validation(self):
        count = 10 ** 400
        result = self.insert("", template={"kind": "delay", "seconds": count})
        self.assert_structure_applied("", result)
        self.assertEqual("macro.sleep(" + str(count) + ")\n", result["analysis"]["source"])

    def test_typed_template_validation_rejects_code_numeric_and_boolean_injection(self):
        templates = ({"kind": "delay", "seconds": "3; evil()"}, {"kind": "delay", "seconds": True},
                     {"kind": "delay", "seconds": -1}, {"kind": "delay", "seconds": float("inf")},
                     {"kind": "repeat", "count": 1.5}, {"kind": "repeat", "count": True},
                     {"kind": "if", "condition": {"kind": "boolean", "value": "evil()"}, "include_else": True},
                     {"kind": "report", "text": "valid", "source": "evil()"},
                     {"kind": "start_routine", "name": "battle", "label": ""})
        for template in templates:
            with self.subTest(template=template):
                self.assert_rejected("", self.insert("", template=template))

    def test_structural_requests_reject_stale_invalid_or_wrong_block_identity(self):
        source = "macro.report('keep')\n"
        for overrides in ({"revision": "stale"}, {"block_id": "missing"}, {"before_statement_id": "statement/4"},
                          {"operation": "replace"}):
            with self.subTest(overrides=overrides):
                self.assert_rejected(source, self.insert(source, **overrides))
        self.assert_rejected(source, self.delete(source, "missing"))
        self.assert_rejected("if True:\n", self.insert("if True:\n"))
        for invalid in ("not-json", "[]", "null"):
            self.assert_rejected(source, json.loads(analyzer.apply_structure(source, invalid)))

    def test_generated_text_is_only_a_literal_and_structural_analysis_never_executes(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            text = "'); __import__('pathlib').Path(" + repr(str(marker)) + ").write_text('ran'); #"
            source = "raise RuntimeError('never run')\n"
            result = self.insert(source, template={"kind": "report", "text": text})
            self.assert_structure_applied(source, result)
            self.assertEqual(2, len(result["analysis"]["statements"]))
            self.assertEqual(text, result["analysis"]["statements"][1]["fields"][0]["display_value"])
            self.assertFalse(marker.exists())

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

    def test_arithmetic_comparison_and_unary_values_use_ordinary_python_semantics(self):
        # Only this trusted test's generated expressions are evaluated. The shipped
        # source analyzer never evaluates any authored program or projected value.
        left = {"kind": "int", "value": 6}
        right = {"kind": "int", "value": 4}
        expected = {"+": 10, "-": 2, "*": 24, "/": 1.5, "//": 1, "%": 2, "**": 1296,
                    "==": False, "!=": True, "<": False, "<=": False, ">": True, ">=": True,
                    "and": 4, "or": 6}
        for operator, value in expected.items():
            with self.subTest(operator=operator):
                typed = {"kind": "binary", "operator": operator, "left": left, "right": right}
                result = self.insert("", template={"kind": "assign", "name": "answer", "value": typed})
                self.assert_structure_applied("", result)
                expression = ast.parse(result["analysis"]["source"]).body[0].value
                self.assertEqual(value, eval(compile(ast.Expression(expression), "<trusted-value-test>", "eval"), {}))
        for operator, expected_value in (("+", 6), ("-", -6), ("not", False)):
            value = {"kind": "unary", "operator": operator, "operand": left}
            self.assertEqual(expected_value, eval(analyzer._value_source(value), {}))
        for operator, expected_value in (("is", True), ("is not", False)):
            value = {"kind": "binary", "operator": operator, "left": {"kind": "none"}, "right": {"kind": "none"}}
            self.assertEqual(expected_value, eval(analyzer._value_source(value), {}))
        for operator, expected_value in (("in", True), ("not in", False)):
            value = {"kind": "binary", "operator": operator,
                     "left": {"kind": "text", "value": "a"}, "right": {"kind": "text", "value": "game"}}
            self.assertEqual(expected_value, eval(analyzer._value_source(value), {}))

    def test_nested_arithmetic_preserves_power_precedence_and_negative_operands(self):
        integer = lambda value: {"kind": "int", "value": value}
        cases = [
            ({"kind": "binary", "operator": "**", "left": integer(-2), "right": integer(2)}, 4),
            ({"kind": "unary", "operator": "-", "operand": {
                "kind": "binary", "operator": "**", "left": integer(2), "right": integer(2)}}, -4),
            ({"kind": "binary", "operator": "*", "left": {
                "kind": "binary", "operator": "+", "left": integer(2), "right": integer(3)}, "right": integer(4)}, 20),
            ({"kind": "binary", "operator": "**", "left": integer(2), "right": {
                "kind": "binary", "operator": "**", "left": integer(3), "right": integer(2)}}, 512),
        ]
        for value, expected in cases:
            with self.subTest(value=value):
                generated = analyzer._value_source(value)
                self.assertEqual(expected, eval(generated, {}))
                source = "answer = -1 ** 2  # retain\n"
                field = self.expression(self.analyze(source), "-1 ** 2")
                result = self.replace_expression(source, field, value)
                self.assert_structure_applied(source, result)
                self.assertTrue(result["analysis"]["source"].endswith("  # retain\n"))
                self.assertEqual(expected, eval(result["source_patch"]["replacement_text"], {}))

    def test_boolean_values_short_circuit_without_coercing_the_selected_operand(self):
        calls = []
        def forbidden():
            calls.append("forbidden")
            raise AssertionError("A short-circuited operand must not run")
        for operator, left in (("and", 0), ("or", "already")):
            typed = {"kind": "binary", "operator": operator,
                     "left": {"kind": "int", "value": left} if type(left) is int else {"kind": "text", "value": left},
                     "right": {"kind": "function_call", "name": "forbidden"}}
            self.assertEqual(left, eval(analyzer._value_source(typed), {"forbidden": forbidden}))
        self.assertEqual([], calls)

    def test_nary_boolean_projection_keeps_one_truth_check_per_original_operand(self):
        class TruthProbe:
            def __init__(self, truth):
                self.truth = truth
                self.calls = 0
            def __bool__(self):
                self.calls += 1
                return self.truth
        for operator, truth in (("and", False), ("or", True)):
            source = "value = a  " + operator + "  b  " + operator + "  c\n"
            field = self.expression(self.analyze(source), source[8:-1])
            self.assertEqual(operator, field["value"]["right"]["operator"])
            probe = TruthProbe(truth)
            result = eval(analyzer._value_source(field["value"]), {"a": probe, "b": 2, "c": 3})
            self.assertIs(probe, result)
            self.assertEqual(1, probe.calls)
            unchanged = self.replace_expression(source, field, field["value"])
            self.assert_structure_applied(source, unchanged)
            self.assertEqual(source, unchanged["analysis"]["source"])
        # CPython can flatten adjacent same-operator groups at compilation even
        # when their AST remains nested. Compare against actual Python semantics
        # instead of assuming an extra truth check from the AST's shape.
        for text, truth in (("(a and b) and c", False), ("(a or b) or c", True),
                            ("(a and b) or c", False), ("(a or b) and c", True)):
            with self.subTest(text=text):
                source = "value = " + text + "\n"
                field = self.expression(self.analyze(source), text)
                original_probe = TruthProbe(truth)
                projected_probe = TruthProbe(truth)
                original_result = eval(text, {"a": original_probe, "b": 2, "c": 3})
                projected_result = eval(analyzer._value_source(field["value"]),
                                        {"a": projected_probe, "b": 2, "c": 3})
                if original_result is original_probe:
                    self.assertIs(projected_probe, projected_result)
                else:
                    self.assertEqual(original_result, projected_result)
                self.assertEqual(original_probe.calls, projected_probe.calls)

    def test_supported_expression_roots_project_assignments_tests_returns_and_repeat_counts(self):
        source = ("count = macro.setting('rounds') + 1\n"
                  "remaining: int = count\n"
                  "def battle():\n"
                  "    while remaining > 0:\n"
                  "        if macro.detect_text('ready') and not blocked:\n"
                  "            return choose(remaining, fallback=None)\n"
                  "    for index in range(count + 2):\n        pass\n")
        analysis = self.analyze(source)
        self.assertTrue(analysis["valid"])
        fields = list(expressions_in(analysis))
        self.assertEqual(6, len(fields))
        self.assertEqual(["value", "value", "test", "test", "value", "count"],
                         [field["id"].rsplit("/", 1)[1] for field in fields])
        self.assertEqual("binary", fields[0]["value"]["kind"])
        self.assertEqual("setting", fields[0]["value"]["left"]["kind"])
        self.assertEqual("text_check", fields[3]["value"]["left"]["kind"])
        self.assertEqual("function_call", fields[4]["value"]["kind"])

    def test_expression_replacement_preserves_exact_surrounding_unicode_crlf_tabs_and_comments(self):
        source = "# 🙂 retained\r\ndef battle():\r\n\tcount  =  left + 2  # note\r\n\treturn count\r\n"
        field = self.expression(self.analyze(source), "left + 2")
        value = {"kind": "binary", "operator": "*", "left": {"kind": "reference", "name": "left"},
                 "right": {"kind": "int", "value": 3}}
        result = self.replace_expression(source, field, value)
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("left + 2", "((left) * (3))"), result["analysis"]["source"])
        revised = self.expression(result["analysis"], "((left) * (3))"[1:-1])
        # AST locations omit outer parentheses; the source-preserving patch owns
        # exactly the parsed expression, while surrounding parentheses stay put.
        self.assertEqual("binary", revised["value"]["kind"])
        self.assertEqual("*", revised["value"]["operator"])

    def test_unchanged_expression_edits_preserve_authored_parentheses_and_spacing(self):
        sources = ("x = (a  +  (b * c))\n", "x = choose(  1, fallback = None )\n",
                   "x = macro.detect_image('ready', region={'left': 0, 'top': 0, 'right': 9, 'bottom': 8}, threshold=3)\n")
        for source in sources:
            with self.subTest(source=source):
                field = next(expressions_in(self.analyze(source)))
                result = self.replace_expression(source, field, field["value"])
                self.assert_structure_applied(source, result)
                self.assertEqual(source, result["analysis"]["source"])

    def test_comment_bearing_multiline_and_unsupported_expressions_keep_literal_and_code_fallback(self):
        sources = ("x = (a +\n     2)\n", "x = (a +  # keep meaning\n     2)\n",
                   "x = (1 < choose() < 3)\n", "x = [item + 1 for item in items]\n", "x = obj.member.method(2)\n",
                   "x = lambda: 2\n", "x = macro\n", "x = 9223372036854775808\n",
                   "x = -9223372036854775809\n", "x = 1e999\n")
        for source in sources:
            with self.subTest(source=source):
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                self.assertEqual([], list(expressions_in(analysis)))
                self.assertEqual(source, analysis["source"])
                if source != "x = macro\n":
                    self.assertTrue(list(fields_in(analysis)), "Existing supported literals must remain editable")
        minimum = self.analyze("x = -9223372036854775808\n")
        self.assertEqual(-9223372036854775808, next(expressions_in(minimum))["value"]["value"])

    def test_while_repeat_and_loop_control_templates_use_scoped_ordinary_python(self):
        value = {"kind": "binary", "operator": ">", "left": {"kind": "reference", "name": "remaining"},
                 "right": {"kind": "int", "value": 0}}
        while_result = self.insert("", template={"kind": "while", "value": value})
        self.assert_structure_applied("", while_result)
        self.assertEqual("while ((remaining) > (0)):\n    pass\n", while_result["analysis"]["source"])
        for control in ("break", "continue"):
            source = while_result["analysis"]["source"]
            result = self.insert(source, "statement/0/body", {"kind": control})
            self.assert_structure_applied(source, result)
            self.assertTrue(result["analysis"]["source"].endswith("    " + control + "\n"))
            self.assert_rejected("", self.insert("", template={"kind": control}))
        count = {"kind": "binary", "operator": "+", "left": {"kind": "setting", "key": "rounds"},
                 "right": {"kind": "int", "value": 2}}
        repeated = self.insert("# retain\n", template={"kind": "repeat_value", "count": count})
        self.assert_structure_applied("# retain\n", repeated)
        self.assertIn("in range(((macro.setting('rounds')) + (2))):", repeated["analysis"]["source"])
        field = next(expressions_in(repeated["analysis"]))
        updated = self.replace_expression(repeated["analysis"]["source"], field, {"kind": "reference", "name": "count"})
        self.assert_structure_applied(repeated["analysis"]["source"], updated)
        argument = ast.parse(updated["analysis"]["source"]).body[0].iter.args[0]
        self.assertIsInstance(argument, ast.Name)
        self.assertEqual("count", argument.id)

    def test_loop_control_scope_resets_for_functions_classes_and_loop_else_inherits_only_outer_loop(self):
        source = ("while active:\n"
                  "    if ready:\n        pass\n"
                  "    def nested():\n        pass\n"
                  "    async def async_nested():\n        pass\n"
                  "    class Nested:\n        pass\n"
                  "    for i in range(2):\n        pass\n    else:\n        pass\n"
                  "else:\n    pass\n")
        analysis = self.analyze(source)
        outer = analysis["statements"][0]
        body, outer_else = outer["blocks"]
        self.assertTrue(body["can_break"] and body["can_continue"])
        self.assertFalse(outer_else["can_break"] or outer_else["can_continue"])
        self.assertTrue(body["statements"][0]["blocks"][0]["can_break"])
        for index in (1, 2, 3):
            nested = body["statements"][index]["blocks"][0]
            self.assertFalse(nested["can_break"] or nested["can_continue"])
            self.assert_rejected(source, self.insert(source, nested["id"], {"kind": "break"}))
        inner_else = body["statements"][4]["blocks"][1]
        self.assertTrue(inner_else["can_break"])
        self.assert_structure_applied(source, self.insert(source, inner_else["id"], {"kind": "break"}))
        self.assert_rejected(source, self.insert(source, outer_else["id"], {"kind": "continue"}))

    def test_loop_controls_inherit_try_if_and_match_blocks_but_compile_rejects_except_star_exit(self):
        source = "while active:\n    try:\n        if ready:\n            pass\n    except Exception:\n        pass\n"
        analysis = self.analyze(source)
        inner_if = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertTrue(inner_if["can_continue"])
        self.assert_structure_applied(source, self.insert(source, inner_if["id"], {"kind": "continue"}))
        forbidden = "while active:\n    try:\n        pass\n    except* Exception:\n        pass\n"
        handler = self.analyze(forbidden)["statements"][0]["blocks"][0]["statements"][0]["blocks"][1]
        self.assert_rejected(forbidden, self.insert(forbidden, handler["id"], {"kind": "break"}))

    def test_expression_edits_reject_stale_invalid_and_literal_field_id_requests_unchanged(self):
        source = "x = left + 2\n"
        field = self.expression(self.analyze(source), "left + 2")
        value = {"kind": "int", "value": 4}
        self.assert_rejected(source, self.replace_expression(source, field, value, revision="stale"))
        self.assert_rejected(source, self.replace_expression(source, field, value, field_id="statement/9/expression/value"))
        self.assert_rejected(source, self.replace_expression(source, field, value,
                            field_id=self.field(self.analyze(source), "2")["id"]))
        invalid = "x = (\n"
        self.assert_rejected(invalid, self.replace_expression(invalid, field, value))

    def test_operator_value_bounds_and_unknown_fields_reject_without_altering_the_program(self):
        leaf = {"kind": "reference", "name": "ready"}
        value = leaf
        for _ in range(7):
            value = {"kind": "unary", "operator": "not", "operand": value}
        accepted = self.insert("", template={"kind": "while", "value": value})
        self.assert_structure_applied("", accepted)
        self.assertEqual(1, len(list(expressions_in(accepted["analysis"]))))
        oversized = {"kind": "unary", "operator": "not", "operand": value}
        invalid = [oversized, {"kind": "unary", "operator": "~", "operand": leaf},
                   {"kind": "binary", "operator": "; evil()", "left": leaf, "right": leaf},
                   {"kind": "binary", "operator": "+", "left": leaf, "right": leaf, "source": "evil()"}]
        source = "x = ready\n"
        field = self.expression(self.analyze(source), "ready")
        for value in invalid:
            with self.subTest(value=value):
                self.assert_rejected(source, self.replace_expression(source, field, value))
        self.assert_rejected("", self.insert("", template={"kind": "break", "label": "unexpected"}))
        self.assert_rejected("", self.insert("", template={"kind": "repeat_value", "count": "evil()"}))

    def test_detection_wait_and_screen_values_roundtrip_without_running_detection(self):
        region = {"left": 0, "top": 3, "right": 9, "bottom": 10}
        values = [
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 2.5, "threshold": 4, "region": region},
            {"kind": "color_check", "target_id": "red", "region": region},
            {"kind": "text_check", "target_id": "start", "min_similarity": 90},
            {"kind": "images_wait", "timeout_seconds": 5.0, "condition": {"kind": "all", "children": [
                {"kind": "image", "alias": "ready", "target_id": "ready"},
                {"kind": "not", "child": {"kind": "text", "alias": "done", "target_id": "done", "region": region}},
            ]}},
        ]
        for value in values:
            with self.subTest(value=value):
                inserted = self.insert("", template={"kind": "assign", "name": "observed", "value": value})
                self.assert_structure_applied("", inserted)
                field = next(expressions_in(inserted["analysis"]))
                self.assertEqual(value, field["value"])
                result = self.replace_expression(inserted["analysis"]["source"], field, field["value"])
                self.assert_structure_applied(inserted["analysis"]["source"], result)
                self.assertEqual(inserted["analysis"]["source"], result["analysis"]["source"])

    def test_signed_decimal_zero_remains_distinct_through_expression_editing(self):
        source = "value = -0.0\n"
        field = self.expression(self.analyze(source), "-0.0")
        self.assertEqual(-1.0, math.copysign(1.0, field["value"]["value"]))
        normalized = {"kind": "unary", "operator": "-", "operand": {"kind": "decimal", "value": 0.0}}
        same = self.replace_expression(source, field, normalized)
        self.assert_structure_applied(source, same)
        self.assertEqual(source, same["analysis"]["source"])
        transported = self.replace_expression(source, field, {"kind": "decimal", "value": "-0.0"})
        self.assert_structure_applied(source, transported)
        self.assertEqual(source, transported["analysis"]["source"])
        changed = self.replace_expression(source, field, {"kind": "decimal", "value": 0.0})
        self.assert_structure_applied(source, changed)
        self.assertEqual("value = 0.0\n", changed["analysis"]["source"])
        self.assertEqual(1.0, math.copysign(1.0, eval(changed["source_patch"]["replacement_text"], {})))

    def test_expression_analysis_and_replacement_never_execute_authored_calls(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            source = "def create_marker():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\nx = create_marker()\n"
            field = self.expression(self.analyze(source), "create_marker()")
            value = {"kind": "binary", "operator": "+", "left": field["value"], "right": {"kind": "int", "value": 1}}
            result = self.replace_expression(source, field, value)
            self.assert_structure_applied(source, result)
            self.assertFalse(marker.exists())

    def test_collection_values_roundtrip_preserving_empty_singleton_and_nested_python_types(self):
        values = [
            ({"kind": "list", "items": []}, []),
            ({"kind": "tuple", "items": []}, ()),
            ({"kind": "tuple", "items": [{"kind": "int", "value": 7}]}, (7,)),
            ({"kind": "dictionary", "entries": []}, {}),
            ({"kind": "list", "items": [
                {"kind": "tuple", "items": [{"kind": "text", "value": "ready:🙂"}, {"kind": "int", "value": 2}]},
                {"kind": "dictionary", "entries": [{"key": {"kind": "text", "value": "items"},
                                                       "value": {"kind": "list", "items": []}}]},
            ]}, [("ready:🙂", 2), {"items": []}]),
        ]
        for value, expected in values:
            with self.subTest(value=value):
                result = self.insert("", template={"kind": "assign", "name": "items", "value": value})
                self.assert_structure_applied("", result)
                field = next(expressions_in(result["analysis"]))
                self.assertEqual(value, field["value"])
                actual = eval(analyzer._value_source(value), {})
                self.assertEqual(expected, actual)
                self.assertIs(type(expected), type(actual))
                unchanged = self.replace_expression(result["analysis"]["source"], field, value)
                self.assert_structure_applied(result["analysis"]["source"], unchanged)
                self.assertEqual(result["analysis"]["source"], unchanged["analysis"]["source"])

    def test_dictionary_projection_preserves_dynamic_duplicate_keys_and_evaluation_order(self):
        text = "{key('first'): value(1), key('second'): value(2), 'other': value(3)}"
        source = "data = " + text + "\n"
        field = self.expression(self.analyze(source), text)
        self.assertEqual("dictionary", field["value"]["kind"])
        self.assertEqual(3, len(field["value"]["entries"]))
        calls = []
        def key(label):
            calls.append(label)
            return "same"
        def value(number):
            calls.append(number)
            return number
        self.assertEqual({"same": 2, "other": 3},
                         eval(analyzer._value_source(field["value"]), {"key": key, "value": value}))
        self.assertEqual(["first", 1, "second", 2, 3], calls)
        result = self.replace_expression(source, field, field["value"])
        self.assert_structure_applied(source, result)
        self.assertEqual(source, result["analysis"]["source"])
        # Equal Python keys are left for Python to merge, including its key identity/order.
        equal = next(expressions_in(self.analyze("data = {1: 'first', True: 'last'}\n")))["value"]
        self.assertEqual(2, len(equal["entries"]))
        self.assertEqual({1: "last"}, eval(analyzer._value_source(equal), {}))
        # Runtime hashability is not inferred or evaluated by the editor.
        unhashable = {"kind": "dictionary", "entries": [{"key": {"kind": "list", "items": []},
                                                          "value": {"kind": "int", "value": 1}}]}
        inserted = self.insert("", template={"kind": "assign", "name": "data", "value": unhashable})
        self.assert_structure_applied("", inserted)

    def test_item_access_keeps_one_key_expression_tuple_keys_and_parenthesized_base(self):
        samples = ["items[-1]", "matrix[row, column]", "matrix[row,]", "matrix[()]",
                   "matrix[[row, column]]", "(left + right)[index]", "(-1)[index]", "get_items()[choose_key()]"]
        for text in samples:
            with self.subTest(text=text):
                source = "item = " + text + "\n"
                field = self.expression(self.analyze(source), text)
                self.assertEqual("item_access", field["value"]["kind"])
                rendered = analyzer._value_source(field["value"])
                self.assertEqual(ast.dump(ast.parse(text, mode="eval"), include_attributes=False),
                                 ast.dump(ast.parse(rendered, mode="eval"), include_attributes=False))
                unchanged = self.replace_expression(source, field, field["value"])
                self.assert_structure_applied(source, unchanged)
                self.assertEqual(source, unchanged["analysis"]["source"])
        calls = []
        class Items:
            def __getitem__(self, key):
                calls.append(("lookup", key))
                return "selected"
        def get_items():
            calls.append("collection")
            return Items()
        def choose_key():
            calls.append("key")
            return (1, 2)
        typed = self.expression(self.analyze("item = get_items()[choose_key()]\n"),
                                "get_items()[choose_key()]")["value"]
        self.assertEqual("selected", eval(analyzer._value_source(typed),
                                          {"get_items": get_items, "choose_key": choose_key}))
        self.assertEqual(["collection", "key", ("lookup", (1, 2))], calls)

    def test_collection_expression_edits_preserve_exact_utf16_crlf_comments_and_tuple_context(self):
        source = "# 🙂 retained\r\ndef collect():\r\n\titems  =  ['old', (1,)]  # note\r\n\treturn items\r\n"
        field = self.expression(self.analyze(source), "['old', (1,)]")
        value = {"kind": "dictionary", "entries": [{"key": {"kind": "text", "value": "ready:🙂"},
                                                     "value": {"kind": "tuple", "items": [{"kind": "int", "value": 2}]}}]}
        result = self.replace_expression(source, field, value)
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("['old', (1,)]", "{'ready:🙂': (2,)}"), result["analysis"]["source"])
        for text in ("1, 2", "(one,)", "()", "[  1, (2, ), ]", "{'a' : 1, 'a' : 2,}", "(items) [ index ]"):
            with self.subTest(text=text):
                program = "x = " + text + "  # retain\r\n"
                selected = next(expressions_in(self.analyze(program)))
                unchanged = self.replace_expression(program, selected, selected["value"])
                self.assert_structure_applied(program, unchanged)
                self.assertEqual(program, unchanged["analysis"]["source"])
                changed = self.replace_expression(program, selected,
                    {"kind": "tuple", "items": [{"kind": "text", "value": "new"}]})
                self.assert_structure_applied(program, changed)
                node = ast.parse(changed["analysis"]["source"]).body[0].value
                self.assertIsInstance(node, ast.Tuple)
                self.assertEqual(1, len(node.elts))
                self.assertTrue(changed["analysis"]["source"].endswith("  # retain\r\n"))

    def test_foreach_template_and_iterable_edits_use_ordinary_scoped_loops_without_altering_targets(self):
        source = "# 🙂 keep\r\n"
        iterable = {"kind": "list", "items": [{"kind": "text", "value": "first"}, {"kind": "text", "value": "second"}]}
        inserted = self.insert(source, template={"kind": "for_each", "name": "item", "iterable": iterable})
        self.assert_structure_applied(source, inserted)
        self.assertEqual(source + "for item in ['first', 'second']:\r\n    pass\r\n", inserted["analysis"]["source"])
        loop = inserted["analysis"]["statements"][0]
        self.assertTrue(loop["blocks"][0]["can_break"] and loop["blocks"][0]["can_continue"])
        self.assertTrue(loop["expressions"][0]["id"].endswith("/iterable"))
        destructured = "for left, right in [(1, 2)]:  # target stays\r\n\tconsume(left, right)\r\nelse:\r\n\tpass\r\n"
        field = self.expression(self.analyze(destructured), "[(1, 2)]")
        replacement = {"kind": "function_call", "name": "pairs"}
        changed = self.replace_expression(destructured, field, replacement)
        self.assert_structure_applied(destructured, changed)
        self.assertEqual(destructured.replace("[(1, 2)]", "pairs()"), changed["analysis"]["source"])
        for text, path in (("range(count)", "count"), ("range(1, count)", "iterable"),
                           ("range()", "iterable"), ("items", "iterable"), ("items['rounds']", "iterable")):
            with self.subTest(text=text):
                field = next(expressions_in(self.analyze("for item in " + text + ":\n    pass\n")))
                self.assertTrue(field["id"].endswith("/" + path))
        for name in ("for", "macro", "item, other", "x; evil()", ""):
            with self.subTest(name=name):
                self.assert_rejected(source, self.insert(source, template={"kind": "for_each", "name": name,
                                                                          "iterable": iterable}))

    def test_unpacking_slices_and_comprehensions_keep_complete_expression_fallback(self):
        samples = ("[*items]", "(1, *items)", "{**mapping}", "{'a': 1, **mapping}",
                   "items[1:3]", "items[:, index]", "items[index, 1:3]", "items[*indices]",
                   "[item for item in items]", "{key: value for key, value in pairs}",
                   "[9223372036854775808]", "items[9223372036854775808]", "{'x': 1e999}",
                   "[1,\n    2]", "[1,  # interior note\n    2]")
        for text in samples:
            with self.subTest(text=text):
                source = "value = " + text + "\n"
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"], analysis["diagnostics"])
                self.assertEqual([], list(expressions_in(analysis)))
                self.assertEqual(source, analysis["source"])

    def test_collection_node_and_depth_limits_cover_dictionary_keys_and_item_access_children(self):
        leaf = {"kind": "none"}
        wide_list = {"kind": "list", "items": [leaf] * 63}
        wide_tuple = {"kind": "tuple", "items": [leaf] * 63}
        dictionary = {"kind": "dictionary", "entries": [{"key": {"kind": "int", "value": index}, "value": leaf}
                                                         for index in range(31)]}
        dictionary["entries"][-1]["value"] = {"kind": "list", "items": [leaf]}
        access = {"kind": "item_access", "collection": {"kind": "list", "items": [leaf] * 61},
                  "key": {"kind": "int", "value": -1}}
        deep = leaf
        for _ in range(7):
            deep = {"kind": "tuple", "items": [deep]}
        for value in (wide_list, wide_tuple, dictionary, access, deep):
            with self.subTest(kind=value["kind"]):
                accepted = self.insert("", template={"kind": "assign", "name": "items", "value": value})
                self.assert_structure_applied("", accepted)
                self.assertEqual(value, next(expressions_in(accepted["analysis"]))["value"])
        invalid = [
            {"kind": "list", "items": [leaf] * 64},
            {"kind": "tuple", "items": [leaf] * 64},
            {"kind": "dictionary", "entries": [{"key": leaf, "value": leaf}] * 32},
            {"kind": "item_access", "collection": wide_list, "key": leaf},
            {"kind": "list", "items": [deep]},
        ]
        for value in invalid:
            with self.subTest(kind=value["kind"]):
                self.assert_rejected("", self.insert("", template={"kind": "assign", "name": "items", "value": value}))
                source = "items = " + analyzer._value_source(value, [1000], depth=-100) + "\n"
                # Arbitrary authored Python still parses; oversized structured values use source editing.
                self.assertTrue(self.analyze(source)["valid"])
                self.assertEqual([], list(expressions_in(self.analyze(source))))

    def test_malformed_collection_fields_reject_without_running_calls_or_altering_source(self):
        source = "items = []\n"
        field = self.expression(self.analyze(source), "[]")
        invalid = [
            {"kind": "list", "items": "evil()"}, {"kind": "tuple", "items": {}},
            {"kind": "dictionary", "entries": {"key": {"kind": "none"}, "value": {"kind": "none"}}},
            {"kind": "dictionary", "entries": [{"key": {"kind": "none"}}]},
            {"kind": "dictionary", "entries": [{"key": {"kind": "none"}, "value": {"kind": "none"}, "source": "evil()"}]},
            {"kind": "item_access", "collection": {"kind": "reference", "name": "items"}, "key": {"kind": "slice"}},
            {"kind": "list", "items": [], "source": "evil()"},
        ]
        for value in invalid:
            with self.subTest(value=value):
                self.assert_rejected(source, self.replace_expression(source, field, value))
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            program = "def make():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\nitems = {make(): [make()]}\n"
            selected = self.expression(self.analyze(program), "{make(): [make()]}")
            typed = {"kind": "item_access", "collection": selected["value"],
                     "key": {"kind": "function_call", "name": "make"}}
            changed = self.replace_expression(program, selected, typed)
            self.assert_structure_applied(program, changed)
            loop = self.insert(program, template={"kind": "for_each", "name": "item", "iterable": selected["value"]})
            self.assert_structure_applied(program, loop)
            self.assertFalse(marker.exists())

    def test_raw_fresh_entry_value_is_scoped_to_allowed_body_and_composes_with_item_arithmetic(self):
        source = ("# 🙂 retained\r\n"
                  "with macro.execution_group('Fresh', entry_check=lambda: macro.detect_image('ready')) as group:\r\n"
                  "\tbefore = group.entry_result\r\n"
                  "\tif group.allowed:\r\n"
                  "\t\tx = group.entry_result['x'] + 2  # retain\r\n"
                  "\t\tmacro.tap(x, group.entry_result['y'], duration=0.2)\r\n"
                  "\telse:\r\n\t\tdenied = group.entry_result\r\n"
                  "after = group.entry_result\r\n")
        analysis = self.analyze(source)
        group_body = analysis["statements"][0]["blocks"][0]
        self.assertEqual([], group_body["entry_results"])
        allowed, denied = group_body["statements"][1]["blocks"]
        entry = {"binding": "group", "label": "Fresh"}
        self.assertEqual([entry], allowed["entry_results"])
        self.assertEqual([], denied["entry_results"])
        self.assertEqual([], analysis["root_block"]["entry_results"])
        fields = list(expressions_in(analysis))
        self.assertFalse(any(field["source_text"] == "group.entry_result" for field in fields))
        field = self.expression(analysis, "group.entry_result['x'] + 2")
        self.assertEqual([entry], field["entry_results"])
        self.assertEqual({"kind": "entry_result", "binding": "group"}, field["value"]["left"]["collection"])
        replacement = {"kind": "binary", "operator": "+", "left": field["value"]["left"],
                       "right": {"kind": "setting", "key": "offset"}}
        changed = self.replace_expression(source, field, replacement)
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace("group.entry_result['x'] + 2",
                                       "(((group.entry_result)['x']) + (macro.setting('offset')))"),
                         changed["analysis"]["source"])
        inserted = self.insert(source, allowed["id"], {"kind": "report_value", "value": field["value"]["left"]})
        self.assert_structure_applied(source, inserted)

    def test_raw_entry_scope_resets_at_definitions_but_retains_outer_owners_in_nested_allowed_groups(self):
        source = ("with macro.execution_group('Outer', entry_check=lambda: ready) as outer:\n"
                  "    if outer.allowed:\n"
                  "        def helper():\n            value = outer.entry_result\n"
                  "        async def async_helper():\n            value = outer.entry_result\n"
                  "        class Helper:\n            value = outer.entry_result\n"
                  "        with macro.execution_group('Inner', entry_check=lambda: popup) as inner:\n"
                  "            before = outer.entry_result\n"
                  "            if inner.allowed:\n                value = [outer.entry_result, inner.entry_result]\n"
                  "            else:\n                value = outer.entry_result\n")
        analysis = self.analyze(source)
        allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        for definition in allowed["statements"][:3]:
            block = definition["blocks"][0]
            self.assertEqual([], block["entry_results"])
            self.assertEqual([], block["statements"][0]["expressions"])
            self.assert_rejected(source, self.insert(source, block["id"], {"kind": "report_value",
                                                                        "value": {"kind": "entry_result", "binding": "outer"}}))
        nested = allowed["statements"][3]["blocks"][0]
        self.assertEqual([{"binding": "outer", "label": "Outer"}], nested["entry_results"])
        inner_allowed, inner_denied = nested["statements"][1]["blocks"]
        self.assertEqual([{"binding": "outer", "label": "Outer"}, {"binding": "inner", "label": "Inner"}],
                         inner_allowed["entry_results"])
        self.assertEqual([{"binding": "outer", "label": "Outer"}], inner_denied["entry_results"])
        field = self.expression(analysis, "[outer.entry_result, inner.entry_result]")
        self.assertEqual(inner_allowed["entry_results"], field["entry_results"])
        self.assert_structure_applied(source, self.replace_expression(source, field, field["value"]))

    def test_raw_entry_binding_mutations_and_forged_scope_cannot_authorize_fresh_values(self):
        base = ("with macro.execution_group('Fresh', entry_check=lambda: ready) as group:\n"
                "    if group.allowed:\n        value = 1\n")
        entry = {"kind": "entry_result", "binding": "group"}
        analysis = self.analyze(base)
        allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        field = self.expression(analysis, "1")
        self.assert_structure_applied(base, self.replace_expression(base, field, entry))
        self.assert_rejected(base, self.insert(base, "statement", {"kind": "report_value", "value": entry},
                                              entry_results=[{"binding": "group", "label": "Forged"}]))
        for mutation in ("group = other", "group.entry_result = other", "group.entry_result['x'] = 4", "del group", "group += other"):
            with self.subTest(mutation=mutation):
                source = base + "        " + mutation + "\n"
                changed_analysis = self.analyze(source)
                body = changed_analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
                self.assertEqual([], body["entry_results"])
                literal = self.expression(changed_analysis, "1")
                self.assert_rejected(source, self.replace_expression(source, literal, entry,
                                    entry_results=[{"binding": "group", "label": "Forged"}]))
                self.assert_rejected(source, self.insert(source, body["id"], {"kind": "delay_value", "value": entry}))
        unrelated = "value = object.entry_result\n"
        self.assertEqual([], list(expressions_in(self.analyze(unrelated))))
        self.assert_rejected(base, self.replace_expression(base, field, {"kind": "entry_result", "binding": "other"}))
        self.assert_rejected(base, self.replace_expression(base, field, entry, revision="stale"))
        plain = "with macro.execution_group('Plain') as group:\n    if group.allowed:\n        value = 1\n"
        self.assert_rejected(plain, self.replace_expression(plain, self.expression(self.analyze(plain), "1"), entry))
        self.assertEqual([{"binding": "group", "label": "Fresh"}], allowed["entry_results"])

    def test_raw_mixed_or_entry_is_available_without_promising_a_positive_alias(self):
        check = ("macro.check_screen({'ready': {'kind': 'image', 'target': 'ready'}, "
                 "'label': {'kind': 'text', 'target': 'start'}}, lambda found: found['ready'] or found['label'])")
        source = ("with macro.execution_group('Either', entry_check=lambda: " + check + ") as group:\n"
                  "    if group.allowed:\n        observed = group.entry_result\n")
        analysis = self.analyze(source)
        body = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([], body["image_results"])
        self.assertEqual([{"binding": "group", "label": "Either"}], body["entry_results"])
        field = self.expression(analysis, "group.entry_result")
        self.assertEqual({"kind": "entry_result", "binding": "group"}, field["value"])
        selected = {"kind": "item_access", "collection": field["value"], "key": {"kind": "text", "value": "ready"}}
        self.assert_structure_applied(source, self.replace_expression(source, field, selected))
        self.assert_rejected(source, self.insert(source, body["id"], {"kind": "tap_group_result", "binding": "group", "alias": "ready"}))

    def test_new_fresh_entry_references_must_keep_authority_in_the_regenerated_program(self):
        source = ("with macro.execution_group('Fresh', entry_check=lambda: ready) as group:\n"
                  "    if group.allowed:\n        pass\n")
        body = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        entry = {"kind": "entry_result", "binding": "group"}
        templates = [
            {"kind": "assign", "name": "group", "value": entry},
            {"kind": "for_each", "name": "group", "iterable": entry},
            {"kind": "function", "name": "helper", "parameters": [{"name": "group", "default": entry}]},
        ]
        for template in templates[:2]:
            with self.subTest(template=template):
                self.assert_rejected(source, self.insert(source, body["id"], template))
        # A parameter belongs to the new function; its default reads the parent
        # once at definition time and does not shadow the surrounding group.
        self.assert_structure_applied(source, self.insert(source, body["id"], templates[2]))
        self.assert_structure_applied(source, self.insert(source, body["id"],
                                     {"kind": "assign", "name": "saved", "value": entry}))

    def test_dynamic_waits_and_delays_render_ordinary_values_and_literal_waits_stay_compatible(self):
        checks = [{"kind": "image_check", "target_id": "ready"}, {"kind": "color_check", "target_id": "red"},
                  {"kind": "text_check", "target_id": "start", "min_similarity": 90},
                  {"kind": "images_check", "condition": {"kind": "all", "children": [
                      {"kind": "image", "alias": "a", "target_id": "ready"},
                      {"kind": "color", "alias": "b", "target_id": "red"}]}}]
        timeout = {"kind": "binary", "operator": "+", "left": {"kind": "setting", "key": "timeout"},
                   "right": {"kind": "function_call", "name": "extra_seconds", "arguments": []}}
        for check in checks:
            with self.subTest(kind=check["kind"]):
                wait = {"kind": "wait_value", "detection": check, "timeout": timeout}
                result = self.insert("", template={"kind": "assign", "name": "observed", "value": wait})
                self.assert_structure_applied("", result)
                field = next(expressions_in(result["analysis"]))
                self.assertEqual(wait, field["value"])
                self.assert_structure_applied(result["analysis"]["source"],
                                             self.replace_expression(result["analysis"]["source"], field, wait))
                conditional = self.insert("", template={"kind": "value_if", "value": wait, "include_else": True})
                self.assert_structure_applied("", conditional)
                legacy = {**check, "kind": check["kind"].replace("_check", "_wait"), "timeout_seconds": 2.5}
                old = self.insert("", template={"kind": "assign", "name": "observed", "value": legacy})
                self.assert_structure_applied("", old)
                self.assertEqual(legacy, next(expressions_in(old["analysis"]))["value"])
        delay = self.insert("# keep\r\n", template={"kind": "delay_value", "value": timeout})
        self.assert_structure_applied("# keep\r\n", delay)
        self.assertEqual("# keep\r\nmacro.sleep(((macro.setting('timeout')) + (extra_seconds())))\r\n",
                         delay["analysis"]["source"])
        self.assertEqual(timeout, next(expressions_in(delay["analysis"]))["value"])

    def test_standalone_wait_template_reopens_immediate_predicates_with_one_dynamic_timeout(self):
        condition = {"kind": "all", "children": [
            {"kind": "image", "alias": "ready", "target_id": "ready image"},
            {"kind": "not", "child": {"kind": "color", "alias": "red", "target_id": "red pixel"}}]}
        cases = (
            ({"kind": "image_check", "target_id": "ready"}, "macro.detect_image('ready')"),
            ({"kind": "color_check", "target_id": "red", "threshold": 7}, "macro.detect_color('red', threshold=7)"),
            ({"kind": "text_check", "target_id": "start", "min_similarity": 90},
             "macro.detect_text('start', min_similarity=90)"),
            ({"kind": "images_check", "condition": condition},
             "macro.check_screen({'ready': {'kind': 'image', 'target': 'ready image'}, "
             "'red': {'kind': 'color', 'target': 'red pixel'}}, lambda found: (found['ready'] and (not found['red'])))"),
            ({"kind": "function_call", "name": "ready", "arguments": [
                {"value": {"kind": "setting", "key": "mode"}}, {"name": "attempt", "value": {"kind": "int", "value": 2}}]},
             "ready(macro.setting('mode'), attempt=2)"),
        )
        timeout = {"kind": "setting", "key": "timeout"}
        for predicate, expression in cases:
            with self.subTest(kind=predicate["kind"]):
                result = self.insert("", template={"kind": "wait_for_value", "detection": predicate, "timeout": timeout})
                self.assert_structure_applied("", result)
                source = result["analysis"]["source"]
                expected = "macro.wait_for(lambda: " + expression + ", timeout=macro.setting('timeout'))"
                self.assertEqual(expected + "\n", source)
                fields = result["analysis"]["statements"][0]["expressions"]
                self.assertEqual(["wait", "timeout", "predicate"],
                                 [field["id"].split("/expression/")[1] for field in fields])
                self.assertEqual({"kind": "wait_value", "detection": predicate, "timeout": timeout}, fields[0]["value"])
                self.assertEqual(timeout, fields[1]["value"])
                self.assertEqual(predicate, fields[2]["value"])
                self.assert_structure_applied(source, self.replace_expression(source, fields[2], predicate))
                changed = self.replace_expression(source, fields[1], {"kind": "function_call", "name": "seconds"})
                self.assert_structure_applied(source, changed)
                self.assertEqual(expected.replace("macro.setting('timeout')", "seconds()") + "\n",
                                 changed["analysis"]["source"])

    def test_standalone_wait_insertion_preserves_utf16_crlf_body_and_literal_timeout(self):
        source = "# 🙂 retained\r\ndef battle():\r\n\tmacro.report('keep')  # exact\r\nafter = 7\r\n"
        target = "quoted ' target\n🙂"
        template = {"kind": "wait_for_value", "detection": {"kind": "image_check", "target_id": target},
                    "timeout": {"kind": "decimal", "value": 0.5}}
        result = self.insert(source, "statement/0/body", template)
        self.assert_structure_applied(source, result)
        expected_wait = "\tmacro.wait_for(lambda: macro.detect_image(" + repr(target) + "), timeout=0.5)\r\n"
        self.assertEqual(source.replace("after = 7\r\n", expected_wait + "after = 7\r\n"),
                         result["analysis"]["source"])
        fields = result["analysis"]["statements"][0]["blocks"][0]["statements"][1]["expressions"]
        self.assertEqual({"kind": "image_wait", "target_id": target, "timeout_seconds": 0.5}, fields[0]["value"])
        self.assert_rejected(source, self.insert(source, "statement/0/body", template, revision="stale"))

    def test_standalone_wait_rejects_nested_waits_unsupported_predicates_and_shared_budget_overflow(self):
        immediate = {"kind": "image_check", "target_id": "ready"}
        timeout = {"kind": "int", "value": 2}
        invalid_predicates = (
            {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 5},
            {"kind": "images_wait", "condition": {"kind": "image", "alias": "a", "target_id": "ready"}, "timeout_seconds": 5},
            {"kind": "wait_value", "detection": immediate, "timeout": timeout},
            {"kind": "helper_wait", "name": "ready", "timeout": timeout},
            {"kind": "bool", "value": True}, {"kind": "reference", "name": "ready"},
            {"kind": "binary", "operator": "and", "left": immediate, "right": immediate},
        )
        source = "# retained\nvalue  =  3\n"
        base = {"kind": "wait_for_value", "detection": immediate, "timeout": timeout}
        for predicate in invalid_predicates:
            with self.subTest(predicate=predicate):
                self.assert_rejected(source, self.insert(source, template={**base, "detection": predicate}))
        for malformed in ({**base, "unexpected": True}, {"kind": "wait_for_value", "detection": immediate}):
            self.assert_rejected(source, self.insert(source, template=malformed))
        helper = {"kind": "function_call", "name": "ready", "arguments": [{"value": {"kind": "none"}} for _ in range(61)]}
        self.assert_structure_applied(source, self.insert(source, template={**base, "detection": helper}))
        too_wide = {**helper, "arguments": helper["arguments"] + [{"value": {"kind": "none"}}]}
        self.assert_rejected(source, self.insert(source, template={**base, "detection": too_wide}))

    def test_legacy_wait_timeout_transport_retains_unchanged_source_and_signed_zero(self):
        detectors = ("macro.detect_image('ready')", "macro.detect_color('red')", "macro.detect_text('start')",
                     "macro.check_images({'a': {'target': 'ready'}}, lambda found: found['a'])")
        for detector in detectors:
            for spelling in ("2.0", "2e0", "2", "-0.0"):
                with self.subTest(detector=detector, spelling=spelling):
                    text = "macro.wait_for(lambda: " + detector + ", timeout = " + spelling + " )"
                    source = "# 🙂 retain\r\nobserved = [" + text + "]  # exact\r\n"
                    field = self.expression(self.analyze(source), "[" + text + "]")
                    value = copy.deepcopy(field["value"])
                    # Emulate JSONObject's integral Double transport and the
                    # explicit sentinel used for its negative-zero exception.
                    value["items"][0]["timeout_seconds"] = "-0.0" if spelling == "-0.0" else 2
                    result = self.replace_expression(source, field, value)
                    self.assert_structure_applied(source, result)
                    self.assertEqual(source, result["analysis"]["source"])
                    if spelling == "-0.0":
                        value["items"][0]["timeout_seconds"] = 0
                        changed = self.replace_expression(source, field, value)
                        self.assert_structure_applied(source, changed)
                        self.assertNotEqual(source, changed["analysis"]["source"])
        template = {"kind": "image_if", "target_id": "ready", "timeout_seconds": "-0.0", "include_else": False}
        inserted = self.insert("", template=template)
        self.assert_structure_applied("", inserted)
        self.assertIn("timeout=-0.0", inserted["analysis"]["source"])
        for invalid in ("0.0", "-1.0", "nan", True):
            with self.subTest(invalid=invalid):
                self.assert_rejected("", self.insert("", template={**template, "timeout_seconds": invalid}))

    def test_wait_timeout_evaluates_once_outside_repeated_predicate_and_analysis_executes_nothing(self):
        calls = []
        class MacroProbe:
            def detect_image(self, target):
                calls.append(("detect", target))
                return {"x": 4, "y": 7} if calls.count(("detect", target)) == 3 else None
            def wait_for(self, predicate, timeout):
                self.assert_timeout = timeout
                return next(found for _ in range(3) if (found := predicate()))
            def sleep(self, seconds):
                calls.append(("sleep", seconds))
        def seconds():
            calls.append("timeout")
            return 3
        typed = {"kind": "wait_value", "detection": {"kind": "image_check", "target_id": "ready"},
                 "timeout": {"kind": "function_call", "name": "seconds", "arguments": []}}
        macro = MacroProbe()
        self.assertEqual({"x": 4, "y": 7}, eval(analyzer._value_source(typed), {"macro": macro, "seconds": seconds}))
        self.assertEqual(3, macro.assert_timeout)
        self.assertEqual(["timeout", ("detect", "ready"), ("detect", "ready"), ("detect", "ready")], calls)
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            source = ("def seconds():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\n    return 2\n"
                      "observed = macro.wait_for(lambda: macro.detect_image('ready'), timeout=seconds())\n"
                      "macro.sleep(seconds())\n")
            analysis = self.analyze(source)
            field = self.expression(analysis, "macro.wait_for(lambda: macro.detect_image('ready'), timeout=seconds())")
            self.assertEqual(typed, field["value"])
            self.assert_structure_applied(source, self.replace_expression(source, field, typed))
            self.assert_structure_applied(source, self.insert(source, template={"kind": "delay_value", "value": typed["timeout"]}))
            self.assertFalse(marker.exists())

    def test_known_action_arguments_reopen_exact_fields_without_changing_call_order_or_sibling_values(self):
        source = ("# 🙂 keep\r\nmacro.tap(  x + 2, y, duration = macro.setting('hold') )  # target\r\n"
                  "macro.swipe(1, 2, 3, 4, duration=0.4)\r\n"
                  "macro.report(['done', total])\r\nmacro.sleep(round_delay)\r\n"
                  "consume(first, fallback = choose(2))\r\n")
        analysis = self.analyze(source)
        fields = list(expressions_in(analysis))
        self.assertEqual(12, len(fields))
        self.assertEqual(["argument/0", "argument/1", "keyword/duration"],
                         [field["id"].split("/expression/")[1] for field in analysis["statements"][0]["expressions"]])
        field = self.expression(analysis, "macro.setting('hold')")
        replacement = {"kind": "binary", "operator": "+", "left": field["value"], "right": {"kind": "decimal", "value": 0.1}}
        result = self.replace_expression(source, field, replacement)
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("macro.setting('hold')", "((macro.setting('hold')) + (0.1))"), result["analysis"]["source"])
        argument = self.expression(analysis, "choose(2)")
        changed = self.replace_expression(source, argument, {"kind": "none"})
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace("choose(2)", "None"), changed["analysis"]["source"])
        unchanged = self.replace_expression(source, field, field["value"])
        self.assert_structure_applied(source, unchanged)
        self.assertEqual(source, unchanged["analysis"]["source"])
        self.assert_rejected(source, self.replace_expression(source, field, replacement, revision="stale"))

    def test_unknown_attribute_actions_unpacking_and_comment_bearing_arguments_keep_source_fallback(self):
        calls = ("object.member.tap(1, 2)", "macro.unknown(1)", "consume(*items, value=2)",
                 "consume(1, **options)", "macro.tap(*coordinates, duration=2)",
                 "macro.tap((left +  # retain\n           2), right)")
        for call in calls:
            with self.subTest(call=call):
                source = call + "\n"
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                fields = list(expressions_in(analysis))
                if call.startswith("macro.tap((left"):
                    self.assertEqual(["right"], [field["source_text"] for field in fields])
                else:
                    self.assertEqual([], fields)
                self.assertEqual(source, analysis["source"])

    def test_wait_value_limits_include_detection_timeout_and_reject_invalid_wrappers(self):
        check = {"kind": "image_check", "target_id": "ready"}
        timeout = {"kind": "function_call", "name": "seconds", "arguments": [{"value": {"kind": "none"}}] * 61}
        value = {"kind": "wait_value", "detection": check, "timeout": timeout}
        accepted = self.insert("", template={"kind": "assign", "name": "observed", "value": value})
        self.assert_structure_applied("", accepted)
        self.assertEqual(value, next(expressions_in(accepted["analysis"]))["value"])
        too_wide = {**value, "timeout": {**timeout, "arguments": timeout["arguments"] + [{"value": {"kind": "none"}}]}}
        deep_timeout = {"kind": "reference", "name": "timeout"}
        for _ in range(6):
            deep_timeout = {"kind": "unary", "operator": "+", "operand": deep_timeout}
        boundary = {"kind": "wait_value", "detection": check, "timeout": deep_timeout}
        self.assert_structure_applied("", self.insert("", template={"kind": "assign", "name": "observed", "value": boundary}))
        invalid = [too_wide, {**boundary, "timeout": {"kind": "unary", "operator": "+", "operand": deep_timeout}},
                   {"kind": "wait_value", "detection": {"kind": "reference", "name": "ready"}, "timeout": {"kind": "int", "value": 2}},
                   {"kind": "wait_value", "detection": {"kind": "image_wait", "target_id": "ready", "timeout_seconds": 2},
                    "timeout": {"kind": "int", "value": 2}},
                   {**value, "source": "evil()"}]
        for typed in invalid:
            with self.subTest(value=typed):
                self.assert_rejected("", self.insert("", template={"kind": "assign", "name": "observed", "value": typed}))

    def test_named_helper_waits_round_trip_bounded_conditions_and_standalone_steps(self):
        timeout = {"kind": "binary", "operator": "+", "left": {"kind": "setting", "key": "seconds"},
                   "right": {"kind": "int", "value": 1}}
        wait = {"kind": "helper_wait", "name": "ready", "timeout": timeout}
        for template in ({"kind": "assign", "name": "observed", "value": wait},
                         {"kind": "value_if", "value": wait, "include_else": True}, wait):
            with self.subTest(template=template["kind"]):
                result = self.insert("# 🙂 keep\r\n", template=template)
                self.assert_structure_applied("# 🙂 keep\r\n", result)
                expected = "macro.wait_for(ready, timeout=((macro.setting('seconds')) + (1)))"
                field = self.expression(result["analysis"], expected)
                self.assertEqual(wait, field["value"])
                same = self.replace_expression(result["analysis"]["source"], field, field["value"])
                self.assert_structure_applied(result["analysis"]["source"], same)
                self.assertEqual(result["analysis"]["source"], same["analysis"]["source"])

    def test_helper_wait_and_inline_helper_call_preserve_callable_capture_and_per_poll_inputs(self):
        # Trusted semantic probes of emitted syntax: direct callbacks are looked
        # up before timeout evaluation; lambda helper calls resolve on each poll.
        for inline in (False, True):
            with self.subTest(inline=inline):
                calls = []
                polls = [0]
                inputs = [0]
                namespace = {}
                def old(*args):
                    calls.append(("old", args))
                    polls[0] += 1
                    return {"x": 4, "y": 7} if polls[0] == 3 else None
                def new(*args):
                    calls.append(("new", args))
                    polls[0] += 1
                    return {"x": 8, "y": 9} if polls[0] == 3 else None
                def seconds():
                    calls.append("timeout")
                    namespace["ready"] = new
                    return 3
                def next_input():
                    inputs[0] += 1
                    calls.append(("input", inputs[0]))
                    return inputs[0]
                class MacroProbe:
                    def wait_for(self, predicate, timeout):
                        self.timeout = timeout
                        return next(found for _ in range(3) if (found := predicate()))
                macro = MacroProbe()
                namespace.update(macro=macro, ready=old, seconds=seconds, next_input=next_input)
                timeout = {"kind": "function_call", "name": "seconds"}
                value = {"kind": "wait_value", "detection": {"kind": "function_call", "name": "ready",
                         "arguments": [{"value": {"kind": "function_call", "name": "next_input"}}]},
                         "timeout": timeout} if inline else {"kind": "helper_wait", "name": "ready", "timeout": timeout}
                found = eval(analyzer._value_source(value), namespace)
                self.assertEqual(3, macro.timeout)
                self.assertEqual({"x": 8, "y": 9} if inline else {"x": 4, "y": 7}, found)
                self.assertEqual(["timeout", ("input", 1), ("new", (1,)), ("input", 2), ("new", (2,)),
                                  ("input", 3), ("new", (3,))] if inline else
                                 ["timeout", ("old", ()), ("old", ()), ("old", ())], calls)

    def test_helper_wait_noop_and_partial_edits_retain_utf16_crlf_and_other_arguments(self):
        source = "# 😀 keep\r\nmacro.wait_for( ready, timeout = 2e0 )  # retained\r\n"
        analysis = self.analyze(source)
        fields = analysis["statements"][0]["expressions"]
        self.assertEqual(["wait", "timeout", "callback"], [field["id"].split("/expression/")[1] for field in fields])
        whole = self.expression(analysis, "macro.wait_for( ready, timeout = 2e0 )")
        self.assertEqual({"kind": "helper_wait", "name": "ready", "timeout": {"kind": "decimal", "value": 2.0}}, whole["value"])
        same = self.replace_expression(source, whole, whole["value"])
        self.assert_structure_applied(source, same)
        self.assertEqual(source, same["analysis"]["source"])
        callback = self.expression(analysis, "ready")
        self.assertEqual("ready", source_at(source, callback["span"]))
        changed = self.replace_expression(source, callback, {"kind": "reference", "name": "popup"})
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace(" ready,", " popup,"), changed["analysis"]["source"])
        timeout = self.expression(analysis, "2e0")
        changed = self.replace_expression(source, timeout, {"kind": "setting", "key": "seconds"})
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace("2e0", "macro.setting('seconds')"), changed["analysis"]["source"])
        self.assert_rejected(source, self.replace_expression(source, callback, {"kind": "reference", "name": "popup"}, revision="stale"))
        self.assert_rejected(source, self.replace_expression(source, callback, {"kind": "reference", "name": "popup"}, field_id="forged/callback"))

    def test_inline_helper_wait_exposes_predicate_and_timeout_without_changing_lambda_semantics(self):
        text = "macro.wait_for(lambda: ready(macro.setting('points'), limit=2), timeout = 5)"
        source = "# 😀 keep\r\n" + text + "  # retained\r\n"
        analysis = self.analyze(source)
        fields = analysis["statements"][0]["expressions"]
        self.assertEqual(["wait", "timeout", "predicate"], [field["id"].split("/expression/")[1] for field in fields])
        whole = self.expression(analysis, text)
        predicate = self.expression(analysis, "ready(macro.setting('points'), limit=2)")
        self.assertEqual("wait_value", whole["value"]["kind"])
        self.assertEqual({"kind": "function_call", "name": "ready", "arguments": [
            {"value": {"kind": "setting", "key": "points"}}, {"name": "limit", "value": {"kind": "int", "value": 2}}]}, predicate["value"])
        same = self.replace_expression(source, whole, whole["value"])
        self.assert_structure_applied(source, same)
        self.assertEqual(source, same["analysis"]["source"])
        changed_value = copy.deepcopy(predicate["value"])
        changed_value["arguments"][1]["value"]["value"] = 4
        changed = self.replace_expression(source, predicate, changed_value)
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace("limit=2", "limit=4"), changed["analysis"]["source"])

    def test_helper_execution_groups_use_raw_fresh_results_only_and_exact_callback_fields(self):
        for policy in ("wait", "cancel", "concurrent"):
            with self.subTest(policy=policy):
                inserted = self.insert("# 😀 keep\r\n", template={"kind": "helper_execution_group", "label": "Ready",
                    "policy": policy, "name": "ready"})
                self.assert_structure_applied("# 😀 keep\r\n", inserted)
                source = inserted["analysis"]["source"]
                self.assertIn("entry_check=ready", source)
                group = inserted["analysis"]["statements"][0]
                callback = self.expression(inserted["analysis"], "ready")
                self.assertTrue(callback["id"].endswith("/expression/keyword/entry_check"))
                self.assertEqual({"kind": "reference", "name": "ready"}, callback["value"])
                body = group["blocks"][0]
                allowed, denied = body["statements"][0]["blocks"]
                self.assertEqual([], body["entry_results"])
                self.assertEqual([{"binding": "_macrion_group_1", "label": "Ready"}], allowed["entry_results"])
                self.assertEqual([], allowed["image_results"])
                self.assertEqual([], denied["entry_results"])
                self.assert_rejected(source, self.insert(source, allowed["id"], {"kind": "tap_group_result", "binding": "_macrion_group_1"}))
                changed = self.replace_expression(source, callback, {"kind": "reference", "name": "popup"})
                self.assert_structure_applied(source, changed)
                self.assertEqual(source.replace("entry_check=ready", "entry_check=popup"), changed["analysis"]["source"])

    def test_inline_helper_group_predicate_edits_keep_body_and_never_infer_image_matches(self):
        source = ("# 😀 keep\r\nwith macro.execution_group( 'Ready', policy='wait', "
                  "entry_check=lambda: ready(macro.setting('points'), limit=2) ) as group:\r\n"
                  "\tif group.allowed:\r\n\t\tmacro.report(group.entry_result)  # body\r\n"
                  "\telse:\r\n\t\tpass\r\n")
        analysis = self.analyze(source)
        field = self.expression(analysis, "ready(macro.setting('points'), limit=2)")
        self.assertTrue(field["id"].endswith("/expression/entry_predicate"))
        body = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([{"binding": "group", "label": "Ready"}], body["entry_results"])
        self.assertEqual([], body["image_results"])
        value = copy.deepcopy(field["value"])
        value["name"] = "popup"
        changed = self.replace_expression(source, field, value)
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace("ready(macro.setting('points'), limit=2)", "popup(macro.setting('points'), limit=2)"),
                         changed["analysis"]["source"])
        self.assert_rejected(source, self.replace_expression(source, field, {"kind": "reference", "name": "ready"}))

    def test_helper_callback_fields_reject_eager_calls_noncallables_and_statement_injection(self):
        for source, text in (("macro.wait_for(ready, timeout=2)\n", "ready"),
                             ("with macro.execution_group('Ready', entry_check=ready) as group:\n    pass\n", "ready")):
            field = self.expression(self.analyze(source), text)
            for value in ({"kind": "function_call", "name": "ready"}, {"kind": "none"}, {"kind": "int", "value": 3},
                          {"kind": "reference", "name": "ready\nraise RuntimeError('bad')"},
                          {"kind": "reference", "name": "ready", "source": "evil()"}):
                with self.subTest(source=source, value=value):
                    self.assert_rejected(source, self.replace_expression(source, field, value))
        source = "macro.wait_for(lambda: ready(), timeout=2)\n"
        field = self.expression(self.analyze(source), "macro.wait_for(lambda: ready(), timeout=2)")
        self.assert_rejected(source, self.replace_expression(source, field, {"kind": "function_call", "name": "ready"}))

    def test_unsupported_helper_wait_and_group_callbacks_keep_source_fallback(self):
        waits = ("macro.wait_for(ready, timeout=2, extra=1)", "macro.wait_for(*callbacks, timeout=2)",
                 "macro.wait_for(ready, **options)", "macro.wait_for(lambda value: ready(value), timeout=2)",
                 "macro.wait_for(lambda: ready(*items), timeout=2)", "macro.wait_for(lambda: ready(**options), timeout=2)",
                 "macro.wait_for(holder.ready, timeout=2)")
        for wait in waits:
            source = "observed = " + wait + "\n"
            analysis = self.analyze(source)
            self.assertTrue(analysis["valid"])
            self.assertEqual([], analysis["statements"][0]["expressions"])
            self.assertEqual(source, analysis["source"])
        checks = ("ready", "lambda: ready(*items)", "lambda value: ready(value)")
        for check in checks:
            # A context containing ** options is deliberately not a known owner.
            source = ("with macro.execution_group('Ready', entry_check=" + check + ", **options) as group:\n"
                      "    if group.allowed:\n        value = 1\n")
            analysis = self.analyze(source)
            self.assertTrue(analysis["valid"])
            self.assertEqual([], analysis["statements"][0]["expressions"])
            allowed = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
            self.assertEqual([], allowed["entry_results"])

    def test_helper_group_raw_results_obey_allowed_nested_definition_and_shadowing_scopes(self):
        source = ("with macro.execution_group('Outer', entry_check=ready) as outer:\n"
                  "    if outer.allowed:\n"
                  "        def helper():\n            value = outer.entry_result\n"
                  "        with macro.execution_group('Inner', entry_check=popup) as inner:\n"
                  "            if inner.allowed:\n                value = [outer.entry_result, inner.entry_result]\n"
                  "            else:\n                value = outer.entry_result\n"
                  "    else:\n        denied = outer.entry_result\n")
        analysis = self.analyze(source)
        allowed, denied = analysis["statements"][0]["blocks"][0]["statements"][0]["blocks"]
        helper = allowed["statements"][0]["blocks"][0]
        self.assertEqual([], helper["entry_results"])
        self.assertEqual([], helper["statements"][0]["expressions"])
        self.assertEqual([], denied["entry_results"])
        self.assertEqual([], denied["statements"][0]["expressions"])
        inner_allowed, inner_denied = allowed["statements"][1]["blocks"][0]["statements"][0]["blocks"]
        self.assertEqual([{"binding": "outer", "label": "Outer"}, {"binding": "inner", "label": "Inner"}],
                         inner_allowed["entry_results"])
        self.assertEqual([{"binding": "outer", "label": "Outer"}], inner_denied["entry_results"])
        selected = self.expression(analysis, "[outer.entry_result, inner.entry_result]")
        self.assert_structure_applied(source, self.replace_expression(source, selected, selected["value"]))
        self.assert_rejected(source, self.insert(source, inner_allowed["id"], {"kind": "assign", "name": "outer",
            "value": {"kind": "entry_result", "binding": "outer"}}))
        shadowed = source.replace("value = [outer.entry_result, inner.entry_result]", "outer = other\n                value = 1")
        shadowed_analysis = self.analyze(shadowed)
        one = self.expression(shadowed_analysis, "1")
        self.assert_rejected(shadowed, self.replace_expression(shadowed, one, {"kind": "entry_result", "binding": "outer"}))

    def test_helper_wait_and_inline_predicates_share_value_node_and_depth_bounds(self):
        leaf = {"kind": "none"}
        timeout = {"kind": "function_call", "name": "seconds", "arguments": [{"value": leaf}] * 62}
        direct = {"kind": "helper_wait", "name": "ready", "timeout": timeout}
        inline = {"kind": "wait_value", "detection": {"kind": "function_call", "name": "ready",
                  "arguments": [{"value": leaf}] * 61}, "timeout": {"kind": "int", "value": 2}}
        deepest = {"kind": "reference", "name": "seconds"}
        for _ in range(6):
            deepest = {"kind": "unary", "operator": "+", "operand": deepest}
        for value in (direct, inline, {"kind": "helper_wait", "name": "ready", "timeout": deepest}):
            result = self.insert("", template={"kind": "assign", "name": "observed", "value": value})
            self.assert_structure_applied("", result)
            self.assertEqual(value, next(expressions_in(result["analysis"]))["value"])
        invalid = [dict(direct, timeout=dict(timeout, arguments=timeout["arguments"] + [{"value": leaf}])),
                   dict(inline, detection=dict(inline["detection"], arguments=inline["detection"]["arguments"] + [{"value": leaf}])),
                   {"kind": "helper_wait", "name": "ready", "timeout": {"kind": "unary", "operator": "+", "operand": deepest}},
                   dict(direct, name="ready()"), dict(direct, source="evil()")]
        for value in invalid:
            with self.subTest(value=value):
                self.assert_rejected("", self.insert("", template={"kind": "assign", "name": "observed", "value": value}))

    def test_helper_analysis_and_source_edits_never_resolve_or_execute_predicates(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "must-not-exist"
            source = ("def ready():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\n    return True\n"
                      "observed = macro.wait_for(ready, timeout=2)\n"
                      "with macro.execution_group('Ready', entry_check=ready) as group:\n    if group.allowed:\n        pass\n")
            analysis = self.analyze(source)
            wait = self.expression(analysis, "macro.wait_for(ready, timeout=2)")
            same = self.replace_expression(source, wait, wait["value"])
            self.assert_structure_applied(source, same)
            self.assertEqual(source, same["analysis"]["source"])
            inserted = self.insert(source, template={"kind": "helper_execution_group", "label": "Next", "policy": "wait", "name": "ready"})
            self.assert_structure_applied(source, inserted)
            self.assertFalse(marker.exists())

    def test_exact_wait_timeout_edits_keep_the_complete_wait_within_its_shared_budget(self):
        source = "macro.wait_for(lambda: ready(" + ", ".join("None" for _ in range(61)) + "), timeout=2)\n"
        field = self.expression(self.analyze(source), "2")
        self.assertTrue(field["id"].endswith("/expression/timeout"))
        self.assert_rejected(source, self.replace_expression(source, field, {"kind": "list", "items": [{"kind": "none"}]}))
        source = "macro.wait_for(ready, timeout=seconds(" + ", ".join("None" for _ in range(62)) + "))\n"
        field = next(field for field in self.analyze(source)["statements"][0]["expressions"]
                     if field["id"].endswith("/expression/timeout"))
        value = copy.deepcopy(field["value"])
        value["arguments"].append({"value": {"kind": "none"}})
        self.assert_rejected(source, self.replace_expression(source, field, value))

    def test_prepared_condition_helpers_reopen_screen_conditions_and_raw_fresh_tap_inputs(self):
        proof = Path(__file__).resolve().parents[6] / "smartautoclicker/src/debug/assets/advanced-proofs/condition-helpers.py"
        source = proof.read_text(encoding="utf-8")
        analysis = self.analyze(source)
        self.assertTrue(analysis["valid"], analysis["diagnostics"])
        definitions = [statement for statement in analysis["statements"] if statement["kind"] == "FunctionDef"]
        for name in ("ready_condition", "done_condition"):
            definition = next(statement for statement in definitions if statement["title"] == "def " + name + "():")
            returned = definition["blocks"][0]["statements"][0]
            field = returned["expressions"][0]
            self.assertEqual("images_check", field["value"]["kind"])
            same = self.replace_expression(source, field, field["value"])
            self.assert_structure_applied(source, same)
            self.assertEqual(source, same["analysis"]["source"])
        recovery = next(statement for statement in definitions if statement["title"] == "def recovery():")
        group = next(statement for statement in recovery["blocks"][0]["statements"] if statement["kind"] == "With")
        self.assertEqual({"kind": "reference", "name": "ready_condition"}, group["expressions"][0]["value"])
        allowed = group["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([{"binding": "group", "label": "Screen recovery"}], allowed["entry_results"])
        self.assertEqual([], allowed["image_results"])
        tap = next(statement for statement in allowed["statements"] if statement["title"].startswith("macro.tap("))
        self.assertEqual(["argument/0", "argument/1"], [field["id"].split("/expression/")[1] for field in tap["expressions"]])
        for field in tap["expressions"]:
            self.assertEqual({"kind": "entry_result", "binding": "group"}, field["value"]["collection"]["collection"])
            same = self.replace_expression(source, field, field["value"])
            self.assert_structure_applied(source, same)
            self.assertEqual(source, same["analysis"]["source"])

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

    def test_mutation_templates_emit_real_item_stores_and_arithmetic_updates(self):
        reference = {"kind": "reference", "name": "progress"}
        key = {"kind": "text", "value": "battles:🙂"}
        leaf = {"kind": "int", "value": 2}
        target = {"kind": "item_access", "collection": reference, "key": key}
        result = self.insert("# keep\r\n", template={"kind": "set_item", "collection": reference,
                                                      "key": key, "value": leaf})
        self.assert_structure_applied("# keep\r\n", result)
        self.assertEqual("# keep\r\n(progress)['battles:🙂'] = 2\r\n", result["analysis"]["source"])
        for operator in ("+", "-", "*", "/", "//", "%", "**"):
            for selected in (reference, target):
                with self.subTest(operator=operator, target=selected):
                    result = self.insert("", template={"kind": "update", "target": selected,
                                                       "operator": operator, "value": leaf})
                    self.assert_structure_applied("", result)
                    statement = ast.parse(result["analysis"]["source"]).body[0]
                    self.assertIsInstance(statement, ast.AugAssign)
                    self.assertEqual(operator, analyzer._BINARY_OPERATORS[type(statement.op)])
                    self.assertIsInstance(statement.target.ctx, ast.Store)

    def test_set_item_and_update_keep_python_target_rhs_evaluation_order(self):
        # These are trusted semantic probes of emitted syntax, not authored macros.
        def call(name):
            return {"kind": "function_call", "name": name}
        for kind in ("set_item", "update"):
            with self.subTest(kind=kind):
                calls = []
                original = [4]
                class Items:
                    def __getitem__(self, key):
                        calls.append(("get", key))
                        return original
                    def __setitem__(self, key, value):
                        calls.append(("set", key, list(value)))
                items = Items()
                def collection():
                    calls.append("collection")
                    return items
                def key():
                    calls.append("key")
                    return "selected"
                def value():
                    calls.append("value")
                    return [7]
                target = {"kind": "item_access", "collection": call("collection"), "key": call("key")}
                template = {"kind": kind, "value": call("value")}
                if kind == "set_item":
                    template.update(collection=call("collection"), key=call("key"))
                else:
                    template.update(target=target, operator="+")
                result = self.insert("", template=template)
                self.assert_structure_applied("", result)
                exec(result["analysis"]["source"], {"collection": collection, "key": key, "value": value})
                if kind == "set_item":
                    self.assertEqual(["value", "collection", "key", ("set", "selected", [7])], calls)
                    self.assertEqual([4], original)
                else:
                    self.assertEqual(["collection", "key", ("get", "selected"), "value",
                                      ("set", "selected", [4, 7])], calls)
                    self.assertEqual([4, 7], original)

    def test_augmented_assignment_retains_list_aliasing_for_name_and_item_targets(self):
        for target in ({"kind": "reference", "name": "items"},
                       {"kind": "item_access", "collection": {"kind": "reference", "name": "progress"},
                        "key": {"kind": "text", "value": "items"}}):
            with self.subTest(target=target):
                result = self.insert("", template={"kind": "update", "target": target, "operator": "+",
                                                   "value": {"kind": "list", "items": [{"kind": "int", "value": 2}]}})
                self.assert_structure_applied("", result)
                items = [1]
                namespace = {"items": items, "progress": {"items": items}}
                exec(result["analysis"]["source"], namespace)
                self.assertEqual([1, 2], items)
                self.assertIs(items, namespace["items"])
                self.assertIs(items, namespace["progress"]["items"])

    def test_mutation_projection_offers_only_load_children_and_rhs(self):
        source = ("résumé['routes'][index]  =  choose()\r\n"
                  "résumé['routes'][index]  +=  adjustment\r\n"
                  "count  +=  1\r\n"
                  "remaining: int = count\r\n")
        analysis = self.analyze(source)
        self.assertTrue(analysis["valid"])
        for statement in analysis["statements"][:2]:
            self.assertEqual(["target/collection", "target/key", "value"],
                             [field["id"].split("/expression/")[1] for field in statement["expressions"]])
            self.assertEqual(["résumé['routes']", "index"],
                             [field["source_text"] for field in statement["expressions"][:2]])
            self.assertTrue(all(field["source_text"] != "résumé['routes'][index]"
                                for field in statement["expressions"]))
        self.assertEqual(["1"], [field["source_text"] for field in analysis["statements"][2]["expressions"]])
        self.assertEqual(["count"], [field["source_text"] for field in analysis["statements"][3]["expressions"]])

    def test_mutation_child_edits_preserve_surrounding_unicode_crlf_comments_and_spacing(self):
        source = "# 🙂 keep\r\ndef update():\r\n\trésumé[choisir()][('x', 2)]  +=  amount  # exact\r\n\treturn résumé\r\n"
        choices = (("résumé[choisir()]", {"kind": "item_access", "collection": {"kind": "reference", "name": "routes"},
                                        "key": {"kind": "int", "value": 1}}),
                   ("('x', 2)", {"kind": "text", "value": "位置:🙂"}),
                   ("amount", {"kind": "binary", "left": {"kind": "reference", "name": "offset"},
                               "operator": "+", "right": {"kind": "int", "value": 3}}))
        for text, replacement in choices:
            with self.subTest(field=text):
                field = self.expression(self.analyze(source), text)
                unchanged = self.replace_expression(source, field, field["value"])
                self.assert_structure_applied(source, unchanged)
                self.assertEqual(source, unchanged["analysis"]["source"])
                result = self.replace_expression(source, field, replacement)
                self.assert_structure_applied(source, result)
                self.assertEqual(source.replace(text, analyzer._value_source(replacement)), result["analysis"]["source"])

    def test_unsupported_mutation_targets_operators_and_layout_keep_source_fallback(self):
        sources = ("first = second = 3\n", "first, second = (1, 2)\n", "object.value = 3\n",
                   "items[1:] = [3]\n", "items[1:][0] = 3\n", "object.value += 3\n",
                   "items[1:] += [3]\n", "items[index] <<= 1\n", "items[index] @= matrix\n",
                   "macro = 3\n")
        for source in sources:
            with self.subTest(source=source):
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                fields = list(expressions_in(analysis))
                if isinstance(ast.parse(source).body[0], ast.Assign):
                    # Existing exact RHS editing survives unsupported target
                    # syntax; no new target child fields are offered there.
                    self.assertEqual(["value"], [field["id"].split("/expression/")[1] for field in fields])
                else:
                    self.assertEqual([], fields)
                self.assertEqual(source, analysis["source"])
        source = "items[(first +  # retain\n       second)] += 3\n"
        analysis = self.analyze(source)
        self.assertEqual(["items", "3"], [field["source_text"] for field in expressions_in(analysis)])

    def test_mutation_templates_validate_exact_fields_targets_and_arithmetic_operators(self):
        leaf = {"kind": "int", "value": 1}
        reference = {"kind": "reference", "name": "items"}
        valid_set = {"kind": "set_item", "collection": reference, "key": leaf, "value": leaf}
        valid_update = {"kind": "update", "target": reference, "operator": "+", "value": leaf}
        invalid = [
            {**valid_set, "collection": "items"}, {**valid_set, "key": None},
            {**valid_set, "source": "evil()"}, {key: value for key, value in valid_set.items() if key != "key"},
            {**valid_update, "target": leaf}, {**valid_update, "target": {"kind": "list", "items": []}},
            {**valid_update, "target": {"kind": "attribute", "source": "items.value"}},
            {**valid_update, "target": {"kind": "reference", "name": "macro"}},
            {**valid_update, "operator": "and"}, {**valid_update, "operator": "=="},
            {**valid_update, "operator": "<<"}, {**valid_update, "operator": "+="},
            {**valid_update, "operator": "\nraise RuntimeError()"}, {**valid_update, "operator": None},
            {**valid_update, "value": None}, {**valid_update, "extra": 1},
        ]
        for template in invalid:
            with self.subTest(template=template):
                self.assert_rejected("# unchanged\r\n", self.insert("# unchanged\r\n", template=template))

    def test_mutation_templates_share_one_value_budget_and_keep_depth_limits(self):
        leaf = {"kind": "int", "value": 1}
        reference = {"kind": "reference", "name": "items"}
        def expression(nodes):
            return {"kind": "function_call", "name": "choose",
                    "arguments": [{"value": leaf} for _ in range(nodes - 1)]}
        bounded = [
            {"kind": "set_item", "collection": expression(32), "key": expression(31), "value": leaf},
            {"kind": "update", "target": reference, "operator": "+", "value": expression(63)},
            {"kind": "update", "target": {"kind": "item_access", "collection": expression(30), "key": leaf},
             "operator": "+", "value": expression(32)},
        ]
        for template in bounded:
            self.assert_structure_applied("", self.insert("", template=template))
        excessive = copy.deepcopy(bounded)
        excessive[0]["key"] = expression(32)
        excessive[1]["value"] = expression(64)
        excessive[2]["value"] = expression(33)
        deep = reference
        for _ in range(8):
            deep = {"kind": "item_access", "collection": deep, "key": leaf}
        excessive.extend([
            {"kind": "set_item", "collection": deep, "key": leaf, "value": leaf},
            {"kind": "update", "target": deep, "operator": "+", "value": leaf},
        ])
        for template in excessive:
            with self.subTest(template=template):
                self.assert_rejected("", self.insert("", template=template))
        depth_eight = reference
        for _ in range(7):
            depth_eight = {"kind": "function_call", "name": "choose", "arguments": [{"value": depth_eight}]}
        result = self.insert("", template={"kind": "set_item", "collection": depth_eight, "key": leaf, "value": leaf})
        self.assert_structure_applied("", result)
        self.assertEqual(["target/collection", "target/key", "value"],
                         [field["id"].split("/expression/")[1] for field in expressions_in(result["analysis"])])

    def test_mutation_fresh_values_require_original_and_regenerated_group_authority(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        values['last'] = 1\n    else:\n        pass\n")
        allowed, denied = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"]
        fresh = {"kind": "entry_result", "binding": "group"}
        reference = {"kind": "reference", "name": "values"}
        key = {"kind": "text", "value": "last"}
        set_item = {"kind": "set_item", "collection": reference, "key": key, "value": fresh}
        update = {"kind": "update", "target": {"kind": "item_access", "collection": reference, "key": key},
                  "operator": "+", "value": {"kind": "item_access", "collection": fresh, "key": {"kind": "text", "value": "x"}}}
        for template in (set_item, update):
            self.assert_structure_applied(source, self.insert(source, allowed["id"], template))
            self.assert_rejected(source, self.insert(source, denied["id"], template))
        # These edits initially have fresh authority but their target write hides
        # the group's owner in the regenerated candidate source.
        group = {"kind": "reference", "name": "group"}
        for template in ({**set_item, "collection": group},
                         {**update, "target": group},
                         {**update, "target": {"kind": "item_access", "collection": group, "key": key}}):
            self.assert_rejected(source, self.insert(source, allowed["id"], template))
        field = self.expression(self.analyze(source), "values")
        hidden = {"kind": "item_access", "collection": group, "key": fresh}
        self.assert_rejected(source, self.replace_expression(source, field, hidden))

    def test_mutation_analysis_and_insertion_never_evaluate_collection_key_or_rhs(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "not-created"
            source = "def mark():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\nitems = {}\n"
            call = {"kind": "function_call", "name": "mark"}
            templates = ({"kind": "set_item", "collection": call, "key": call, "value": call},
                         {"kind": "update", "target": {"kind": "item_access", "collection": call, "key": call},
                          "operator": "+", "value": call})
            for template in templates:
                result = self.insert(source, template=template)
                self.assert_structure_applied(source, result)
                self.assertTrue(result["analysis"]["valid"])
            self.assertFalse(marker.exists())

    def test_function_parameter_edit_owns_only_exact_unicode_crlf_header_interior(self):
        source = ("# 🙂 exact\r\n@decorate(\"outside()\")\r\n"
                  "def résumé ( value, items = [1, (2, 3)], text=\"[)]🙂\" ) -> tuple[str, int]: # keep\r\n"
                  "\treturn (value, items)  # unchanged body\r\n"
                  "résumé(4)  # unchanged call\r\n")
        field = self.function_parameters(self.analyze(source))
        self.assertEqual(" value, items = [1, (2, 3)], text=\"[)]🙂\" ", field["source_text"])
        self.assertEqual(field["source_text"], source_at(source, field["span"]))
        self.assertEqual(["value", "items", "text"], [parameter["name"] for parameter in field["parameters"]])
        changed_parameters = copy.deepcopy(field["parameters"])
        changed_parameters[1]["default"] = {"kind": "dictionary", "entries": []}
        changed_parameters.append({"name": "enabled", "default": {"kind": "bool", "value": True}})
        result = self.replace_parameters(source, field, changed_parameters)
        self.assert_structure_applied(source, result)
        replacement = analyzer._parameters_source(changed_parameters)
        self.assertEqual(source.replace(field["source_text"], replacement), result["analysis"]["source"])
        self.assertEqual(field["span"], result["source_patch"]["span"])
        self.assertEqual(field["source_text"], result["source_patch"]["expected_text"])
        self.assertEqual(replacement, result["source_patch"]["replacement_text"])
        old, new = ast.parse(source), ast.parse(result["analysis"]["source"])
        old.body[0].args = new.body[0].args
        self.assertEqual(ast.dump(old), ast.dump(new))

    def test_function_parameter_unchanged_apply_retains_multiline_parentheses_spacing_and_signed_zero(self):
        source = ("def calculate(\r\n"
                  "    count = (2.0),\r\n"
                  "    adjustment = (-0.0),\r\n"
                  "    enabled = first and second and third,\r\n"
                  "    items = [1,\r\n        2],\r\n"
                  ") -> int:\r\n    return count  # exact\r\n")
        field = self.function_parameters(self.analyze(source))
        same = self.replace_parameters(source, field, field["parameters"])
        self.assert_structure_applied(source, same)
        self.assertEqual(source, same["analysis"]["source"])
        transported = copy.deepcopy(field["parameters"])
        transported[0]["default"]["value"] = 2
        transported[1]["default"]["value"] = "-0.0"
        same = self.replace_parameters(source, field, transported)
        self.assert_structure_applied(source, same)
        self.assertEqual(source, same["analysis"]["source"])
        transported[1]["default"]["value"] = 0.0
        changed = self.replace_parameters(source, field, transported)
        self.assert_structure_applied(source, changed)
        self.assertNotEqual(source, changed["analysis"]["source"])
        self.assertIn("adjustment=0.0", changed["analysis"]["source"])
        self.assertTrue(changed["analysis"]["source"].endswith(") -> int:\r\n    return count  # exact\r\n"))
        normalized_name_source = "def K( K = 2 ): return K\n"
        normalized_field = self.function_parameters(self.analyze(normalized_name_source))
        self.assertEqual("K", normalized_field["parameters"][0]["name"])
        normalized_same = self.replace_parameters(normalized_name_source, normalized_field, normalized_field["parameters"])
        self.assert_structure_applied(normalized_name_source, normalized_same)
        self.assertEqual(normalized_name_source, normalized_same["analysis"]["source"])

    def test_function_parameter_edit_supports_empty_signatures_inline_bodies_and_nested_definitions(self):
        for source in ("def run( ): return 7  # exact\n", "@decorator\ndef run():\n    return 7\n"):
            field = self.function_parameters(self.analyze(source))
            self.assertEqual([], field["parameters"])
            same = self.replace_parameters(source, field, [])
            self.assert_structure_applied(source, same)
            self.assertEqual(source, same["analysis"]["source"])
            added = self.replace_parameters(source, field, [{"name": "count", "default": {"kind": "int", "value": 3}}])
            self.assert_structure_applied(source, added)
            updated = self.function_parameters(added["analysis"])
            removed = self.replace_parameters(added["analysis"]["source"], updated, [])
            self.assert_structure_applied(added["analysis"]["source"], removed)
            self.assertIn("run()", removed["analysis"]["source"])
        source = "def outer():\n    def inner(value=1):\n        return value\n    return inner()\n"
        field = self.function_parameters(self.analyze(source), "statement/0/body/0")
        result = self.replace_parameters(source, field, [{"name": "value", "default": {"kind": "int", "value": 4}}])
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace("value=1", "value=4"), result["analysis"]["source"])

    def test_function_parameter_edit_keeps_default_outer_name_and_mutable_evaluation_semantics(self):
        source = "value = 7\ndef collect(value=value, items=[]):\n    return (value, items)\n"
        field = self.function_parameters(self.analyze(source), "statement/1")
        self.assertEqual({"kind": "reference", "name": "value"}, field["parameters"][0]["default"])
        self.assertEqual({"kind": "list", "items": []}, field["parameters"][1]["default"])
        changed = copy.deepcopy(field["parameters"])
        changed[0]["default"] = {"kind": "binary", "left": {"kind": "reference", "name": "value"},
                                 "operator": "+", "right": {"kind": "int", "value": 1}}
        result = self.replace_parameters(source, field, changed)
        self.assert_structure_applied(source, result)
        arguments = ast.parse(result["analysis"]["source"]).body[1].args
        self.assertIsInstance(arguments.defaults[0], ast.BinOp)
        self.assertIsInstance(arguments.defaults[1], ast.List)
        self.assertEqual(source.split("\n", 1)[1].split(":", 1)[1],
                         result["analysis"]["source"].split("\n", 1)[1].split(":", 1)[1])

    def test_function_parameter_edit_does_not_rename_function_body_or_calls(self):
        source = "def compute(value=1):\n    return value\ncompute(value=3)\n"
        field = self.function_parameters(self.analyze(source))
        result = self.replace_parameters(source, field, [{"name": "renamed", "default": {"kind": "int", "value": 2}}])
        self.assert_structure_applied(source, result)
        self.assertEqual("def compute(renamed=2):\n    return value\ncompute(value=3)\n", result["analysis"]["source"])

    def test_unsupported_function_signatures_and_comments_retain_source_and_body_fields(self):
        sources = ("def run(x, /, y=2):\n    return 3\n", "def run(*, x=2):\n    return 3\n",
                   "def run(*args):\n    return 3\n", "def run(**kwargs):\n    return 3\n",
                   "def run(x: int = 2):\n    return 3\n", "def run[T](x=2):\n    return 3\n",
                   "async def run(x=2):\n    return 3\n", "def run(x=object.value):\n    return 3\n",
                   "def run(\n    x=2,  # retained parameter comment\n):\n    return 3\n")
        for source in sources:
            with self.subTest(source=source):
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                self.assertIsNone(analysis["statements"][0]["function_parameters"])
                self.assertEqual(source, analysis["source"])
                self.assertTrue(any(field["source_text"] == "3" for field in fields_in(analysis)))
                fake = {"id": "statement/0/parameters"}
                self.assert_rejected(source, self.replace_parameters(source, fake, []))

    def test_function_parameter_edits_reject_stale_wrong_fields_invalid_drafts_and_invalid_parameters(self):
        source = "def run(value=1):\n    return value\n"
        field = self.function_parameters(self.analyze(source))
        self.assert_rejected(source, self.replace_parameters(source, field, [], revision="stale"))
        self.assert_rejected(source, self.replace_parameters(source, field, [], field_id="statement/0"))
        self.assert_rejected(source, self.replace_parameters(source, field, [], field_id="statement/0/expression/value"))
        self.assert_rejected("def broken(\n", self.replace_parameters("def broken(\n", field, []))
        invalid = (None, {}, [None], [{"name": "macro"}], [{"name": "a-b"}], [{"name": "for"}],
                   [{"name": "a\nraise RuntimeError()"}], [{"name": "x", "default": None}],
                   [{"name": "x", "annotation": "str"}], [{"name": "x"}, {"name": "x"}],
                   [{"name": "K"}, {"name": "K"}],
                   [{"name": "x", "default": {"kind": "int", "value": 1}}, {"name": "required"}],
                   [{"name": "x", "default": {"kind": "raw", "source": "evil()"}}])
        for parameters in invalid:
            with self.subTest(parameters=parameters):
                self.assert_rejected(source, self.replace_parameters(source, field, parameters))

    def test_function_parameter_fresh_defaults_use_outer_allowed_scope_and_do_not_enter_function_body(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        def helper(value=1):\n            return value\n"
                  "    else:\n        def denied(value=1):\n            return value\n")
        allowed = self.function_parameters(self.analyze(source), "statement/0/body/0/body/0")
        denied = self.function_parameters(self.analyze(source), "statement/0/body/0/orelse/0")
        self.assertEqual([{"binding": "group", "label": "Ready"}], allowed["entry_results"])
        self.assertEqual([], denied["entry_results"])
        fresh = {"kind": "entry_result", "binding": "group"}
        request = [{"name": "group", "default": fresh}]
        result = self.replace_parameters(source, allowed, request)
        self.assert_structure_applied(source, result)
        updated = self.function_parameters(result["analysis"], "statement/0/body/0/body/0")
        self.assertEqual(fresh, updated["parameters"][0]["default"])
        body = result["analysis"]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]["statements"][0]["blocks"][0]
        self.assertEqual([], body["entry_results"])
        self.assert_rejected(source, self.replace_parameters(source, denied, request))
        self.assert_rejected(source, self.replace_parameters(source, allowed,
                             [{"name": "value", "default": {"kind": "entry_result", "binding": "other"}}]))
        nested = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        def outer():\n            def inner(value=1):\n                return value\n")
        nested_field = self.function_parameters(self.analyze(nested), "statement/0/body/0/body/0/body/0")
        self.assertEqual([], nested_field["entry_results"])
        self.assert_rejected(nested, self.replace_parameters(nested, nested_field, request))

    def test_function_parameters_share_value_budget_and_parameter_count_and_individual_depth_bounds(self):
        source = "def run():\n    pass\n"
        field = self.function_parameters(self.analyze(source))
        required = [{"name": "value" + str(index)} for index in range(64)]
        self.assert_structure_applied(source, self.replace_parameters(source, field, required))
        self.assert_rejected(source, self.replace_parameters(source, field, required + [{"name": "excess"}]))
        leaf = {"kind": "int", "value": 1}
        def value(nodes):
            return {"kind": "function_call", "name": "choose", "arguments": [{"value": leaf}] * (nodes - 1)}
        parameters = [{"name": "first", "default": value(33)}, {"name": "second", "default": value(31)}]
        bounded = self.replace_parameters(source, field, parameters)
        self.assert_structure_applied(source, bounded)
        self.assertEqual(2, len(self.function_parameters(bounded["analysis"])["parameters"]))
        excessive = [{"name": "first", "default": value(33)}, {"name": "second", "default": value(32)}]
        self.assert_rejected(source, self.replace_parameters(source, field, excessive))
        excessive_source = "def run(" + ", ".join(parameter["name"] + "=" + analyzer._value_source(parameter["default"])
                                                for parameter in excessive) + "):\n    pass\n"
        self.assertIsNone(self.analyze(excessive_source)["statements"][0]["function_parameters"])
        deep = {"kind": "reference", "name": "value"}
        for _ in range(7):
            deep = {"kind": "function_call", "name": "choose", "arguments": [{"value": deep}]}
        self.assert_structure_applied(source, self.replace_parameters(source, field, [{"name": "value", "default": deep}]))
        deep = {"kind": "function_call", "name": "choose", "arguments": [{"value": deep}]}
        self.assert_rejected(source, self.replace_parameters(source, field, [{"name": "value", "default": deep}]))

    def test_function_parameter_projection_and_edits_do_not_evaluate_defaults_or_decorators(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "not-created"
            source = ("def mark():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\n"
                      "@mark()\ndef run(value=mark()):\n    return value\n")
            field = self.function_parameters(self.analyze(source), "statement/1")
            parameters = field["parameters"] + [{"name": "items", "default": {"kind": "function_call", "name": "mark"}}]
            result = self.replace_parameters(source, field, parameters)
            self.assert_structure_applied(source, result)
            self.assertFalse(marker.exists())


    def test_method_values_project_native_collection_text_item_function_and_chained_receivers(self):
        source = ("values.append(3)\n"
                  "clean = text.strip().lower()\n"
                  "found = routes[index].get('x', default=choose())\n"
                  "copied = [1, 2].copy()\n"
                  "removed = make_items().pop()\n"
                  "name = ('A', 'B').count('A')\n"
                  "size = (2.0).as_integer_ratio()\n")
        analysis = self.analyze(source)
        self.assertTrue(analysis["valid"])
        for statement in analysis["statements"]:
            field = next(field for field in statement["expressions"]
                         if field["id"].endswith("/expression/call") or field["id"].endswith("/expression/value"))
            self.assertEqual("method_call", field["value"]["kind"])
            result = self.replace_expression(source, field, field["value"])
            self.assert_structure_applied(source, result)
            self.assertEqual(source, result["analysis"]["source"])
        chain = analysis["statements"][1]["expressions"][0]["value"]
        self.assertEqual("lower", chain["method"])
        self.assertEqual("method_call", chain["receiver"]["kind"])
        self.assertEqual("strip", chain["receiver"]["method"])
        lookup = analysis["statements"][2]["expressions"][0]["value"]
        self.assertEqual("item_access", lookup["receiver"]["kind"])
        self.assertEqual("default", lookup["arguments"][1]["name"])

    def test_method_templates_and_values_keep_native_mutation_aliases_return_values_and_chaining(self):
        source = "items = [1]\nalias = items\n"
        appended = self.insert(source, template={"kind": "method_call", "receiver": {"kind": "reference", "name": "items"},
                                               "method": "append", "arguments": [{"value": {"kind": "int", "value": 2}}]})
        self.assert_structure_applied(source, appended)
        popped = self.insert(appended["analysis"]["source"], template={"kind": "assign", "name": "removed", "value": {
            "kind": "method_call", "receiver": {"kind": "reference", "name": "items"}, "method": "pop"}})
        self.assert_structure_applied(appended["analysis"]["source"], popped)
        clean = {"kind": "method_call", "receiver": {"kind": "method_call", "receiver": {"kind": "text", "value": " READY "},
                                                     "method": "strip"}, "method": "lower"}
        cleaned = self.insert(popped["analysis"]["source"], template={"kind": "assign", "name": "clean", "value": clean})
        self.assert_structure_applied(popped["analysis"]["source"], cleaned)
        namespace = {}
        exec(cleaned["analysis"]["source"], namespace)
        self.assertIs(namespace["items"], namespace["alias"])
        self.assertEqual([1], namespace["items"])
        self.assertEqual(2, namespace["removed"])
        self.assertEqual("ready", namespace["clean"])
        # The action stays an ordinary call, without converting the mutation to
        # assignment or manufacturing a copied collection.
        self.assertIsInstance(ast.parse(appended["analysis"]["source"]).body[-1], ast.Expr)

    def test_method_rendering_evaluates_receiver_and_bound_member_before_arguments_in_keyword_order(self):
        value = {"kind": "method_call", "receiver": {"kind": "function_call", "name": "receiver"}, "method": "run",
                 "arguments": [
                     {"value": {"kind": "function_call", "name": "argument", "arguments": [
                         {"value": {"kind": "text", "value": "first"}}]}},
                     {"name": "second", "value": {"kind": "function_call", "name": "argument", "arguments": [
                         {"value": {"kind": "text", "value": "second"}}]}},
                     {"name": "third", "value": {"kind": "function_call", "name": "argument", "arguments": [
                         {"value": {"kind": "text", "value": "third"}}]}},
                 ]}
        events = []
        class Probe:
            def __getattribute__(self, name):
                if name == "run":
                    events.append("bound lookup")
                return object.__getattribute__(self, name)
            def run(self, *arguments, **keywords):
                events.append((arguments, list(keywords.items())))
                return "original bound method"
        probe = Probe()
        def receiver():
            events.append("receiver")
            return probe
        def argument(name):
            events.append(name)
            # Bound resolution already happened; changing the receiver's member
            # while evaluating an input must not replace this selected method.
            probe.run = lambda *args, **kwargs: "new method"
            return name
        result = eval(analyzer._value_source(value), {"receiver": receiver, "argument": argument})
        self.assertEqual("original bound method", result)
        self.assertEqual(["receiver", "bound lookup", "first", "second", "third",
                          (("first",), [("second", "second"), ("third", "third")])], events)

    def test_method_exact_receiver_argument_and_whole_call_edits_preserve_external_unicode_crlf_comments(self):
        source = ("# 🙂 keep\r\ndef update():\r\n"
                  "\trésumé[ index ].append( choose(), flag=2 )  # exact\r\n"
                  "\treturn résumé\r\n")
        analysis = self.analyze(source)
        fields = analysis["statements"][0]["blocks"][0]["statements"][0]["expressions"]
        self.assertEqual(["call", "receiver", "argument/0", "keyword/flag"],
                         [field["id"].split("/expression/")[1] for field in fields])
        for field in fields:
            unchanged = self.replace_expression(source, field, field["value"])
            self.assert_structure_applied(source, unchanged)
            self.assertEqual(source, unchanged["analysis"]["source"])
        changes = ((fields[1], {"kind": "item_access", "collection": {"kind": "reference", "name": "routes"},
                               "key": {"kind": "text", "value": "finished"}}),
                   (fields[2], {"kind": "method_call", "receiver": {"kind": "text", "value": " READY "}, "method": "strip"}),
                   (fields[3], {"kind": "bool", "value": True}))
        for field, value in changes:
            result = self.replace_expression(source, field, value)
            self.assert_structure_applied(source, result)
            self.assertEqual(source.replace(field["source_text"], analyzer._value_source(value)), result["analysis"]["source"])
        renamed = copy.deepcopy(fields[0]["value"])
        renamed["method"] = "extend"
        result = self.replace_expression(source, fields[0], renamed)
        self.assert_structure_applied(source, result)
        self.assertEqual(source.replace(fields[0]["source_text"], analyzer._value_source(renamed)), result["analysis"]["source"])

    def test_method_noops_retain_parentheses_numeric_spelling_and_normalized_member_names(self):
        source = "value = ((2.0)).as_integer_ratio()\nname = object.K( adjustment=(-0.0) )\nobject.macro()\n"
        analysis = self.analyze(source)
        self.assertEqual("K", analysis["statements"][1]["expressions"][0]["value"]["method"])
        for statement in analysis["statements"]:
            for field in statement["expressions"]:
                value = copy.deepcopy(field["value"])
                if value.get("kind") == "method_call" and value["method"] == "K":
                    value["arguments"][0]["value"]["value"] = "-0.0"
                result = self.replace_expression(source, field, value)
                self.assert_structure_applied(source, result)
                self.assertEqual(source, result["analysis"]["source"])

    def test_method_multiline_and_comment_layout_keeps_safe_exact_child_fields(self):
        source = "values.append(\n    1,  # exact argument comment\n    flag=2,\n)\n"
        analysis = self.analyze(source)
        fields = analysis["statements"][0]["expressions"]
        self.assertEqual(["receiver", "argument/0", "keyword/flag"],
                         [field["id"].split("/expression/")[1] for field in fields])
        receiver = fields[0]
        changed = self.replace_expression(source, receiver, {"kind": "reference", "name": "queue"})
        self.assert_structure_applied(source, changed)
        self.assertEqual(source.replace("values", "queue"), changed["analysis"]["source"])
        source = "values.append((first +  # exact nested comment\n               second))\n"
        fields = self.analyze(source)["statements"][0]["expressions"]
        self.assertEqual(["receiver"], [field["id"].split("/expression/")[1] for field in fields])

    def test_method_projection_keeps_reserved_macro_patterns_and_unsupported_receivers_unpacking_as_source(self):
        sources = ("object.member.append(1)\n", "items[1:].append(1)\n", "items.append(*values, flag=1)\n",
                   "items.extend(1, **options)\n", "items.append(lambda: 1)\n", "macro.unknown(1)\n",
                   "macro.detect_image('ready')\n", "macro.setting('value')\n")
        for source in sources:
            with self.subTest(source=source):
                analysis = self.analyze(source)
                self.assertTrue(analysis["valid"])
                self.assertEqual([], list(expressions_in(analysis)))
                self.assertEqual(source, analysis["source"])
                self.assertTrue(list(fields_in(analysis)))
        source = "value = macro.setting('name').strip()\nmacro.report(items.pop())\n"
        analysis = self.analyze(source)
        self.assertEqual("setting", analysis["statements"][0]["expressions"][0]["value"]["receiver"]["kind"])
        self.assertEqual(["argument/0"], [field["id"].split("/expression/")[1]
                                         for field in analysis["statements"][1]["expressions"]])
        self.assertEqual("method_call", analysis["statements"][1]["expressions"][0]["value"]["kind"])

    def test_method_templates_validate_members_receivers_argument_rules_and_exact_fields(self):
        leaf = {"kind": "int", "value": 1}
        base = {"kind": "method_call", "receiver": {"kind": "reference", "name": "items"}, "method": "append",
                "arguments": [{"value": leaf}]}
        invalid = ({**base, "method": "for"}, {**base, "method": "append()\nraise RuntimeError()"},
                   {**base, "method": None}, {**base, "receiver": "items"},
                   {**base, "receiver": {"kind": "reference", "name": "macro"}},
                   {**base, "receiver": {"kind": "attribute", "source": "object.member"}},
                   {**base, "source": "evil()"}, {**base, "arguments": None},
                   {**base, "arguments": [{"name": "first", "value": leaf}, {"value": leaf}]},
                   {**base, "arguments": [{"name": "first", "value": leaf}, {"name": "first", "value": leaf}]},
                   {**base, "arguments": [{"name": "first", "value": leaf}, {"name": "K", "value": leaf},
                                         {"name": "K", "value": leaf}]},
                   {**base, "arguments": [{"value": leaf, "unpack": True}]})
        for template in invalid:
            with self.subTest(template=template):
                self.assert_rejected("# exact\r\n", self.insert("# exact\r\n", template=template))
        macro_member = {**base, "method": "macro"}
        self.assert_structure_applied("", self.insert("", template=macro_member))

    def test_method_call_templates_and_child_edits_share_root_receiver_arguments_budget_and_depth(self):
        leaf = {"kind": "int", "value": 1}
        reference = {"kind": "reference", "name": "items"}
        def expression(nodes):
            return {"kind": "function_call", "name": "choose", "arguments": [{"value": leaf}] * (nodes - 1)}
        bounded = {"kind": "method_call", "receiver": expression(31), "method": "append",
                   "arguments": [{"value": expression(32)}]}
        result = self.insert("", template=bounded)
        self.assert_structure_applied("", result)
        call = next(field for field in expressions_in(result["analysis"]) if field["id"].endswith("/expression/call"))
        self.assert_structure_applied(result["analysis"]["source"], self.replace_expression(result["analysis"]["source"], call, call["value"]))
        receiver = next(field for field in expressions_in(result["analysis"]) if field["id"].endswith("/expression/receiver"))
        self.assert_rejected(result["analysis"]["source"], self.replace_expression(result["analysis"]["source"], receiver, expression(32)))
        argument = next(field for field in expressions_in(result["analysis"]) if field["id"].endswith("/expression/argument/0"))
        self.assert_rejected(result["analysis"]["source"], self.replace_expression(result["analysis"]["source"], argument, expression(33)))
        excessive = ({**bounded, "receiver": expression(32)},
                     {**bounded, "arguments": [{"value": expression(33)}]},
                     {"kind": "method_call", "receiver": reference, "method": "append", "arguments": [{"value": leaf}] * 65})
        for template in excessive:
            self.assert_rejected("", self.insert("", template=template))
        deep = reference
        for _ in range(7):
            deep = {"kind": "method_call", "receiver": deep, "method": "copy"}
        self.assert_structure_applied("", self.insert("", template=deep))
        deep = {"kind": "method_call", "receiver": deep, "method": "copy"}
        self.assert_rejected("", self.insert("", template=deep))
        oversized_source = "items.append(" + ", ".join("1" for _ in range(63)) + ")\n"
        self.assertEqual([], list(expressions_in(self.analyze(oversized_source))))

    def test_method_fresh_receivers_and_arguments_keep_original_and_regenerated_group_scope(self):
        source = ("with macro.execution_group('Ready', entry_check=lambda: macro.detect_image('ready')) as group:\n"
                  "    if group.allowed:\n        values.append(1)\n    else:\n        values.append(2)\n")
        allowed, denied = self.analyze(source)["statements"][0]["blocks"][0]["statements"][0]["blocks"]
        fresh = {"kind": "entry_result", "binding": "group"}
        template = {"kind": "method_call", "receiver": fresh, "method": "get",
                    "arguments": [{"value": {"kind": "text", "value": "x"}}]}
        self.assert_structure_applied(source, self.insert(source, allowed["id"], template))
        self.assert_rejected(source, self.insert(source, denied["id"], template))
        allowed_receiver = next(field for field in allowed["statements"][0]["expressions"] if field["id"].endswith("/expression/receiver"))
        denied_receiver = next(field for field in denied["statements"][0]["expressions"] if field["id"].endswith("/expression/receiver"))
        self.assert_structure_applied(source, self.replace_expression(source, allowed_receiver, fresh))
        self.assert_rejected(source, self.replace_expression(source, denied_receiver, fresh))
        # Fresh values nested under a method still obey regenerated ownership:
        # creating this binding shadows the actual group before its default reads.
        shadowing = {"kind": "assign", "name": "group", "value": template}
        self.assert_rejected(source, self.insert(source, allowed["id"], shadowing))
        source_only = source.replace("values.append(2)", "group.entry_result.get('x')")
        denied_statement = self.analyze(source_only)["statements"][0]["blocks"][0]["statements"][0]["blocks"][1]["statements"][0]
        self.assertEqual([], denied_statement["expressions"])

    def test_method_analysis_and_source_edits_never_resolve_receivers_members_or_arguments(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "not-created"
            source = ("def mark():\n    open(" + repr(str(marker)) + ", 'w').write('bad')\n"
                      "mark().append(mark(), value=mark())\n")
            field = next(field for field in self.analyze(source)["statements"][1]["expressions"]
                         if field["id"].endswith("/expression/call"))
            same = self.replace_expression(source, field, field["value"])
            self.assert_structure_applied(source, same)
            value = copy.deepcopy(field["value"])
            value["method"] = "extend"
            changed = self.replace_expression(source, field, value)
            self.assert_structure_applied(source, changed)
            self.assertFalse(marker.exists())

    def test_sibling_move_preserves_exact_source_and_is_one_atomic_receipt(self):
        first = "macro.report('First')  # stays with First"
        second = "macro.sleep(2)  # stays with sleep"
        prefix, suffix = "before = 1\n", "\nafter = 2\n"
        source = prefix + first + "\n\n" + second + suffix
        moved = self.move(source, "statement/1", 1)
        self.assert_structure_applied(source, moved)
        self.assertEqual(prefix + second + "\n\n" + first + suffix, moved["analysis"]["source"])
        self.assertEqual(first + "\n\n" + second, moved["source_patch"]["expected_text"])
        restored = self.move(moved["analysis"]["source"], "statement/2", -1)
        self.assert_structure_applied(moved["analysis"]["source"], restored)
        self.assertEqual(source, restored["analysis"]["source"])

    def test_sibling_move_keeps_if_else_as_one_complete_step(self):
        condition = "if ready:\n    macro.tap(1, 2)\nelse:\n    macro.report('Missing')"
        source = condition + "\nmacro.sleep(1)\n"
        moved = self.move(source, "statement/0", 1)
        self.assert_structure_applied(source, moved)
        self.assertEqual("macro.sleep(1)\n" + condition + "\n", moved["analysis"]["source"])
        actual = ast.parse(moved["analysis"]["source"])
        self.assertIsInstance(actual.body[1], ast.If)
        self.assertEqual(1, len(actual.body[1].orelse))

    def test_sibling_move_preserves_crlf_tabs_unicode_internal_comments_and_final_newline(self):
        prefix = "# 😀 outside receipt\r\ndef battle():\r\n"
        first = "\tif ready:\r\n\t\t# retained inside the group\r\n\t\tmacro.report('🍃')"
        second = "\tmacro.sleep(1)"
        for ending in ("", "\r\n"):
            with self.subTest(ending=ending):
                source = prefix + first + "\r\n" + second + ending
                moved = self.move(source, "statement/0/body/0", 1)
                self.assert_structure_applied(source, moved)
                self.assertEqual(prefix + second + "\r\n" + first + ending, moved["analysis"]["source"])
                self.assertEqual(utf16_length(prefix), moved["source_patch"]["span"]["start"])

    def test_sibling_move_preserves_unknown_python_and_does_not_execute_it(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "not-created"
            first = "open(" + repr(str(marker)) + ", 'w').write('bad')"
            second = "mystery().complex_call(*dynamic, **options)"
            source = first + "\n" + second + "\n"
            moved = self.move(source, "statement/0", 1)
            self.assert_structure_applied(source, moved)
            self.assertEqual(second + "\n" + first + "\n", moved["analysis"]["source"])
            self.assertFalse(marker.exists())

    def test_sibling_move_has_a_receipt_even_when_identical_source_does_not_change(self):
        source = "if ready:\n    pass\nif ready:\n    pass\n"
        moved = self.move(source, "statement/0", 1)
        self.assert_structure_applied(source, moved)
        self.assertEqual(source, moved["analysis"]["source"])
        self.assertIsNotNone(moved["source_patch"])

    def test_sibling_move_can_operate_inside_else_and_cancellation_handler(self):
        fixtures = (
            ("if ready:\n    pass\nelse:\n    macro.report('First')\n    macro.sleep(1)\n", "statement/0/orelse/0"),
            ("try:\n    pass\nexcept RuntimeError:\n    macro.report('First')\n    macro.sleep(1)\n", "statement/0/handler/0/0"),
        )
        for source, identity in fixtures:
            with self.subTest(identity=identity):
                moved = self.move(source, identity, 1)
                self.assert_structure_applied(source, moved)
                self.assertEqual(source.replace("    macro.report('First')\n    macro.sleep(1)",
                                                "    macro.sleep(1)\n    macro.report('First')"),
                                 moved["analysis"]["source"])

    def test_sibling_move_rejects_ambiguous_standalone_comments_without_changing_source(self):
        fixtures = (
            "# belongs to First\nmacro.report('First')\nmacro.sleep(1)\n",
            "macro.report('First')\n# belongs to sleep\nmacro.sleep(1)\n",
            "macro.report('First')\nmacro.sleep(1)\n\n# possible trailing note\n",
        )
        for source in fixtures:
            with self.subTest(source=source):
                rejected = self.move(source, "statement/0", 1)
                self.assert_rejected(source, rejected)
                self.assertIsNone(rejected["source_patch"])
                self.assertIn("comment", rejected["rejection"].lower())

    def test_sibling_move_rejects_shared_lines_inline_suites_decorators_and_elif_ownership(self):
        fixtures = (
            ("macro.report('First'); macro.sleep(1)\n", "statement/0"),
            ("if ready: macro.report('First'); macro.sleep(1)\n", "statement/0/body/0"),
            ("@decorate\ndef helper():\n    pass\nmacro.sleep(1)\n", "statement/0"),
            ("macro.sleep(1)\n@decorate\ndef helper():\n    pass\n", "statement/0"),
            ("if ready:\n    pass\nelif later:\n    pass\n", "statement/0/orelse/0"),
        )
        for source, identity in fixtures:
            with self.subTest(source=source):
                self.assert_rejected(source, self.move(source, identity, 1))

    def test_sibling_move_rejects_stale_wrong_scope_boundaries_and_noninteger_direction(self):
        source = "if ready:\n    macro.report('First')\nmacro.sleep(1)\n"
        fixtures = (
            self.move(source, "statement/0", 1, revision="stale"),
            self.move(source, "statement/0/body/0", 1),
            self.move(source, "statement/0", -1),
            self.move(source, "statement/99", 1),
            self.move(source, "statement/0", 0),
            self.move(source, "statement/0", True),
            self.move(source, "statement/0", "1"),
        )
        for rejected in fixtures:
            self.assert_rejected(source, rejected)
            self.assertIsNone(rejected["source_patch"])

    def test_sibling_move_rejects_invalid_python_and_compile_scope_changes(self):
        invalid = "if unfinished(\n"
        self.assert_rejected(invalid, self.move(invalid, "statement/0", 1))
        source = "from __future__ import annotations\nmacro.sleep(1)\n"
        self.assert_rejected(source, self.move(source, "statement/0", 1))


if __name__ == "__main__":
    print(f"CPython {sys.version_info.major}.{sys.version_info.minor}", flush=True)
    unittest.main(verbosity=2)
