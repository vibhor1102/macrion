/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter

import androidx.lifecycle.ViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugTimelineFilterTimestamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject

class DebugReportTimelineFiltersViewModel @Inject constructor() : ViewModel() {

    private val _timeUiState: MutableStateFlow<DebugReportTimeFilterUiState?> = MutableStateFlow(null)
    val timeUiState: StateFlow<DebugReportTimeFilterUiState?> = _timeUiState

    private val _imageEventsUiState: MutableStateFlow<DebugReportEventFilterUiState?> = MutableStateFlow(null)
    val imageEventsUiState: StateFlow<DebugReportEventFilterUiState?> = _imageEventsUiState

    private val _triggerEventsUiState: MutableStateFlow<DebugReportEventFilterUiState?> = MutableStateFlow(null)
    val triggerEventsUiState: StateFlow<DebugReportEventFilterUiState?> = _triggerEventsUiState


    fun setupUserValues(reportDurationMs: Long, filters: List<DebugReportTimelineFilter>) {
        if (_timeUiState.value != null) return
        val time = filters.firstNotNullOfOrNull { it as? DebugReportTimelineFilter.Time }
        _timeUiState.value = buildTimeFilterUiState(
            reportDurationMs,
            time?.lowerBoundMs ?: 0L,
            time?.upperBoundMs ?: reportDurationMs,
        )
        _imageEventsUiState.value = filters.firstNotNullOfOrNull { it as? DebugReportTimelineFilter.Events.Image }
            .toUiState()
        _triggerEventsUiState.value = filters.firstNotNullOfOrNull { it as? DebugReportTimelineFilter.Events.Trigger }
            .toUiState()
    }

    fun setUserTimeRange(lowerBoundMs: Long, upperBoundMs: Long) {
        _timeUiState.update { previous ->
            previous?.let { buildTimeFilterUiState(it.upperBoundMs, lowerBoundMs, upperBoundMs) }
        }
    }

    fun toggleShowImageEvents() {
        _imageEventsUiState.update { state -> state?.copy(checkboxState = !state.checkboxState) }
    }

    fun toggleShowTriggerEvents() {
        _triggerEventsUiState.update { state -> state?.copy(checkboxState = !state.checkboxState) }
    }

    fun setEventsFilter(filter: DebugReportTimelineFilter.Events) {
        val category = when (filter) {
            is DebugReportTimelineFilter.Events.Image -> _imageEventsUiState
            is DebugReportTimelineFilter.Events.Trigger -> _triggerEventsUiState
        }
        category.update { state -> state?.copy(filteredIds = filter.filteredIds) }
    }

    fun getImageEventsFilter(): DebugReportTimelineFilter.Events.Image {
        val state = _imageEventsUiState.value ?: return DebugReportTimelineFilter.Events.Image()
        return DebugReportTimelineFilter.Events.Image(
            filterAll = !state.checkboxState,
            filteredIds = state.filteredIds,
        )
    }

    fun getTriggerEventsFilter(): DebugReportTimelineFilter.Events.Trigger {
        val state = _triggerEventsUiState.value ?: return DebugReportTimelineFilter.Events.Trigger()
        return DebugReportTimelineFilter.Events.Trigger(
            filterAll = !state.checkboxState,
            filteredIds = state.filteredIds,
        )
    }

    fun getAllFilters(): List<DebugReportTimelineFilter> =
        buildList {
            _timeUiState.value?.let { state ->
                add(DebugReportTimelineFilter.Time(
                    lowerBoundMs = state.lowerValueMs,
                    upperBoundMs = state.upperValueMs,
                ))
            }
            _imageEventsUiState.value?.let { state ->
                add(DebugReportTimelineFilter.Events.Image(
                    filterAll = !state.checkboxState,
                    filteredIds = state.filteredIds,
                ))
            }
            _triggerEventsUiState.value?.let { state ->
                add(DebugReportTimelineFilter.Events.Trigger(
                    filterAll = !state.checkboxState,
                    filteredIds = state.filteredIds,
                ))
            }
        }

    private fun buildTimeFilterUiState(
        durationMs: Long,
        requestedLower: Long,
        requestedUpper: Long,
    ): DebugReportTimeFilterUiState {
        val maxTime = durationMs.coerceAtLeast(0L)
        val minimumRange = minOf(1L, maxTime)
        val lowerValue = requestedLower.coerceIn(0L, maxTime - minimumRange)
        val upperValue = requestedUpper.coerceIn(lowerValue + minimumRange, maxTime)

        return DebugReportTimeFilterUiState(
            lowerBoundMs = 0,
            upperBoundMs = maxTime,
            lowerValueMs = lowerValue,
            upperValueMs = upperValue,
            lowerValueText = lowerValue.formatDebugTimelineFilterTimestamp(),
            upperValueText = upperValue.formatDebugTimelineFilterTimestamp(),
        )
    }

    private fun DebugReportTimelineFilter.Events?.toUiState() = DebugReportEventFilterUiState(
        checkboxState = this?.filterAll != true,
        filteredIds = this?.filteredIds.orEmpty(),
    )
}
