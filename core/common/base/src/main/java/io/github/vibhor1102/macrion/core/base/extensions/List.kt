/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.base.extensions

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable
import kotlin.math.min

/** Returns a new list stripped from all element with index equals or over [toIndex]. */
fun <T> List<T>.trim(toIndex: Int): List<T> =
    subList(0, min(size, toIndex))

/** Reorder current values only if the requested order contains every current ID exactly once. */
fun <T : Identifiable> List<T>.reorderedByIds(order: List<Identifier>): List<T>? {
    if (order.size != size) return null
    val remaining = associateByTo(mutableMapOf()) { it.id }
    return order.map { id -> remaining.remove(id) ?: return null }
}
