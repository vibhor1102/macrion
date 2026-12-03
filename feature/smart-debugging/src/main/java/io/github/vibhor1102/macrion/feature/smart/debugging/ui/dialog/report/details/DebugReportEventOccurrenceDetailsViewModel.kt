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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.observeReportContents

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject


class DebugReportEventOccurrenceDetailsViewModel @Inject constructor(
    private val smartRepository: IRepository,
) : ViewModel() {

    private data class Request(val scenarioId: Long, val eventId: Long, val isScreenEvent: Boolean)

    private val request = MutableStateFlow<Request?>(null)

    val uiState = request.filterNotNull()
        .observeReportContents(DebugReportEventOccurrenceUiState.Unavailable) { current ->
            flow<DebugReportEventOccurrenceUiState> {
                emit(DebugReportEventOccurrenceUiState.Loading)
                val event = smartRepository.getEvent(current.scenarioId, current.eventId)
                    ?.takeIf { (it is ScreenEvent) == current.isScreenEvent }
                emit(event?.let { DebugReportEventOccurrenceUiState.Available(it) }
                    ?: DebugReportEventOccurrenceUiState.Unavailable)
            }
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            DebugReportEventOccurrenceUiState.Loading,
        )

    fun setOccurrence(scenarioId: Long, occurrence: DebugReportEventOccurrence) {
        request.value = Request(scenarioId, occurrence.eventId, occurrence is DebugReportEventOccurrence.ScreenEvent)
    }
}
