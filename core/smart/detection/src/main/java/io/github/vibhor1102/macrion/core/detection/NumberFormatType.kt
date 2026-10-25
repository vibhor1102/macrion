/*
 * Copyright (C) 2026 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.detection

/** Ordinals must match the C++ NumberFormat enum (AUTO=0, DOT_DECIMAL=1, COMMA_DECIMAL=2). */
enum class NumberFormatType {
    /** Infer only unambiguous structures; choose an explicit format for values such as 1,234. */
    AUTO,
    /** Dot decimals with optional comma/space thousands groups. Malformed grouping is not a number. */
    DOT_DECIMAL,
    /** Comma decimals with optional dot/space thousands groups. Malformed grouping is not a number. */
    COMMA_DECIMAL,
}
