/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui

import android.content.Context
import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.TimeUnitDropDownItem
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedElementState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.pause.PauseViewModel
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.trigger.timer.TimerReachedConditionViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DurationEditorTests {
    private val eventId = Identifier(databaseId = 1)
    private val childId = Identifier(databaseId = 2)
    private val editionState = mockk<IEditionState>()
    private val repository = mockk<EditionRepository> {
        every { editionState } returns this@DurationEditorTests.editionState
        every { isEditingAction } returns flowOf(true)
        every { isEditingCondition } returns flowOf(true)
    }

    @Test
    fun smartWaitKeepsTypedTextAndRejectsOverflowWithoutRejectingZero() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val initial = Pause(childId, eventId, "Wait", priority = 0, pauseDuration = 2_000)
            val edits = MutableStateFlow<EditedElementState<Action>>(EditedElementState(initial, false, true))
            every { editionState.editedActionState } returns edits
            every { editionState.getEditedAction<Pause>() } answers { edits.value.value as Pause }
            every { repository.updateEditedAction(any()) } answers {
                val action = firstArg<Pause>()
                edits.value = EditedElementState(action, true, action.isComplete())
            }
            val context = mockk<Context>(relaxed = true)
            val model = PauseViewModel(context, repository)
            store.put("wait", model)

            model.setPauseDuration("003")
            assertEquals("003", model.durationInput.first().text)
            assertEquals(3_000L, (edits.value.value as Pause).pauseDuration)

            model.setPauseDuration(Long.MAX_VALUE.toString())
            model.setTimeUnit(TimeUnitDropDownItem.Milliseconds)
            assertEquals(Long.MAX_VALUE.toString(), model.durationInput.first().text)
            assertFalse(model.isValidAction.first())

            model.setPauseDuration("0")
            assertTrue(model.isValidAction.first())
            assertEquals(0L, (edits.value.value as Pause).pauseDuration)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun timerUsesStoredMillisecondsOnUnitChangeAndPreservesAnEmptyInput() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val initial = TriggerCondition.OnTimerReached(childId, eventId, "Timer", 3_500, restartWhenReached = false)
            val edits = MutableStateFlow<EditedElementState<TriggerCondition>>(EditedElementState(initial, false, true))
            every { editionState.editedTriggerConditionState } returns edits
            every { editionState.getEditedCondition<TriggerCondition.OnTimerReached>() } answers {
                edits.value.value as TriggerCondition.OnTimerReached
            }
            every { repository.updateEditedCondition(any()) } answers {
                val condition = firstArg<TriggerCondition.OnTimerReached>()
                edits.value = EditedElementState(condition, true, condition.isComplete())
            }
            val model = TimerReachedConditionViewModel(repository, mockk())
            store.put("timer", model)

            model.setTimeUnit(TimeUnitDropDownItem.Seconds)
            assertEquals("3", model.durationInput.first().text)
            assertEquals(initial, edits.value.value)

            model.setDuration("")
            model.setTimeUnit(TimeUnitDropDownItem.Milliseconds)
            assertEquals("", model.durationInput.first().text)
            assertFalse(model.conditionCanBeSaved.first())

            model.setDuration("03500")
            assertEquals("03500", model.durationInput.first().text)
            assertEquals(initial, edits.value.value)
            assertTrue(model.conditionCanBeSaved.first())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
