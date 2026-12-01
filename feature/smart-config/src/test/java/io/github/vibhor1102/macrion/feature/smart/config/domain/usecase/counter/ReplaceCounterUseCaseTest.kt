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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.counter

import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.PositionCounters
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ReplaceCounterUseCaseTest {
    private val editionState = mockk<IEditionState>()
    private val repository = mockk<EditionRepository>(relaxed = true) {
        every { editionState } returns this@ReplaceCounterUseCaseTest.editionState
    }
    private val useCase = ReplaceCounterUseCase(repository)

    @Test
    fun replacesAllActionReferencesInOneEventUpdate() {
        val oldValue = CounterOperationValue.Counter(FROM_COUNTER_NAME)
        val newValue = CounterOperationValue.Counter(TO_COUNTER_NAME)
        val write = changeCounterAction(FROM_COUNTER_NAME)
        val read = changeCounterAction("other", oldValue).copy(id = Identifier(databaseId = 10))
        val readAndWrite = changeCounterAction(FROM_COUNTER_NAME, oldValue).copy(id = Identifier(databaseId = 11))
        val notification = notificationAction("Score: {$FROM_COUNTER_NAME}")
        val text = setTextAction("Value: {$FROM_COUNTER_NAME} {$FROM_COUNTER_NAME}")
        val source = trigger(actions = listOf(write, read, readAndWrite, notification, text))
        every { editionState.getAllEditedEvents() } returns listOf(source)

        useCase(FROM_COUNTER, TO_COUNTER)

        val expected = source.copy(actions = listOf(
            write.copy(counterName = TO_COUNTER_NAME),
            read.copy(operationValue = newValue),
            readAndWrite.copy(counterName = TO_COUNTER_NAME, operationValue = newValue),
            notification.copy(messageText = "Score: {$TO_COUNTER_NAME}"),
            text.copy(text = "Value: {$TO_COUNTER_NAME} {$TO_COUNTER_NAME}"),
        ))
        verify(exactly = 1) { repository.replaceEventReferences(listOf(expected)) }
        verify(exactly = 0) { repository.startEventEdition(any()) }
    }

    @Test
    fun rewritesTheMatchingConditionsInBothEventTypes() {
        val oldValue = CounterOperationValue.Counter(FROM_COUNTER_NAME)
        val newValue = CounterOperationValue.Counter(TO_COUNTER_NAME)
        val threshold = counterReachedCondition("other", oldValue)
        val reached = counterReachedCondition(FROM_COUNTER_NAME).copy(id = Identifier(databaseId = 10))
        val number = numberCondition(oldValue)
        val screen = ScreenEvent(
            id = Identifier(databaseId = 3), scenarioId = FROM_COUNTER.scenarioId, name = "Screen",
            conditionOperator = AND, priority = 4, keepDetecting = false, cooldownMs = 0,
            conditions = listOf(number),
        )
        val trigger = trigger(conditions = listOf(reached, threshold))
        every { editionState.getAllEditedEvents() } returns listOf(screen, trigger)

        useCase(FROM_COUNTER, TO_COUNTER)

        verify(exactly = 1) {
            repository.replaceEventReferences(listOf(
                screen.copy(conditions = listOf(number.copy(counterValue = newValue))),
                trigger.copy(conditions = listOf(
                    reached.copy(counterName = TO_COUNTER_NAME),
                    threshold.copy(counterValue = newValue),
                )),
            ))
        }
    }

    @Test
    fun rewritesAxesInsideCombinedGestures() {
        val child = Click(
            Identifier(databaseId = 2), Identifier(databaseId = 1), "Remembered", 0, 100,
            Click.PositionType.USER_SELECTED, positionCounters = PositionCounters(FROM_COUNTER_NAME, "Other"),
        )
        val group = SplitAction(
            Identifier(databaseId = 3), child.eventId, "Group", 0,
            listOf(child, child.copy(id = Identifier(databaseId = 4))),
        )
        val source = trigger(actions = listOf(group))
        every { editionState.getAllEditedEvents() } returns listOf(source)

        useCase(FROM_COUNTER, TO_COUNTER)

        val newChildren = group.subActions.map { (it as Click).copy(positionCounters = PositionCounters(TO_COUNTER_NAME, "Other")) }
        verify { repository.replaceEventReferences(listOf(source.copy(actions = listOf(group.copy(subActions = newChildren))))) }
    }

    @Test
    fun leavesUnrelatedEventsAndEmptyScenariosAlone() {
        val unrelated = trigger(
            actions = listOf(changeCounterAction("other"), notificationAction("No counter here")),
            conditions = listOf(counterReachedCondition("other")),
        )
        every { editionState.getAllEditedEvents() } returns listOf(unrelated) andThen emptyList()

        repeat(2) { useCase(FROM_COUNTER, TO_COUNTER) }

        verify(exactly = 0) { repository.replaceEventReferences(any()) }
    }

    private fun trigger(
        actions: List<Action> = emptyList(),
        conditions: List<TriggerCondition> = emptyList(),
    ) = TriggerEvent(Identifier(databaseId = 1), FROM_COUNTER.scenarioId, "Trigger", AND, actions, conditions)

    private fun counterReachedCondition(
        counterName: String,
        counterValue: CounterOperationValue = CounterOperationValue.Number(5.0),
    ): TriggerCondition.OnCounterCountReached = TriggerCondition.OnCounterCountReached(
        id = Identifier(databaseId = 1L),
        eventId = Identifier(databaseId = 1L),
        name = "Counter reached",
        counterName = counterName,
        comparisonOperation = ComparisonOperation.EQUALS,
        counterValue = counterValue,
    )

    private fun numberCondition(
        counterValue: CounterOperationValue,
    ): ScreenCondition.Number = ScreenCondition.Number(
        id = Identifier(databaseId = 1L),
        eventId = Identifier(databaseId = 1L),
        name = "Number condition",
        threshold = 0,
        shouldBeDetected = true,
        priority = 0,
        detectionArea = Rect(0, 0, 100, 100),
        comparisonOperation = ComparisonOperation.EQUALS,
        counterValue = counterValue,
    )

    private fun changeCounterAction(
        counterName: String,
        operationValue: CounterOperationValue = CounterOperationValue.Number(1.0),
    ): ChangeCounter = ChangeCounter(
        id = Identifier(databaseId = 1L),
        eventId = Identifier(databaseId = 1L),
        name = "Change $counterName",
        priority = 0,
        counterName = counterName,
        operation = ChangeCounter.OperationType.ADD,
        operationValue = operationValue,
    )

    private fun notificationAction(messageText: String): Notification = Notification(
        id = Identifier(databaseId = 2L),
        eventId = Identifier(databaseId = 1L),
        name = "Notification",
        priority = 0,
        messageText = messageText,
        channelImportance = 3,
    )

    private fun setTextAction(text: String): SetText = SetText(
        id = Identifier(databaseId = 3L),
        eventId = Identifier(databaseId = 1L),
        name = "SetText",
        priority = 0,
        text = text,
        validateInput = false,
    )

    // endregion

    private companion object {
        const val FROM_COUNTER_NAME = "fromCounter"
        const val TO_COUNTER_NAME = "toCounter"

        val FROM_COUNTER = Counter(
            counterName = FROM_COUNTER_NAME,
            defaultValue = 0.0,
            scenarioId = Identifier(databaseId = 1L),
        )
        val TO_COUNTER = Counter(
            counterName = TO_COUNTER_NAME,
            defaultValue = 0.0,
            scenarioId = Identifier(databaseId = 1L),
        )
    }
}
