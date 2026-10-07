# Copyright (C) 2026 Vibhor Goel
# SPDX-License-Identifier: GPL-3.0-or-later

"""Trusted source projection and exact edits for the isolated editor proof.

Authored Python is only parsed, tokenized and compiled for validation. It is never
executed, imported, or evaluated. The complete original source is authoritative;
this projection is not a second program and does not regenerate Python from AST.
"""

import ast
from bisect import bisect_left
import copy
import hashlib
import io
import json
import re
import tokenize


_FILENAME = "<macrion-editor>"
_NON_EDITABLE_STRING_NODES = (ast.JoinedStr,)
if hasattr(ast, "TemplateStr"):
    _NON_EDITABLE_STRING_NODES += (ast.TemplateStr,)


class _Positions:
    """Translate CPython UTF-8 AST columns to exact Kotlin UTF-16 offsets."""

    def __init__(self, source):
        self.source = source
        self.utf16 = [0]
        for character in source:
            self.utf16.append(self.utf16[-1] + (2 if ord(character) > 0xFFFF else 1))
        self.line_starts = [0]
        # splitlines would also split Unicode characters inside Python strings.
        for newline in re.finditer(r"\r\n|\r|\n", source):
            self.line_starts.append(newline.end())
        self.line_bytes = []
        for index, start in enumerate(self.line_starts):
            end = self.line_starts[index + 1] if index + 1 < len(self.line_starts) else len(source)
            columns = [0]
            for character in source[start:end]:
                columns.append(columns[-1] + len(character.encode("utf-8", "surrogatepass")))
            self.line_bytes.append(columns)

    def character_index(self, line, column):
        row = max(0, min(line - 1, len(self.line_starts) - 1))
        start = self.line_starts[row]
        end = self.line_starts[row + 1] if row + 1 < len(self.line_starts) else len(self.source)
        return max(start, min(start + column, end))

    def ast_index(self, line, byte_column):
        columns = self.line_bytes[line - 1]
        character_column = bisect_left(columns, byte_column)
        if character_column >= len(columns) or columns[character_column] != byte_column:
            raise ValueError("AST location does not align with a UTF-8 character")
        return self.line_starts[line - 1] + character_column

    def span(self, node):
        start = self.ast_index(node.lineno, node.col_offset)
        end = self.ast_index(node.end_lineno, node.end_col_offset)
        return {"start": self.utf16[start], "end": self.utf16[end]}

    def text(self, span):
        return self.source[self.python_index(span["start"]):self.python_index(span["end"])]

    def python_index(self, utf16_offset):
        index = bisect_left(self.utf16, utf16_offset)
        if index >= len(self.utf16) or self.utf16[index] != utf16_offset:
            raise ValueError("Span does not align with a UTF-16 character")
        return index


def _revision(source):
    return hashlib.sha256(source.encode("utf-8", "surrogatepass")).hexdigest()


def _json(value):
    # JSON escapes preserve all source characters, including unmatched surrogates
    # in an invalid draft, rather than attempting an unsafe transport conversion.
    return json.dumps(value, ensure_ascii=True, allow_nan=False)


def _diagnostic(error, positions):
    line = getattr(error, "lineno", None)
    column = getattr(error, "offset", None)
    span = None
    if line is not None and column is not None:
        start = positions.character_index(line, max(column - 1, 0))
        end_line = getattr(error, "end_lineno", None) or line
        end_column = getattr(error, "end_offset", None)
        end = positions.character_index(end_line, max((end_column or column) - 1, 0))
        span = {"start": positions.utf16[start], "end": positions.utf16[max(start, end)]}
    message = getattr(error, "msg", None) or str(error)
    return {"message": message, "line": line, "column": column, "span": span}


def _tokens(source, positions):
    tokens = []
    # CPython normalizes physical newlines for parsing. Normalize only the input
    # to tokenize too; its row/character columns still map to the original text.
    token_source = source.replace("\r\n", "\n").replace("\r", "\n")
    for token in tokenize.generate_tokens(io.StringIO(token_source).readline):
        start = positions.character_index(*token.start)
        end = positions.character_index(*token.end)
        tokens.append((token.type, positions.utf16[start], positions.utf16[end]))
    return tokens


