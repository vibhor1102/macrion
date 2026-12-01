/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.references

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.MissingCopyReference


import io.mockk.every
import io.mockk.mockk

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ReplaceMissingScreenConditionReferenceUseCaseTest {

    private lateinit var useCase: ReplaceMissingScreenConditionReferenceUseCase

    @Before
    fun setUp() {
        useCase = ReplaceMissingScreenConditionReferenceUseCase()
    }

    @Test
    fun `replace click condition id with replacement condition id`() {
        val oldConditionId = Identifier(databaseId = 100L)
        val replacementConditionId = Identifier(databaseId = 200L)
        val click = click(clickOnConditionId = oldConditionId)
        val event = triggerEventWithActions(listOf(click))
        val missingRef = MissingCopyReference.ScreenConditionReference("Old Condition", conditionId = oldConditionId)
        val replacement = mockk<ScreenCondition.Image>(relaxed = true) {
            every { id } returns replacementConditionId
        }

        val result = useCase(event, click.id, missingRef, replacement) as TriggerEvent
        val updatedClick = result.actions[0] as Click
        assertEquals(replacementConditionId, updatedClick.clickOnConditionId)
    }

    @Test
    fun `non-click action returns unchanged event`() {
        val pause = mockk<Pause>(relaxed = true)
        val event = triggerEventWithActions(listOf(pause))
        val missingRef = MissingCopyReference.ScreenConditionReference("Old Condition", conditionId = Identifier(databaseId = 100L))
        val replacement = mockk<ScreenCondition.Image>(relaxed = true)

        val result = useCase(event, pause.id, missingRef, replacement)
        assertEquals(event, result)
    }

    @Test
    fun `click with non-matching condition id returns unchanged event`() {
        val clickConditionId = Identifier(databaseId = 100L)
        val differentConditionId = Identifier(databaseId = 999L)
        val click = click(clickOnConditionId = clickConditionId)
        val event = triggerEventWithActions(listOf(click))
        val missingRef = MissingCopyReference.ScreenConditionReference("Other Condition", conditionId = differentConditionId)
        val replacement = mockk<ScreenCondition.Image>(relaxed = true)

        val result = useCase(event, click.id, missingRef, replacement)
        assertEquals(event, result)
    }

    @Test
    fun `action not found in event returns unchanged event`() {
        val conditionId = Identifier(databaseId = 100L)
        val click = click(clickOnConditionId = conditionId)
        val otherClick = click.copy(id = Identifier(tempId = ACTION_ID.databaseId))
        val event = triggerEventWithActions(listOf(otherClick))
        val missingRef = MissingCopyReference.ScreenConditionReference("Old Condition", conditionId = conditionId)
        val replacement = mockk<ScreenCondition.Image>(relaxed = true) {
            every { id } returns Identifier(databaseId = 200L)
        }

        val result = useCase(event, click.id, missingRef, replacement)
        assertEquals(event, result)
    }

    @Test
    fun `action position in event is preserved after replacement`() {
        val pause = mockk<Pause>(relaxed = true)
        val conditionId = Identifier(databaseId = 100L)
        val replacementConditionId = Identifier(databaseId = 200L)
        val click = click(clickOnConditionId = conditionId)
        val event = triggerEventWithActions(listOf(pause, click))
        val missingRef = MissingCopyReference.ScreenConditionReference("Old Condition", conditionId = conditionId)
        val replacement = mockk<ScreenCondition.Image>(relaxed = true) {
            every { id } returns replacementConditionId
        }

        val result = useCase(event, click.id, missingRef, replacement) as TriggerEvent
        assertEquals(pause, result.actions[0])
        val updatedClick = result.actions[1] as Click
        assertEquals(replacementConditionId, updatedClick.clickOnConditionId)
    }

    @Test
    fun `repairing a second condition on a gesture preserves the first repair`() {
        val oldFirst = Identifier(databaseId = 100L)
        val oldSecond = Identifier(databaseId = 101L)
        val newFirst = Identifier(tempId = 1L)
        val newSecond = Identifier(tempId = 2L)
        val firstClick = click(oldFirst)
        val secondClick = click(oldSecond).copy(id = Identifier(databaseId = 2L))
        val gesture = SplitAction(
            id = Identifier(databaseId = 3L), eventId = EVENT_ID, priority = 0,
            subActions = listOf(firstClick, secondClick),
        )
        val source = triggerEventWithActions(listOf(gesture))
        val firstReplacement = mockk<ScreenCondition.Image> { every { id } returns newFirst }
        val secondReplacement = mockk<ScreenCondition.Image> { every { id } returns newSecond }

        val first = useCase(source, gesture.id, MissingCopyReference.ScreenConditionReference("First", oldFirst), firstReplacement)
        val result = useCase(first, gesture.id, MissingCopyReference.ScreenConditionReference("Second", oldSecond), secondReplacement)

        val updated = result.actions.single() as SplitAction
        assertEquals(listOf(newFirst, newSecond), updated.subActions.map { (it as Click).clickOnConditionId })
    }

    private fun triggerEventWithActions(actions: List<io.github.vibhor1102.macrion.core.domain.model.action.Action>) = TriggerEvent(
        id = EVENT_ID,
        scenarioId = SCENARIO_ID,
        name = "test event",
        conditionOperator = AND,
        actions = actions,
        conditions = emptyList(),
    )

    private fun click(clickOnConditionId: Identifier?) = Click(
        id = ACTION_ID,
        eventId = EVENT_ID,
        priority = 0,
        positionType = Click.PositionType.ON_DETECTED_CONDITION,
        clickOnConditionId = clickOnConditionId,
        pressDuration = 100L,
    )

    private companion object {
        val ACTION_ID = Identifier(databaseId = 1L)
        val EVENT_ID = Identifier(databaseId = 10L)
        val SCENARIO_ID = Identifier(databaseId = 20L)
    }
}
