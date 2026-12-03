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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.recoverReportRead
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.DebugReportTimelineFilter
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalCoroutinesApi::class)
class DebugReportTimelineViewModel @Inject constructor(
    @ApplicationContext context: Context,
    debuggingRepository: DebuggingRepository,
    smartRepository: IRepository,
) : ViewModel() {

    /** List of filters applied to the timeline. */
    private val filters = MutableStateFlow<List<DebugReportTimelineFilter>>(emptyList())

    val uiState: StateFlow<DebugReportTimelineUiState> = debuggingRepository.getLastReportActivity()
        .flatMapLatest { recording ->
            if (recording == null) return@flatMapLatest flowOf(DebugReportTimelineUiState.NotAvailable)
            val scenarioId = recording.overview.scenarioId
            combine(
                smartRepository.observeScenarioName(scenarioId),
                smartRepository.observeScenarioEvents(scenarioId),
                filters,
            ) { scenarioName, (screenEvents, triggerEvents), userFilters ->
                if (scenarioName == null) return@combine DebugReportTimelineUiState.NotAvailable
                recording.occurrences.toTimelineUiState(context, screenEvents, triggerEvents, userFilters)
            }
        }
        .flowOn(Dispatchers.Default)
        .recoverReportRead(DebugReportTimelineUiState.NotAvailable)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = DebugReportTimelineUiState.Loading,
        )

    fun setFilters(timelineFilters: List<DebugReportTimelineFilter>) {
        filters.update { timelineFilters }
    }

    fun getFilters(): List<DebugReportTimelineFilter> = filters.value

    fun clearFilters() {
        filters.value = emptyList()
    }
}
