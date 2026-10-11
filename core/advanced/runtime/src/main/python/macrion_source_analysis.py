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
import keyword
import math
import re
import tokenize
import unicodedata
from macrion_gestures import validate_recorded_strokes


_FILENAME = "<macrion-editor>"
_NON_EDITABLE_STRING_NODES = (ast.JoinedStr,)
if hasattr(ast, "TemplateStr"):
    _NON_EDITABLE_STRING_NODES += (ast.TemplateStr,)

_BINARY_OPERATORS = {ast.Add: "+", ast.Sub: "-", ast.Mult: "*", ast.Div: "/",
                     ast.FloorDiv: "//", ast.Mod: "%", ast.Pow: "**"}
_COMPARISON_OPERATORS = {ast.Eq: "==", ast.NotEq: "!=", ast.Lt: "<", ast.LtE: "<=",
                         ast.Gt: ">", ast.GtE: ">=", ast.Is: "is", ast.IsNot: "is not",
                         ast.In: "in", ast.NotIn: "not in"}
_UNARY_OPERATORS = {ast.Not: "not", ast.UAdd: "+", ast.USub: "-"}
_BINARY_OPERATOR_NAMES = set(_BINARY_OPERATORS.values()) | set(_COMPARISON_OPERATORS.values()) | {"and", "or"}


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


def _line_parts(positions, line):
    start = positions.line_starts[line - 1]
    stop = positions.line_starts[line] if line < len(positions.line_starts) else len(positions.source)
    content_end = stop
    while content_end > start and positions.source[content_end - 1] in "\r\n":
        content_end -= 1
    return start, content_end, stop


def _before_location(node, positions):
    """A complete physical header, including decorators, is an insertion anchor."""
    source = positions.source
    if re.match(r"elif\b", positions.text(positions.span(node))):
        return None, "This elif belongs to its original condition; edit its Body instead."
    first_line = min([node.lineno] + [decorator.lineno for decorator in getattr(node, "decorator_list", ())])
    start, _, _ = _line_parts(positions, first_line)
    if getattr(node, "decorator_list", ()):
        first_header = source[start:positions.ast_index(node.lineno, node.col_offset)]
        if not first_header.lstrip(" \t\f").startswith("@"):
            return None, "This decorated header needs the Python editor."
    else:
        prefix = source[start:positions.ast_index(node.lineno, node.col_offset)]
        if prefix.strip(" \t\f"):
            return None, "Inline suites and shared statement lines need the Python editor in this proof."
    _, content_end, _ = _line_parts(positions, node.end_lineno)
    tail = source[positions.ast_index(node.end_lineno, node.end_col_offset):content_end]
    if not re.fullmatch(r"[ \t\f]*(?:#.*)?", tail):
        return None, "Shared statement lines need the Python editor in this proof."
    return start, None


def _step_name_header(node, positions, tokens):
    """Own a suffix on the logical header, never an adjacent user's comment."""
    if _before_location(node, positions)[1]:
        return None
    first = positions.span(node)["start"]
    newline = next((start for kind, start, end in tokens if kind == tokenize.NEWLINE and start >= first), None)
    if newline is None:
        return None
    end = positions.python_index(newline)
    line_start = max(positions.source.rfind("\n", 0, end), positions.source.rfind("\r", 0, end)) + 1
    if any(positions.span(child)["start"] < newline for child in getattr(node, "body", ())):
        return None  # Inline suites share a header with executable statements.
    comment = next(((start, stop) for kind, start, stop in tokens if kind == tokenize.COMMENT
                    and positions.utf16[line_start] <= start < newline), None)
    if comment:
        comment_start = positions.python_index(comment[0])
        text = positions.source[comment_start:positions.python_index(comment[1])]
        match = re.search(r"(?:^#|  #) macrion-name: (.+)$", text)
        if match:
            try:
                name = json.loads(match.group(1))
                if isinstance(name, str) and name.strip() and len(name) <= 160:
                    start = comment_start + match.start()
                    return (start, end, name, start == comment_start)
            except (ValueError, TypeError):
                pass
    return (end, end, None, False)


def _owned_name_comment(text):
    try:
        if not text.startswith("# macrion-name: "):
            return False
        name = json.loads(text[len("# macrion-name: "):])
        return isinstance(name, str) and bool(name.strip()) and len(name) <= 160
    except (ValueError, TypeError):
        return False


def _delete_rejection(node, positions, tokens):
    _, reason = _before_location(node, positions)
    if reason:
        return reason
    if getattr(node, "decorator_list", ()):
        return "Deleting a decorated definition needs the Python editor in this proof."
    span = positions.span(node)
    if any(kind == tokenize.COMMENT and start < span["end"] and end > span["start"]
           and not _owned_name_comment(positions.text({"start": start, "end": end}))
           for kind, start, end in tokens):
        return "This step contains comments; keep those comments through the Python editor when deleting it."
    return None


def _statement_metadata(node, positions, tokens):
    _, insert_reason = _before_location(node, positions)
    delete_reason = _delete_rejection(node, positions, tokens)
    name_header = _step_name_header(node, positions, tokens)
    return {
        "name": name_header[2] if name_header else None,
        "can_rename": name_header is not None,
        "can_insert_before": insert_reason is None,
        "insert_before_rejection": insert_reason,
        "can_delete": delete_reason is None,
        "delete_rejection": delete_reason,
    }


def _literal_region(node):
    """Recognize a safe pixel rectangle without evaluating authored Python."""
    if not isinstance(node, ast.Dict) or len(node.keys) != 4:
        return False
    fields = {}
    for key, value in zip(node.keys, node.values):
        if not isinstance(key, ast.Constant) or key.value not in ("left", "top", "right", "bottom") or \
                key.value in fields or not isinstance(value, ast.Constant) or type(value.value) is not int:
            return False
        fields[key.value] = value.value
    return _valid_region(fields)


def _valid_region(region):
    return isinstance(region, dict) and set(region) == {"left", "top", "right", "bottom"} and \
        all(type(value) is int and 0 <= value <= 2147483647 for value in region.values()) and \
        region["right"] > region["left"] and region["bottom"] > region["top"]


def _literal_detection_options(fields, text=False):
    """Project only literal, kind-specific overrides, without evaluating Python."""
    option = "min_similarity" if text else "threshold"
    if set(fields) - {option, "region"}:
        return False
    if option in fields:
        value = fields[option]
        lower, upper = (80, 95) if text else (1, 20)
        if not isinstance(value, ast.Constant) or type(value.value) is not int or not lower <= value.value <= upper:
            return False
    return "region" not in fields or _literal_region(fields["region"])


def _batch_image_results(detection):
    """Recognize named observations plus a pure Boolean predicate, never running it."""
    screen = _macro_call(detection, "check_screen")
    if not (screen or _macro_call(detection, "check_images")) or len(detection.args) != 2 or detection.keywords:
        return None
    targets, predicate = detection.args
    if not isinstance(targets, ast.Dict) or not targets.keys or len(targets.keys) > 64 or \
            not isinstance(predicate, ast.Lambda):
        return None
    arguments = predicate.args
    if arguments.posonlyargs or len(arguments.args) != 1 or arguments.defaults or arguments.kwonlyargs or \
            arguments.vararg or arguments.kwarg:
        return None
    name = arguments.args[0].arg
    images = {}
    for alias, options in zip(targets.keys, targets.values):
        if not isinstance(alias, ast.Constant) or not isinstance(alias.value, str) or not alias.value or \
                alias.value in images or not isinstance(options, ast.Dict):
            return None
        fields = {}
        for key, value in zip(options.keys, options.values):
            if not isinstance(key, ast.Constant) or not isinstance(key.value, str) or key.value in fields:
                return None
            fields[key.value] = value
        required = {"target", "kind"} if screen else {"target"}
        if not required <= set(fields):
            return None
        text = False
        if screen:
            kind = fields["kind"]
            if not isinstance(kind, ast.Constant) or kind.value not in ("image", "color", "text", "number"):
                return None
            text = kind.value == "text"
        overrides = {key: value for key, value in fields.items() if key not in required}
        if screen and kind.value == "number":
            if overrides:
                return None
        elif not _literal_detection_options(overrides, text):
            return None
        target = fields["target"]
        if not isinstance(target, ast.Constant) or not isinstance(target.value, str) or not target.value:
            return None
        images[alias.value] = target.value

    remaining = 64

    def guaranteed(node, truth=True, depth=1):
        # Keep this recognition bounded like insertion. Unknown Python remains
        # source-editable, without promising that its result is a usable match.
        nonlocal remaining
        remaining -= 1
        if depth > 8 or remaining < 0:
            raise ValueError("Condition is too large")
        if isinstance(node, ast.Subscript) and isinstance(node.value, ast.Name) and node.value.id == name and \
                isinstance(node.slice, ast.Constant) and isinstance(node.slice.value, str) and node.slice.value in images:
            return {node.slice.value} if truth else set()
        if isinstance(node, ast.UnaryOp) and isinstance(node.op, ast.Not):
            return guaranteed(node.operand, not truth, depth + 1)
        if isinstance(node, ast.BoolOp) and isinstance(node.op, (ast.And, ast.Or)):
            children = [guaranteed(child, truth, depth + 1) for child in node.values]
            requires_all = isinstance(node.op, ast.And) == truth
            return set.union(*children) if requires_all else set.intersection(*children)
        raise ValueError("Unknown condition")

    try:
        positive = guaranteed(predicate.body)
    except ValueError:
        return None
    return [{"alias": alias, "target_id": target} for alias, target in images.items() if alias in positive]


def _image_group_results(node):
    """Recognize exact fresh entry matches without evaluating authored code."""
    if not isinstance(node, ast.With) or len(node.items) != 1:
        return None
    item = node.items[0]
    call = item.context_expr
    if not isinstance(item.optional_vars, ast.Name) or item.optional_vars.id == "macro" or \
            not _macro_call(call, "execution_group") or len(call.args) > 1 or \
            any(isinstance(argument, ast.Starred) for argument in call.args):
        return None
    keywords = {argument.arg: argument.value for argument in call.keywords}
    if len(keywords) != len(call.keywords) or set(keywords) - {"name", "policy", "entry_check"} or \
            (call.args and "name" in keywords):
        return None
    policy = keywords.get("policy")
    if policy is not None and (not isinstance(policy, ast.Constant) or policy.value not in ("wait", "cancel", "concurrent")):
        return None
    check = keywords.get("entry_check")
    if not isinstance(check, ast.Lambda) or check.args.posonlyargs or check.args.args or \
            check.args.kwonlyargs or check.args.vararg or check.args.kwarg:
        return None
    detection = check.body
    if _macro_call(detection, "check_images") or _macro_call(detection, "check_screen"):
        results = _batch_image_results(detection)
        if results is None:
            return None
    else:
        text = _macro_call(detection, "detect_text")
        number = _macro_call(detection, "detect_number")
        if not (number or text or _macro_call(detection, "detect_image") or _macro_call(detection, "detect_color")) or \
                len(detection.args) != 1 or len(detection.keywords) > 2:
            return None
        arguments = {argument.arg: argument.value for argument in detection.keywords}
        if len(arguments) != len(detection.keywords) or (bool(arguments) if number else not _literal_detection_options(arguments, text)):
            return None
        target = detection.args[0]
        if not isinstance(target, ast.Constant) or not isinstance(target.value, str) or not target.value:
            return None
        results = [{"target_id": target.value}]
    binding = item.optional_vars.id
    # A handwritten reassignment can make a syntactic `binding.allowed` refer to
    # a different object. Be conservative rather than offer an obsolete match.
    if any(binding in _written_names(child) for child in node.body):
        return None
    label = call.args[0] if call.args else keywords.get("name")
    return [{**result, "binding": binding,
             "label": label.value if isinstance(label, ast.Constant) and isinstance(label.value, str) else None}
            for result in results]


def _macro_call(node, method):
    return isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and \
        node.func.attr == method and isinstance(node.func.value, ast.Name) and node.func.value.id == "macro"


