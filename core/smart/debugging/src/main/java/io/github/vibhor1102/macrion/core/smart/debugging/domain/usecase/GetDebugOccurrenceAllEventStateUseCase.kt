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

import android.util.Log
import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.IndexedDebugStateRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.contains
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Reconstruct the screen and trigger event states at the same recorded occurrence. */
class GetDebugOccurrenceAllEventStateUseCase @Inject constructor(
    private val smartRepository: IRepository,
    private val debuggingRepository: DebuggingRepository,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    operator fun invoke(selection: DebugReportOccurrenceSelection): Flow<List<DebugEventOccurrenceEventState>> {
        (debuggingRepository as? IndexedDebugStateRepository)?.getOccurrenceEventState(selection)?.let { indexedFlow ->
            return indexedFlow.flatMapLatest { state ->
                if (state != null) {
                    flowOf(state)
                } else {
                    legacyEventStateFlow(selection)
                }
            }
        }
        return legacyEventStateFlow(selection)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun legacyEventStateFlow(selection: DebugReportOccurrenceSelection): Flow<List<DebugEventOccurrenceEventState>> =
        debuggingRepository.getLastReportActivity().flatMapLatest { report ->
            if (report == null || !report.contains(selection)) return@flatMapLatest flowOf(emptyList())

            val initialEvents = report.overview.initialEvents
            if (initialEvents != null) {
                flowOf(report.replayEventStates(selection.index, initialEvents))
            } else {
                flow<List<DebugInitialEvent>?> { emit(readLegacyReportEvents(report.overview.scenarioId)) }
                    .retryFailedRead { Log.w("DebugReport", "Could not read legacy report events", it) }
                    .map { events -> events?.let { report.replayEventStates(selection.index, it) }.orEmpty() }
            }
        }

    private suspend fun DebugReportActivity.replayEventStates(
        occurrenceIndex: Int,
        initialEvents: List<DebugInitialEvent>,
    ): List<DebugEventOccurrenceEventState> {
        val currentValues = initialEvents.associateTo(mutableMapOf()) { it.id to it.enabledOnStart }
        val previousValues = mutableMapOf<Long, Boolean>()

        val context = currentCoroutineContext()
        for (index in 0..occurrenceIndex) {
            context.ensureActive()
            for (change in occurrences[index].eventStateChanges) {
                val previousValue = currentValues[change.eventId] ?: continue
                if (index == occurrenceIndex) previousValues.putIfAbsent(change.eventId, previousValue)
                currentValues[change.eventId] = change.newValue
            }
        }

        val (screenEvents, triggerEvents) = initialEvents.partition { it.screenPriority != null }
        return (screenEvents.sortedBy { it.screenPriority } + triggerEvents).map { event ->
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
