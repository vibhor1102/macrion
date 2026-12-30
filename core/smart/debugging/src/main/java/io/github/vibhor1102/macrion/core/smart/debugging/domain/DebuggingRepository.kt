/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.domain

import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceCounterState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionTimings
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow


interface DebuggingRepository {

    /** Tells if a detection session is currently live debugged, iow, displaying the debug overlay while detecting. */
    val isLiveDebugging: Flow<Boolean>

    /** The last event that has been matched, with all interpreted conditions results. */
    val lastImageEventProcessed: Flow<DebugLiveEventOccurrence?>

    /** Tells if a debug report is available. */
    val isDebugReportAvailable: StateFlow<Boolean>

    /** Tells if the debugging overlay should be enabled while detecting. */
    fun isDebugViewEnabled(): Boolean

    /** Tells if a debug report should be created while detecting. */
    fun isDebugReportEnabled(): Boolean

    /** Replace the existing debug configuration settings with the provided ones. */
    fun setDebuggingConfig(debugView: Boolean, debugReport: Boolean)

    /** Read the last detection session report overview, if any. */
    fun getLastReportOverview(): Flow<DebugReportOverview?>

    /** Observe the latest completed report's overview, occurrences, and initial counters together. */
    fun getLastReportActivity(): Flow<DebugReportActivity?>

    /** Read the overview and aggregate condition timings together. */
    fun getLastReportConditionTimings(): Flow<DebugReportConditionTimings?>
}

/**
 * Optional internal capability implemented by [DebuggingRepositoryImpl] for indexed debug report
 * state queries without changing [DebuggingRepository] or breaking existing mocks.
 */
internal interface IndexedDebugStateRepository {
    fun getOccurrenceCounterState(
        selection: DebugReportOccurrenceSelection,
    ): Flow<List<DebugEventOccurrenceCounterState>>?

    /** Returns null when indexed state queries are disabled, or when the emitted state requires fallback. */
    fun getOccurrenceEventState(
        selection: DebugReportOccurrenceSelection,
    ): Flow<List<DebugEventOccurrenceEventState>?>?
}