def _execution_group_option_nodes(node, positions, tokens):
    """Admit one ordinary call with static options, without interpreting its body."""
    if not isinstance(node, ast.With) or len(node.items) != 1:
        return None
    item = node.items[0]
    call = item.context_expr
    if not _macro_call(call, "execution_group") or len(call.args) > 1 or \
            any(isinstance(argument, ast.Starred) for argument in call.args) or \
            (item.optional_vars is not None and
             (not isinstance(item.optional_vars, ast.Name) or item.optional_vars.id == "macro")):
        return None
    keywords = {argument.arg: argument.value for argument in call.keywords}
    if len(keywords) != len(call.keywords) or set(keywords) - {"name", "policy", "entry_check"} or \
            (call.args and "name" in keywords):
        return None
    name = call.args[0] if call.args else keywords.get("name")
    policy = keywords.get("policy")
    if not isinstance(name, ast.Constant) or type(name.value) is not str or not name.value.strip() or \
            (policy is not None and (not isinstance(policy, ast.Constant) or
                                    type(policy.value) is not str or
                                    policy.value not in ("wait", "cancel", "concurrent"))):
        return None
    check = keywords.get("entry_check")
    if check is not None and not (isinstance(check, ast.Constant) and check.value is None) and \
            not isinstance(check, ast.Name) and not (
                isinstance(check, ast.Lambda) and not (check.args.posonlyargs or check.args.args or
                check.args.defaults or check.args.kwonlyargs or check.args.vararg or check.args.kwarg)):
        return None
    # Comments around the options remain byte-for-byte. A concatenated literal
    # containing an interior comment cannot be safely replaced as one literal.
    for value in (name, policy):
        if value is not None:
            span = positions.span(value)
            if any(kind == tokenize.COMMENT and start < span["end"] and end > span["start"]
                   for kind, start, end in tokens):
                return None
    return call, name, policy


def _execution_group_options(node, positions, tokens):
    admitted = _execution_group_option_nodes(node, positions, tokens)
    if admitted is None:
        return None
    call, name, policy = admitted
    span = positions.span(call)
    return {"name": name.value, "policy": policy.value if policy is not None else "wait",
            "span": span, "source_text": positions.text(span)}


def _matched_tap_coordinate(node, axis):
    if not isinstance(node, ast.Subscript) or not isinstance(node.slice, ast.Constant) or node.slice.value != axis:
        return None
    result, alias = node.value, None
    if isinstance(result, ast.Subscript):
        if not isinstance(result.slice, ast.Constant) or type(result.slice.value) is not str or not result.slice.value:
            return None
        alias = result.slice.value
        result = result.value
    if not isinstance(result, ast.Attribute) or result.attr != "entry_result" or not isinstance(result.value, ast.Name):
        return None
    return result.value.id, alias


def _matched_tap_nodes(node, positions, tokens, image_results):
    """Only two coordinates from the same positively guaranteed result are a matched tap."""
    if not isinstance(node, ast.Expr) or not _macro_call(node.value, "tap"):
        return None
    call = node.value
    if len(call.args) != 2 or any(isinstance(argument, ast.Starred) for argument in call.args) or \
            any(option.arg is None for option in call.keywords) or \
            len({option.arg for option in call.keywords}) != len(call.keywords):
        return None
    match = _matched_tap_coordinate(call.args[0], "x")
    if match is None or _matched_tap_coordinate(call.args[1], "y") != match or not any(
            result["binding"] == match[0] and result.get("alias") == match[1] for result in image_results):
        return None
    for coordinate in call.args:
        span = positions.span(coordinate)
        if any(kind == tokenize.COMMENT and start < span["end"] and end > span["start"]
               for kind, start, end in tokens):
            return None
    return call, match


def _matched_tap(node, positions, tokens, image_results):
    admitted = _matched_tap_nodes(node, positions, tokens, image_results)
    if admitted is None:
        return None
    call, (binding, alias) = admitted
    span = positions.span(call)
    return {"binding": binding, "alias": alias, "span": span, "source_text": positions.text(span)}


def _execution_group_entry(node):
    """Recognize the owner of raw entry data, without asserting a positive image alias."""
    if not isinstance(node, ast.With) or len(node.items) != 1:
        return None
    item = node.items[0]
    call = item.context_expr
    if not isinstance(item.optional_vars, ast.Name) or item.optional_vars.id == "macro" or \
            not _macro_call(call, "execution_group") or len(call.args) > 1 or \
            any(isinstance(argument, ast.Starred) for argument in call.args):
        return None
    keywords = {argument.arg: argument.value for argument in call.keywords}
    if len(keywords) != len(call.keywords) or set(keywords) - {"name", "policy", "entry_check"} or \
            (call.args and "name" in keywords):
        return None
    policy = keywords.get("policy")
    if policy is not None and (not isinstance(policy, ast.Constant) or policy.value not in ("wait", "cancel", "concurrent")):
        return None
    check = keywords.get("entry_check")
    if isinstance(check, ast.Name):
        try:
            _identifier(check.id)
        except ValueError:
            return None
    elif not isinstance(check, ast.Lambda) or check.args.posonlyargs or check.args.args or check.args.defaults or \
            check.args.kwonlyargs or check.args.vararg or check.args.kwarg:
        return None
    binding = item.optional_vars.id
    if any(binding in _written_names(child) for child in node.body):
        return None
    label = call.args[0] if call.args else keywords.get("name")
    return {"binding": binding,
            "label": label.value if isinstance(label, ast.Constant) and type(label.value) is str else None}


