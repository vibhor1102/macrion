# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Text searches over one OCR observation, separate from image templates."""
from dataclasses import dataclass, replace
import re

from macrion_ocr import _ALPHABETS, read
from macrion_screen import Bounds, Layout, Match, _UNSET, _finite


@dataclass(frozen=True, slots=True)
class TextTemplate:
    """Reusable expected text. Its matching options take precedence over call options."""
    text: str
    similarity: float = 0.7
    segment: str = "word"
    case_sensitive: bool = False

    def __post_init__(self):
        if not isinstance(self.text, str) or not self.text.strip() or len(self.text) > 4096:
            raise ValueError("A TextTemplate needs 1–4096 characters of nonblank expected text")
        _finite(self.similarity, "Text similarity", 0, 1)
        if not isinstance(self.segment, str) or self.segment not in ("word", "line", "paragraph", "auto", "regex"):
            raise ValueError("Text segmentation must be word, line, paragraph, auto or regex")
        if type(self.case_sensitive) is not bool:
            raise ValueError("Text case_sensitive must be a boolean")

    def with_options(self, *, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET):
        return replace(self, **{name: value for name, value in (("similarity", similarity),
            ("segment", segment), ("case_sensitive", case_sensitive)) if value is not _UNSET})


@dataclass(frozen=True, slots=True)
class _Query:
    mode: str
    templates: tuple[TextTemplate, ...]
    region: Bounds | None
    alphabet: str
    layout: Layout | None
    whitelist: frozenset[str] | None
    blacklist: frozenset[str]
    scale: float
    patterns: tuple


def query(mode, values, *, similarity=_UNSET, segment=_UNSET, case_sensitive=_UNSET,
          region=None, alphabet=None, layout=None, whitelist=None, blacklist=None, scale=1):
    if mode in ("all", "any", "absent_all"):
        if not isinstance(values, (list, tuple)) or not 1 <= len(values) <= 64:
            raise ValueError("A text set needs 1–64 strings or TextTemplates")
    else:
        values = (values,)
    options = {name: value for name, value in (("similarity", similarity), ("segment", segment),
        ("case_sensitive", case_sensitive)) if value is not _UNSET}
    templates = tuple(value if isinstance(value, TextTemplate) else TextTemplate(value, **options) for value in values)
    if region is not None and not isinstance(region, Bounds):
        raise ValueError("Use Bounds for an actual-pixel text search region")
    if layout is not None and not isinstance(layout, Layout):
        raise ValueError("Use a Layout for text search coordinates")
    alphabet = "latin" if alphabet is None else alphabet
    if not isinstance(alphabet, str) or alphabet not in _ALPHABETS:
        raise ValueError("Use an installed OCR alphabet such as latin or arabic")
    if any(value is not None and not isinstance(value, str) for value in (whitelist, blacklist)):
        raise ValueError("Text character filters must be strings or None")
    scale = _finite(scale, "OCR scale", 0, float("inf"), exclusive_minimum=True)
    patterns = []
    for template in templates:
        pattern = None
        if template.segment == "regex":
            try:
                pattern = re.compile(template.text, 0 if template.case_sensitive else re.IGNORECASE)
            except (re.error, OverflowError, RecursionError):
                pass  # An invalid pattern is an unsuccessful search, as in Macrorify.
        patterns.append(pattern)
    return _Query(mode, templates, region, alphabet, layout,
                  None if whitelist is None else frozenset(whitelist), frozenset(blacklist or ""), scale, tuple(patterns))


@dataclass(frozen=True, slots=True)
class _WordSpan:
    start: int
    end: int
    bounds: Bounds


@dataclass(frozen=True, slots=True)
class _Unit:
    text: str
    bounds: Bounds
    order: int
    words: tuple[_WordSpan, ...] = ()


@dataclass(frozen=True, slots=True)
class _TextLine:
    text: str
    words: tuple[_WordSpan, ...]
    bounds: Bounds | None


def _union(units):
    return Bounds(min(u.bounds.left for u in units), min(u.bounds.top for u in units),
                  max(u.bounds.right for u in units), max(u.bounds.bottom for u in units))


def _observed_unit(block, order):
    text = block.text.strip()
    if not block.words:
        words = (_WordSpan(0, len(text), block.bounds),) if len(text.split()) == 1 else ()
        return _Unit(text, block.bounds, order, words)
    words, cursor = [], 0
    for word in block.words:
        start = text.find(word.text, cursor)
        end = start + len(word.text)
        if (start < 0 or (start > 0 and not text[start - 1].isspace()) or
                (end < len(text) and not text[end].isspace())):
            # Geometry is usable only when the word observations align with the
            # block's actual text. Do not estimate character or word positions.
            return _Unit(text, block.bounds, order)
        words.append(_WordSpan(start, end, word.bounds))
        cursor = end
    return _Unit(text, block.bounds, order, tuple(words))


