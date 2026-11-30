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

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.findWithId

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject


@OptIn(ExperimentalCoroutinesApi::class)
class DebugReportEventOccurrenceDetailsViewModel @Inject constructor(
    private val smartRepository: IRepository,
) : ViewModel() {


    private data class Request(val scenarioId: Long, val occurrence: DebugReportEventOccurrence)

    private val request = MutableStateFlow<Request?>(null)

    val uiState = request.flatMapLatest { current ->
        flow<DebugReportEventOccurrenceUiState> {
            if (current == null) return@flow
            val events = when (current.occurrence) {
                is DebugReportEventOccurrence.ScreenEvent -> smartRepository.getScreenEvents(current.scenarioId)
                is DebugReportEventOccurrence.TriggerEvent -> smartRepository.getTriggerEvents(current.scenarioId)
            }
            val event = events.findWithId(current.occurrence.eventId)
            emit(event?.let { DebugReportEventOccurrenceUiState.Available(it) }
                ?: DebugReportEventOccurrenceUiState.Unavailable)
        }.onStart {
            emit(DebugReportEventOccurrenceUiState.Loading)
        }.catch { error ->
            Log.w("DebugOccurrenceDetails", "Could not load event details", error)
            emit(DebugReportEventOccurrenceUiState.Unavailable)
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, DebugReportEventOccurrenceUiState.Loading)

    fun setOccurrence(scenarioId: Long, occurrence: DebugReportEventOccurrence) {
        request.value = Request(scenarioId, occurrence)
    }
}