def _written_names(node):
    """Conservative explicit writes; nested function/class bodies own their scopes."""
    names = set()

    def visit(current):
        if isinstance(current, (ast.Name, ast.Attribute, ast.Subscript)) and \
                isinstance(current.ctx, (ast.Store, ast.Del)):
            root = current
            while isinstance(root, (ast.Attribute, ast.Subscript)):
                root = root.value
            if isinstance(root, ast.Name):
                names.add(root.id)
        if isinstance(current, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            names.add(current.name)
            # Defaults/decorators execute in the surrounding scope; their bodies do not.
            for attribute, value in ast.iter_fields(current):
                if attribute == "body":
                    continue
                for child in value if isinstance(value, list) else [value]:
                    if isinstance(child, ast.AST):
                        visit(child)
            return
        if isinstance(current, ast.alias):
            names.add(current.asname or current.name.split(".", 1)[0])
        elif isinstance(current, (ast.ExceptHandler, ast.MatchAs, ast.MatchStar)) and current.name:
            names.add(current.name)
        elif isinstance(current, ast.MatchMapping) and current.rest:
            names.add(current.rest)
        for child in ast.iter_child_nodes(current):
            visit(child)

    visit(node)
    return names


def _project_screen_condition(node):
    """Recognize a complete named screen predicate without evaluating its lambda."""
    screen = _macro_call(node, "check_screen")
    if not (screen or _macro_call(node, "check_images")) or len(node.args) != 2 or node.keywords:
        raise ValueError("Not a supported screen condition")
    targets, predicate = node.args
    if not isinstance(targets, ast.Dict) or not targets.keys or len(targets.keys) > 64 or \
            not isinstance(predicate, ast.Lambda):
        raise ValueError("Not a supported screen condition")
    args = predicate.args
    if args.posonlyargs or len(args.args) != 1 or args.defaults or args.kwonlyargs or args.vararg or args.kwarg:
        raise ValueError("Not a supported screen predicate")
    bindings = {}
    for key, options in zip(targets.keys, targets.values):
        if not isinstance(key, ast.Constant) or type(key.value) is not str or not key.value or \
                key.value in bindings or not isinstance(options, ast.Dict):
            raise ValueError("Not a supported named screen target")
        fields = {}
        for name, value in zip(options.keys, options.values):
            if not isinstance(name, ast.Constant) or type(name.value) is not str or name.value in fields:
                raise ValueError("Not a supported screen target field")
            fields[name.value] = value
        required = {"kind", "target"} if screen else {"target"}
        if not required <= set(fields):
            raise ValueError("Missing screen target fields")
        kind = fields.get("kind")
        if screen and (not isinstance(kind, ast.Constant) or kind.value not in ("image", "color", "text", "number")):
            raise ValueError("Unsupported screen target kind")
        kind = kind.value if screen else "image"
        target = fields["target"]
        if not isinstance(target, ast.Constant) or type(target.value) is not str or not target.value:
            raise ValueError("Unsupported target identifier")
        overrides = {name: value for name, value in fields.items() if name not in required}
        if kind == "number" and overrides:
            raise ValueError("Number checks use their owned target's configuration")
        options = {} if kind == "number" else _project_detection_options(overrides, kind == "text")
        bindings[key.value] = {"kind": kind, "alias": key.value, "target_id": target.value, **options}
    used = set()
    remaining = [64]

    def visit(expression, depth=1):
        remaining[0] -= 1
        if depth > 8 or remaining[0] < 0:
            raise ValueError("The screen condition is too deeply nested or large")
        if isinstance(expression, ast.Subscript) and isinstance(expression.value, ast.Name) and \
                expression.value.id == args.args[0].arg and isinstance(expression.slice, ast.Constant):
            alias = expression.slice.value
            if type(alias) is not str or alias not in bindings or alias in used:
                raise ValueError("Each screen alias must be used exactly once")
            used.add(alias)
            return bindings[alias]
        if isinstance(expression, ast.UnaryOp) and isinstance(expression.op, ast.Not):
            return {"kind": "not", "child": visit(expression.operand, depth + 1)}
        if isinstance(expression, ast.BoolOp) and isinstance(expression.op, (ast.And, ast.Or)):
            return {"kind": "all" if isinstance(expression.op, ast.And) else "any",
                    "children": [visit(child, depth + 1) for child in expression.values]}
        raise ValueError("Unsupported screen predicate")

    result = visit(predicate.body)
    if used != set(bindings):
        raise ValueError("The screen predicate must reference every named target")
    _screen_source(result)  # Apply the same bounds and option rules as visual insertion.
    return result


def _project_detection_options(fields, text=False):
    if not _literal_detection_options(fields, text):
        raise ValueError("Only supported literal detection overrides can be projected")
    result = {}
    for key, node in fields.items():
        if key == "region":
            result[key] = {name.value: value.value for name, value in zip(node.keys, node.values)}
        else:
            result[key] = node.value
    return result


def _project_value(node, budget=None, depth=1):
    """Project ordinary supported expressions as data; never resolve names or call code."""
    budget = [64] if budget is None else budget
    budget[0] -= 1
    if depth > 8 or budget[0] < 0:
        raise ValueError("The visual value is too deeply nested or large")
    literal_kind = _literal_kind(node)
    if literal_kind is not None:
        value = node.operand.value if isinstance(node, ast.UnaryOp) else node.value
        if isinstance(node, ast.UnaryOp) and isinstance(node.op, ast.USub):
            value = -value
        kind = {"none": "none", "boolean": "bool", "integer": "int", "float": "decimal", "string": "text"}[literal_kind]
        if kind == "int" and not -9223372036854775808 <= value <= 9223372036854775807:
            raise ValueError("This integer needs the Python editor")
        if kind == "decimal" and not math.isfinite(value):
            raise ValueError("This decimal needs the Python editor")
        return {"kind": kind} if kind == "none" else {"kind": kind, "value": value}
    if isinstance(node, ast.Name):
        return {"kind": "reference", "name": _identifier(node.id)}
    if isinstance(node, ast.Attribute) and node.attr == "entry_result" and isinstance(node.value, ast.Name):
        return {"kind": "entry_result", "binding": _identifier(node.value.id)}
    if isinstance(node, (ast.List, ast.Tuple)):
        # A Starred item deliberately falls back to source editing below.
        return {"kind": "list" if isinstance(node, ast.List) else "tuple",
                "items": [_project_value(item, budget, depth + 1) for item in node.elts]}
    if isinstance(node, ast.Dict):
        if any(key is None for key in node.keys):
            raise ValueError("Dictionary unpacking needs the Python editor")
        # Entries remain ordered data, rather than a decoded dictionary. Dynamic
        # and duplicate keys must be evaluated by Python exactly as authored.
        return {"kind": "dictionary", "entries": [
            {"key": _project_value(key, budget, depth + 1),
             "value": _project_value(value, budget, depth + 1)}
            for key, value in zip(node.keys, node.values)]}
    if isinstance(node, ast.Subscript):
        # Slice (including a slice nested in a tuple key) is unsupported data;
        # ordinary tuple keys such as matrix[row, column] remain item access.
        return {"kind": "item_access", "collection": _project_value(node.value, budget, depth + 1),
                "key": _project_value(node.slice, budget, depth + 1)}
    if isinstance(node, ast.BinOp) and type(node.op) in _BINARY_OPERATORS:
        return {"kind": "binary", "operator": _BINARY_OPERATORS[type(node.op)],
                "left": _project_value(node.left, budget, depth + 1),
                "right": _project_value(node.right, budget, depth + 1)}
    if isinstance(node, ast.UnaryOp) and type(node.op) in _UNARY_OPERATORS:
        return {"kind": "unary", "operator": _UNARY_OPERATORS[type(node.op)],
                "operand": _project_value(node.operand, budget, depth + 1)}
    if isinstance(node, ast.Compare) and len(node.ops) == 1 and type(node.ops[0]) in _COMPARISON_OPERATORS:
        # A chained comparison is deliberately not decomposed: its middle value
        # must be evaluated once, and Binary cannot describe that contract.
        return {"kind": "binary", "operator": _COMPARISON_OPERATORS[type(node.ops[0])],
                "left": _project_value(node.left, budget, depth + 1),
                "right": _project_value(node.comparators[0], budget, depth + 1)}
    if isinstance(node, ast.BoolOp) and isinstance(node.op, (ast.And, ast.Or)):
        values = [_project_value(child, budget, depth + 1) for child in node.values]
        operator = "and" if isinstance(node.op, ast.And) else "or"
        # Right association follows n-ary short-circuit evaluation directly,
        # without relying on compiler flattening of same-operator groups.
        result = values[-1]
        for left in reversed(values[:-1]):
            result = {"kind": "binary", "operator": operator, "left": left, "right": result}
        return result
    if not isinstance(node, ast.Call):
        raise ValueError("This expression needs the Python editor")
    keywords = {}
    for option in node.keywords:
        if option.arg is None or option.arg in keywords:
            raise ValueError("Unpacking or duplicate call keywords need the Python editor")
        keywords[option.arg] = option.value
    if _macro_call(node, "setting") and len(node.args) == 1 and not keywords and \
            isinstance(node.args[0], ast.Constant) and type(node.args[0].value) is str and node.args[0].value:
        return {"kind": "setting", "key": node.args[0].value}
    if _macro_call(node, "detect_number") and len(node.args) == 1 and not keywords and \
            isinstance(node.args[0], ast.Constant) and type(node.args[0].value) is str and node.args[0].value:
        return {"kind": "number_check", "target_id": node.args[0].value}
    for method, kind in (("detect_image", "image_check"), ("detect_color", "color_check"), ("detect_text", "text_check")):
        if _macro_call(node, method) and len(node.args) == 1 and isinstance(node.args[0], ast.Constant) and \
                type(node.args[0].value) is str and node.args[0].value:
            return {"kind": kind, "target_id": node.args[0].value,
                    **_project_detection_options(keywords, kind == "text_check")}
    if _macro_call(node, "check_images") or _macro_call(node, "check_screen"):
        return {"kind": "images_check", "condition": _project_screen_condition(node)}
    if _macro_call(node, "wait_for") and len(node.args) == 1 and set(keywords) == {"timeout"}:
        predicate = node.args[0]
        if isinstance(predicate, ast.Name):
            # Passing the name captures this callable before Python evaluates
            # the timeout. It must not become a lambda that resolves it per poll.
            return {"kind": "helper_wait", "name": _identifier(predicate.id),
                    "timeout": _project_value(keywords["timeout"], budget, depth + 1)}
        if not isinstance(predicate, ast.Lambda):
            raise ValueError("A supported detection wait needs a lambda")
        args = predicate.args
        if args.posonlyargs or args.args or args.defaults or args.kwonlyargs or args.vararg or args.kwarg:
            raise ValueError("A detection wait lambda must not take arguments")
        # Lambda/call/timeout syntax is one typed Wait value. Its implementation
        # details must not consume the surrounding expression's value-node budget.
        detection = _project_value(predicate.body, depth=1)
        timeout = _project_value(keywords["timeout"], depth=1)
        if detection["kind"] not in _WAIT_PREDICATE_KINDS:
            raise ValueError("This detection wait needs the Python editor")
        if detection["kind"] != "function_call" and timeout["kind"] in ("int", "decimal") and timeout["value"] >= 0:
            return {**detection, "kind": detection["kind"].replace("_check", "_wait"),
                    "timeout_seconds": timeout["value"]}
        return {"kind": "wait_value", "detection": _project_value(predicate.body, budget, depth + 1),
                "timeout": _project_value(keywords["timeout"], budget, depth + 1)}
    if isinstance(node.func, ast.Name):
        name = _identifier(node.func.id)
        arguments = [{"value": _project_value(argument, budget, depth + 1)} for argument in node.args]
        arguments.extend({"name": _identifier(name), "value": _project_value(value, budget, depth + 1)}
                         for name, value in keywords.items())
        return {"kind": "function_call", "name": name, "arguments": arguments}
    if isinstance(node.func, ast.Attribute):
        receiver = _project_value(node.func.value, budget, depth + 1)
        method = _method_identifier(node.func.attr)
        arguments = [{"value": _project_value(argument, budget, depth + 1)} for argument in node.args]
        arguments.extend({"name": _identifier(name), "value": _project_value(value, budget, depth + 1)}
                         for name, value in keywords.items())
        return {"kind": "method_call", "receiver": receiver, "method": method, "arguments": arguments}
    raise ValueError("This call needs the Python editor")


def _validate_entry_results(value, entries):
    """Authorize transient fresh-result references using the current parser's lexical scope."""
    allowed = {entry["binding"] for entry in entries}

    def visit(item):
        if isinstance(item, dict):
            if item.get("kind") == "entry_result" and item.get("binding") not in allowed:
                raise ValueError("This fresh group result is not available in the selected source block.")
            for child in item.values():
                visit(child)
        elif isinstance(item, list):
            for child in item:
                visit(child)

    visit(value)


def _action_arguments(call, entry_results):
    """Offer exact inputs of known actions, named calls and fully recognized bounded methods."""
    known = {"report", "sleep", "tap", "swipe", "start_routine", "parallel",
             "write_text", "system_action", "external_action", "notify", "play_sound",
             "capture_screenshot", "send_intent"}
    named_or_macro = isinstance(call.func, ast.Name) or any(_macro_call(call, method) for method in known)
    if any(isinstance(argument, ast.Starred) for argument in call.args) or \
            any(option.arg is None for option in call.keywords) or \
            len({option.arg for option in call.keywords}) != len(call.keywords):
        return []
    receiver_fields = []
    if not named_or_macro:
        if not isinstance(call.func, ast.Attribute):
            return []
        try:
            method = _project_value(call)
            if method["kind"] != "method_call":
                return []
            _value_source(method)
            _validate_entry_results(method, entry_results)
        except (ValueError, TypeError, OverflowError, RecursionError):
            return []
        receiver_fields = [("call", call), ("receiver", call.func.value)]
    return receiver_fields + [("argument/" + str(index), argument) for index, argument in enumerate(call.args)] + \
        [("keyword/" + option.arg, option.value) for option in call.keywords]


_WAIT_PREDICATE_KINDS = ("image_check", "color_check", "text_check", "number_check", "images_check", "function_call")
_WAIT_VALUE_KINDS = ("helper_wait", "wait_value", "image_wait", "color_wait", "text_wait", "number_wait", "images_wait")


def _wait_fields(call, entry_results):
    if not _macro_call(call, "wait_for"):
        return None
    try:
        value = _project_value(call)
        if value["kind"] not in _WAIT_VALUE_KINDS:
            return []
        _value_source(value)
        _validate_entry_results(value, entry_results)
    except (ValueError, TypeError, OverflowError, RecursionError):
        return []
    predicate = call.args[0]
    timeout = next(option.value for option in call.keywords if option.arg == "timeout")
    return [("wait", call), ("timeout", timeout)] + (
        [("callback", predicate)] if isinstance(predicate, ast.Name) else [("predicate", predicate.body)])


def _entry_check_field(node):
    """Own only an admitted group's callback or its supported lambda body."""
    if _execution_group_entry(node) is None:
        return []
    call = node.items[0].context_expr
    check = next(option.value for option in call.keywords if option.arg == "entry_check")
    if isinstance(check, ast.Name):
        return [("keyword/entry_check", check)]
    try:
        value = _project_value(check.body)
        _value_source(value)
        if value["kind"] in _WAIT_PREDICATE_KINDS:
            return [("entry_predicate", check.body)]
    except (ValueError, TypeError, OverflowError, RecursionError):
        pass
    return []


def _mutation_target_fields(target, item_inputs=False):
    """Recognize one bounded target, exposing only its Load-context item inputs."""
    if not isinstance(target, (ast.Name, ast.Subscript)):
        return None
    try:
        # Recognition never offers the Store-context target itself as a value
        # field. A nested subscript's collection and key remain ordinary loads.
        if item_inputs and isinstance(target, ast.Subscript):
            # SetItem budgets its collection/key as ordinary top-level inputs;
            # its generated Store wrapper is not an additional value node/depth.
            budget = [64]
            _value_source(_project_value(target.value), budget)
            _value_source(_project_value(target.slice), budget)
        else:
            _value_source(_project_value(target))
    except (ValueError, TypeError, OverflowError, RecursionError):
        return None
    if isinstance(target, ast.Name):
        return []
    return [("target/collection", target.value), ("target/key", target.slice)]


def _expression_fields(statement, statement_id, positions, tokens, entry_results):
    candidates = []
    if isinstance(statement, (ast.Assign, ast.AnnAssign)) and statement.value is not None:
        targets = statement.targets if isinstance(statement, ast.Assign) else [statement.target]
        if len(targets) == 1:
            target_fields = _mutation_target_fields(targets[0], item_inputs=True)
            if target_fields is not None:
                candidates.extend(target_fields)
        # Existing assignment RHS edits remain safe regardless of whether its
        # targets are supported by the new mutation forms.
        candidates.append(("value", statement.value))
    elif isinstance(statement, ast.AugAssign) and type(statement.op) in _BINARY_OPERATORS:
        target_fields = _mutation_target_fields(statement.target)
        if target_fields is not None:
            candidates.extend(target_fields)
            candidates.append(("value", statement.value))
    elif isinstance(statement, (ast.If, ast.While)):
        candidates.append(("test", statement.test))
    elif isinstance(statement, ast.Return) and statement.value is not None:
        candidates.append(("value", statement.value))
    elif isinstance(statement, ast.For):
        if isinstance(statement.iter, ast.Call) and isinstance(statement.iter.func, ast.Name) and \
                statement.iter.func.id == "range" and len(statement.iter.args) == 1 and not statement.iter.keywords:
            candidates.append(("count", statement.iter.args[0]))
        else:
            candidates.append(("iterable", statement.iter))
    elif isinstance(statement, ast.Expr) and isinstance(statement.value, ast.Call):
        wait_fields = _wait_fields(statement.value, entry_results)
        candidates.extend(_action_arguments(statement.value, entry_results) if wait_fields is None else wait_fields)
    elif isinstance(statement, ast.With):
        candidates.extend(_entry_check_field(statement))
    fields = []
    for path, node in candidates:
        span = positions.span(node)
        if any(kind == tokenize.COMMENT and start < span["end"] and end > span["start"]
               for kind, start, end in tokens):
            continue
        # Replacing a deliberately laid-out multiline expression would erase its
        # layout. Keep those expressions in source/literal editing for this alpha.
        if "\n" in positions.text(span) or "\r" in positions.text(span):
            continue
        try:
            value = _project_value(node)
            _value_source(value)  # Validate the complete folded value's depth/node budget too.
            _validate_entry_results(value, entry_results)
        except (ValueError, TypeError, OverflowError, RecursionError):
            continue
        fields.append({"id": statement_id + "/expression/" + path, "span": span,
                       "source_text": positions.text(span), "value": value, "entry_results": entry_results})
    return fields


def _function_parameters(node, statement_id, positions, tokens, entry_results):
    """Project only simple arguments, owning exactly their balanced token interior."""
    if not isinstance(node, ast.FunctionDef) or getattr(node, "type_params", ()):
        return None
    arguments = node.args
    if arguments.posonlyargs or arguments.kwonlyargs or arguments.vararg or arguments.kwarg or \
            any(argument.annotation is not None for argument in arguments.args) or len(arguments.args) > 64:
        return None
    try:
        parameters = []
        budget = [64]
        default_start = len(arguments.args) - len(arguments.defaults)
        for index, argument in enumerate(arguments.args):
            parameter = {"name": _identifier(argument.arg)}
            if index >= default_start:
                parameter["default"] = _project_value(arguments.defaults[index - default_start], budget)
            parameters.append(parameter)
        _parameters_source(parameters)
        _validate_entry_results(parameters, entry_results)
    except (ValueError, TypeError, OverflowError, RecursionError):
        return None

    # FunctionDef's AST span starts at `def`, after every decorator. Ignore
    # whitespace/continuation tokens, while strings inside defaults remain one
    # token so their brackets cannot accidentally close the signature.
    node_span = positions.span(node)
    significant = [(kind, start, end) for kind, start, end in tokens
                   if node_span["start"] <= start < node_span["end"] and
                   kind not in (tokenize.INDENT, tokenize.DEDENT, tokenize.NEWLINE,
                                tokenize.NL, tokenize.COMMENT)]
    if len(significant) < 4:
        return None
    header = [positions.text({"start": start, "end": end}) for _, start, end in significant[:3]]
    if header[0] != "def" or unicodedata.normalize("NFKC", header[1]) != node.name or header[2] != "(":
        return None
    stack = ["("]
    closing = {")": "(", "]": "[", "}": "{"}
    for kind, start, end in significant[3:]:
        if kind != tokenize.OP:
            continue
        text = positions.text({"start": start, "end": end})
        if text in ("(", "[", "{"):
            stack.append(text)
        elif text in closing:
            if not stack or stack.pop() != closing[text]:
                return None
            if not stack:
                span = {"start": significant[2][2], "end": start}
                if any(token_kind == tokenize.COMMENT and token_start < span["end"] and token_end > span["start"]
                       for token_kind, token_start, token_end in tokens):
                    return None
                return {"id": statement_id + "/parameters", "span": span,
                        "source_text": positions.text(span), "parameters": parameters,
                        "entry_results": entry_results}
    return None


def _structure(tree, positions):
    """Map parser-owned list identities; no arbitrary source span is accepted."""
    blocks = {}

    def visit(nodes, identity, is_module=False, groups=None, image_results=None, entry_groups=None, entry_results=None,
              can_return=False, in_loop=False):
        groups = groups or {}
        image_results = image_results or {}
        entry_groups = entry_groups or {}
        entry_results = entry_results or {}
        reason = None
        indent = ""
        if not is_module:
            if not nodes:
                reason = "This source suite has no supported insertion location."
            elif re.match(r"elif\b", positions.text(positions.span(nodes[0]))):
                reason = "This elif belongs to its original condition; edit its Body instead."
            else:
                start, _, _ = _line_parts(positions, nodes[0].lineno)
                indent = positions.source[start:positions.ast_index(nodes[0].lineno, nodes[0].col_offset)]
                if not indent or indent.strip(" \t\f"):
                    reason = "Inline suites need the Python editor in this proof."
        blocks[identity] = {"id": identity, "nodes": nodes, "module": is_module,
                            "indent": indent, "insert_rejection": reason,
                            "image_results": list(image_results.values()), "can_return": can_return,
                            "entry_results": list(entry_results.values()), "can_break": in_loop, "can_continue": in_loop}
        for index, node in enumerate(nodes):
            statement_id = identity + "/" + str(index)
            child_groups = groups
            child_results = image_results
            child_entry_groups = entry_groups
            child_entry_results = entry_results
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
                child_groups = {}
                child_results = {}
                child_entry_groups = {}
                child_entry_results = {}
            if getattr(node, "body", None):
                body_groups = child_groups
                body_results = child_results
                body_entry_groups = child_entry_groups
                body_entry_results = child_entry_results
                results = _image_group_results(node)
                if results:
                    body_groups = {**child_groups, results[0]["binding"]: results}
                entry = _execution_group_entry(node)
                if entry is not None:
                    body_entry_groups = {**child_entry_groups, entry["binding"]: entry}
                if isinstance(node, ast.If) and isinstance(node.test, ast.Attribute) and \
                        node.test.attr == "allowed" and isinstance(node.test.value, ast.Name):
                    results = child_groups.get(node.test.value.id)
                    if results is not None:
                        body_results = {**child_results, **{
                            (result["binding"], result.get("alias")): result for result in results}}
                    entry = child_entry_groups.get(node.test.value.id)
                    if entry is not None:
                        body_entry_results = {**child_entry_results, entry["binding"]: entry}
                body_can_return = True if isinstance(node, ast.FunctionDef) else \
                    False if isinstance(node, (ast.AsyncFunctionDef, ast.ClassDef)) else can_return
                body_in_loop = False if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)) else \
                    True if isinstance(node, (ast.For, ast.AsyncFor, ast.While)) else in_loop
                visit(node.body, statement_id + "/body", groups=body_groups, image_results=body_results,
                      entry_groups=body_entry_groups, entry_results=body_entry_results,
                      can_return=body_can_return, in_loop=body_in_loop)
            for handler_index, handler in enumerate(getattr(node, "handlers", ())):
                visit(handler.body, statement_id + "/handler/" + str(handler_index),
                      groups=child_groups, image_results=child_results, entry_groups=child_entry_groups,
                      entry_results=child_entry_results, can_return=can_return, in_loop=in_loop)
            for attribute in ("orelse", "finalbody"):
                if getattr(node, attribute, None):
                    visit(getattr(node, attribute), statement_id + "/" + attribute,
                          groups=child_groups, image_results=child_results, entry_groups=child_entry_groups,
                          entry_results=child_entry_results, can_return=can_return, in_loop=in_loop)
            for case_index, case in enumerate(getattr(node, "cases", ())):
                visit(case.body, statement_id + "/case/" + str(case_index),
                      groups=child_groups, image_results=child_results, entry_groups=child_entry_groups,
                      entry_results=child_entry_results, can_return=can_return, in_loop=in_loop)

    visit(tree.body, "statement", is_module=True)
    return blocks


