# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Raw OCR observations and explicit, conservative number interpretation."""
from dataclasses import dataclass, field, replace
import math
import re
import unicodedata

from macrion_capabilities import CapabilityError
from macrion_screen import Bounds, Layout, _finite


@dataclass(frozen=True, slots=True)
class TextMatch:
    text: str
    confidence: float
    bounds: Bounds
    _click: object = field(repr=False, compare=False)
    words: tuple["TextMatch", ...] = ()

    @property
    def center(self):
        return self.bounds.center

    def click(self, duration=None, *, repeat=1, delay_before=0, delay_after=0.1, jitter=0):
        return self._click(self.center, duration, repeat=repeat, delay_before=delay_before, delay_after=delay_after, jitter=jitter)


@dataclass(frozen=True, slots=True)
class NumberReading:
    """Parse filtered text while preserving original OCR blocks; value=None means unparseable."""
    text: str
    value: float | None
    confidence: float
    bounds: Bounds
    blocks: tuple[TextMatch, ...]

    @property
    def center(self):
        return self.bounds.center


_ALPHABETS = frozenset(("arabic", "chinese_simplified", "chinese_traditional", "cyrillic", "devanagari",
                       "japanese", "kannada", "korean", "latin", "tamil", "telugu"))
_FORMATS = frozenset(("auto", "dot_decimal", "comma_decimal"))


def _character_filters(whitelist, blacklist):
    if any(value is not None and not isinstance(value, str) for value in (whitelist, blacklist)):
        raise ValueError("Text character filters must be strings or None")
    return None if whitelist is None else frozenset(whitelist), frozenset(blacklist or "")


def _filter_characters(text, whitelist, blacklist):
    if whitelist is None and not blacklist:
        return text
    return "".join(char for char in text if char not in blacklist and (whitelist is None or char in whitelist))


def _filtered_blocks(blocks, whitelist, blacklist, checkpoint):
    whitelist, blacklist = _character_filters(whitelist, blacklist)
    if whitelist is None and not blacklist:
        return blocks
    filtered = []
    for block in blocks:
        checkpoint()
        text = _filter_characters(block.text, whitelist, blacklist)
        if not text.strip():
            continue
        words = []
        for word in block.words:
            checkpoint()
            word_text = _filter_characters(word.text, whitelist, blacklist)
            if word_text.strip():
                words.append(replace(word, text=word_text))
        filtered.append(replace(block, text=text, words=tuple(words)))
    checkpoint()
    return filtered


def number_format(value):
    if not isinstance(value, str) or value not in _FORMATS:
        raise ValueError("Use auto, dot_decimal or comma_decimal for number_format")
    return value


def parse_number(text, format):
    number_format(format)
    text = unicodedata.normalize("NFKC", text).strip().replace("\u2212", "-")
    text = "".join(str(unicodedata.decimal(c)) if c.isdecimal() else c for c in text)
    if not text or len(text) > 4096 or "\n" in text or "\r" in text:
        return None
    sign = ""
    if text[0] in "+-":
        sign, text = text[0], text[1:]
    if not text or re.fullmatch(r"[0-9., ]+", text) is None:
        return None
    if " " in text:
        # Spaces are grouping separators, never a license to merge unrelated numbers.
        if re.fullmatch(r"[0-9]{1,3}(?: [0-9]{3})+(?:[.,][0-9]+)?", text) is None:
            return None
        text = text.replace(" ", "")
    decimal = "." if format == "dot_decimal" else "," if format == "comma_decimal" else None
    if format == "auto":
        if "." in text and "," in text:
            decimal = "." if text.rfind(".") > text.rfind(",") else ","
        elif "." in text or "," in text:
            separator = "." if "." in text else ","
            parts = text.split(separator)
            if len(parts) > 2:
                if re.fullmatch(r"[0-9]{1,3}(?:" + re.escape(separator) + r"[0-9]{3})+", text) is None:
                    return None
                text = text.replace(separator, "")
            else:
                before, after = parts
                if len(after) == 3 and 1 <= len(before) <= 3 and before != "0":
                    return None
                decimal = separator
    if decimal is not None:
        grouping = "," if decimal == "." else "."
        if text.count(decimal) > 1:
            return None
        integer, marker, fraction = text.partition(decimal)
        if grouping in integer:
            if re.fullmatch(r"[0-9]{1,3}(?:" + re.escape(grouping) + r"[0-9]{3})+", integer) is None:
                return None
            integer = integer.replace(grouping, "")
        if grouping in fraction or marker and not fraction:
            return None
        text = integer + ("." + fraction if marker else "")
    if re.fullmatch(r"(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)", text) is None:
        return None
    value = float(sign + text)
    return value if math.isfinite(value) else None


def _lines(blocks, rtl=False):
    lines = []
    for block in sorted(blocks, key=lambda b: (b.bounds.top + b.bounds.height / 2, b.bounds.left)):
        line = next((line for line in reversed(lines) if any(
            min(block.bounds.bottom, other.bounds.bottom) - max(block.bounds.top, other.bounds.top)
            >= min(block.bounds.height, other.bounds.height) * 0.5 for other in line)), None)
        if line is None:
            lines.append([block])
        else:
            line.append(block)
    return [sorted(line, key=lambda b: b.bounds.left, reverse=rtl) for line in lines]


