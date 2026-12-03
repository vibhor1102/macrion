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
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.contains
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Reconstruct the screen and trigger event states at the same recorded occurrence. */
class GetDebugOccurrenceAllEventStateUseCase @Inject constructor(
    private val smartRepository: IRepository,
    private val debuggingRepository: DebuggingRepository,
) {
    operator fun invoke(selection: DebugReportOccurrenceSelection): Flow<List<DebugEventOccurrenceEventState>> =
        debuggingRepository.getLastReportActivity().map { report ->
            if (report == null || !report.contains(selection)) return@map emptyList()
            val occurrenceIndex = selection.index

            val initialEvents = report.overview.initialEvents
                ?: readLegacyReportEvents(report.overview.scenarioId)
            val currentValues = initialEvents.associateTo(mutableMapOf()) { it.id to it.enabledOnStart }
            val previousValues = mutableMapOf<Long, Boolean>()

            val context = currentCoroutineContext()
            for (index in 0..occurrenceIndex) {
                context.ensureActive()
                for (change in report.occurrences[index].eventStateChanges) {
                    val previousValue = currentValues[change.eventId] ?: continue
                    if (index == occurrenceIndex) previousValues.putIfAbsent(change.eventId, previousValue)
                    currentValues[change.eventId] = change.newValue
                }
            }

            val (screenEvents, triggerEvents) = initialEvents.partition { it.screenPriority != null }
            (screenEvents.sortedBy { it.screenPriority } + triggerEvents).map { event ->
                val current = currentValues.getValue(event.id)
                val previous = previousValues[event.id]
                val priority = event.screenPriority
                if (priority != null) {
                    DebugEventOccurrenceEventState.Screen(event.id, event.name, current, previous, priority)
                } else {
                    DebugEventOccurrenceEventState.Trigger(event.id, event.name, current, previous)
                }
            }
        }

    private suspend fun readLegacyReportEvents(scenarioId: Long): List<DebugInitialEvent> {
        val scenario = smartRepository.getScenarioContent(scenarioId) ?: return emptyList()
        return (scenario.screenEvents + scenario.triggerEvents).map(::DebugInitialEvent)
    }
}