def _block_metadata(block):
    return {"id": block["id"], "can_insert": block["insert_rejection"] is None,
            "insert_rejection": block["insert_rejection"], "image_results": block["image_results"],
            "entry_results": block["entry_results"],
            "can_return": block["can_return"], "can_break": block["can_break"],
            "can_continue": block["can_continue"]}


def _recorded_gesture(node, positions, tokens):
    if not isinstance(node, ast.Expr) or not _macro_call(node.value, "gesture"):
        return None
    call = node.value
    span = positions.span(call)
    if any(kind == tokenize.COMMENT and start < span["end"] and end > span["start"] for kind, start, end in tokens):
        return None
    if len(call.args) != 1 or call.keywords:
        return None
    try:
        if sum(1 for _ in ast.walk(call.args[0])) > 12000:
            return None
        literal = ast.literal_eval(call.args[0])
        if isinstance(literal, str) and 1 <= len(literal) <= 64 and all(c.isascii() and (c.isalnum() or c in "_-") for c in literal):
            return {"strokes": "", "resourceId": literal, "span": positions.span(call)}
        value = validate_recorded_strokes(literal)
        if not isinstance(value, list) or not 1 <= len(value) <= 10:
            return None
        encoded = json.dumps(value, allow_nan=False)
        if len(encoded) > 128000:
            return None
        return {"strokes": encoded, "span": positions.span(call)}
    except (ValueError, TypeError, RecursionError):
        return None


