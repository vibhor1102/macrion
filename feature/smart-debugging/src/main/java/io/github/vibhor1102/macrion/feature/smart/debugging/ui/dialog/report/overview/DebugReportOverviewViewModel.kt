/*
 * Copyright (C) 2025 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.overview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.recoverReportRead
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.activity.buildEventActivityReport
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.activity.toScreenEventActivitySources
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.activity.toTriggerEventActivitySources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject


@OptIn(ExperimentalCoroutinesApi::class)
class DebugReportOverviewViewModel @Inject constructor(
    debuggingRepository: DebuggingRepository,
    smartRepository: IRepository,
) : ViewModel() {

    private val reportData = debuggingRepository.getLastReportActivity().flatMapLatest { recording ->
        if (recording == null) return@flatMapLatest flowOf(null)

        combine(
            smartRepository.observeScenarioName(recording.overview.scenarioId),
            smartRepository.observeScenarioEvents(recording.overview.scenarioId),
        ) { scenarioName, (screenEvents, triggerEvents) ->
            OverviewReportData(recording.overview, scenarioName, screenEvents, triggerEvents, recording.occurrences)
        }
    }

    val uiState: StateFlow<DebugReportOverviewUiState> = reportData
        .map { data -> data.toUiState() }
        .flowOn(Dispatchers.Default)
        .recoverReportRead(DebugReportOverviewUiState.NotAvailable)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = DebugReportOverviewUiState.Loading,
        )

    private fun OverviewReportData?.toUiState(): DebugReportOverviewUiState {
        if (this == null || scenarioName == null) return DebugReportOverviewUiState.NotAvailable
        val activity = buildEventActivityReport(
            screenEvents = screenEvents.toScreenEventActivitySources(),
            triggerEvents = triggerEvents.toTriggerEventActivitySources(),
            occurrences = occurrences,
        )
        val executionLimiterIdleTime = buildExecutionLimiterIdleTime(overview, occurrences)

        return DebugReportOverviewUiState.Available(
            scenario = OverviewEntry(
                titleRes = R.string.input_field_label_scenario_name,
                value = scenarioName,
            ),
            totalDuration = OverviewEntry(
                titleRes = R.string.item_title_report_total_duration,
                value = overview.duration.toString(),
            ),
            frameCount = OverviewEntry(
                titleRes = R.string.item_title_report_frame_processed,
                value = overview.frameCount.toString(),
            ),
            averageFrameProcessingDuration = OverviewEntry(
                titleRes = R.string.item_title_report_avg_image_processing_duration,
                value = overview.averageFrameProcessingDuration.toString(),
            ),
            executionLimiterIdleTime = OverviewEntry(
                titleRes = R.string.item_title_report_execution_limiter_idle_time,
                value = executionLimiterIdleTime?.formatPercentage(),
                valueRes = if (executionLimiterIdleTime == null) R.string.item_value_report_unavailable else null,
            ),
            imageEventFulfilledCount = OverviewEntry(
                titleRes = R.string.item_title_report_image_event_fulfilled,
                value = overview.imageEventFulfilledCount.toString(),
            ),
            triggerEventFulfilledCount = OverviewEntry(
                titleRes = R.string.item_title_report_trigger_event_fulfilled,
                value = overview.triggerEventFulfilledCount.toString(),
            ),
            eventActivity = EventActivitySummary(
                reachedEventCount = activity.reachedEventCount,
                totalOccurrenceCount = activity.totalOccurrenceCount,
                mostFrequentEventName = activity.mostFrequentEvent?.name,
                mostFrequentEventCount = activity.mostFrequentEvent?.occurrenceCount,
            ),
        )
    }

}

private data class OverviewReportData(
    val overview: DebugReportOverview,
    val scenarioName: String?,
    val screenEvents: List<ScreenEvent>,
    val triggerEvents: List<TriggerEvent>,
    val occurrences: List<DebugReportEventOccurrence>,
)
