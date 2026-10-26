# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Rich saved-target check results, independent of internal bridge dictionaries."""
from collections.abc import Mapping
from dataclasses import dataclass, field
from types import MappingProxyType

from macrion_capabilities import CapabilityError
from macrion_screen import Point


@dataclass(frozen=True, slots=True, eq=False)
class TargetMatch(Mapping):
    """A fixed saved-target observation; legacy key access is read-only."""
    _kind: str
    _values: Mapping = field(repr=False)
    _click: object = field(repr=False, compare=False)

    @property
    def kind(self):
        return self._kind

    @property
    def center(self):
        return Point(self._values["x"], self._values["y"])

    @property
    def frame_width(self):
        return int(self._values["frameWidth"])

    @property
    def frame_height(self):
        return int(self._values["frameHeight"])

    @property
    def threshold(self):
        return self._values.get("threshold")

    def click(self, duration=None, *, repeat=1, delay_before=0, delay_after=0.1, jitter=0):
        return self._click(self.center, duration, repeat=repeat, delay_before=delay_before, delay_after=delay_after, jitter=jitter)

    def __getitem__(self, key):
        return self._values[key]

    def __iter__(self):
        return iter(self._values)

    def __len__(self):
        return len(self._values)

    def __repr__(self):
        return f"{type(self).__name__}(kind={self.kind!r}, center={self.center!r})"


@dataclass(frozen=True, slots=True, eq=False, repr=False)
class TextTargetMatch(TargetMatch):
    """Saved text-condition similarity, distinct from raw OCR recognition confidence."""

    @property
    def score(self):
        return self._values["similarity"] / 100

    @property
    def minimum_score(self):
        return self._values["minSimilarity"] / 100

    def __repr__(self):
        return f"TextTargetMatch(score={self.score!r}, center={self.center!r})"


@dataclass(frozen=True, slots=True, eq=False, repr=False)
class NumberTargetMatch(TargetMatch):
    """A saved numeric comparison that succeeded, including observed zero."""

    @property
    def value(self):
        return self._values["number"]

    @property
    def confidence(self):
        return self._values["confidence"] / 100

    def __repr__(self):
        return f"NumberTargetMatch(value={self.value!r}, confidence={self.confidence!r}, center={self.center!r})"


def target_match(values, kind, click):
    """Adapt already validated transport scalars without inventing unreported bounds/scores."""
    try:
        Point(values["x"], values["y"])
        if any(int(values[key]) != values[key] for key in ("x", "y")):
            raise ValueError("Saved-target centers must be whole screenshot pixels")
        for key in ("frameWidth", "frameHeight"):
            if not 0 < values[key] <= 2_147_483_647 or int(values[key]) != values[key]:
                raise ValueError("Invalid saved-target frame dimensions")
        keys = {"x", "y", "frameWidth", "frameHeight"}
        if kind in ("image", "color"):
            keys.add("threshold")
            result_type = TargetMatch
        elif kind == "text":
            keys |= {"minSimilarity", "similarity"}
            result_type = TextTargetMatch
        elif kind == "number":
            keys |= {"number", "confidence"}
            result_type = NumberTargetMatch
        else:
            raise ValueError("Unknown saved-target result kind")
        # Known fields are validated scalars. Undocumented transport extras do
        # not become a mutable back door into a fixed observation.
        detached = MappingProxyType({key: value for key, value in values.items() if key in keys})
        return result_type(kind, detached, click)
    except (KeyError, TypeError, ValueError, OverflowError) as error:
        raise CapabilityError("Host returned invalid saved-target observations") from error