def _join_units(units):
    words, offset = [], 0
    for unit in units:
        words.extend(_WordSpan(word.start + offset, word.end + offset, word.bounds) for word in unit.words)
        offset += len(unit.text) + 1
    return _Unit(" ".join(unit.text for unit in units), _union(units), min(unit.order for unit in units), tuple(words))


def _line_units(blocks, rtl, checkpoint):
    # Reuse the geometry policy of Macrion's existing phrase matcher: comparable
    # heights, substantial vertical overlap, and gaps no wider than the text height.
    units = [_observed_unit(block, index) for index, block in enumerate(blocks)]
    unique = []
    for unit in units:
        checkpoint()
        box = unit.bounds
        if any(other is not unit and other.bounds.left <= box.left and other.bounds.top <= box.top and
               other.bounds.right >= box.right and other.bounds.bottom >= box.bottom and
               (other.bounds != box or other.order < unit.order) for other in units):
            continue
        unique.append(unit)
    rows = []
    for unit in sorted(unique, key=lambda u: u.bounds.top + u.bounds.bottom):
        box = unit.bounds
        nearest, nearest_distance = None, float("inf")
        for row in rows:
            anchor = row[0].bounds
            height = min(box.height, anchor.height)
            overlap = min(box.bottom, anchor.bottom) - max(box.top, anchor.top)
            distance = abs(box.top + box.bottom - anchor.top - anchor.bottom)
            if (max(box.height, anchor.height) <= 2 * height and overlap * 5 >= height * 3 and
                    distance <= height and distance < nearest_distance):
                nearest, nearest_distance = row, distance
        if nearest is None:
            rows.append([unit])
        else:
            nearest.append(unit)
    lines = []
    for row in rows:
        run = []
        for unit in sorted(row, key=lambda u: u.bounds.left, reverse=rtl):
            checkpoint()
            if run:
                before, box = run[-1].bounds, unit.bounds
                gap = before.left - box.right if rtl else box.left - before.right
                if gap > min(before.height, box.height) or gap * 2 < -min(before.width, box.width):
                    lines.append(_join_units(run))
                    run = []
            run.append(unit)
        if run:
            lines.append(_join_units(run))
    return sorted(lines, key=lambda u: u.order)


def _paragraph_units(lines, checkpoint):
    paragraphs = []
    for line in sorted(lines, key=lambda u: (u.bounds.top, u.bounds.left)):
        checkpoint()
        nearest, nearest_gap = None, float("inf")
        for paragraph in paragraphs:
            previous = paragraph[-1].bounds
            box = line.bounds
            height = min(previous.height, box.height)
            gap = box.top - previous.bottom
            overlap = min(previous.right, box.right) - max(previous.left, box.left)
            if (0 <= gap <= height * 1.5 and max(previous.height, box.height) <= 2 * height and
                    overlap * 2 >= min(previous.width, box.width) and gap < nearest_gap):
                nearest, nearest_gap = paragraph, gap
        if nearest is None:
            paragraphs.append([line])
        else:
            nearest.append(line)
    return sorted((_Unit("\n".join(line.text for line in paragraph), _union(paragraph),
                         min(line.order for line in paragraph)) for paragraph in paragraphs), key=lambda u: u.order)


def _word_units(blocks):
    words = []
    for index, block in enumerate(blocks):
        if block.words:
            words.extend(_Unit(word.text, word.bounds, index) for word in block.words)
        elif len(block.text.split()) == 1:
            # A single-word block already has a usable word rectangle. Never
            # invent per-word positions inside an unaligned multiword block.
            words.append(_Unit(block.text.strip(), block.bounds, index))
    return words


def _similarity(actual, expected, checkpoint):
    if actual == expected:
        return 1.0
    if not actual or not expected:
        return 0.0
    denominator = max(len(actual), len(expected))
    if len(actual) < len(expected):
        actual, expected = expected, actual
    previous = list(range(len(expected) + 1))
    for row, char in enumerate(actual, 1):
        if row % 32 == 1:
            checkpoint()
        current = [row]
        for column, other in enumerate(expected, 1):
            current.append(min(current[-1] + 1, previous[column] + 1, previous[column - 1] + (char != other)))
        previous = current
    return 1 - previous[-1] / denominator


def _filtered(text, request):
    return "".join(char for char in text if char not in request.blacklist and
                   (request.whitelist is None or char in request.whitelist))


def _text_lines(units):
    for unit in units:
        # Even a detector's multiline block must not let AUTO/REGEX cross lines.
        for part in re.finditer(r"[^\r\n]+", unit.text):
            start, end = part.span()
            words = tuple(_WordSpan(word.start - start, word.end - start, word.bounds) for word in unit.words
                          if start <= word.start < word.end <= end)
            yield _TextLine(part.group(), words, unit.bounds if start == 0 and end == len(unit.text) else None)


