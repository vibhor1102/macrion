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
package io.github.vibhor1102.macrion.feature.smart.config.data

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.data.events.EventsEditor
import io.github.vibhor1102.macrion.feature.smart.config.data.events.ScreenEventsEditor
import io.github.vibhor1102.macrion.feature.smart.config.data.events.TriggerEventsEditor
import io.github.vibhor1102.macrion.feature.smart.config.data.incremental.EditorProjectionSnapshot
import io.github.vibhor1102.macrion.feature.smart.config.data.incremental.IncrementalEditorSession
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedElementState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

@OptIn(ExperimentalCoroutinesApi::class)
internal class ScenarioEditor(
    useIncrementalProjection: Boolean = false,
) {

    /** Optional incremental view projection controller (opt-in; null when disabled). */
    private var incrementalSession: IncrementalEditorSession? =
        if (useIncrementalProjection) IncrementalEditorSession() else null
    private val _projectionSnapshot: MutableStateFlow<EditorProjectionSnapshot?> = MutableStateFlow(null)
    val projectionSnapshot: StateFlow<EditorProjectionSnapshot?> = _projectionSnapshot

    /** Enables or disables the opt-in incremental editor projection without changing defaults. */
    fun setIncrementalProjectionEnabled(enabled: Boolean) {
        if (enabled && incrementalSession == null) {
            incrementalSession = IncrementalEditorSession()
            val scenario = _editedScenario.value
            if (scenario != null) {
                _projectionSnapshot.value = incrementalSession?.load(
                    scenario = scenario,
                    screenEvents = imageEventsEditor.editedList.value ?: emptyList(),
                    triggerEvents = triggerEventsEditor.editedList.value ?: emptyList(),
                )
            }
        } else if (!enabled) {
            incrementalSession?.clear()
            incrementalSession = null
            _projectionSnapshot.value = null
        }
    }

    /** Identity of one open event draft, including when the same saved event is reopened. */
    class EventDraft

    class ScenarioDraft

    var currentScenarioDraft: ScenarioDraft? = null
        private set

    var currentEventDraft: EventDraft? = null
        private set

    private val referenceScenario: MutableStateFlow<Scenario?> = MutableStateFlow(null)
    private val _editedScenario: MutableStateFlow<Scenario?> = MutableStateFlow(null)

    private val _currentEventEditor: MutableStateFlow<EventsEditor<Event, Condition>?> = MutableStateFlow(null)

    val editedScenario: StateFlow<Scenario?> = _editedScenario
    val editedScenarioState: Flow<EditedElementState<Scenario>> = combine(referenceScenario, _editedScenario) { ref, edit ->
        val hasChanged =
            if (ref == null || edit == null) false
            else ref != edit

        val canBeSaved = edit != null && edit.name.isNotBlank()

        EditedElementState(edit, hasChanged, canBeSaved)
    }

    private val imageEventsEditor = ScreenEventsEditor(::deleteAllReferencesToEvent, editedScenario)
    private val triggerEventsEditor = TriggerEventsEditor(::deleteAllReferencesToEvent, editedScenario)
    private val counterListEditor = CountersEditor()

    val currentEventEditor: StateFlow<EventsEditor<Event, Condition>?> = _currentEventEditor

    val allEditedCounters: StateFlow<List<Counter>?> = counterListEditor.editedList
    val editedCountersListState: Flow<EditedListState<Counter>> = counterListEditor.listState

    val allEditedEvents: Flow<List<Event>> =
        combine(imageEventsEditor.allEditedItems, triggerEventsEditor.allEditedItems) { imageEvent, triggerEvents ->
            buildList {
                addAll(imageEvent)
                addAll(triggerEvents)
            }
        }

    val editedScreenEventListState: Flow<EditedListState<ScreenEvent>> = imageEventsEditor.listState
    val editedScreenEventState: Flow<EditedElementState<ScreenEvent>> = imageEventsEditor.editedItemState

    val editedTriggerEventListState: Flow<EditedListState<TriggerEvent>> = triggerEventsEditor.listState
    val editedTriggerEventState: Flow<EditedElementState<TriggerEvent>> = triggerEventsEditor.editedItemState


    fun startEdition(scenario: Scenario, screenEvents: List<ScreenEvent>, triggerEvents: List<TriggerEvent>, counters: List<Counter>) {
        currentScenarioDraft = ScenarioDraft()
        referenceScenario.value = scenario
        _editedScenario.value = scenario

        counterListEditor.startEdition(counters)
        imageEventsEditor.startEdition(screenEvents)
        triggerEventsEditor.startEdition(triggerEvents)
        incrementalSession?.let { session ->
            _projectionSnapshot.value = session.load(scenario, screenEvents, triggerEvents)
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun startEventEdition(event: Event): Boolean {
        if (editedScenario.value?.id != event.scenarioId) return false
        val nextEditor = when (event) {
            is ScreenEvent -> imageEventsEditor
            is TriggerEvent -> triggerEventsEditor
        } as EventsEditor<Event, Condition>

        val previousEditor = _currentEventEditor.value
        if (previousEditor === nextEditor && nextEditor.editedItem.value?.id == event.id) return true

        currentEventDraft = null
        previousEditor?.stopItemEdition()
        nextEditor.startItemEdition(event)
        currentEventDraft = EventDraft()
        _currentEventEditor.value = nextEditor
        return true
    }

    fun updateEditedEvent(event: Event) =
        currentEventEditor.value?.updateEditedItem(event)

    fun startConditionEdition(condition: Condition): Boolean {
        val editor = currentEventEditor.value ?: return false
        if (editor.editedItem.value?.id != condition.eventId) return false
        editor.conditionsEditor.startItemEdition(condition)
        return true
    }

    fun replaceEventReferences(events: List<Event>) {
        val screens = events.filterIsInstance<ScreenEvent>()
        val triggers = events.filterIsInstance<TriggerEvent>()
        imageEventsEditor.replaceItems(screens)
        triggerEventsEditor.replaceItems(triggers)
        syncProjectionFromEditors()
    }

    /** Apply the reviewed child lists without replacing the parent's draft fields. */
    fun applyReviewedEventChildren(review: Event): Boolean {
        val editor = currentEventEditor.value ?: return false
        val draft = editor.editedItem.value ?: return false
        if (draft.id != review.id) return false

        if (draft.actions != review.actions) editor.actionsEditor.updateList(review.actions)
        if (draft.conditions != review.conditions) editor.conditionsEditor.updateList(review.conditions)
        return true
    }

    fun reorderActions(draft: EventDraft, order: List<Identifier>) {
        if (currentEventDraft !== draft) return
        currentEventEditor.value?.actionsEditor?.reorderItems(order)
    }

    fun reorderScreenConditions(draft: EventDraft, order: List<Identifier>) {
        if (currentEventDraft !== draft) return
        imageEventsEditor.conditionsEditor.reorderItems(order)
    }

    fun upsertEditedEvent() = preservingFolderPositions {
        currentEventDraft = null
        currentEventEditor.value?.upsertEditedItem()
    }

    fun deleteEditedEvent() = preservingFolderPositions {
        currentEventDraft = null
        currentEventEditor.value?.deleteEditedItem()
    }

    private inline fun preservingFolderPositions(update: () -> Unit) {
        val before = getScreenEvents()
        update()
        val scenario = _editedScenario.value ?: return
        val layout = reconcileEventLayout(before, scenario.folders, getScreenEvents())
        imageEventsEditor.updateList(layout.events)
        val updatedScenario = scenario.copy(folders = layout.folders)
        _editedScenario.value = updatedScenario
        syncProjectionFromEditors(updatedScenario)
    }

    private fun syncProjectionFromEditors(scenario: Scenario? = _editedScenario.value) {
        val session = incrementalSession ?: return
        if (!session.isLoaded()) return
        if (scenario != null && scenario != session.snapshot.scenario) {
            session.updateScenario(scenario)
        }
        imageEventsEditor.editedList.value?.let(session::syncScreenEvents)
        triggerEventsEditor.editedList.value?.let(session::syncTriggerEvents)
        _projectionSnapshot.value = session.snapshot
    }

    fun isReferenced(event: Event): Boolean {
        val snapshot = _projectionSnapshot.value
        if (snapshot != null) return snapshot.isEventReferenced(event.id)
        return getAllEditedEvents().any { other ->
            other.id != event.id && other.actions.any { action ->
                action is ToggleEvent && !action.toggleAll && action.eventToggles.any { it.targetEventId == event.id }
            }
        }
    }

    /** Insert beside the source in the draft. Only screen events persist an execution priority. */
    fun insertDuplicate(source: Event, copy: Event) {
        val scenario = editedScenario.value ?: return
        when (copy) {
            is ScreenEvent -> {
                val events = getScreenEvents()
                val index = events.indexOfFirst { it.id == source.id }
                if (index < 0) return
                val folders = completeFolders(events, scenario.folders).map {
                    if (it.eventIndex > index) it.copy(eventIndex = it.eventIndex + 1) else it
                }
                val updatedEvents = events.toMutableList().apply { add(index + 1, copy) }
                imageEventsEditor.updateList(updatedEvents)
                updateEditedScenario(scenario.copy(folders = folders))
                syncProjectionFromEditors(_editedScenario.value)
            }
            is TriggerEvent -> {
                val events = triggerEventsEditor.editedList.value ?: return
                val index = events.indexOfFirst { it.id == source.id }
                if (index < 0) return
                triggerEventsEditor.updateList(events.toMutableList().apply { add(index + 1, copy) })
                syncProjectionFromEditors(_editedScenario.value)
            }
        }
    }

    fun deleteEvent(event: Event) {
        when (event) {
            is ScreenEvent -> deleteScreenEvents(listOf(event))
            is TriggerEvent -> {
                deleteAllReferencesToEvent(event)
                syncProjectionFromEditors()
            }
        }
    }

    fun deleteScreenEvents(events: List<ScreenEvent>) = preservingFolderPositions {
        events.forEach(::deleteAllReferencesToEvent)
    }

    fun stopEventEdition() {
        currentEventDraft = null
        currentEventEditor.value?.stopItemEdition()
        _currentEventEditor.value = null
    }

    fun stopEdition() {
        currentEventDraft = null
        currentScenarioDraft = null
        imageEventsEditor.stopEdition()
        triggerEventsEditor.stopEdition()
        counterListEditor.stopEdition()
        _currentEventEditor.value = null

        referenceScenario.value = null
        _editedScenario.value = null
        incrementalSession?.clear()
        _projectionSnapshot.value = null
    }

    fun updateEditedScenario(item: Scenario) {
        if (_editedScenario.value?.id != item.id) return
        _editedScenario.value = item
        incrementalSession?.let { session ->
            if (session.isLoaded()) _projectionSnapshot.value = session.updateScenario(item)
        }
    }

    fun getCounter(name: String): Counter? =
        counterListEditor.getCounter(name)

    fun addCounter(item: Counter) {
        counterListEditor.addCounter(item)
    }

    fun updateCounter(item: Counter) {
        counterListEditor.updateCounter(item)
    }

    fun deleteCounter(item: Counter) {
        counterListEditor.deleteEditedCounter(item)
    }

    fun saveCountersEditionAsReference() {
        counterListEditor.saveEditionAsReference()
    }

    fun updateImageEventsOrder(newEvents: List<ScreenEvent>) {
        imageEventsEditor.updateList(newEvents)
        incrementalSession?.let { session ->
            if (session.isLoaded()) {
                _projectionSnapshot.value = session.syncScreenEvents(imageEventsEditor.editedList.value ?: newEvents)
            }
        }
    }

    fun getScreenEvents(): List<ScreenEvent> =
        imageEventsEditor.editedList.value ?: emptyList()

    fun getAllEditedEvents(): List<Event> = buildList {
        imageEventsEditor.editedList.value?.let { addAll(it) }
        triggerEventsEditor.editedList.value?.let { addAll(it) }
    }

    fun getAllEditedCounters(): List<Counter> =
        counterListEditor.editedList.value ?: emptyList()

    fun getEditedImageEventsCount(): Int =
        imageEventsEditor.editedList.value?.size ?: 0

    private fun deleteAllReferencesToEvent(event: Event) {
        imageEventsEditor.deleteAllEventToggleReferencing(event)
        triggerEventsEditor.deleteAllEventToggleReferencing(event)
    }
}
