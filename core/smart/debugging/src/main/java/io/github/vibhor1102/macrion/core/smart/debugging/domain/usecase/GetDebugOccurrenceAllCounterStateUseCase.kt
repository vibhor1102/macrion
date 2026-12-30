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
package io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase

import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.IndexedDebugStateRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceCounterState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.contains

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * Get the state of all counters for the given event occurrence.
 * The output will be ordered by name.
 */
class GetDebugOccurrenceAllCounterStateUseCase @Inject constructor(private val debuggingRepository: DebuggingRepository) {

    operator fun invoke(selection: DebugReportOccurrenceSelection): Flow<List<DebugEventOccurrenceCounterState>> {
        (debuggingRepository as? IndexedDebugStateRepository)?.getOccurrenceCounterState(selection)?.let { return it }
        return debuggingRepository.getLastReportActivity().map { report ->
            if (report == null || !report.contains(selection)) return@map emptyList()
            val occurrenceIndex = selection.index
            val initialValues = report.initialCounters.associate { it.counterName to it.initialValue }
            val currentValues = report.overview.counterNames.associateWithTo(mutableMapOf()) { name ->
                initialValues[name] ?: 0.0
            }
            val previousValues = mutableMapOf<String, Double>()

            val context = currentCoroutineContext()
            for (index in 0..occurrenceIndex) {
                context.ensureActive()
                for (change in report.occurrences[index].counterChanges) {
                    if (index == occurrenceIndex) {
                        previousValues.putIfAbsent(change.counterName, change.previousValue)
                    }
                    currentValues[change.counterName] = change.newValue
                }
            }

            currentValues.keys.sorted().map { name ->
                DebugEventOccurrenceCounterState(
                    counterName = name,
                    currentValue = currentValues.getValue(name),
                    previousValue = previousValues[name],
                )
            }
        }
    }

}