def _statements(nodes, path, positions, tokens, structure):
    projected = []
    for index, node in enumerate(nodes):
        identity = path + "/" + str(index)
        blocks = []
        if getattr(node, "body", None):
            blocks.append({
                **_block_metadata(structure[identity + "/body"]),
                "label": "Body",
                "statements": _statements(node.body, identity + "/body", positions, tokens, structure),
            })
        for handler_index, handler in enumerate(getattr(node, "handlers", ())):
            handler_title = _title(handler, positions).removesuffix(":")
            blocks.append({
                **_block_metadata(structure[identity + "/handler/" + str(handler_index)]),
                "label": handler_title[:1].upper() + handler_title[1:],
                "statements": _statements(handler.body, identity + "/handler/" + str(handler_index), positions, tokens, structure),
            })
        for attribute, label in (("orelse", "Else"), ("finalbody", "Finally")):
            body = getattr(node, attribute, None)
            if body:
                blocks.append({
                    **_block_metadata(structure[identity + "/" + attribute]),
                    "label": label,
                    "statements": _statements(body, identity + "/" + attribute, positions, tokens, structure),
                })
        for case_index, case in enumerate(getattr(node, "cases", ())):
            pattern_span = positions.span(case.pattern)
            blocks.append({
                **_block_metadata(structure[identity + "/case/" + str(case_index)]),
                "label": "Case " + positions.text(pattern_span),
                "statements": _statements(case.body, identity + "/case/" + str(case_index), positions, tokens, structure),
            })
        projected.append({
            "id": identity,
            "kind": type(node).__name__,
            "title": _title(node, positions),
            "span": positions.span(node),
            "fields": _literal_fields(node, identity, positions, tokens),
            "expressions": _expression_fields(node, identity, positions, tokens, structure[path]["entry_results"]),
            "function_parameters": _function_parameters(node, identity, positions, tokens,
                                                         structure[path]["entry_results"]),
            "execution_group": _execution_group_options(node, positions, tokens),
            "matched_tap": _matched_tap(node, positions, tokens, structure[path]["image_results"]),
            "gesture": _recorded_gesture(node, positions, tokens),
            "flow_label": (ast.get_docstring(node, clean=False) or "").splitlines()[0] if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and ast.get_docstring(node, clean=False) else None,
            "blocks": blocks,
            **_statement_metadata(node, positions, tokens),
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
        "root_block": {"id": "statement", "label": "Program", "can_insert": False,
                       "insert_rejection": "Fix the Python draft before adding a visual step.", "image_results": [],
                       "entry_results": [],
                       "can_return": False, "can_break": False, "can_continue": False},
    }
    try:
        tree = ast.parse(source, filename=_FILENAME, mode="exec")
        # ast.parse accepts statements such as `return` outside a function.
        # Compile validates these scopes without running a single authored step.
        compile(tree, _FILENAME, "exec", dont_inherit=True)
        tokens = _tokens(source, positions)
        structure = _structure(tree, positions)
        statements = _statements(tree.body, "statement", positions, tokens, structure)
    except (SyntaxError, ValueError, UnicodeError, RecursionError, tokenize.TokenError) as error:
        result["diagnostics"] = [_diagnostic(error, positions)]
        return result
    result["valid"] = True
    result["statements"] = statements
    result["root_block"] = {**_block_metadata(structure["statement"]), "label": "Program"}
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


def _expressions(analysis):
    def from_statements(statements):
        for statement in statements:
            yield from statement["expressions"]
            for block in statement["blocks"]:
                yield from from_statements(block["statements"])
    return from_statements(analysis["statements"])


def _parameter_fields(analysis):
    def from_statements(statements):
        for statement in statements:
            if statement["function_parameters"] is not None:
                yield statement["function_parameters"]
            for block in statement["blocks"]:
                yield from from_statements(block["statements"])
    return from_statements(analysis["statements"])


def _replace_expression_tree(tree, positions, span, replacement):
    class ReplaceExpression(ast.NodeTransformer):
        def __init__(self):
            self.replaced = 0

        def visit(self, node):
            if isinstance(node, ast.expr) and positions.span(node) == span:
                self.replaced += 1
                return copy.deepcopy(replacement)
            return super().visit(node)

    operation = ReplaceExpression()
    result = operation.visit(tree)
    if operation.replaced != 1:
        raise ValueError("The selected expression no longer has one exact source location")
    return result


def _same_expression_value(left, right):
    if isinstance(left, dict) and isinstance(right, dict) and set(left) == set(right):
        if left.get("kind") in ("image_wait", "color_wait", "text_wait", "number_wait", "images_wait") and \
                left.get("kind") == right.get("kind"):
            a, b = left["timeout_seconds"], right["timeout_seconds"]
            # Legacy waits have one numeric timeout field, rather than an int or
            # decimal value kind. JSONObject can serialize Double(2.0) as 2.
            # Preserve the original expression for that unchanged numeric value,
            # but keep the sign of zero meaningful just like decimal literals.
            if type(a) not in (int, float) or type(b) not in (int, float) or a != b or \
                    (a == 0 and math.copysign(1, a) != math.copysign(1, b)):
                return False
            return all(_same_expression_value(left[key], right[key]) for key in left if key != "timeout_seconds")
        return all(_same_expression_value(left[key], right[key]) for key in left)
    if isinstance(left, list) and isinstance(right, list):
        return len(left) == len(right) and all(_same_expression_value(a, b) for a, b in zip(left, right))
    # Decimal signed zero compares equal in ordinary dict equality. JSON preserves
    # that distinction, while sorted keys tolerate ordinary transport key ordering.
    return json.dumps(left, sort_keys=True, allow_nan=False) == json.dumps(right, sort_keys=True, allow_nan=False)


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


def _authored_names(tree):
    names = {"macro"}
    for node in ast.walk(tree):
        if isinstance(node, ast.Name):
            names.add(node.id)
        elif isinstance(node, ast.arg):
            names.add(node.arg)
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            names.add(node.name)
        elif isinstance(node, ast.alias):
            names.add(node.asname or node.name.split(".", 1)[0])
        elif isinstance(node, (ast.Global, ast.Nonlocal)):
            names.update(node.names)
        elif isinstance(node, ast.ExceptHandler) and node.name:
            names.add(node.name)
        elif isinstance(node, (ast.MatchAs, ast.MatchStar)) and node.name:
            names.add(node.name)
        elif isinstance(node, ast.MatchMapping) and node.rest:
            names.add(node.rest)
    return {unicodedata.normalize("NFKC", name) for name in names}


def _unique_name(prefix, tree):
    existing = _authored_names(tree)
    index = 1
    while prefix + str(index) in existing:
        index += 1
    return prefix + str(index)


def _identifier(value):
    if not isinstance(value, str) or not value:
        raise ValueError("Choose a Python identifier; macro is reserved.")
    name = unicodedata.normalize("NFKC", value)
    if not name.isidentifier() or keyword.iskeyword(name) or name == "macro":
        raise ValueError("Choose a Python identifier; macro is reserved.")
    return name


def _method_identifier(value):
    # Member names do not bind or replace the reserved macro runtime reference.
    if not isinstance(value, str) or not value:
        raise ValueError("Choose a Python method name.")
    name = unicodedata.normalize("NFKC", value)
    if not name.isidentifier() or keyword.iskeyword(name):
        raise ValueError("Choose a Python method name.")
    return name


def _threshold_keyword(fields):
    """Only a validated whole per-use threshold may become a detection keyword."""
    if "threshold" not in fields:
        return ""
    threshold = fields["threshold"]
    if type(threshold) is not int or not 1 <= threshold <= 20:
        raise ValueError("Enter a whole image threshold from 1 to 20.")
    return ", threshold=" + str(threshold)


def _min_similarity_keyword(fields):
    if "min_similarity" not in fields:
        return ""
    similarity = fields["min_similarity"]
    if type(similarity) is not int or not 80 <= similarity <= 95:
        raise ValueError("Enter a whole minimum text similarity from 80 to 95 percent.")
    return ", min_similarity=" + str(similarity)


def _region_keyword(fields):
    if "region" not in fields:
        return ""
    region = fields["region"]
    if not _valid_region(region):
        raise ValueError("Enter nonnegative whole pixel bounds with Right after Left and Bottom after Top.")
    # Stable ordering is useful when either editor inserts this ordinary Python.
    return ", region=" + repr({key: region[key] for key in ("left", "top", "right", "bottom")})


def _detection_keywords(fields, text=False):
    return (_min_similarity_keyword(fields) if text else _threshold_keyword(fields)) + _region_keyword(fields)


def _screen_source(condition):
    """Discard the insert-time tree after rendering one ordinary Python check."""
    targets = {}
    kinds = {}
    remaining = 64

    def visit(node, depth):
        nonlocal remaining
        remaining -= 1
        if depth > 8 or remaining < 0:
            raise ValueError("The visual condition is too deeply nested or large.")
        if not isinstance(node, dict):
            raise ValueError("Choose a supported screen condition.")
        kind = node.get("kind")
        if kind in ("image", "color", "text", "number"):
            option = "min_similarity" if kind == "text" else "threshold"
            if not {"kind", "alias", "target_id"} <= set(node) or \
                    set(node) - ({"kind", "alias", "target_id"} if kind == "number" else {"kind", "alias", "target_id", option, "region"}):
                raise ValueError("The screen condition fields are invalid.")
            alias, target = node["alias"], node["target_id"]
            if not isinstance(alias, str) or not alias or alias in targets or not isinstance(target, str) or not target:
                raise ValueError("Each screen condition needs a unique name and an owned target.")
            options = {"target": target}
            if option in node:
                if kind == "text":
                    _min_similarity_keyword(node)
                else:
                    _threshold_keyword(node)
                options[option] = node[option]
            if "region" in node:
                _region_keyword(node)
                options["region"] = {key: node["region"][key] for key in ("left", "top", "right", "bottom")}
            targets[alias] = options
            kinds[alias] = kind
            return "found[" + repr(alias) + "]"
        if kind in ("all", "any"):
            children = node.get("children")
            if set(node) != {"kind", "children"} or not isinstance(children, list) or not children:
                raise ValueError("All and Any conditions need at least one child.")
            operator = " and " if kind == "all" else " or "
            return "(" + operator.join(visit(child, depth + 1) for child in children) + ")"
        if kind == "not" and set(node) == {"kind", "child"}:
            return "(not " + visit(node["child"], depth + 1) + ")"
        raise ValueError("Choose an Image, Color, Text, All, Any, or Not condition.")

    expression = visit(condition, 1)
    if any(kind != "image" for kind in kinds.values()):
        # Image-only output stays byte-for-byte compatible with older inserts.
        targets = {alias: {"kind": kinds[alias], **options} for alias, options in targets.items()}
        return "macro.check_screen(" + repr(targets) + ", lambda found: " + expression + ")"
    return "macro.check_images(" + repr(targets) + ", lambda found: " + expression + ")"


def _arguments_source(arguments, budget=None, depth=1):
    """Validate ordered arguments before rendering ordinary call syntax."""
    if not isinstance(arguments, list) or len(arguments) > 64:
        raise ValueError("A visual call accepts at most 64 arguments.")
    budget = [64] if budget is None else budget
    keywords = set()
    rendered = []
    for argument in arguments:
        if not isinstance(argument, dict) or not {"value"} <= set(argument) or set(argument) - {"value", "name"}:
            raise ValueError("The function argument fields are invalid.")
        expression = _value_source(argument["value"], budget, depth)
        if "name" in argument:
            name = _identifier(argument["name"])
            if name in keywords:
                raise ValueError("Each keyword argument needs a unique name.")
            keywords.add(name)
            expression = name + "=" + expression
        elif keywords:
            raise ValueError("Put positional arguments before keyword arguments.")
        rendered.append(expression)
    return ", ".join(rendered)


def _parameters_source(parameters):
    if not isinstance(parameters, list) or len(parameters) > 64:
        raise ValueError("A visual function accepts at most 64 parameters.")
    names = set()
    saw_default = False
    rendered = []
    budget = [64]
    for parameter in parameters:
        if not isinstance(parameter, dict) or not {"name"} <= set(parameter) or set(parameter) - {"name", "default"}:
            raise ValueError("The function parameter fields are invalid.")
        name = _identifier(parameter["name"])
        if name in names:
            raise ValueError("Each function parameter needs a unique name.")
        names.add(name)
        if "default" in parameter:
            saw_default = True
            name += "=" + _value_source(parameter["default"], budget)
        elif saw_default:
            raise ValueError("Put required parameters before parameters with defaults.")
        rendered.append(name)
    return ", ".join(rendered)


def _value_source(value, budget=None, depth=1):
    """Typed insert-time input, rendered as one ordinary, non-evaluated expression."""
    budget = [64] if budget is None else budget
    budget[0] -= 1
    if depth > 8 or budget[0] < 0:
        raise ValueError("The visual value is too deeply nested or large.")
    if not isinstance(value, dict):
        raise ValueError("Choose a supported visual value.")
    kind = value.get("kind")
    keys = {
        "none": set(), "bool": {"value"}, "int": {"value"}, "decimal": {"value"}, "text": {"value"},
        "reference": {"name"}, "setting": {"key"}, "image_check": {"target_id"},
        "image_wait": {"target_id", "timeout_seconds"}, "images_check": {"condition"},
        "color_check": {"target_id"}, "color_wait": {"target_id", "timeout_seconds"},
        "text_check": {"target_id"}, "text_wait": {"target_id", "timeout_seconds"},
        "number_check": {"target_id"}, "number_wait": {"target_id", "timeout_seconds"},
        "images_wait": {"condition", "timeout_seconds"},
        "function_call": {"name"},
        "method_call": {"receiver", "method"},
        "binary": {"left", "operator", "right"}, "unary": {"operator", "operand"},
        "list": {"items"}, "tuple": {"items"}, "dictionary": {"entries"},
        "item_access": {"collection", "key"},
        "entry_result": {"binding"}, "wait_value": {"detection", "timeout"},
        "helper_wait": {"name", "timeout"},
    }.get(kind)
    optional = {"threshold", "region"} if kind in ("image_check", "image_wait", "color_check", "color_wait") else \
        {"min_similarity", "region"} if kind in ("text_check", "text_wait") else \
        {"arguments"} if kind in ("function_call", "method_call") else set()
    if keys is None or not {"kind", *keys} <= set(value) or set(value) - {"kind", *keys, *optional}:
        raise ValueError("The visual value fields are invalid.")
    if kind == "none":
        return "None"
    if kind == "entry_result":
        return _identifier(value["binding"]) + ".entry_result"
    if kind == "wait_value":
        detection = value["detection"]
        if not isinstance(detection, dict) or detection.get("kind") not in _WAIT_PREDICATE_KINDS:
            raise ValueError("A wait needs a supported detection check or helper call.")
        rendered = _value_source(detection, budget, depth + 1)
        timeout = _value_source(value["timeout"], budget, depth + 1)
        # The timeout is an argument, evaluated once by Python before polling.
        return "macro.wait_for(lambda: " + rendered + ", timeout=" + timeout + ")"
    if kind == "helper_wait":
        name = _identifier(value["name"])
        timeout = _value_source(value["timeout"], budget, depth + 1)
        return "macro.wait_for(" + name + ", timeout=" + timeout + ")"
    if kind in ("list", "tuple"):
        items = value["items"]
        if not isinstance(items, list):
            raise ValueError("Enter ordered collection items.")
        contents = ", ".join(_value_source(item, budget, depth + 1) for item in items)
        if kind == "list":
            return "[" + contents + "]"
        return "(" + contents + ("," if len(items) == 1 else "") + ")"
    if kind == "dictionary":
        entries = value["entries"]
        if not isinstance(entries, list):
            raise ValueError("Enter ordered dictionary entries.")
        rendered = []
        for entry in entries:
            if not isinstance(entry, dict) or set(entry) != {"key", "value"}:
                raise ValueError("Each dictionary entry needs a key and value.")
            rendered.append(_value_source(entry["key"], budget, depth + 1) + ": " +
                            _value_source(entry["value"], budget, depth + 1))
        return "{" + ", ".join(rendered) + "}"
    if kind == "item_access":
        return "(" + _value_source(value["collection"], budget, depth + 1) + ")[" + \
            _value_source(value["key"], budget, depth + 1) + "]"
    if kind == "binary":
        operator = value["operator"]
        if not isinstance(operator, str) or operator not in _BINARY_OPERATOR_NAMES:
            raise ValueError("Choose a supported Python binary operator.")
        left = _value_source(value["left"], budget, depth + 1)
        right = _value_source(value["right"], budget, depth + 1)
        # Operand parentheses also protect negative literals on the left of **.
        # Ordinary and/or syntax retains Python short-circuiting and operand values.
        return "((" + left + ") " + operator + " (" + right + "))"
    if kind == "unary":
        operator = value["operator"]
        if not isinstance(operator, str) or operator not in _UNARY_OPERATORS.values():
            raise ValueError("Choose a supported Python unary operator.")
        return "(" + operator + " (" + _value_source(value["operand"], budget, depth + 1) + "))"
    if kind == "function_call":
        return _identifier(value["name"]) + "(" + _arguments_source(value.get("arguments", []), budget, depth + 1) + ")"
    if kind == "method_call":
        # Native Python resolves this bound member before evaluating arguments;
        # parenthesizing also protects literals, arithmetic and chained calls.
        receiver = _value_source(value["receiver"], budget, depth + 1)
        method = _method_identifier(value["method"])
        return "(" + receiver + ")." + method + "(" + \
            _arguments_source(value.get("arguments", []), budget, depth + 1) + ")"
    if kind in ("bool", "int", "decimal", "text"):
        literal = value["value"]
        if kind == "bool" and type(literal) is not bool or \
                kind == "int" and type(literal) is not int or \
                kind == "text" and not isinstance(literal, str):
            raise ValueError("The visual literal has an invalid type.")
        if kind == "decimal":
            # JSONObject may serialize an integral Double as a JSON integer.
            # The explicit kind preserves decimal intent without accepting bool.
            # Its negative zero is the one exact string spelling allowed here;
            # JSONObject would otherwise serialize -0.0 as integer -0.
            if literal == "-0.0":
                literal = -0.0
            if type(literal) not in (int, float):
                raise ValueError("Enter a finite decimal value.")
            try:
                literal = float(literal)
            except (ValueError, OverflowError):
                raise ValueError("Enter a finite decimal value.")
            if not math.isfinite(literal):
                raise ValueError("Enter a finite decimal value.")
        return repr(literal)
    if kind == "reference":
        return _identifier(value["name"])
    if kind in ("images_check", "images_wait"):
        detection = _screen_source(value["condition"])
    else:
        key = "key" if kind == "setting" else "target_id"
        text = value[key]
        if not isinstance(text, str) or not text:
            raise ValueError("Enter text for " + key + ".")
        if kind == "setting":
            return "macro.setting(" + repr(text) + ")"
        is_text = kind in ("text_check", "text_wait")
        method = "detect_number" if kind in ("number_check", "number_wait") else "detect_text" if is_text else "detect_color" if kind in ("color_check", "color_wait") else "detect_image"
        detection = "macro." + method + "(" + repr(text) + _detection_keywords(value, is_text) + ")"
    if kind in ("image_check", "color_check", "text_check", "number_check", "images_check"):
        return detection
    timeout = value["timeout_seconds"]
    if timeout == "-0.0":
        timeout = -0.0
    if type(timeout) not in (int, float) or \
            (type(timeout) is float and not math.isfinite(timeout)) or timeout < 0:
        raise ValueError("Enter a finite nonnegative detection timeout.")
    return "macro.wait_for(lambda: " + detection + ", timeout=" + repr(timeout) + ")"


def _template_source(template, tree, block):
    """Only trusted templates produce code. Strings are always Python literals."""
    _validate_entry_results(template, block["entry_results"])
    if not isinstance(template, dict):
        raise ValueError("Select a supported visual step.")

    def require_keys(keys, optional=()):
        if not {"kind", *keys} <= set(template) or set(template) - {"kind", *keys, *optional}:
            raise ValueError("The visual step fields are invalid.")

    def text(key, nonempty=False):
        value = template.get(key)
        if not isinstance(value, str) or (nonempty and not value):
            raise ValueError("Enter text for " + key + ".")
        return value

    def number(key):
        value = template.get(key)
        if key == "timeout_seconds" and value == "-0.0":
            value = -0.0
        if type(value) not in (int, float) or (type(value) is float and not math.isfinite(value)) or value < 0:
            raise ValueError("Enter a finite nonnegative number for " + key + ".")
        return repr(value)

    def identifier(key="name"):
        return _identifier(text(key, nonempty=True))

    def duration_keyword(budget=None):
        # Values remain ordinary Python expressions; the runtime validates the
        # actual gesture duration after evaluating them in the worker.
        return ", duration=" + _value_source(template["duration"], budget) if "duration" in template else ""

    kind = template.get("kind")
    if kind == "device_action":
        require_keys({"method", "arguments"})
        if template["method"] not in {"write_text", "system_action", "external_action", "notify", "play_sound",
                                      "capture_screenshot", "send_intent"}:
            raise ValueError("Choose a supported Android action")
        # This trusted action uses the runtime directly. It must not pass macro
        # through the user-variable validator, which correctly reserves its name.
        return "macro." + template["method"] + "(" + _arguments_source(template["arguments"]) + ")"
    if kind == "report":
        require_keys({"text"})
        return "macro.report(" + repr(text("text")) + ")"
    if kind == "report_value":
        require_keys({"value"})
        return "macro.report(" + _value_source(template["value"]) + ")"
    if kind == "assign":
        require_keys({"name", "value"})
        return identifier() + " = " + _value_source(template["value"])
    if kind == "set_item":
        require_keys({"collection", "key", "value"})
        budget = [64]
        collection = _value_source(template["collection"], budget)
        key = _value_source(template["key"], budget)
        value = _value_source(template["value"], budget)
        return "(" + collection + ")[" + key + "] = " + value
    if kind == "update":
        require_keys({"target", "operator", "value"})
        target = template["target"]
        if not isinstance(target, dict) or target.get("kind") not in ("reference", "item_access"):
            raise ValueError("An update needs a variable or item target.")
        operator = template["operator"]
        if not isinstance(operator, str) or operator not in _BINARY_OPERATORS.values():
            raise ValueError("Choose a supported Python arithmetic update.")
        budget = [64]
        rendered_target = _value_source(target, budget)
        value = _value_source(template["value"], budget)
        # Preserve Python's in-place operation and once-only item target lookup.
        return rendered_target + " " + operator + "= " + value
    if kind == "value_if":
        require_keys({"value", "include_else"})
        if type(template["include_else"]) is not bool:
            raise ValueError("Choose whether this condition has an Else branch.")
        return "if " + _value_source(template["value"]) + ":\n    pass" + \
            ("\nelse:\n    pass" if template["include_else"] else "")
    if kind == "gesture_resource":
        require_keys({"id"})
        resource_id = text("id")
        if not 1 <= len(resource_id) <= 64 or any(not c.isascii() or not (c.isalnum() or c in "_-") for c in resource_id):
            raise ValueError("Invalid gesture resource key")
        return "macro.gesture(" + repr(resource_id) + ")"
    if kind == "gesture":
        require_keys({"strokes"})
        strokes = validate_recorded_strokes(json.loads(text("strokes")))
        if not isinstance(strokes, list) or not 1 <= len(strokes) <= 10 or len(repr(strokes)) > 128000:
            raise ValueError("A recorded gesture needs one to ten bounded strokes")
        return "macro.gesture(" + repr(strokes) + ")"
    if kind in ("tap", "swipe"):
        coordinates = ("x", "y") if kind == "tap" else ("start_x", "start_y", "end_x", "end_y")
        require_keys(set(coordinates), {"duration"})
        budget = [64]
        arguments = ", ".join(_value_source(template[key], budget) for key in coordinates)
        return "macro." + kind + "(" + arguments + duration_keyword(budget) + ")"
    if kind == "tap_observed_result":
        require_keys({"name"}, {"duration"})
        name = identifier()
        return "macro.tap(" + name + "['x'], " + name + "['y']" + duration_keyword() + ")"
    if kind == "delay":
        require_keys({"seconds"})
        return "macro.sleep(" + number("seconds") + ")"
    if kind == "delay_value":
        require_keys({"value"})
        return "macro.sleep(" + _value_source(template["value"]) + ")"
    if kind == "wait_for_value":
        require_keys({"detection", "timeout"})
        return _value_source({"kind": "wait_value", "detection": template["detection"], "timeout": template["timeout"]})
    if kind == "helper_wait":
        require_keys({"name", "timeout"})
        return _value_source(template)
    if kind == "helper_execution_group":
        require_keys({"label", "policy", "name"})
        policy = text("policy")
        if policy not in ("wait", "cancel", "concurrent"):
            raise ValueError("Choose Wait, Cancel, or Concurrent execution.")
        binding = _unique_name("_macrion_group_", tree)
        return ("with macro.execution_group(" + repr(text("label", nonempty=True)) + ", policy=" + repr(policy) +
                ", entry_check=" + identifier() + ") as " + binding + ":\n    if " + binding +
                ".allowed:\n        pass\n    else:\n        pass")
    if kind == "value_execution_group":
        require_keys({"label", "policy", "condition"})
        label = text("label", nonempty=True)
        if not label.strip():
            raise ValueError("Enter a group name.")
        policy = text("policy")
        if policy not in ("wait", "cancel", "concurrent"):
            raise ValueError("Choose Wait, Cancel, or Concurrent execution.")
        binding = _unique_name("_macrion_group_", tree)
        group = "with macro.execution_group(" + repr(label) + ", policy=" + repr(policy)
        condition = template["condition"]
        if condition is None or condition == {"kind": "none"}:
            return group + ") as " + binding + ":\n    pass"
        if not isinstance(condition, dict) or condition.get("kind") not in _WAIT_PREDICATE_KINDS:
            raise ValueError("Choose an immediate detection or condition helper call.")
        predicate = _value_source(condition)
        return (group + ", entry_check=lambda: " + predicate + ") as " + binding +
                ":\n    if " + binding + ".allowed:\n        pass")
    if kind in ("execution_group", "image_execution_group", "color_execution_group", "text_execution_group", "images_execution_group"):
        single = kind in ("image_execution_group", "color_execution_group", "text_execution_group")
        is_text = kind == "text_execution_group"
        require_keys({"label", "policy", "target_id"} if single else
                     {"label", "policy", "condition"} if kind == "images_execution_group" else {"label", "policy"},
                     {"min_similarity" if is_text else "threshold", "region"} if single else ())
        policy = text("policy")
        if policy not in ("wait", "cancel", "concurrent"):
            raise ValueError("Choose Wait, Cancel, or Concurrent execution.")
        binding = _unique_name("_macrion_group_", tree)
        group = "with macro.execution_group(" + repr(text("label", nonempty=True)) + ", policy=" + repr(policy)
        if kind == "execution_group":
            return group + ") as " + binding + ":\n    pass"
        method = "detect_text" if is_text else "detect_color" if kind == "color_execution_group" else "detect_image"
        detection = (_screen_source(template["condition"]) if kind == "images_execution_group" else
                     "macro." + method + "(" + repr(text("target_id", nonempty=True)) + _detection_keywords(template, is_text) + ")")
        return (group + ", entry_check=lambda: " + detection + ") as " +
                binding + ":\n    if " + binding + ".allowed:\n        pass")
    if kind == "cancellation_handler":
        require_keys(set())
        return "try:\n    pass\nexcept macro.GroupCancelled:\n    pass"
    if kind == "stop_macro":
        require_keys(set())
        return "macro.stop_macro()"
    if kind == "tap_group_result":
        require_keys({"binding"}, {"alias", "duration"})
        binding = identifier("binding")
        alias = text("alias", nonempty=True) if "alias" in template else None
        if not any(result["binding"] == binding and result.get("alias") == alias for result in block["image_results"]):
            raise ValueError("This fresh group result is not available in the selected source block.")
        result = binding + ".entry_result" + ("[" + repr(alias) + "]" if alias is not None else "")
        return "macro.tap(" + result + "['x'], " + result + "['y']" + duration_keyword() + ")"
    if kind in ("if", "image_if", "color_if", "text_if", "images_if"):
        if kind == "if":
            require_keys({"condition", "include_else"})
            condition = template.get("condition")
            if not isinstance(condition, dict) or set(condition) != {"kind", "value"} or \
                    condition.get("kind") != "boolean" or type(condition.get("value")) is not bool:
                raise ValueError("Choose a boolean condition for this visual step.")
            expression = repr(condition["value"])
        elif kind in ("image_if", "color_if", "text_if"):
            is_text = kind == "text_if"
            require_keys({"target_id", "timeout_seconds", "include_else"}, {"min_similarity" if is_text else "threshold", "region"})
            method = "detect_text" if is_text else "detect_color" if kind == "color_if" else "detect_image"
            expression = ("macro.wait_for(lambda: macro." + method + "(" + repr(text("target_id", nonempty=True)) +
                          _detection_keywords(template, is_text) + "), timeout=" + number("timeout_seconds") + ")")
        else:
            require_keys({"condition", "timeout_seconds", "include_else"})
            expression = "macro.wait_for(lambda: " + _screen_source(template["condition"]) + ", timeout=" + number("timeout_seconds") + ")"
        if type(template.get("include_else")) is not bool:
            raise ValueError("Choose whether this condition has an Else branch.")
        return "if " + expression + ":\n    pass" + ("\nelse:\n    pass" if template["include_else"] else "")
    if kind == "repeat":
        require_keys({"count"})
        count = template.get("count")
        if type(count) is not int or count < 0:
            raise ValueError("Enter a nonnegative whole repeat count.")
        return "for " + _unique_name("_macrion_repeat_", tree) + " in range(" + str(count) + "):\n    pass"
    if kind == "repeat_value":
        require_keys({"count"})
        return "for " + _unique_name("_macrion_repeat_", tree) + " in range(" + _value_source(template["count"]) + "):\n    pass"
    if kind == "for_each":
        require_keys({"name", "iterable"})
        return "for " + identifier() + " in " + _value_source(template["iterable"]) + ":\n    pass"
    if kind == "while":
        require_keys({"value"})
        return "while " + _value_source(template["value"]) + ":\n    pass"
    if kind in ("break", "continue"):
        require_keys(set())
        if not block["can_" + kind]:
            raise ValueError(kind.capitalize() + " is available inside an enclosing loop body.")
        return kind
    if kind == "function":
        require_keys({"name"}, {"parameters"})
        name = identifier()
        if name in _authored_names(tree):
            raise ValueError("That function name is already used in this program; choose a new name.")
        return "def " + name + "(" + _parameters_source(template.get("parameters", [])) + "):\n    pass"
    if kind == "call":
        require_keys({"name"}, {"arguments"})
        return _value_source({**template, "kind": "function_call"})
    if kind == "method_call":
        require_keys({"receiver", "method"}, {"arguments"})
        return _value_source(template)
    if kind == "return":
        require_keys(set(), {"value"})
        if not block["can_return"]:
            raise ValueError("Return is available inside an ordinary Python function.")
        return "return" + (" " + _value_source(template["value"]) if "value" in template else "")
    if kind in ("start_routine", "parallel"):
        require_keys({"name", "label"}, {"arguments"})
        arguments = _arguments_source(template.get("arguments", []))
        return "macro." + kind + "(" + repr(text("label", nonempty=True)) + ", " + identifier() + \
            (", " + arguments if arguments else "") + ")"
    raise ValueError("This visual step is not supported by this proof.")


def _newline(source):
    match = re.search(r"\r\n|\r|\n", source)
    return match.group() if match else "\n"


def _indent_unit(structure):
    # Existing tabs remain tabs. Newly added suite levels do not reindent source.
    return "\t" if any("\t" in block["indent"] for block in structure.values()) else "    "


def _adjacent_standalone_comment(positions, tokens, line, direction):
    """Nearby comment-only lines cannot safely acquire a different step owner."""
    while 1 <= line <= len(positions.line_starts):
        start, content_end, _ = _line_parts(positions, line)
        if not positions.source[start:content_end].strip(" \t\f"):
            line += direction
            continue
        return any(kind == tokenize.COMMENT and positions.utf16[start] <= token_start < positions.utf16[content_end]
                   and not positions.source[start:positions.python_index(token_start)].strip(" \t\f")
                   for kind, token_start, _ in tokens)
    return False


def apply_structure(source, request_json):
    """Apply one parser-owned structural edit without executing authored code."""
    original = _analyze(source)

    def reject(message):
        return _json({"applied": False, "analysis": original, "rejection": message, "source_patch": None})

    if not original["valid"]:
        return reject("Fix the Python draft before changing its visual structure.")
    try:
        request = json.loads(request_json)
    except (ValueError, TypeError):
        return reject("The structural edit request is invalid.")
    if not isinstance(request, dict):
        return reject("The structural edit request is invalid.")
    if request.get("revision") != original["revision"]:
        return reject("The Python source changed; analyze the current draft before editing.")

    try:
        positions = _Positions(source)
        tree = ast.parse(source, filename=_FILENAME, mode="exec")
        tokens = _tokens(source, positions)
        structure = _structure(tree, positions)
        expected = copy.deepcopy(tree)
        expected_structure = _structure(expected, positions)
        operation = request.get("operation")
        method_expression_owner = None
        wait_expression_owner = None
        entry_expression_owner = None
        if operation == "rename":
            identity, name = request.get("statement_id"), request.get("name")
            if not isinstance(name, str) or len(name) > 160 or "\n" in name or "\r" in name:
                return reject("Choose a single-line name up to 160 characters.")
            matches = [node for block_id, block in structure.items() for index, node in enumerate(block["nodes"])
                       if identity == block_id + "/" + str(index)]
            if len(matches) != 1:
                return reject("The selected step no longer exists.")
            header = _step_name_header(matches[0], positions, tokens)
            if header is None:
                return reject("This header needs the Python editor to rename it safely.")
            start, end, old_name, owns_comment = header
            name = name.strip()
            replacement = ("# macrion-name: " + json.dumps(name, ensure_ascii=True)) if name else ""
            if old_name is None and name:
                replacement = "  " + replacement
            elif old_name is not None and not owns_comment and name:
                replacement = "  " + replacement
            if not name and old_name is None:
                replacement = ""
        elif operation == "insert":
            block_id = request.get("block_id")
            if not isinstance(block_id, str) or block_id not in structure:
                return reject("The selected source block no longer exists.")
            block = structure[block_id]
            scope_owner = block_id
            scope_value = request.get("template")
            if block["insert_rejection"]:
                return reject(block["insert_rejection"])
            before = request.get("before_statement_id")
            nodes = block["nodes"]
            if before is None:
                insertion_index = len(nodes)
                start = len(source) if block["module"] else _line_parts(positions, nodes[-1].end_lineno)[2]
            else:
                matches = [index for index in range(len(nodes)) if before == block_id + "/" + str(index)]
                if len(matches) != 1:
                    return reject("The insertion anchor does not belong to this source block.")
                insertion_index = matches[0]
                start, reason = _before_location(nodes[insertion_index], positions)
                if reason:
                    return reject(reason)
            code = _template_source(request.get("template"), tree, block)
            generated = ast.parse(code, filename=_FILENAME, mode="exec").body
            if len(generated) != 1:
                return reject("The visual step did not generate exactly one statement.")
            expected_structure[block_id]["nodes"].insert(insertion_index, generated[0])
            newline = _newline(source)
            indent = block["indent"]
            unit = _indent_unit(structure)
            lines = []
            for line in code.split("\n"):
                levels = (len(line) - len(line.lstrip(" "))) // 4
                lines.append(indent + unit * levels + line.lstrip(" "))
            replacement = newline.join(lines) + newline
            if start > 0 and source[start - 1] not in "\r\n":
                replacement = newline + replacement
            end = start
        elif operation == "replace_expression":
            field = next((field for field in _expressions(original) if field["id"] == request.get("field_id")), None)
            if field is None:
                return reject("The selected supported expression no longer exists.")
            owner = field["id"].split("/expression/", 1)[0].rsplit("/", 1)[0]
            _validate_entry_results(request.get("value"), structure[owner]["entry_results"])
            scope_owner = owner
            scope_value = request.get("value")
            statement_identity, field_path = field["id"].split("/expression/", 1)
            statement_block, statement_index = statement_identity.rsplit("/", 1)
            statement_index = int(statement_index)
            statement = structure[statement_block]["nodes"][statement_index]
            if isinstance(statement, ast.With) and field_path in ("keyword/entry_check", "entry_predicate"):
                if field_path == "keyword/entry_check" and (
                        not isinstance(scope_value, dict) or scope_value.get("kind") != "reference"):
                    return reject("Choose a named condition helper for this captured group callback.")
                if field_path == "entry_predicate" and (
                        not isinstance(scope_value, dict) or scope_value.get("kind") not in _WAIT_PREDICATE_KINDS):
                    return reject("Choose a supported detection or condition helper call.")
                entry_expression_owner = (statement_block, statement_index, _execution_group_entry(statement))
            if isinstance(statement, ast.Expr) and _macro_call(statement.value, "wait_for"):
                if field_path == "callback" and (
                        not isinstance(scope_value, dict) or scope_value.get("kind") != "reference"):
                    return reject("Choose a named condition helper for this captured wait callback.")
                if field_path == "predicate" and (
                        not isinstance(scope_value, dict) or scope_value.get("kind") not in _WAIT_PREDICATE_KINDS):
                    return reject("Choose a supported detection or condition helper call.")
                wait_expression_owner = (statement_block, statement_index)
            replacement = _value_source(request.get("value"))
            replacement_node = ast.parse(replacement, filename=_FILENAME, mode="eval").body
            start = positions.python_index(field["span"]["start"])
            end = positions.python_index(field["span"]["end"])
            projected_replacement = _project_value(replacement_node)
            if _same_expression_value(field["value"], projected_replacement):
                # An unchanged value leaves every original parenthesis and space
                # intact, including n-ary Boolean syntax and call keyword order.
                replacement = source[start:end]
                replacement_node = ast.parse(replacement.strip(), filename=_FILENAME, mode="eval").body
            expected = _replace_expression_tree(expected, positions, field["span"], replacement_node)
            # A method's exact receiver/argument fields belong to one recognized
            # bounded call. Editing one child must not silently grow its total
            # receiver-plus-arguments budget beyond the visual contract.
            statement_identity = field["id"].split("/expression/", 1)[0]
            method_block, method_index = statement_identity.rsplit("/", 1)
            method_statement = structure[method_block]["nodes"][int(method_index)]
            if isinstance(method_statement, ast.Expr) and isinstance(method_statement.value, ast.Call):
                try:
                    if _project_value(method_statement.value)["kind"] == "method_call":
                        method_expression_owner = (method_block, int(method_index))
                except (ValueError, TypeError, OverflowError, RecursionError):
                    pass
        elif operation == "replace_parameters":
            field = next((field for field in _parameter_fields(original) if field["id"] == request.get("field_id")), None)
            if field is None:
                return reject("The selected supported function parameters no longer exist.")
            identity = field["id"].removesuffix("/parameters")
            owner, index = identity.rsplit("/", 1)
            scope_owner = owner
            scope_value = request.get("parameters")
            _validate_entry_results(scope_value, structure[owner]["entry_results"])
            replacement = _parameters_source(scope_value)
            rendered_source = "def _edited(" + replacement + "):\n    pass"
            replacement_node = ast.parse(rendered_source, filename=_FILENAME, mode="exec").body[0]
            # Project the rendered arguments before comparing, so decimal signed
            # zero and folded waits survive ordinary JSON transport unchanged.
            rendered_positions = _Positions(rendered_source)
            rendered_field = _function_parameters(replacement_node, "edited", rendered_positions,
                                                 _tokens(rendered_source, rendered_positions),
                                                 structure[owner]["entry_results"])
            if rendered_field is None:
                return reject("The requested function parameters need the Python editor.")
            start = positions.python_index(field["span"]["start"])
            end = positions.python_index(field["span"]["end"])
            if _same_expression_value(field["parameters"], rendered_field["parameters"]):
                replacement = source[start:end]
                replacement_node.args = copy.deepcopy(structure[owner]["nodes"][int(index)].args)
            expected_structure[owner]["nodes"][int(index)].args = replacement_node.args
        elif operation == "replace_execution_group_options":
            identity = request.get("statement_id")
            matches = [(block_id, index, node) for block_id, block in structure.items()
                       for index, node in enumerate(block["nodes"])
                       if identity == block_id + "/" + str(index)]
            if len(matches) != 1:
                return reject("The selected execution group no longer exists.")
            owner, index, node = matches[0]
            admitted = _execution_group_option_nodes(node, positions, tokens)
            if admitted is None:
                return reject("These execution-group options need the Python editor.")
            name, policy = request.get("name"), request.get("policy")
            if type(name) is not str or not name.strip() or \
                    type(policy) is not str or policy not in ("wait", "cancel", "concurrent"):
                return reject("Enter a group name and choose Wait, Cancel, or Concurrent.")
            call, name_node, policy_node = admitted
            call_span = positions.span(call)
            start, end = positions.python_index(call_span["start"]), positions.python_index(call_span["end"])
            replacement = source[start:end]
            edits = []
            expected_call = expected_structure[owner]["nodes"][index].items[0].context_expr
            if name != name_node.value:
                name_span = positions.span(name_node)
                edits.append((positions.python_index(name_span["start"]) - start,
                              positions.python_index(name_span["end"]) - start, repr(name)))
                if expected_call.args:
                    expected_call.args[0] = ast.Constant(name)
                else:
                    next(option for option in expected_call.keywords if option.arg == "name").value = ast.Constant(name)
            if policy_node is not None and policy != policy_node.value:
                policy_span = positions.span(policy_node)
                edits.append((positions.python_index(policy_span["start"]) - start,
                              positions.python_index(policy_span["end"]) - start, repr(policy)))
                next(option for option in expected_call.keywords if option.arg == "policy").value = ast.Constant(policy)
            elif policy_node is None and policy != "wait":
                # The AST literal span excludes parentheses around its value.
                # Append at the call's own closing delimiter instead, retaining
                # those parentheses, trailing commas and all interior comments.
                significant = [(kind, token_start, token_end) for kind, token_start, token_end in tokens
                               if token_start >= call_span["start"] and token_end <= call_span["end"] and
                               kind not in (tokenize.COMMENT, tokenize.NL, tokenize.NEWLINE,
                                            tokenize.INDENT, tokenize.DEDENT)]
                trailing_comma = len(significant) >= 2 and positions.text(
                    {"start": significant[-2][1], "end": significant[-2][2]}) == ","
                insertion = end - start - 1
                edits.append((insertion, insertion, ("" if trailing_comma else ", ") + "policy=" + repr(policy)))
                expected_call.keywords.append(ast.keyword(arg="policy", value=ast.Constant(policy)))
            for edit_start, edit_end, text in sorted(edits, reverse=True):
                replacement = replacement[:edit_start] + text + replacement[edit_end:]
            scope_owner, scope_value = owner, None
        elif operation == "replace_tap_group_result":
            identity = request.get("statement_id")
            matches = [(block_id, index, node) for block_id, block in structure.items()
                       for index, node in enumerate(block["nodes"])
                       if identity == block_id + "/" + str(index)]
            if len(matches) != 1:
                return reject("The selected matched tap no longer exists.")
            owner, index, node = matches[0]
            results = structure[owner]["image_results"]
            admitted = _matched_tap_nodes(node, positions, tokens, results)
            if admitted is None:
                return reject("This tap does not use one guaranteed fresh group result.")
            binding, alias = _identifier(request.get("binding")), request.get("alias")
            if alias is not None and (type(alias) is not str or not alias):
                return reject("Choose a named fresh match or the whole single-target match.")
            if not any(result["binding"] == binding and result.get("alias") == alias for result in results):
                return reject("This fresh group result is not available in the selected source block.")
            call, match = admitted
            call_span = positions.span(call)
            start, end = positions.python_index(call_span["start"]), positions.python_index(call_span["end"])
            replacement = source[start:end]
            if (binding, alias) != match:
                result = binding + ".entry_result" + ("[" + repr(alias) + "]" if alias is not None else "")
                edits = []
                expected_call = expected_structure[owner]["nodes"][index].value
                for coordinate_index, axis in enumerate(("x", "y")):
                    coordinate = call.args[coordinate_index]
                    span = positions.span(coordinate)
                    rendered = result + "[" + repr(axis) + "]"
                    edits.append((positions.python_index(span["start"]) - start,
                                  positions.python_index(span["end"]) - start, rendered))
                    expected_call.args[coordinate_index] = ast.parse(rendered, filename=_FILENAME, mode="eval").body
                for edit_start, edit_end, text in sorted(edits, reverse=True):
                    replacement = replacement[:edit_start] + text + replacement[edit_end:]
            scope_owner, scope_value = owner, None
        elif operation == "move":
            identity = request.get("statement_id")
            direction = request.get("direction")
            if not isinstance(identity, str):
                return reject("The selected step no longer exists.")
            if type(direction) is not int or direction not in (-1, 1):
                return reject("Choose the previous or next sibling.")
            matches = [(block_id, block, index) for block_id, block in structure.items()
                       for index in range(len(block["nodes"])) if identity == block_id + "/" + str(index)]
            if len(matches) != 1:
                return reject("The selected step no longer exists.")
            block_id, block, index = matches[0]
            if block["insert_rejection"]:
                return reject(block["insert_rejection"])
            neighbor = index + direction
            if not 0 <= neighbor < len(block["nodes"]):
                return reject("There is no sibling in that direction.")
            left_index, right_index = sorted((index, neighbor))
            left, right = block["nodes"][left_index], block["nodes"][right_index]
            for node in (left, right):
                if getattr(node, "decorator_list", ()):
                    return reject("Moving a decorated definition needs the Python editor.")
            start, reason = _before_location(left, positions)
            if reason:
                return reject(reason)
            right_start, reason = _before_location(right, positions)
            if reason:
                return reject(reason)
            _, left_end, _ = _line_parts(positions, left.end_lineno)
            _, end, _ = _line_parts(positions, right.end_lineno)
            separator = source[left_end:right_start]
            if start >= right_start or left_end > right_start or not separator or separator.strip(" \t\f\r\n"):
                return reject("Comments between steps need the Python editor when moving them.")
            if _adjacent_standalone_comment(positions, tokens, left.lineno - 1, -1) or \
                    _adjacent_standalone_comment(positions, tokens, right.end_lineno + 1, 1):
                return reject("Nearby standalone comments need the Python editor when moving these steps.")
            # Own both complete physical statements, including inline/internal
            # comments. Leave the final newline outside this one atomic patch.
            replacement = source[right_start:end] + separator + source[start:left_end]
            expected_nodes = expected_structure[block_id]["nodes"]
            expected_nodes[left_index], expected_nodes[right_index] = \
                expected_nodes[right_index], expected_nodes[left_index]
        elif operation == "delete":
            identity = request.get("statement_id")
            if not isinstance(identity, str):
                return reject("The selected step no longer exists.")
            matches = [(block_id, block, index, node) for block_id, block in structure.items()
                       for index, node in enumerate(block["nodes"]) if identity == block_id + "/" + str(index)]
            if len(matches) != 1:
                return reject("The selected step no longer exists.")
            block_id, block, index, node = matches[0]
            reason = _delete_rejection(node, positions, tokens)
            if reason:
                return reject(reason)
            span = positions.span(node)
            start = positions.python_index(span["start"])
            end = positions.python_index(span["end"])
            _, line_end, _ = _line_parts(positions, node.end_lineno)
            if _owned_name_comment(source[end:line_end].lstrip(" \t\f")):
                end = line_end  # Includes the final child's label when deleting a compound step.
            replacement = "pass" if not block["module"] and len(block["nodes"]) == 1 else ""
            expected_nodes = expected_structure[block_id]["nodes"]
            if replacement:
                expected_nodes[index] = ast.Pass()
            else:
                del expected_nodes[index]
        else:
            return reject("Choose an insert, move, delete, supported expression, function parameter, execution-group, or matched-tap edit.")

        changed = source[:start] + replacement + source[end:]
        candidate = _analyze(changed)
        if not candidate["valid"]:
            return reject("The edit would make the Python program invalid: " + candidate["diagnostics"][0]["message"])
        actual = ast.parse(changed, filename=_FILENAME, mode="exec")
        if ast.dump(expected, include_attributes=False) != ast.dump(actual, include_attributes=False):
            return reject("The edit would also change surrounding Python code; use the Python editor for this layout.")
        if operation not in ("delete", "move", "rename"):
            # A new assignment/function/loop binding may shadow its group's name.
            # The requested fresh references must remain authorized after the edit.
            candidate_structure = _structure(actual, _Positions(changed))
            _validate_entry_results(scope_value, candidate_structure[scope_owner]["entry_results"])
            if method_expression_owner is not None:
                method_block, method_index = method_expression_owner
                method_statement = candidate_structure[method_block]["nodes"][method_index]
                method_value = _project_value(method_statement.value)
                _value_source(method_value)
                _validate_entry_results(method_value, candidate_structure[method_block]["entry_results"])
            if wait_expression_owner is not None:
                wait_block, wait_index = wait_expression_owner
                wait_statement = candidate_structure[wait_block]["nodes"][wait_index]
                wait_value = _project_value(wait_statement.value)
                if wait_value["kind"] not in _WAIT_VALUE_KINDS:
                    return reject("The edited operation must remain a supported bounded wait.")
                _value_source(wait_value)
                _validate_entry_results(wait_value, candidate_structure[wait_block]["entry_results"])
            if entry_expression_owner is not None:
                entry_block, entry_index, entry_owner = entry_expression_owner
                entry_statement = candidate_structure[entry_block]["nodes"][entry_index]
                if _execution_group_entry(entry_statement) != entry_owner:
                    return reject("The edit would change this group's fresh-result ownership.")
                fields = _entry_check_field(entry_statement)
                if not fields:
                    return reject("The entry check must remain a supported condition callback.")
                entry_value = _project_value(fields[0][1])
                _value_source(entry_value)
                _validate_entry_results(entry_value, candidate_structure[entry_block]["entry_results"])
        patch = {"span": {"start": positions.utf16[start], "end": positions.utf16[end]},
                 "expected_text": source[start:end], "replacement_text": replacement}
        return _json({"applied": True, "analysis": candidate, "rejection": None, "source_patch": patch})
    except (SyntaxError, ValueError, TypeError, UnicodeError, RecursionError, tokenize.TokenError) as error:
        return reject("The structural edit could not be applied: " + (getattr(error, "msg", None) or str(error)))