def read(capabilities, target, region, alphabet, min_confidence, layout, *, frame=None, dimensions=None, reading_order=True,
         scale=1, whitelist=None, blacklist=None):
    whitelist, blacklist = _character_filters(whitelist, blacklist)
    payload = {}
    scale = _finite(scale, "OCR scale", 0, float("inf"), exclusive_minimum=True)
    if scale != 1:
        payload["scale"] = scale
    if target is not None:
        if not isinstance(target, str) or len(target) > 64 or not target or not all(c.isascii() and (c.isalnum() or c in "_-") for c in target):
            raise ValueError("A reading target must be an owned text or number key")
        payload["target"] = target
    if region is not None:
        payload["region"] = capabilities._region(region)
    if alphabet is not None:
        if not isinstance(alphabet, str) or alphabet not in _ALPHABETS:
            raise ValueError("Use an installed OCR alphabet such as latin or arabic")
        payload["alphabet"] = alphabet.upper()
    if min_confidence is not None:
        payload["minConfidence"] = _finite(min_confidence, "OCR confidence", 0, 1)
    if layout is not None:
        if not isinstance(layout, Layout):
            raise ValueError("Use a Layout for reading coordinates")
        payload["layout"] = layout._screen_options()
    if frame is not None:
        payload["frame"] = frame
    result = capabilities.read_text(payload)
    try:
        width, height = result["width"], result["height"]
        if any(type(v) is not int or not 0 < v <= 2_147_483_647 for v in (width, height)):
            raise ValueError("Invalid OCR frame dimensions")
        if dimensions is not None and (width, height) != dimensions:
            raise ValueError("OCR returned another picture's dimensions")
        saved_format = number_format(result["numberFormat"])
        recognized_alphabet = result["alphabet"]
        if recognized_alphabet not in _ALPHABETS:
            raise ValueError("Invalid OCR alphabet")
        raw = result["blocks"]
        if not isinstance(raw, list) or len(raw) > 512:
            raise ValueError("Invalid OCR block list")
        blocks, length, word_count, word_length = [], 0, 0, 0
        for item in raw:
            capabilities.checkpoint()
            text = item["text"]
            if not isinstance(text, str) or not text.strip():
                raise ValueError("Invalid OCR text")
            length += len(text)
            if length > 128_000:
                raise ValueError("Too much OCR text")
            confidence = _finite(item["confidence"], "OCR confidence", 0, 1)
            if min_confidence is not None and confidence < min_confidence:
                raise ValueError("OCR returned a block below the requested confidence")
            bounds = Bounds(item["left"], item["top"], item["right"], item["bottom"])
            if bounds.right > width or bounds.bottom > height:
                raise ValueError("OCR returned out-of-picture bounds")
            if region is not None:
                area = payload["region"]
                if not (area["left"] <= bounds.left < bounds.right <= area["right"] and
                        area["top"] <= bounds.top < bounds.bottom <= area["bottom"]):
                    raise ValueError("OCR returned out-of-region bounds")
            raw_words = item.get("words", [])
            if not isinstance(raw_words, list):
                raise ValueError("Invalid OCR word list")
            word_count += len(raw_words)
            if word_count > 4096:
                raise ValueError("Too many OCR words")
            words = []
            for word in raw_words:
                capabilities.checkpoint()
                word_text = word["text"]
                if not isinstance(word_text, str) or not word_text.strip() or word.get("words", []) != []:
                    raise ValueError("Invalid OCR word")
                word_length += len(word_text)
                if word_length > 128_000:
                    raise ValueError("Too much OCR word text")
                word_confidence = _finite(word["confidence"], "OCR word confidence", 0, 1)
                word_bounds = Bounds(word["left"], word["top"], word["right"], word["bottom"])
                if not (bounds.left <= word_bounds.left < word_bounds.right <= bounds.right and
                        bounds.top <= word_bounds.top < word_bounds.bottom <= bounds.bottom):
                    raise ValueError("OCR returned word bounds outside their text block")
                words.append(TextMatch(word_text, word_confidence, word_bounds, capabilities.click_point))
            blocks.append(TextMatch(text, confidence, bounds, capabilities.click_point, tuple(words)))
        lines = _lines(blocks, recognized_alphabet == "arabic")
        ordered = [block for line in lines for block in line] if reading_order else blocks
        text = "\n".join(" ".join(b.text for b in line) for line in lines)
        text = _filter_characters(text, whitelist, blacklist)
        capabilities.checkpoint()
        # Keep original observations for numeric bounds/confidence/diagnostics.
        # read_text filters its returned blocks independently; string/number
        # filters also cover the combined text's inserted spaces and newlines.
        return ordered, text, saved_format
    except (KeyError, TypeError, ValueError, OverflowError) as error:
        raise CapabilityError("Host returned invalid OCR observations") from error


def numeric_reading(result, format):
    blocks, text, saved_format = result
    if not blocks:
        return None
    bounds = Bounds(min(b.bounds.left for b in blocks), min(b.bounds.top for b in blocks),
                    max(b.bounds.right for b in blocks), max(b.bounds.bottom for b in blocks))
    return NumberReading(text, parse_number(text, saved_format if format is None else format),
                         min(b.confidence for b in blocks), bounds, tuple(blocks))
