# Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later
# Macrion supplies this object when executing the authored program. Describe
# that environment to Pylance/Pyright without requiring an import in the source.
from macrion import _Macro as _MacrionMacro

macro: _MacrionMacro