def _span_bounds(line, start, end):
    while start < end and line.text[start].isspace():
        start += 1
    while start < end and line.text[end - 1].isspace():
        end -= 1
    if start == end:
        return None
    words = [word for word in line.words if word.start < end and word.end > start]
    if not words:
        return line.bounds if start == 0 and end == len(line.text) else None
    if len(words) == 1 and words[0].start < start and end < words[0].end:
        return None  # A middle-only substring has no independent word geometry.
    cursor = start
    for word in words:
        if line.text[cursor:min(word.start, end)].strip():
            return None
        cursor = max(cursor, word.end)
    if line.text[cursor:end].strip():
        return None
    return _union(words)


def _literal_score(actual, template, request, checkpoint):
    actual = _filtered(actual, request)
    if not actual:
        return None
    expected = template.text
    if not template.case_sensitive:
        actual, expected = actual.casefold(), expected.casefold()
    if 1 - abs(len(actual) - len(expected)) / max(len(actual), len(expected)) < template.similarity:
        return None
    score = _similarity(actual, expected, checkpoint)
    return score if score >= template.similarity else None


def _auto_matches(template, lines, request, capabilities):
    found = []
    count = len(template.text.split())
    for line in _text_lines(lines):
        capabilities.checkpoint()
        tokens = list(re.finditer(r"\S+", line.text))
        candidates = []
        for start in range(len(tokens)):
            capabilities.checkpoint()
            end = min(start + count, len(tokens))
            bounds = _span_bounds(line, tokens[start].start(), tokens[end - 1].end())
            if bounds is None:
                continue
            score = _literal_score(" ".join(token.group() for token in tokens[start:end]), template, request,
                                   capabilities.checkpoint)
            if score is not None:
                candidates.append((score, start, end, bounds))
        used = set()
        # Match stronger phrases first within each OCR line, without reusing
        # the same observed words. Line order itself remains unchanged.
        for score, start, end, bounds in sorted(candidates, key=lambda candidate: -candidate[0]):
            capabilities.checkpoint()
            if any(index in used for index in range(start, end)):
                continue
            used.update(range(start, end))
            found.append(Match(score, bounds, capabilities.click_point))
    return found


def _filtered_line(line, request):
    if request.whitelist is None and not request.blacklist:
        return line
    text, offsets = [], [0]
    for char in line.text:
        if char not in request.blacklist and (request.whitelist is None or char in request.whitelist):
            text.append(char)
        offsets.append(len(text))
    words = tuple(_WordSpan(offsets[word.start], offsets[word.end], word.bounds) for word in line.words
                  if offsets[word.start] < offsets[word.end])
    return _TextLine("".join(text), words, line.bounds)


def _regex_matches(pattern, lines, request, capabilities):
    if pattern is None:
        return []
    found = []
    for original in _text_lines(lines):
        capabilities.checkpoint()
        line = _filtered_line(original, request)
        for occurrence in pattern.finditer(line.text):
            capabilities.checkpoint()
            bounds = _span_bounds(line, *occurrence.span())
            if bounds is not None:
                found.append(Match(1.0, bounds, capabilities.click_point))
            if request.mode != "multi":
                break  # Macrorify's single-result path considers the first occurrence per line.
    return found


def scan(capabilities, request, *, frame=None, dimensions=None):
    blocks, _, _ = read(capabilities, None, request.region, request.alphabet, None, request.layout,
                        frame=frame, dimensions=dimensions, reading_order=False, scale=request.scale)
    checkpoint = capabilities.checkpoint
    units = {}
    matches = []
    for template, pattern in zip(request.templates, request.patterns):
        checkpoint()
        segment = "word" if template.segment == "auto" and len(template.text.split()) == 1 else template.segment
        if segment not in units:
            if segment == "word":
                units["word"] = _word_units(blocks)
            else:
                if "line" not in units:
                    units["line"] = _line_units(blocks, request.alphabet == "arabic", checkpoint)
                if segment == "paragraph":
                    units["paragraph"] = _paragraph_units(units["line"], checkpoint)
        if segment in ("auto", "regex"):
            matches.append(_auto_matches(template, units["line"], request, capabilities) if segment == "auto" else
                           _regex_matches(pattern, units["line"], request, capabilities))
            continue
        found = []
        for unit in units[segment]:
            checkpoint()
            score = _literal_score(unit.text, template, request, checkpoint)
            if score is not None:
                found.append(Match(score, unit.bounds, capabilities.click_point))
        matches.append(found)
    checkpoint()
    if request.mode == "multi":
        return matches[0]
    best = [max(found, key=lambda hit: hit.score) if found else None for found in matches]
    if request.mode == "best":
        return best[0]
    if request.mode == "all":
        return best if all(hit is not None for hit in best) else None
    if request.mode == "any":
        return best if any(hit is not None for hit in best) else None
    return all(hit is None for hit in best)
