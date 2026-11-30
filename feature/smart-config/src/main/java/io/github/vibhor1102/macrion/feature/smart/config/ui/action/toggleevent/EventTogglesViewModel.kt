/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.toggleevent

import android.content.Context
import androidx.lifecycle.ViewModel

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject

class EventTogglesViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    private data class Selection(
        val originalToggleId: Identifier?,
        val type: ToggleEvent.ToggleType?,
    )

    private data class PickerState(
        val actionId: Identifier,
        val parentIsTrigger: Boolean,
        val events: List<Event>,
        val selections: Map<Identifier, Selection>,
    )

    private val pickerState = MutableStateFlow<PickerState?>(null)

    val currentItems: Flow<List<EventTogglesListItem>?> = pickerState.map { state ->
        state ?: return@map null
        val imageEvents = state.events.filterIsInstance<ScreenEvent>().sortedBy { it.priority }
        val triggerEvents = state.events.filterIsInstance<TriggerEvent>()

        buildList {
            fun addSection(title: Int, events: List<Event>) {
                if (events.isEmpty()) return

                add(EventTogglesListItem.Header(context.getString(title)))
                events.forEach { event ->
                    add(EventTogglesListItem.Item(
                        event = event,
                        actionsCount = event.actions.size,
                        conditionsCount = event.conditions.size,
                        toggleState = state.selections.getValue(event.id).type,
                    ))
                }
            }

            if (state.parentIsTrigger) {
                addSection(R.string.list_header_trigger_events, triggerEvents)
                addSection(R.string.list_header_image_events, imageEvents)
            } else {
                addSection(R.string.list_header_image_events, imageEvents)
                addSection(R.string.list_header_trigger_events, triggerEvents)
            }
        }
    }

    fun setDialogArgs(toggleEventAction: ToggleEvent, parentEvent: Event, events: List<Event>) {
        if (pickerState.value != null) return

        val originalToggles = toggleEventAction.eventToggles
        val selections = events.associate { event ->
            val toggle = originalToggles.find { it.targetEventId == event.id }
            event.id to Selection(toggle?.id, toggle?.toggleType)
        }
        pickerState.value = PickerState(toggleEventAction.id, parentEvent is TriggerEvent, events, selections)
    }

    fun changeEventToggleState(eventId: Identifier, newState: ToggleEvent.ToggleType?) {
        pickerState.update { state ->
            val selection = state?.selections?.get(eventId) ?: return@update state
            state.copy(selections = state.selections + (eventId to selection.copy(type = newState)))
        }
    }

    fun getEditedEventToggleList(): List<EventToggle> {
        val state = pickerState.value ?: return emptyList()
        return state.selections.mapNotNull { (eventId, selection) ->
            val type = selection.type ?: return@mapNotNull null
            editionRepository.editedItemsBuilder.createNewEventToggle(
                actionId = state.actionId,
                targetEventId = eventId,
                toggleType = type,
                id = selection.originalToggleId,
            )
        }
    }
}

sealed class EventTogglesListItem {

    data class Header(
        val title: String,
    ) : EventTogglesListItem()

    data class Item(
        val event: Event,
        val actionsCount: Int,
        val conditionsCount: Int,
        val toggleState: ToggleEvent.ToggleType?,
    ) : EventTogglesListItem()
}