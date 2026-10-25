# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
"""Immutable sampled colors and local, capture-free color comparison."""
from dataclasses import dataclass
import math


def _lab(color):
    # Standard sRGB -> XYZ -> CIE Lab, D65 / 2-degree observer. Use the
    # published AndroidX ColorUtils coefficients and white reference:
    # https://developer.android.com/reference/androidx/core/graphics/ColorUtils
    # This is a local numeric calculation, not an Android/bridge operation.
    linear = tuple(channel / 255 / 12.92 if channel / 255 < .04045 else
                   ((channel / 255 + .055) / 1.055) ** 2.4
                   for channel in (color.red, color.green, color.blue))
    matrix = ((.4124, .3576, .1805), (.2126, .7152, .0722), (.0193, .1192, .9505))
    white = (95.047, 100.0, 108.883)
    xyz = tuple(100 * sum(coefficient * channel for coefficient, channel in zip(row, linear)) / reference
                for row, reference in zip(matrix, white))
    x, y, z = (component ** (1 / 3) if component > .008856 else (903.3 * component + 16) / 116
               for component in xyz)
    return max(0.0, 116 * y - 16), 500 * (x - y), 200 * (y - z)


@dataclass(frozen=True, slots=True)
class PixelColor:
    """RGB(A) channels from 0 to 255; screenshot samples use opaque alpha=255."""
    red: int
    green: int
    blue: int
    alpha: int = 255

    def __post_init__(self):
        if any(type(value) is not int or not 0 <= value <= 255
               for value in (self.red, self.green, self.blue, self.alpha)):
            raise ValueError("Color channels must be whole numbers from zero through 255")

    @classmethod
    def from_value(cls, value):
        """Parse #RRGGBB / #AARRGGBB or a signed/unsigned packed ARGB integer."""
        if isinstance(value, cls):
            return value
        if isinstance(value, str):
            if (len(value) not in (7, 9) or value[0] != "#" or
                    any(character not in "0123456789abcdefABCDEF" for character in value[1:])):
                raise ValueError("Use #RRGGBB or #AARRGGBB for a color string")
            packed = int(value[1:], 16)
            if len(value) == 7:
                packed |= 0xFF000000
        elif type(value) is int and -0x80000000 <= value <= 0xFFFFFFFF:
            # Python represents both Android's signed form and unsigned hex
            # literals exactly. Never saturate a positive unsigned ARGB value.
            packed = value & 0xFFFFFFFF
        else:
            raise ValueError("Use a PixelColor, hex color string or packed 32-bit ARGB integer")
        return cls((packed >> 16) & 255, (packed >> 8) & 255, packed & 255, (packed >> 24) & 255)

    @property
    def rgb(self):
        return (self.red << 16) | (self.green << 8) | self.blue

    @property
    def argb(self):
        return (self.alpha << 24) | self.rgb

    def __str__(self):
        return f"#{self.rgb:06X}" if self.alpha == 255 else f"#{self.argb:08X}"

    def delta_e(self, other, *, method="cie76"):
        """CIE76 Lab distance ignoring alpha, or raw four-channel distance for rgba."""
        if not isinstance(method, str) or method not in ("cie76", "rgba"):
            raise ValueError("Choose cie76 or rgba; CIE94 and CIE2000 are not supported")
        other = PixelColor.from_value(other)
        if method == "rgba":
            return math.dist((self.red, self.green, self.blue, self.alpha),
                             (other.red, other.green, other.blue, other.alpha))
        return math.dist(_lab(self), _lab(other))

    def is_same(self, other, *, method="cie76"):
        """Macrorify-style inclusive difference <= 10; use delta_e for another threshold."""
        return self.delta_e(other, method=method) <= 10

    def is_exact(self, other, *, method="cie76"):
        """Zero difference; the default ignores alpha, whereas rgba includes it."""
        return self.delta_e(other, method=method) == 0

    def compare(self, other):
        """Perceptual similarity, 1 / (1 + CIE76 difference); identical RGB gives one."""
        return 1 / (1 + self.delta_e(other))

    def compare_rgb(self, other):
        """Macrorify-compatible channel similarity; includes alpha despite the RGB name."""
        return 1 / (1 + self.delta_e(other, method="rgba"))
