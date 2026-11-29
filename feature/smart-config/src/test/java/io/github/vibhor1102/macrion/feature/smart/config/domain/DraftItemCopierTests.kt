/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.domain

import android.graphics.Rect
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.identifier.IdentifierCreator
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DraftItemCopierTests {
    private val copier = DraftItemCopier(
        IdentifierCreator(), IdentifierCreator(), IdentifierCreator(), IdentifierCreator(), IdentifierCreator(),
    )

    @Test
    fun copyingAnIntentPreservesUnsetFieldsAndFollowsTheNewActionId() {
        val actionId = Identifier(databaseId = 12)
        val intent = Intent(
            id = actionId,
            eventId = Identifier(databaseId = 5),
            priority = 0,
            isBroadcast = true,
            extras = listOf(IntentExtra(Identifier(databaseId = 19), actionId, key = null, value = 3)),
        )
        val destinationId = Identifier(tempId = 40)

        val copy = copier.copyAction(intent, destinationId) as Intent

        assertEquals(destinationId, copy.eventId)
        assertNotEquals(actionId, copy.id)
        assertNull(copy.name)
        assertNull(copy.intentAction)
        val extra = copy.extras!!.single()
        assertEquals(copy.id, extra.actionId)
        assertNotEquals(intent.extras!!.single().id, extra.id)
        assertNull(extra.key)
        assertEquals(3, extra.value)
    }

    @Test
    fun eachEventCopyRemapsItsOwnConditionReferencesIncludingCombinedActions() {
        val eventId = Identifier(databaseId = 5)
        val condition = ScreenCondition.Color(
            id = Identifier(databaseId = 8), eventId = eventId, name = "Green", threshold = 4,
            shouldBeDetected = true, priority = 0, color = 0, detectionArea = mockk<Rect>(),
        )
        val click = Click(
            id = Identifier(databaseId = 9), eventId = eventId, name = "Tap", priority = 0,
            pressDuration = 100L, positionType = Click.PositionType.ON_DETECTED_CONDITION,
            clickOnConditionId = condition.id,
        )
        val changeCounter = ChangeCounter(
            id = Identifier(databaseId = 11), eventId = eventId, name = "Remember X", priority = 1,
            counterName = "x", operation = ChangeCounter.OperationType.SET,
            operationValue = CounterOperationValue.ConditionPosition(condition.id, ConditionCoordinate.CENTER_X),
        )
        val source = ScreenEvent(
            id = eventId, scenarioId = Identifier(databaseId = 2), name = "Source",
            conditionOperator = AND, conditions = listOf(condition),
            actions = listOf(
                SplitAction(Identifier(databaseId = 10), eventId, "Group", 0, listOf(click, click.copy(priority = 1))),
                changeCounter,
            ),
            priority = 6, keepDetecting = false, cooldownMs = 0,
        )
        val destination = Identifier(databaseId = 3)

        val first = copier.copyEvent(source, destination) as ScreenEvent
        val second = copier.copyEvent(source, destination) as ScreenEvent

        assertNotEquals(first.id, second.id)
        assertNotEquals(first.conditions.single().id, second.conditions.single().id)
        for (copy in listOf(first, second)) {
            assertEquals(destination, copy.scenarioId)
            assertEquals(source.priority, copy.priority)
            val copiedCondition = copy.conditions.single()
            assertEquals(copy.id, copiedCondition.eventId)
            assertNotEquals(condition.id, copiedCondition.id)
            val combined = copy.actions.first() as SplitAction
            assertEquals(copy.id, combined.eventId)
            assertEquals(2, combined.subActions.map { it.id }.distinct().size)
            for (touch in combined.subActions.filterIsInstance<Click>()) {
                assertEquals(copy.id, touch.eventId)
                assertEquals(copiedCondition.id, touch.clickOnConditionId)
            }
            val counter = copy.actions.last() as ChangeCounter
            assertEquals(CounterOperationValue.ConditionPosition(copiedCondition.id, ConditionCoordinate.CENTER_X), counter.operationValue)
        }

        val standalone = copier.copyAction(click, second.id) as Click
        assertEquals(condition.id, standalone.clickOnConditionId)
    }
}
