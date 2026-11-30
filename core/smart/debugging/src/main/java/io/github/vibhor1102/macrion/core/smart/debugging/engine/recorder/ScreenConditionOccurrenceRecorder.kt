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
package io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder

import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import javax.inject.Inject


internal class ScreenConditionOccurrenceRecorder @Inject constructor() {

    private val conditionDurationRecorder: DurationRecorder = DurationRecorder()

    private val _screenConditionResults: MutableList<DebugReportConditionResult.ScreenCondition> = mutableListOf()
    val screenConditionResults: List<DebugReportConditionResult.ScreenCondition> = _screenConditionResults


    fun onEventProcessingStarted() {
        reset()
    }

    fun onImageConditionProcessingStarted(timestampMs: Long) {
        conditionDurationRecorder.start(timestampMs)
    }

    fun onImageConditionProcessingCompleted(result: ProcessedConditionResult.Screen, timestampMs: Long) {
        _screenConditionResults.add(
            DebugReportConditionResult.ScreenCondition(
                conditionId = result.condition.id.databaseId,
                isFulFilled = result.isFulfilled,
                detectionDurationMs = conditionDurationRecorder.durationMs(timestampMs),
                confidenceRate = result.confidenceRate,
            )
        )

        conditionDurationRecorder.reset()
    }

    fun reset() {
        conditionDurationRecorder.reset()
        _screenConditionResults.clear()
    }
}