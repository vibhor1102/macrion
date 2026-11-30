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
package io.github.vibhor1102.macrion.core.processing.data.processor

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult


internal class ConditionsResults {

    private val _results: MutableMap<Identifier, ProcessedConditionResult> = mutableMapOf()

    var fulfilled: Boolean? = null
        private set

    fun getScreenConditionResult(conditionId: Identifier): ProcessedConditionResult.Screen? =
        _results[conditionId]?.let { result -> result as? ProcessedConditionResult.Screen }

    fun getFirstScreenConditionDetectedResult(): ProcessedConditionResult.Screen? =
        _results.values.find { it is ProcessedConditionResult.Screen && it.isFulfilled && it.condition.shouldBeDetected }
                as ProcessedConditionResult.Screen?

    fun getAllTriggerConditionsResults(): List<ProcessedConditionResult.Trigger> =
        _results.mapNotNull { it.value as? ProcessedConditionResult.Trigger }

    fun getAllScreenConditionsResults(): List<ProcessedConditionResult.Screen> =
        _results.mapNotNull { it.value as? ProcessedConditionResult.Screen }

    fun getDetectedCoordinate(conditionId: Identifier, coordinate: ConditionCoordinate): Double? {
        val result = getScreenConditionResult(conditionId) ?: return null
        if (!result.haveBeenDetected || !result.isFulfilled || !result.condition.shouldBeDetected) return null
        val center = result.position ?: return null
        val size = result.size ?: return null
        return when (coordinate) {
            ConditionCoordinate.CENTER_X -> center.x.toDouble()
            ConditionCoordinate.CENTER_Y -> center.y.toDouble()
            ConditionCoordinate.LEFT -> center.x.toDouble() - size.x / 2
            ConditionCoordinate.RIGHT -> center.x.toDouble() + size.x / 2
            ConditionCoordinate.TOP -> center.y.toDouble() - size.y / 2
            ConditionCoordinate.BOTTOM -> center.y.toDouble() + size.y / 2
        }
    }

    fun reset() {
        _results.clear()
        fulfilled = null
    }

    fun addResult(conditionId: Identifier, result: ProcessedConditionResult) {
        if (fulfilled != null) return
        _results[conditionId] = result
    }

    fun setFulfilledState(state: Boolean) {
        fulfilled = state
    }
}