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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.event

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase.GetDebugOccurrenceAllEventStateUseCase
import io.github.vibhor1102.macrion.feature.smart.debugging.R

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import io.github.vibhor1102.macrion.core.ui.R as UiR

@OptIn(ExperimentalCoroutinesApi::class)
class DebugEventsStateContentViewModel @Inject constructor(
    private val getEventStates: GetDebugOccurrenceAllEventStateUseCase,
) : ViewModel() {

    private val selectedOccurrence = MutableStateFlow<DebugReportOccurrenceSelection?>(null)

    val uiState: StateFlow<DebugEventsStateContentUiState> = selectedOccurrence
        .flatMapLatest { occurrence ->
            if (occurrence == null) return@flatMapLatest flowOf(DebugEventsStateContentUiState.Loading)
            getEventStates(occurrence).map { states ->
                if (states.isEmpty()) DebugEventsStateContentUiState.Empty
                else DebugEventsStateContentUiState.Available(
                    eventsState = buildEventsStateItems(
                        imgItems = states.filterIsInstance<DebugEventOccurrenceEventState.Screen>().toUiItems(),
                        trigItems = states.filterIsInstance<DebugEventOccurrenceEventState.Trigger>().toUiItems(),
                    ),
                )
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = DebugEventsStateContentUiState.Loading,
        )

    fun setOccurrence(occurrence: DebugReportOccurrenceSelection) {
        selectedOccurrence.value = occurrence
    }

    private fun List<DebugEventOccurrenceEventState>.toUiItems(): List<DebugEventStateItem.EventState> =
        map { state ->
            DebugEventStateItem.EventState(
                eventId = state.eventId.toString(),
                eventName = state.eventName,
                isEnabled = state.currentValue,
                haveChanged = state.previousValue != null,
            )
        }

    private fun buildEventsStateItems(
        imgItems: List<DebugEventStateItem>,
        trigItems: List<DebugEventStateItem>,
    ): List<DebugEventStateItem> = buildList {

        if (imgItems.isNotEmpty()) {
            add(getImageEventsHeader())
            addAll(imgItems)
        }

        if (trigItems.isNotEmpty()) {
            add(getTriggerEventsHeader())
            addAll(trigItems)
        }
    }

    private fun getImageEventsHeader(): DebugEventStateItem.Header =
        DebugEventStateItem.Header(
            title = R.string.item_event_state_header_image,
            icon = UiR.drawable.ic_condition,
        )

    private fun getTriggerEventsHeader(): DebugEventStateItem.Header =
        DebugEventStateItem.Header(
            title = R.string.item_event_state_header_trigger,
            icon = UiR.drawable.ic_trigger_event,
        )
}