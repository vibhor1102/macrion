/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.base.text

import io.github.vibhor1102.macrion.core.base.extensions.toNaturalString

fun String.appendCounterReference(counterName: String, atIndex: Int = -1): String {
    val reference = "{$counterName}"

    return if (atIndex !in indices) "${this}${reference}"
    else StringBuilder(this).insert(atIndex, reference).toString()
}

/** Counter names in appearance order, including repeated references. */
fun String.findCounterReferences(): List<String> =
    if ('{' !in this) emptyList()
    else counterReferencePattern.findAll(this).map { it.groupValues[1] }.toList()

fun String.replaceCounterReferences(counterToValueMap: Map<String, Double>): String {
    if (counterToValueMap.isEmpty() || '{' !in this) return this
    var result = this
    counterToValueMap.entries.forEach { (counterName, counterValue) ->
        result = result.replace(
            oldValue = "{$counterName}",
            newValue = counterValue.toNaturalString()
        )
    }

    return result
}

private val counterReferencePattern = Regex("\\{([^}]+)\\}")
