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
package io.github.vibhor1102.macrion.feature.smart.config.ui.copy.event

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.GetScreenEventsForCopyUseCase
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.GetTriggerEventsForCopyUseCase
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.EventsForCopy
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.unreachable.IsEventRelatedToUnreachableItemUseCase
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.event.toUiImageEvent
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.event.toUiTriggerEvent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import kotlin.collections.forEach


/** View model for the [EventCopyDialog]. */
@OptIn(ExperimentalCoroutinesApi::class)
class EventCopyViewModel @Inject constructor(
    getScreenEventsForCopyUseCase: GetScreenEventsForCopyUseCase,
    getTriggerEventsForCopyUseCase: GetTriggerEventsForCopyUseCase,
    private val isEventRelatedToUnreachableItemUseCase: IsEventRelatedToUnreachableItemUseCase,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    private val requestTriggerEvents: MutableStateFlow<Boolean?> = MutableStateFlow(null)

    private val searchQuery = MutableStateFlow<String?>(null)
    private val checkedForCopy: MutableStateFlow<Set<Identifier>> = MutableStateFlow(emptySet())

    private val eventsToCopy: Flow<EventsForCopy<out Event>> = requestTriggerEvents
        .flatMapLatest { isRequestingTriggerEvents ->
            if (isRequestingTriggerEvents == true) getTriggerEventsForCopyUseCase()
            else getScreenEventsForCopyUseCase()
        }

    private val allCopyItems: Flow<List<EventCopyItem>> =
        combine(eventsToCopy, checkedForCopy) { events, checked ->
            buildList {
                if (events.thisScenario.isNotEmpty()) {
                    add(EventCopyItem.Header(R.string.list_header_copy_event_this))
                    addAll(events.thisScenario.toCopyItems(checked).sortedBy { it.name })
                }
                if (events.otherScenario.isNotEmpty()) {
                    add(EventCopyItem.Header(R.string.list_header_copy_event_all))
                    addAll(events.otherScenario.toCopyItems(checked).sortedBy { it.name })
                }
            }
        }

    val uiState: StateFlow<List<EventCopyItem>?> = allCopyItems
        .combine(searchQuery) { allItems, query ->
            if (query.isNullOrEmpty()) allItems
            else allItems
                .filterIsInstance<EventCopyItem.EventItem>()
                .filter { item -> item.name.contains(query, true) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3_000), null)


    fun setCopyListType(triggerEvents: Boolean) {
        requestTriggerEvents.update { triggerEvents }
    }

    fun toggleCheckedForCopy(id: Identifier) {
        checkedForCopy.update { selected ->
            if (id in selected) selected - id else selected + id
        }
    }

    fun updateSearchQuery(query: String?) {
        searchQuery.update { query }
    }

    internal val currentScenarioDraft: ScenarioEditor.ScenarioDraft? get() = editionRepository.currentScenarioDraft

    internal suspend fun getEventsCopy(draft: ScenarioEditor.ScenarioDraft): List<Event>? {
        val selected = uiState.value?.mapNotNull { item ->
            if (item !is EventCopyItem.EventItem || !item.checked) return@mapNotNull null
            item.uiEvent.event
        }.orEmpty()
        if (selected.isEmpty()) return emptyList()

        return editionRepository.prepareCopy(selected.flatMap { it.conditions }, { currentScenarioDraft === draft }) {
            editionRepository.editedItemsBuilder.copyEvents(selected)
        }
    }


    fun eventsCopyShouldWarnUser(copyEvents: List<Event>): Boolean {
        copyEvents.forEach { event ->
            if (isEventRelatedToUnreachableItemUseCase(event, copyEvents)) return true
        }

        return false
    }

    internal fun saveCopyEvents(draft: ScenarioEditor.ScenarioDraft, eventCopies: List<Event>): Boolean {
        if (currentScenarioDraft !== draft) return false
        eventCopies.forEach { event ->
            if (editionRepository.startEventEdition(event)) editionRepository.upsertEditedEvent()
        }
        return true
    }

    private fun List<Event>.toCopyItems(checked: Set<Identifier>): List<EventCopyItem.EventItem> = map { event ->
        when (event) {
            is ScreenEvent -> EventCopyItem.EventItem.Image(
                name = event.name,
                uiEvent = event.toUiImageEvent(inError = !event.isComplete()),
                actionsIcons = event.actions.map { it.getIconRes() },
                checked = checked.contains(event.id),
            )

            is TriggerEvent -> EventCopyItem.EventItem.Trigger(
                name = event.name,
                uiEvent = event.toUiTriggerEvent(inError = !event.isComplete()),
                checked = checked.contains(event.id),
            )
        }
    }
}
