/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief

import android.content.Context
import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.availability.IsActionCopyAvailableUseCase
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertNull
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
        val event = mockk<ScreenEvent> { every { id } returns eventId }
        val state = mockk<IEditionState> {
            every { editedEventActionsState } returns emptyFlow()
            every { editedEventState } returns emptyFlow()
            every { getEditedEventActions<Action>() } answers { actions }
            every { getEditedEvent() } returns event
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
        val tutorials = mockk<TutorialRepository> {
            every { tutorialState } returns MutableStateFlow<TutorialState>(TutorialState.Stopped)
        }
        val copyCheck = mockk<IsActionCopyAvailableUseCase> { every { this@mockk.invoke() } returns flowOf(false) }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = SmartActionsBriefViewModel(context, copyCheck, mockk(), repository, processing, tutorials, mockk())
            store.put("actions", model)

            model.playAction(context, action)
            actions = listOf(other, changed)
            advanceTimeBy(501)
            coVerify(exactly = 1) { processing.tryAction(context, scenario, changed) }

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
            every { editedEventActionsState } returns emptyFlow()
            every { editedEventState } returns emptyFlow()
            every { getEditedEventActions<Action>() } returns emptyList()
        }
        var draft = ScenarioEditor.EventDraft()
        val repository = mockk<EditionRepository> {
            every { editionState } returns state
            every { currentEventDraft } answers { draft }
        }
        val processing = mockk<SmartProcessingRepository> {
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val tutorials = mockk<TutorialRepository> {
            every { tutorialState } returns MutableStateFlow<TutorialState>(TutorialState.Stopped)
        }
        val copyCheck = mockk<IsActionCopyAvailableUseCase> { every { this@mockk.invoke() } returns flowOf(false) }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = SmartActionsBriefViewModel(context, copyCheck, mockk(), repository, processing, tutorials, mockk())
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
}
