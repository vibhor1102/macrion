package io.github.vibhor1102.macrion.feature.smart.config.domain

import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor

/** A menu belongs to the scenario and event that opened it, even across image preparation. */
internal class EventListActions(
    val event: Event,
    private val repository: EditionRepository,
    private val editor: ScenarioEditor,
) {
    private val draft = editor.currentScenarioDraft

    fun isCurrent(): Boolean = draft != null && editor.currentScenarioDraft === draft &&
        editor.currentEventDraft == null && event in editor.getAllEditedEvents()

    fun isReferenced(): Boolean = editor.isReferenced(event)

    fun toggleInitialState() {
        if (isCurrent()) editor.replaceEventReferences(listOf(event.copyBase(enabledOnStart = !event.enabledOnStart)))
    }

    fun delete() {
        if (isCurrent()) editor.deleteEvent(event)
    }

    suspend fun duplicate(): Boolean = repository.prepareCopy(event.conditions, ::isCurrent) {
        val names = editor.getAllEditedEvents().mapTo(mutableSetOf()) { it.name }
        val name = generateSequence(2) { it + 1 }.map { "${event.name} ($it)" }.first { it !in names }
        val copy = repository.editedItemsBuilder.copyEvents(listOf(event)).single()
        editor.insertDuplicate(event, copy.copyBase(name = name))
        true
    } ?: false
}
