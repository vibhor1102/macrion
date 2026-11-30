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

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * Get the state of all image events at the given event occurrence.
 * The output will be ordered by priority.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GetDebugOccurrenceAllScreenEventStateUseCase @Inject constructor(
    private val smartRepository: IRepository,
    private val debuggingRepository: DebuggingRepository,
) {

    operator fun invoke(eventOccurrence: DebugReportEventOccurrence): Flow<List<DebugEventOccurrenceEventState.Screen>> =
        debuggingRepository.getLastReportActivity().map { report ->
            if (report == null) return@map emptyList()
            val occurrenceIndex = report.occurrences.indexOf(eventOccurrence)
            if (occurrenceIndex < 0) return@map emptyList()
            val events = smartRepository.getScreenEvents(report.overview.scenarioId)

            // Initialize all events state
            val eventsStateMap: MutableMap<Long, DebugEventOccurrenceEventState.Screen> = mutableMapOf()
            events.forEach { event ->
                eventsStateMap[event.id.databaseId] = DebugEventOccurrenceEventState.Screen(
                    eventId = event.id.databaseId,
                    eventName = event.name,
                    eventPriority = event.priority,
                    currentValue = event.enabledOnStart,
                )
            }

            // Update events state up to requested event occurrence
            for (index in 0..occurrenceIndex) {
                val occurrence = report.occurrences[index]
                val isRequestedOccurrence = index == occurrenceIndex

                occurrence.eventStateChanges.forEach { stateChange ->
                    val previousState = eventsStateMap[stateChange.eventId] ?: return@forEach
                    eventsStateMap[stateChange.eventId] = previousState.copy(
                        currentValue = stateChange.newValue,
                        previousValue = if (isRequestedOccurrence) !stateChange.newValue else null,
                    )
                }
            }

            // Convert to list and ordered it by priority
            eventsStateMap.values.sortedBy { state -> state.eventPriority }
        }
}