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


/**
 * Buffers per-condition results in reusable primitive arrays so unfulfilled events
 * incur zero heap allocations. Materializes immutable objects only when an event
 * is actually fulfilled and flushed to the report writer.
 */
internal class ScreenConditionOccurrenceRecorder @Inject constructor() {

    private val conditionDurationRecorder: DurationRecorder = DurationRecorder()

    private var conditionIds = LongArray(INITIAL_CAPACITY)
    private var fulfilledFlags = BooleanArray(INITIAL_CAPACITY)
    private var durationsMs = LongArray(INITIAL_CAPACITY)
    private var confidenceRates = DoubleArray(INITIAL_CAPACITY)
    private var count: Int = 0

    fun onEventProcessingStarted() {
        reset()
    }

    fun onImageConditionProcessingStarted(timestampMs: Long) {
        conditionDurationRecorder.start(timestampMs)
    }

    fun onImageConditionProcessingCompleted(result: ProcessedConditionResult.Screen, timestampMs: Long) {
        val index = count
        if (index == conditionIds.size) grow(index * 2)

        conditionIds[index] = result.condition.id.databaseId
        fulfilledFlags[index] = result.isFulfilled
        durationsMs[index] = conditionDurationRecorder.durationMs(timestampMs)
        confidenceRates[index] = result.confidenceRate
        count = index + 1

        conditionDurationRecorder.reset()
    }

    /** Materializes the buffered primitive entries into an immutable list for report persistence. */
    fun snapshotResults(): List<DebugReportConditionResult.ScreenCondition> {
        val size = count
        if (size == 0) return emptyList()
        val result = ArrayList<DebugReportConditionResult.ScreenCondition>(size)
        for (i in 0 until size) {
            result.add(
                DebugReportConditionResult.ScreenCondition(
                    conditionId = conditionIds[i],
                    isFulFilled = fulfilledFlags[i],
                    detectionDurationMs = durationsMs[i],
                    confidenceRate = confidenceRates[i],
                )
            )
        }
        return result
    }

    fun reset() {
        conditionDurationRecorder.reset()
        count = 0
    }

    private fun grow(newCapacity: Int) {
        conditionIds = conditionIds.copyOf(newCapacity)
        fulfilledFlags = fulfilledFlags.copyOf(newCapacity)
        durationsMs = durationsMs.copyOf(newCapacity)
        confidenceRates = confidenceRates.copyOf(newCapacity)
    }
}

private const val INITIAL_CAPACITY = 16