/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.data

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioFolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenarioEventDraftTest {
    private val scenario = Scenario(Identifier(databaseId = 1), "Scenario", 600)
    private val screen = ScreenEvent(
        id = Identifier(databaseId = 2),
        scenarioId = scenario.id,
        name = "Screen event",
        conditionOperator = OR,
        priority = 0,
        keepDetecting = false,
        cooldownMs = 0,
    )
    private val trigger = TriggerEvent(Identifier(databaseId = 3), scenario.id, "Trigger", OR)

    @Test
    fun reopeningTheCurrentEventKeepsItsUnsavedFieldsAndAction() {
        val editor = ScenarioEditor().apply { startEdition(scenario, listOf(screen), listOf(trigger), emptyList()) }
        editor.startEventEdition(screen)
        val openDraft = editor.currentEventDraft
        val draft = screen.copy(name = "Unsaved name")
        editor.updateEditedEvent(draft)
        val action = Pause(Identifier(tempId = 10), screen.id, "Unsaved action", priority = 0, pauseDuration = 1)
        checkNotNull(editor.currentEventEditor.value).actionsEditor.startItemEdition(action)

        editor.startEventEdition(screen)

        assertEquals(draft, editor.currentEventEditor.value?.editedItem?.value)
        assertEquals(action, editor.currentEventEditor.value?.actionsEditor?.editedItem?.value)
        assertSame(openDraft, editor.currentEventDraft)
    }

    @Test
    fun changingEventTypeClearsTheOldDraftFromCopyAndPreviewLists() = runTest {
        val editor = ScenarioEditor().apply { startEdition(scenario, listOf(screen), listOf(trigger), emptyList()) }
        editor.startEventEdition(screen)
        editor.updateEditedEvent(screen.copy(name = "Abandoned name"))
        val previous = checkNotNull(editor.currentEventEditor.value)
        previous.actionsEditor.startItemEdition(
            Pause(Identifier(tempId = 10), screen.id, "Abandoned action", priority = 0, pauseDuration = 1),
        )

        editor.startEventEdition(trigger)

        assertNull(previous.editedItem.value)
        assertNull(previous.actionsEditor.editedItem.value)
        assertEquals(listOf(screen, trigger), editor.allEditedEvents.first())
    }

    @Test
    fun aConditionCanOnlyBeOpenedInTheEventItBelongsTo() {
        val replacement = trigger.copy(id = Identifier(databaseId = 4))
        val editor = ScenarioEditor().apply {
            startEdition(scenario, emptyList(), listOf(trigger, replacement), emptyList())
        }
        val original = TriggerCondition.OnTimerReached(
            id = Identifier(tempId = 10), eventId = trigger.id, name = "Timer",
            durationMs = 500, restartWhenReached = false,
        )
        editor.startEventEdition(trigger)
        assertTrue(editor.startConditionEdition(original))

        editor.startEventEdition(replacement)
        val replacementCondition = original.copy(eventId = replacement.id)
        assertTrue(editor.startConditionEdition(replacementCondition))

        assertFalse(editor.startConditionEdition(original))
        assertEquals(replacementCondition, editor.currentEventEditor.value?.conditionsEditor?.editedItem?.value)
    }

    @Test
    fun openingAnotherIntentCannotReapplyThePreviousActionsExtra() {
        val originalActionId = Identifier(databaseId = 11)
        val firstExtra = IntentExtra(Identifier(databaseId = 12), originalActionId, "key", "original")
        val first = Intent(originalActionId, screen.id, priority = 0, isBroadcast = true, extras = listOf(firstExtra))
        val second = first.copy(id = Identifier(databaseId = 13), priority = 1, extras = emptyList())
        val editor = ActionsEditor<Any>({}, MutableStateFlow(null)).apply {
            startEdition(listOf<Action>(first, second))
        }
        editor.startItemEdition(first)
        editor.intentExtraEditor.startItemEdition(firstExtra)
        editor.intentExtraEditor.updateEditedItem(firstExtra.copy(value = "abandoned"))

        editor.startItemEdition(second)
        editor.intentExtraEditor.upsertEditedItem()

        assertNull(editor.intentExtraEditor.editedItem.value)
        assertEquals(second, editor.editedItem.value)
    }

    @Test
    fun normalizingLegacyPrioritiesPublishesAnEditWithoutChangingTheOriginalEvent() = runTest {
        val originalAction = Pause(Identifier(databaseId = 8), screen.id, "Wait", priority = 9, pauseDuration = 1)
        val originalEvent = screen.copy(actions = listOf(originalAction))
        val editor = ScenarioEditor().apply {
            startEdition(scenario, listOf(originalEvent), emptyList(), emptyList())
        }
        editor.startEventEdition(originalEvent)

        editor.reorderActions(checkNotNull(editor.currentEventDraft), listOf(originalAction.id))

        val draft = editor.editedScreenEventState.first()
        assertTrue(draft.hasChanged)
        assertEquals(0, draft.value?.actions?.single()?.priority)
        assertEquals(9, originalEvent.actions.single().priority)
        editor.stopEventEdition()
        assertEquals(9, editor.getScreenEvents().single().actions.single().priority)
    }

    @Test
    fun anOldOrderCannotReorderAReopenedEventWithTheSameActions() {
        val first = Pause(Identifier(databaseId = 8), screen.id, "First", priority = 0, pauseDuration = 1)
        val second = first.copy(id = Identifier(databaseId = 9), priority = 1)
        val original = screen.copy(actions = listOf(first, second))
        val editor = ScenarioEditor().apply {
            startEdition(scenario, listOf(original), emptyList(), emptyList())
            startEventEdition(original)
        }
        val oldDraft = checkNotNull(editor.currentEventDraft)
        val reversed = listOf(second.id, first.id)

        editor.stopEventEdition()
        editor.startEventEdition(original)
        val newDraft = checkNotNull(editor.currentEventDraft)
        assertNotSame(oldDraft, newDraft)
        editor.reorderActions(oldDraft, reversed)
        assertEquals(listOf(first, second), editor.currentEventEditor.value?.editedItem?.value?.actions)

        editor.reorderActions(newDraft, reversed)
        assertEquals(
            listOf(second.copy(priority = 0), first.copy(priority = 1)),
            editor.currentEventEditor.value?.editedItem?.value?.actions,
        )
    }

    @Test
    fun aStaleScenarioOrEventCannotReplaceTheCurrentDraft() {
        val replacement = scenario.copy(id = Identifier(databaseId = 30))
        val currentEvent = screen.copy(scenarioId = replacement.id)
        val editor = ScenarioEditor().apply {
            startEdition(replacement, listOf(currentEvent), emptyList(), emptyList())
            startEventEdition(currentEvent)
        }
        val currentDraft = editor.currentEventDraft

        editor.updateEditedScenario(scenario)
        editor.startEventEdition(screen)

        assertEquals(replacement, editor.editedScenario.value)
        assertSame(currentDraft, editor.currentEventDraft)
        assertEquals(currentEvent, editor.currentEventEditor.value?.editedItem?.value)
    }

    @Test
    fun rewritingEventReferencesKeepsExistingPrioritiesAndFolderPositions() {
        val original = screen.copy(priority = 4, folder = "Folder")
        val scenarioWithFolder = scenario.copy(folders = listOf(ScenarioFolder("Folder", 0)))
        val editor = ScenarioEditor().apply {
            startEdition(scenarioWithFolder, listOf(original), listOf(trigger), emptyList())
        }
        val updated = original.copy(actions = listOf(
            Pause(Identifier(databaseId = 8), screen.id, "Wait", priority = 7, pauseDuration = 1),
        ))

        editor.replaceEventReferences(listOf(updated, trigger.copy(id = Identifier(tempId = 20))))

        assertEquals(listOf(updated, trigger), editor.getAllEditedEvents())
        assertEquals(4, editor.getScreenEvents().single().priority)
        assertEquals(scenarioWithFolder.folders, editor.editedScenario.value?.folders)
        assertNull(editor.currentEventEditor.value)
    }
}
