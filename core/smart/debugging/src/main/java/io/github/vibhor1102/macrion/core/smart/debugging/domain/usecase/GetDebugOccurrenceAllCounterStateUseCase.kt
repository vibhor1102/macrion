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
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceCounterState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.contains

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * Get the state of all counters for the given event occurrence.
 * The output will be ordered by name.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GetDebugOccurrenceAllCounterStateUseCase @Inject constructor(private val debuggingRepository: DebuggingRepository) {

    operator fun invoke(selection: DebugReportOccurrenceSelection): Flow<List<DebugEventOccurrenceCounterState>> =
        debuggingRepository.getLastReportActivity().map { report ->
            if (report == null || !report.contains(selection)) return@map emptyList()
            val occurrenceIndex = selection.index
            val initialValuesByName = report.initialCounters.associateBy { it.counterName }

            // Initialize all counters state using their actual initial values
            val countersStateMap = mutableMapOf<String, DebugEventOccurrenceCounterState>()
            report.overview.counterNames.forEach { counterName ->
                countersStateMap[counterName] = DebugEventOccurrenceCounterState(
                    counterName = counterName,
                    currentValue = initialValuesByName[counterName]?.initialValue ?: 0.0,
                )
            }

            // Update counters state up to requested event occurrence
            for (index in 0..occurrenceIndex) {
                val occurrence = report.occurrences[index]
                val isRequestedOccurrence = index == occurrenceIndex

                // If several action changes the same counter, we need to merge them
                val occurrenceChanges = mutableMapOf<String, DebugEventOccurrenceCounterState>()
                occurrence.counterChanges.forEach { counterChange ->

                    // Only provide a previous value if this event occurrence changed it
                    // If we already have a change for this occurrence, keep the previous value.
                    val previousChange = occurrenceChanges[counterChange.counterName]
                    occurrenceChanges[counterChange.counterName] = DebugEventOccurrenceCounterState(
                        counterName = counterChange.counterName,
                        currentValue = counterChange.newValue,
                        previousValue = when {
                            isRequestedOccurrence && previousChange != null -> previousChange.previousValue
                            isRequestedOccurrence -> counterChange.previousValue
                            else -> null
                        }
                    )
                }

                // Report merged changes in global state
                countersStateMap.putAll(occurrenceChanges)
            }

            // Convert to list and ordered it by name
            countersStateMap.values.sortedBy { state -> state.counterName }
        }

}
