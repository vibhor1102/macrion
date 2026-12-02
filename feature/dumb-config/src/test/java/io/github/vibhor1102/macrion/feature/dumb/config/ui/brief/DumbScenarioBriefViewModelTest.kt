/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.ui.brief

import android.content.Context
import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.feature.dumb.config.domain.DumbEditionRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DumbScenarioBriefViewModelTest {
    @Test
    fun rejectedRecordingEndsCaptureWithoutAddingAnAction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>()
        val repository = mockk<DumbEditionRepository> {
            every { editedDumbScenario } returns MutableStateFlow(null)
            every { currentDraft } returns DumbEditionRepository.Draft()
        }
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            val model = DumbScenarioBriefViewModel(context, dispatcher, repository, mockk())
            store.put("brief", model)
            val capture = checkNotNull(model.startGestureCaptureState())
            runCurrent()
            assertTrue(model.isGestureCaptureStarted.value)

            model.endGestureCaptureState(capture, context, gesture = null)
            runCurrent()

            assertFalse(model.isGestureCaptureStarted.value)
            verify(exactly = 0) { repository.addNewDumbAction(any()) }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun lateRecordingCannotEndTheNextCaptureOrWriteToAReopenedDraft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockk<Context>()
        var draft = DumbEditionRepository.Draft()
        val repository = mockk<DumbEditionRepository> {
            every { editedDumbScenario } returns MutableStateFlow(null)
            every { currentDraft } answers { draft }
        }
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            val model = DumbScenarioBriefViewModel(context, dispatcher, repository, mockk())
            store.put("brief", model)
            val cancelled = checkNotNull(model.startGestureCaptureState())
            model.cancelGestureCaptureState()
            val recording = checkNotNull(model.startGestureCaptureState())

            model.endGestureCaptureState(cancelled, context, ClickDescription())
            runCurrent()
            assertTrue(model.isGestureCaptureStarted.value)

            draft = DumbEditionRepository.Draft()
            model.endGestureCaptureState(recording, context, ClickDescription())
            runCurrent()
            assertFalse(model.isGestureCaptureStarted.value)
            verify(exactly = 0) { repository.addNewDumbAction(any()) }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
