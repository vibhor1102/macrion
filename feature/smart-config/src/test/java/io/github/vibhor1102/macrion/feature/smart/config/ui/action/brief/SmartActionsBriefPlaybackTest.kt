/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief

import android.content.Context
import android.graphics.Rect
import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.PlaybackPreview
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefActionPreview
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedElementState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.availability.IsActionCopyAvailableUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SmartActionsBriefPlaybackTest {
    @Test
    fun pendingTryUsesTheCurrentActionAndSkipsItIfRemoved() = runTest {
        val context = mockk<Context>()
        val eventId = Identifier(databaseId = 1)
        val scenario = Scenario(Identifier(databaseId = 2), "Smart", 600)
        val action = Pause(Identifier(databaseId = 3), eventId, "Wait", priority = 0, pauseDuration = 100)
        val other = action.copy(id = Identifier(databaseId = 4))
        val changed = action.copy(pauseDuration = 200)
        var actions: List<Action> = listOf(action, other)
        val event = ScreenEvent(
            id = eventId, scenarioId = scenario.id, name = "Event", conditionOperator = AND,
            priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        val state = mockk<IEditionState> {
            every { editedEventState } returns emptyFlow()
            every { getEditedEventActions<Action>() } answers { actions }
            every { getEditedEvent() } answers { event.copy(actions = actions) }
            every { getScenario() } returns scenario
        }
        var draft = ScenarioEditor.EventDraft()
        val repository = mockk<EditionRepository> {
            every { editionState } returns state
            every { currentEventDraft } answers { draft }
        }
        val processing = mockk<SmartProcessingRepository>(relaxed = true) {
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val preview = mockk<PlaybackPreview>()
        every { preview.stop() } returns true
        every { processing.isDetectionActive() } returns true
        coEvery { processing.tryAction(context, scenario, changed) } returns preview
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = createViewModel(context, repository, processing)
            store.put("actions", model)

            model.playAction(context, action)
            advanceTimeBy(200)
            assertTrue(model.stopAction())
            advanceTimeBy(501)
            coVerify(exactly = 0) { processing.tryAction(any(), any(), any()) }
            verify(exactly = 0) { processing.stopDetection() }

            model.playAction(context, action)
            actions = listOf(other, changed)
            advanceTimeBy(501)
            coVerify(exactly = 1) { processing.tryAction(context, scenario, changed) }
            assertTrue(model.stopAction())
            assertFalse(model.stopAction())
            verify(exactly = 1) { preview.stop() }
            verify(exactly = 0) { processing.stopDetection() }

            model.playAction(context, action)
            actions = listOf(other)
            advanceTimeBy(501)
            coVerify(exactly = 1) { processing.tryAction(any(), any(), any()) }

            actions = listOf(action)
            model.playAction(context, action)
            draft = ScenarioEditor.EventDraft()
            advanceTimeBy(501)
            coVerify(exactly = 1) { processing.tryAction(any(), any(), any()) }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun staleRecordingCannotCancelTheNextRecordingOrAddAnActionToAnotherDraft() = runTest {
        val context = mockk<Context>()
        val state = mockk<IEditionState> {
            every { editedEventState } returns emptyFlow()
            every { getEditedEvent() } returns null
        }
        var draft = ScenarioEditor.EventDraft()
        val repository = mockk<EditionRepository> {
            every { editionState } returns state
            every { currentEventDraft } answers { draft }
        }
        val processing = mockk<SmartProcessingRepository> {
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = createViewModel(context, repository, processing)
            store.put("actions", model)
            val first = checkNotNull(model.startGestureCaptureState())
            model.cancelGestureCaptureState()
            val second = checkNotNull(model.startGestureCaptureState())

            model.endGestureCaptureState(first, context, null)
            assertNull(model.startGestureCaptureState())

            draft = ScenarioEditor.EventDraft()
            model.endGestureCaptureState(second, context, ClickDescription(position = null, pressDurationMs = 100))
            verify(exactly = 0) { repository.startActionEdition(any()) }
            checkNotNull(model.startGestureCaptureState())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun recordingCancelsThePendingConditionPreview() = runTest {
        val eventId = Identifier(databaseId = 1)
        val imageId = Identifier(databaseId = 2)
        val image = mockk<ScreenCondition.Image> {
            every { id } returns imageId
            every { path } returns "condition.png"
            every { area } returns mockk<Rect> {
                every { width() } returns 4
                every { height() } returns 4
            }
        }
        val action = Click(
            id = Identifier(databaseId = 3), eventId = eventId, priority = 0,
            positionType = Click.PositionType.ON_DETECTED_CONDITION, clickOnConditionId = imageId,
        )
        val event = ScreenEvent(
            id = eventId, scenarioId = Identifier(databaseId = 5), name = "Image match",
            conditionOperator = AND, actions = listOf(action), conditions = listOf(image),
            priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        val eventState = MutableStateFlow(EditedElementState<Event>(event, hasChanged = false, canBeSaved = true))
        val state = mockk<IEditionState> {
            every { editedEventState } returns eventState
            every { getEditedEvent() } answers { eventState.value.value }
        }
        val repository = mockk<EditionRepository> {
            every { editionState } returns state
            every { currentEventDraft } returns ScenarioEditor.EventDraft()
        }
        val processing = mockk<SmartProcessingRepository> {
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        var cancelled = false
        val bitmaps = mockk<BitmapRepository> {
            coEvery { getImageConditionBitmap("condition.png", 4, 4) } coAnswers {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = createViewModel(mockk(), repository, processing, bitmaps)
            store.put("actions", model)
            val results = mutableListOf<BriefActionPreview?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                model.actionVisualization.collect { results.add(it) }
            }
            runCurrent()
            coVerify(exactly = 1) { bitmaps.getImageConditionBitmap("condition.png", 4, 4) }

            checkNotNull(model.startGestureCaptureState())
            runCurrent()
            assertTrue(cancelled)
            assertTrue(results.isEmpty())

            eventState.value = EditedElementState(null, hasChanged = false, canBeSaved = false)
            model.cancelGestureCaptureState()
            runCurrent()
            assertEquals(listOf(null), results)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun createViewModel(
        context: Context,
        repository: EditionRepository,
        processing: SmartProcessingRepository,
        bitmaps: BitmapRepository = mockk(),
    ): SmartActionsBriefViewModel {
        val tutorials = mockk<TutorialRepository> {
            every { tutorialState } returns MutableStateFlow<TutorialState>(TutorialState.Stopped)
        }
        val copyCheck = mockk<IsActionCopyAvailableUseCase> { every { this@mockk.invoke() } returns flowOf(false) }
        return SmartActionsBriefViewModel(context, copyCheck, bitmaps, repository, processing, tutorials, mockk())
    }
}
