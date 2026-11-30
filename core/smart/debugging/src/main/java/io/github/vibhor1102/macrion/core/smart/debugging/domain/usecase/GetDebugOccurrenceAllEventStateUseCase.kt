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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Reconstruct the screen and trigger event states at the same recorded occurrence. */
class GetDebugOccurrenceAllEventStateUseCase @Inject constructor(
    private val smartRepository: IRepository,
    private val debuggingRepository: DebuggingRepository,
) {
    operator fun invoke(occurrence: DebugReportEventOccurrence): Flow<List<DebugEventOccurrenceEventState>> =
        debuggingRepository.getLastReportActivity().map { report ->
            if (report == null) return@map emptyList()
            val occurrenceIndex = report.occurrences.indexOf(occurrence)
            if (occurrenceIndex < 0) return@map emptyList()

            val scenario = smartRepository.getScenarioContent(report.overview.scenarioId) ?: return@map emptyList()
            val currentValues = (scenario.screenEvents + scenario.triggerEvents)
                .associate { it.id.databaseId to it.enabledOnStart }
                .toMutableMap()
            val previousValues = mutableMapOf<Long, Boolean>()

            for (index in 0..occurrenceIndex) {
                for (change in report.occurrences[index].eventStateChanges) {
                    val previousValue = currentValues[change.eventId] ?: continue
                    if (index == occurrenceIndex) previousValues.putIfAbsent(change.eventId, previousValue)
                    currentValues[change.eventId] = change.newValue
                }
            }

            buildList {
                for (event in scenario.screenEvents.sortedBy { it.priority }) {
                    val id = event.id.databaseId
                    add(DebugEventOccurrenceEventState.Screen(
                        eventId = id, eventName = event.name, eventPriority = event.priority,
                        currentValue = currentValues.getValue(id), previousValue = previousValues[id],
                    ))
                }
                for (event in scenario.triggerEvents) {
                    val id = event.id.databaseId
                    add(DebugEventOccurrenceEventState.Trigger(
                        eventId = id, eventName = event.name,
                        currentValue = currentValues.getValue(id), previousValue = previousValues[id],
                    ))
                }
            }
        }
}