def _literal_kind(node):
    if isinstance(node, ast.UnaryOp) and isinstance(node.op, (ast.USub, ast.UAdd)):
        if isinstance(node.operand, ast.Constant) and type(node.operand.value) in (int, float):
            return "integer" if type(node.operand.value) is int else "float"
        return None
    if not isinstance(node, ast.Constant):
        return None
    value = node.value
    if value is None:
        return "none"
    if type(value) is bool:
        return "boolean"
    if type(value) is int:
        return "integer"
    if type(value) is float:
        return "float"
    if type(value) is str:
        return "string"
    return None


def _literal_display(node):
    if isinstance(node, ast.UnaryOp):
        value = node.operand.value
        if isinstance(node.op, ast.USub):
            value = -value
    else:
        value = node.value
    if type(value) is str:
        return value
    return repr(value)


def _literal_fields(statement, statement_id, positions, tokens):
    fields = []

    def visit(node, path):
        # Child statements have their own fields. JoinedStr/TemplateStr may have
        # synthetic Constant locations covering the entire formatted string;
        # offering these as ordinary literals would corrupt authored expressions.
        if isinstance(node, ast.stmt) and node is not statement:
            return
        if isinstance(node, _NON_EDITABLE_STRING_NODES):
            return
        kind = _literal_kind(node)
        if kind is not None:
            span = positions.span(node)
            has_comment = any(
                token_type == tokenize.COMMENT and start < span["end"] and end > span["start"]
                for token_type, start, end in tokens
            )
            # Unusual concatenated strings/unary expressions with an interior
            # comment stay source-editable until a comment-preserving field edit
            # is implemented. Never silently delete those comments in this proof.
            if not has_comment:
                fields.append({
                    "id": statement_id + "/" + path,
                    "kind": kind,
                    "span": span,
                    "source_text": positions.text(span),
                    "display_value": _literal_display(node),
                })
            # A whole unary expression/concatenated Constant gets one field,
            # rather than overlapping fields for its children.
            return
        for attribute, value in ast.iter_fields(node):
            if isinstance(value, ast.AST):
                visit(value, path + "/" + attribute)
            elif isinstance(value, list):
                for index, child in enumerate(value):
                    if isinstance(child, ast.AST):
                        visit(child, path + "/" + attribute + "/" + str(index))

    visit(statement, "literal")
    return fields


def _title(node, positions):
    source = positions.text(positions.span(node))
    first_line = re.split(r"\r\n|\r|\n", source, maxsplit=1)[0].strip()
    return first_line[:160]


def _statements(nodes, path, positions, tokens):
    projected = []
    for index, node in enumerate(nodes):
        identity = path + "/" + str(index)
        blocks = []
        if getattr(node, "body", None):
            blocks.append({
                "label": "Body",
                "statements": _statements(node.body, identity + "/body", positions, tokens),
            })
        for handler_index, handler in enumerate(getattr(node, "handlers", ())):
            handler_title = _title(handler, positions).removesuffix(":")
            blocks.append({
                "label": handler_title[:1].upper() + handler_title[1:],
                "statements": _statements(handler.body, identity + "/handler/" + str(handler_index), positions, tokens),
            })
        for attribute, label in (("orelse", "Else"), ("finalbody", "Finally")):
            body = getattr(node, attribute, None)
            if body:
                blocks.append({
                    "label": label,
                    "statements": _statements(body, identity + "/" + attribute, positions, tokens),
                })
        for case_index, case in enumerate(getattr(node, "cases", ())):
            pattern_span = positions.span(case.pattern)
            blocks.append({
                "label": "Case " + positions.text(pattern_span),
                "statements": _statements(case.body, identity + "/case/" + str(case_index), positions, tokens),
            })
        projected.append({
            "id": identity,
            "kind": type(node).__name__,
            "title": _title(node, positions),
            "span": positions.span(node),
            "fields": _literal_fields(node, identity, positions, tokens),
            "blocks": blocks,
        })
    return projected


