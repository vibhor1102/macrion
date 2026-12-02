/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.data

import android.graphics.Rect
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionState
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenConditionDeletionTest {
    private val scenario = Scenario(Identifier(databaseId = 1), "Scenario", 600)
    private val eventId = Identifier(databaseId = 2)
    private val removed = condition(id = 3, priority = 0)
    private val retained = condition(id = 4, priority = 1)
    private val click = Click(
        Identifier(databaseId = 5), eventId, "Click", priority = 0, pressDuration = 10,
        positionType = Click.PositionType.ON_DETECTED_CONDITION, clickOnConditionId = removed.id,
    )
    private val gesture = SplitAction(
        Identifier(databaseId = 6), eventId, "Multi-touch", priority = 1,
        subActions = listOf(
            click.copy(id = Identifier(databaseId = 7)),
            click.copy(id = Identifier(databaseId = 8), clickOnConditionId = retained.id, priority = 1),
        ),
    )
    private val positionCounter = ChangeCounter(
        Identifier(databaseId = 9), eventId, "Read position", priority = 2,
        counterName = "X", operation = ChangeCounter.OperationType.SET,
        operationValue = CounterOperationValue.ConditionPosition(removed.id, ConditionCoordinate.CENTER_X),
    )
    private val wait = Pause(Identifier(databaseId = 10), eventId, "Wait", priority = 3, pauseDuration = 1)

    @Test
    fun andDeletionWarnsAndRemovesActionsThatRequireTheCondition() {
        val editor = openEvent(AND, listOf(click, gesture, positionCounter, wait))
        val conditions = checkNotNull(editor.currentEventEditor.value).conditionsEditor
        conditions.startItemEdition(removed)

        assertTrue(EditionState(editor).isEditedConditionRequiredByAction())
        conditions.deleteEditedItem()

        assertEquals(listOf(wait.copy(priority = 0)), editor.currentEventEditor.value?.editedItem?.value?.actions)
        assertEquals(listOf(retained.copy(priority = 0)), editor.currentEventEditor.value?.editedItem?.value?.conditions)
    }

    @Test
    fun orDeletionWarnsForTheCounterAndKeepsTheGestureWithItsSurvivingTargets() {
        val editor = openEvent(OR, listOf(gesture.copy(priority = 0), positionCounter.copy(priority = 1)))
        val conditions = checkNotNull(editor.currentEventEditor.value).conditionsEditor
        conditions.startItemEdition(removed)

        assertTrue(EditionState(editor).isEditedConditionRequiredByAction())
        conditions.deleteEditedItem()

        val survivingGesture = editor.currentEventEditor.value?.editedItem?.value?.actions?.single() as SplitAction
        assertEquals(listOf(null, retained.id), survivingGesture.subActions.map { (it as Click).clickOnConditionId })
    }

    @Test
    fun reorderingConditionsDoesNotChangeAnOrClickOrTriggerTheDeleteWarning() {
        val editor = openEvent(OR, listOf(click))
        editor.reorderScreenConditions(checkNotNull(editor.currentEventDraft), listOf(retained.id, removed.id))
        val conditions = checkNotNull(editor.currentEventEditor.value).conditionsEditor
        conditions.startItemEdition(removed)

        assertFalse(EditionState(editor).isEditedConditionRequiredByAction())
        assertEquals(listOf(click), editor.currentEventEditor.value?.editedItem?.value?.actions)

        conditions.deleteEditedItem()
        assertEquals(listOf(click.copy(clickOnConditionId = null)), editor.currentEventEditor.value?.editedItem?.value?.actions)
    }

    private fun openEvent(operator: Int, actions: List<Action>): ScenarioEditor {
        val event = ScreenEvent(
            eventId, scenario.id, "Event", operator, actions, listOf(removed, retained),
            priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        return ScenarioEditor().apply {
            startEdition(scenario, listOf(event), emptyList(), emptyList())
            startEventEdition(event)
        }
    }

    private fun condition(id: Long, priority: Int) = ScreenCondition.Color(
        Identifier(databaseId = id), eventId, "Condition", threshold = 0, shouldBeDetected = true,
        priority = priority, color = 0, detectionArea = mockk<Rect>(),
    )
}
