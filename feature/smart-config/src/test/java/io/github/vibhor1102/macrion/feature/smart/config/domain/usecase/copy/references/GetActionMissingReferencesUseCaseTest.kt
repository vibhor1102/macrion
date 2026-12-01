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
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.ItemWithMissingReferences
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.MissingCopyReference
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.unreachable.IsActionRelatedToUnreachableItemUseCase

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GetActionMissingReferencesUseCaseTest {

    private val mockEditionState: IEditionState = mockk()
    private val mockEditionRepository: EditionRepository = mockk {
        every { editionState } returns mockEditionState
    }
    private val mockSmartRepository: IRepository = mockk()

    private lateinit var useCase: GetActionMissingReferencesUseCase

    @Before
    fun setUp() {
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        useCase = GetActionMissingReferencesUseCase(mockEditionRepository, mockSmartRepository)
    }

    // region Simple action types — always no missing references

    @Test
    fun `pause action has no missing references`() = runTest {
        val result = references(mockk<Pause>(relaxed = true))
        assertActionItem(result, expectedMissingCount = 0)
    }

    @Test
    fun `swipe action has no missing references`() = runTest {
        val result = references(mockk<Swipe>(relaxed = true))
        assertActionItem(result, expectedMissingCount = 0)
    }

    @Test
    fun `intent action has no missing references`() = runTest {
        val result = references(mockk<Intent>(relaxed = true))
        assertActionItem(result, expectedMissingCount = 0)
    }

    @Test
    fun `system action has no missing references`() = runTest {
        val result = references(mockk<SystemAction>(relaxed = true))
        assertActionItem(result, expectedMissingCount = 0)
    }

    // endregion

    // region ChangeCounter

    @Test
    fun `change counter with reachable counter name and number value has no missing references`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns mockk<Counter>()
        val result = references(changeCounter(COUNTER_NAME, CounterOperationValue.Number(5.0)))
        assertActionItem(result, expectedMissingCount = 0)
    }

    @Test
    fun `change counter with missing counter name has one counter reference`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns null
        val result = references(changeCounter(COUNTER_NAME, CounterOperationValue.Number(5.0)))
        assertActionItem(result, expectedMissingCount = 1)
        assertEquals(MissingCopyReference.CounterReference(COUNTER_NAME), result.missingReferences[0])
    }

    @Test
    fun `change counter with reachable name but missing counter value has one counter reference`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns mockk<Counter>()
        every { mockEditionState.getCounter(COUNTER_VALUE_NAME) } returns null
        val result = references(changeCounter(COUNTER_NAME, CounterOperationValue.Counter(COUNTER_VALUE_NAME)))
        assertActionItem(result, expectedMissingCount = 1)
        assertEquals(MissingCopyReference.CounterReference(COUNTER_VALUE_NAME), result.missingReferences[0])
    }

    @Test
    fun `change counter with both name and value missing has two counter references`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns null
        every { mockEditionState.getCounter(COUNTER_VALUE_NAME) } returns null
        val result = references(changeCounter(COUNTER_NAME, CounterOperationValue.Counter(COUNTER_VALUE_NAME)))
        assertActionItem(result, expectedMissingCount = 2)
        assertTrue(result.missingReferences.contains(MissingCopyReference.CounterReference(COUNTER_NAME)))
        assertTrue(result.missingReferences.contains(MissingCopyReference.CounterReference(COUNTER_VALUE_NAME)))
    }

    // endregion

    // region Click

    @Test
    fun `click user selected position has no missing references`() = runTest {
        val click = mockk<Click>(relaxed = true) {
            every { positionType } returns Click.PositionType.USER_SELECTED
        }
        assertActionItem(references(click), expectedMissingCount = 0)
    }

    @Test
    fun `click on detected condition with null conditionId has no missing references`() = runTest {
        val click = mockk<Click>(relaxed = true) {
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns null
        }
        assertActionItem(references(click), expectedMissingCount = 0)
    }

    @Test
    fun `click on detected condition with conditionId found in its own edited event has no missing references`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        val condition = mockk<ScreenCondition>(relaxed = true) { every { id } returns conditionId }
        val event = mockk<ScreenEvent>(relaxed = true) {
            every { id } returns EVENT_ID
            every { conditions } returns listOf(condition)
        }
        every { mockEditionState.getAllEditedEvents() } returns listOf(event)

        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        assertActionItem(references(click), expectedMissingCount = 0)
    }

    @Test
    fun `click on detected condition with conditionId found in a different edited event has one screen condition reference`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        val condition = mockk<ScreenCondition>(relaxed = true) { every { id } returns conditionId }
        val otherEvent = mockk<ScreenEvent>(relaxed = true) {
            every { id } returns OTHER_EVENT_ID
            every { conditions } returns listOf(condition)
        }
        every { mockEditionState.getAllEditedEvents() } returns listOf(otherEvent)
        coEvery { mockSmartRepository.getConditionName(conditionId) } returns CONDITION_NAME

        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        val result = references(click)
        assertActionItem(result, expectedMissingCount = 1)
        val ref = result.missingReferences[0] as MissingCopyReference.ScreenConditionReference
        assertEquals(CONDITION_NAME, ref.name)
        assertEquals(conditionId, ref.conditionId)
    }

    @Test
    fun `click on detected condition with conditionId in its own eventsToCopy event has no missing references`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        val condition = mockk<ScreenCondition>(relaxed = true) { every { id } returns conditionId }
        val copyEvent = mockk<ScreenEvent>(relaxed = true) {
            every { id } returns EVENT_ID
            every { conditions } returns listOf(condition)
        }
        every { mockEditionState.getAllEditedEvents() } returns emptyList()

        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        assertActionItem(references(click, eventsToCopy = listOf(copyEvent)), expectedMissingCount = 0)
    }

    @Test
    fun `click on detected condition with conditionId in a different eventsToCopy event has one screen condition reference`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        val condition = mockk<ScreenCondition>(relaxed = true) { every { id } returns conditionId }
        val copyEvent = mockk<ScreenEvent>(relaxed = true) {
            every { id } returns OTHER_EVENT_ID
            every { conditions } returns listOf(condition)
        }
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        coEvery { mockSmartRepository.getConditionName(conditionId) } returns CONDITION_NAME

        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        val result = references(click, eventsToCopy = listOf(copyEvent))
        assertActionItem(result, expectedMissingCount = 1)
        val ref = result.missingReferences[0] as MissingCopyReference.ScreenConditionReference
        assertEquals(CONDITION_NAME, ref.name)
        assertEquals(conditionId, ref.conditionId)
    }

    @Test
    fun `click on detected condition with conditionId not found in repository reports a reference with unknown name`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        coEvery { mockSmartRepository.getConditionName(conditionId) } returns null

        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        val result = references(click)
        assertEquals(
            listOf(MissingCopyReference.ScreenConditionReference("Unknown", conditionId)),
            result.missingReferences,
        )
    }

    @Test
    fun `click on detected condition with conditionId not found but name in repository has one screen condition reference`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        coEvery { mockSmartRepository.getConditionName(conditionId) } returns CONDITION_NAME

        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        val result = references(click)
        assertActionItem(result, expectedMissingCount = 1)
        val ref = result.missingReferences[0] as MissingCopyReference.ScreenConditionReference
        assertEquals(CONDITION_NAME, ref.name)
        assertEquals(conditionId, ref.conditionId)
    }

    // endregion

    // region Notification

    @Test
    fun `notification with no counter references has no missing references`() = runTest {
        assertActionItem(references(notification("Hello world")), expectedMissingCount = 0)
    }

    @Test
    fun `notification with reachable counter reference has no missing references`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns mockk<Counter>()
        assertActionItem(references(notification("Value: {$COUNTER_NAME}")), expectedMissingCount = 0)
    }

    @Test
    fun `notification with missing counter reference has one counter reference`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns null
        val result = references(notification("Value: {$COUNTER_NAME}"))
        assertActionItem(result, expectedMissingCount = 1)
        assertEquals(MissingCopyReference.CounterReference(COUNTER_NAME), result.missingReferences[0])
    }

    // endregion

    // region SetText

    @Test
    fun `set text with no counter references has no missing references`() = runTest {
        assertActionItem(references(setText("Hello world")), expectedMissingCount = 0)
    }

    @Test
    fun `set text with reachable counter reference has no missing references`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns mockk<Counter>()
        assertActionItem(references(setText("Value: {$COUNTER_NAME}")), expectedMissingCount = 0)
    }

    @Test
    fun `set text with missing counter reference has one counter reference`() = runTest {
        every { mockEditionState.getCounter(COUNTER_NAME) } returns null
        val result = references(setText("Value: {$COUNTER_NAME}"))
        assertActionItem(result, expectedMissingCount = 1)
        assertEquals(MissingCopyReference.CounterReference(COUNTER_NAME), result.missingReferences[0])
    }

    // endregion

    // region ToggleEvent

    @Test
    fun `toggle all event has no missing references`() = runTest {
        val action = mockk<ToggleEvent>(relaxed = true) {
            every { toggleAll } returns true
        }
        assertActionItem(references(action), expectedMissingCount = 0)
    }

    @Test
    fun `toggle event with all targets in edited events has no missing references`() = runTest {
        val event = mockk<Event>(relaxed = true) { every { id } returns EVENT_ID }
        every { mockEditionState.getAllEditedEvents() } returns listOf(event)

        val action = toggleEvent(listOf(eventToggle(targetEventId = EVENT_ID)))
        assertActionItem(references(action), expectedMissingCount = 0)
    }

    @Test
    fun `toggle event with target in eventsToCopy has no missing references`() = runTest {
        val copyEvent = mockk<Event>(relaxed = true) { every { id } returns OTHER_EVENT_ID }
        every { mockEditionState.getAllEditedEvents() } returns emptyList()

        val action = toggleEvent(listOf(eventToggle(targetEventId = OTHER_EVENT_ID)))
        assertActionItem(references(action, eventsToCopy = listOf(copyEvent)), expectedMissingCount = 0)
    }

    @Test
    fun `toggle event with target not found in repository has one event toggle reference with unknown name`() = runTest {
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        coEvery { mockSmartRepository.getEventName(OTHER_EVENT_ID) } returns null

        val action = toggleEvent(listOf(eventToggle(targetEventId = OTHER_EVENT_ID)))
        val result = references(action)
        assertActionItem(result, expectedMissingCount = 1)
        assertEquals(MissingCopyReference.EventToggleReference("Unknown"), result.missingReferences[0])
    }

    @Test
    fun `toggle event with target not found but name in repository has one event toggle reference`() = runTest {
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        coEvery { mockSmartRepository.getEventName(OTHER_EVENT_ID) } returns EVENT_NAME

        val action = toggleEvent(listOf(eventToggle(targetEventId = OTHER_EVENT_ID)))
        val result = references(action)
        assertActionItem(result, expectedMissingCount = 1)
        assertEquals(MissingCopyReference.EventToggleReference(EVENT_NAME), result.missingReferences[0])
    }

    @Test
    fun `toggle event with multiple missing targets only reports one event toggle reference`() = runTest {
        val anotherEventId = Identifier(databaseId = 12L)
        every { mockEditionState.getAllEditedEvents() } returns emptyList()
        coEvery { mockSmartRepository.getEventName(OTHER_EVENT_ID) } returns EVENT_NAME
        coEvery { mockSmartRepository.getEventName(anotherEventId) } returns "anotherEvent"

        val action = toggleEvent(listOf(
            eventToggle(targetEventId = OTHER_EVENT_ID),
            eventToggle(targetEventId = anotherEventId),
        ))
        assertActionItem(references(action), expectedMissingCount = 1)
    }

    @Test
    fun `preflight and review both flag a toggle with an unset target`() = runTest {
        val action = toggleEvent(listOf(eventToggle(targetEventId = null)))
        assertEquals(true, IsActionRelatedToUnreachableItemUseCase(mockEditionRepository)(action))
        assertEquals(listOf(MissingCopyReference.EventToggleReference("Unknown")), references(action).missingReferences)
    }

    // endregion

    @Test
    fun `all actions in one review use the same event snapshot`() = runTest {
        val target = mockk<Event> { every { id } returns OTHER_EVENT_ID }
        every { mockEditionState.getAllEditedEvents() } returns listOf(target) andThen emptyList()
        val action = toggleEvent(listOf(eventToggle(targetEventId = OTHER_EVENT_ID)))

        val results = useCase(listOf(action, action.copy(id = Identifier(databaseId = 12L))))

        assertEquals(listOf(emptyList<MissingCopyReference>(), emptyList()), results.map { it.missingReferences })
        verify(exactly = 1) { mockEditionState.getAllEditedEvents() }
    }

    private suspend fun references(action: Action, eventsToCopy: List<Event> = emptyList()) =
        useCase(listOf(action), eventsToCopy).single()

    @Test
    fun `a condition checking for absence cannot supply a required position`() = runTest {
        val conditionId = Identifier(databaseId = 100L)
        val condition = mockk<ScreenCondition> {
            every { id } returns conditionId
            every { shouldBeDetected } returns false
        }
        val andEvent = ScreenEvent(
            id = EVENT_ID, scenarioId = OTHER_EVENT_ID, name = "Event", conditionOperator = AND,
            conditions = listOf(condition), priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        val orEvent = andEvent.copy(conditionOperator = OR)
        val click = mockk<Click>(relaxed = true) {
            every { eventId } returns EVENT_ID
            every { positionType } returns Click.PositionType.ON_DETECTED_CONDITION
            every { clickOnConditionId } returns conditionId
        }
        val counter = changeCounter(
            COUNTER_NAME, CounterOperationValue.ConditionPosition(conditionId, ConditionCoordinate.CENTER_X),
        )
        every { mockEditionState.getCounter(COUNTER_NAME) } returns mockk<Counter>()
        coEvery { mockSmartRepository.getConditionName(conditionId) } returns CONDITION_NAME
        val missing = listOf(MissingCopyReference.ScreenConditionReference(CONDITION_NAME, conditionId))

        assertEquals(missing, references(click, listOf(andEvent)).missingReferences)
        assertEquals(emptyList<MissingCopyReference>(), references(click, listOf(orEvent)).missingReferences)
        assertEquals(missing, references(counter, listOf(orEvent)).missingReferences)
    }

    private fun assertActionItem(result: ItemWithMissingReferences.ActionItem, expectedMissingCount: Int) {
        assertEquals(expectedMissingCount, result.missingReferences.size)
    }

    private fun changeCounter(counterName: String, operationValue: CounterOperationValue) = ChangeCounter(
        id = ACTION_ID,
        eventId = EVENT_ID,
        priority = 0,
        counterName = counterName,
        operation = ChangeCounter.OperationType.SET,
        operationValue = operationValue,
    )

    private fun notification(messageText: String) = Notification(
        id = ACTION_ID,
        eventId = EVENT_ID,
        priority = 0,
        messageText = messageText,
        channelImportance = 3,
    )

    private fun setText(text: String) = SetText(
        id = ACTION_ID,
        eventId = EVENT_ID,
        priority = 0,
        text = text,
        validateInput = false,
    )

    private fun eventToggle(targetEventId: Identifier?) = EventToggle(
        id = Identifier(databaseId = 1L),
        actionId = ACTION_ID,
        targetEventId = targetEventId,
        toggleType = ToggleEvent.ToggleType.ENABLE,
    )

    private fun toggleEvent(toggles: List<EventToggle>) = ToggleEvent(
        id = ACTION_ID,
        eventId = EVENT_ID,
        priority = 0,
        toggleAll = false,
        eventToggles = toggles,
    )

    private companion object {
        val ACTION_ID = Identifier(databaseId = 1L)
        val EVENT_ID = Identifier(databaseId = 10L)
        val OTHER_EVENT_ID = Identifier(databaseId = 11L)
        const val COUNTER_NAME = "myCounter"
        const val COUNTER_VALUE_NAME = "otherCounter"
        const val CONDITION_NAME = "myCondition"
        const val EVENT_NAME = "myEvent"
    }
}