def _analyze(source):
    positions = _Positions(source)
    result = {
        "source": source,
        "revision": _revision(source),
        "valid": False,
        "diagnostics": [],
        "statements": [],
    }
    try:
        tree = ast.parse(source, filename=_FILENAME, mode="exec")
        # ast.parse accepts statements such as `return` outside a function.
        # Compile validates these scopes without running a single authored step.
        compile(tree, _FILENAME, "exec", dont_inherit=True)
        tokens = _tokens(source, positions)
        statements = _statements(tree.body, "statement", positions, tokens)
    except (SyntaxError, ValueError, UnicodeError, RecursionError, tokenize.TokenError) as error:
        result["diagnostics"] = [_diagnostic(error, positions)]
        return result
    result["valid"] = True
    result["statements"] = statements
    return result


def analyze_source(source):
    """Return a JSON projection or diagnostics, preserving the entire draft."""
    return _json(_analyze(source))


def _fields(analysis):
    def from_statements(statements):
        for statement in statements:
            yield from statement["fields"]
            for block in statement["blocks"]:
                yield from from_statements(block["statements"])
    return from_statements(analysis["statements"])


def _matches_single_literal_edit(source, changed, selected_span, replacement_node):
    """Source patches may alter context even when both programs compile.

    Check the complete AST against the exact intended edit. This catches a
    replacement comment swallowing neighboring statements or unary precedence
    changing the meaning of expressions outside the selected literal.
    """
    original_tree = ast.parse(source, filename=_FILENAME, mode="exec")
    positions = _Positions(source)

    class ReplaceSelectedLiteral(ast.NodeTransformer):
        def __init__(self):
            self.replaced = 0

        def visit(self, node):
            if _literal_kind(node) is not None and positions.span(node) == selected_span:
                self.replaced += 1
                return copy.deepcopy(replacement_node)
            return super().visit(node)

    replace = ReplaceSelectedLiteral()
    expected_tree = replace.visit(original_tree)
    actual_tree = ast.parse(changed, filename=_FILENAME, mode="exec")
    return replace.replaced == 1 and ast.dump(expected_tree, include_attributes=False) == ast.dump(
        actual_tree, include_attributes=False
    )


def apply_patch(source, patch_json):
    """Replace one current literal only; rejected requests leave source intact."""
    original = _analyze(source)

    def reject(message):
        return _json({"applied": False, "analysis": original, "rejection": message})

    if not original["valid"]:
        return reject("Fix the Python draft before editing a visual field.")
    try:
        patch = json.loads(patch_json)
    except (ValueError, TypeError):
        return reject("The edit request is invalid.")
    if not isinstance(patch, dict):
        return reject("The edit request is invalid.")
    if patch.get("revision") != original["revision"]:
        return reject("The Python source changed; analyze the current draft before editing.")
    field = next((field for field in _fields(original) if field["id"] == patch.get("field_id")), None)
    if field is None:
        return reject("The selected literal no longer exists.")
    span = patch.get("span")
    if not isinstance(span, dict) or type(span.get("start")) is not int or type(span.get("end")) is not int:
        return reject("The selected source span is invalid.")
    if span != field["span"] or patch.get("expected_text") != field["source_text"]:
        return reject("The selected source span changed; the edit was not applied.")
    replacement = patch.get("replacement_text")
    if not isinstance(replacement, str):
        return reject("Enter a Python literal for this field.")
    try:
        replacement_tree = ast.parse(replacement.strip(), filename=_FILENAME, mode="eval")
        if _literal_kind(replacement_tree.body) is None:
            return reject("This proof edits literal values; use the Python editor for expressions.")
    except (SyntaxError, ValueError, UnicodeError, RecursionError) as error:
        return reject("The replacement is not a valid Python literal: " + (getattr(error, "msg", None) or str(error)))
    positions = _Positions(source)
    start = positions.python_index(field["span"]["start"])
    end = positions.python_index(field["span"]["end"])
    changed = source[:start] + replacement + source[end:]
    candidate = _analyze(changed)
    if not candidate["valid"]:
        return reject("The edit would make the Python program invalid: " + candidate["diagnostics"][0]["message"])
    try:
        matches_intended_edit = _matches_single_literal_edit(source, changed, field["span"], replacement_tree.body)
    except RecursionError:
        return reject("This expression is too deeply nested for this proof's visual edit. Use the Python editor.")
    if not matches_intended_edit:
        return reject(
            "The replacement would also change surrounding Python code. "
            "Use parentheses around a signed literal when its expression requires them."
        )
    return _json({"applied": True, "analysis": candidate, "rejection": None})
