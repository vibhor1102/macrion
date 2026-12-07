/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.feature.dumb.config.ui

import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.feature.dumb.config.domain.DumbEditionRepository
import io.github.vibhor1102.macrion.feature.dumb.config.ui.scenario.DumbScenarioViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DumbMainMenuModelTest {
    @Test
    fun aNamedScenarioCanBeSavedBeforeItHasActions() = runTest {
        val scenario = DumbScenario(Identifier(databaseId = 1), "Original", emptyList(), 1, false, 1, true, false)
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(scenario)
        val edition = DumbEditionRepository(repository)
        edition.startEdition(1)
        val model = DumbScenarioViewModel(edition)

        assertEquals(true, model.canBeSaved.first())
        edition.updateDumbScenario(scenario.copy(name = " "))
        assertEquals(false, model.canBeSaved.first())
    }

    @Test
    fun pauseRemainsAvailableWhenTheCurrentScenarioCannotBeRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val playing = MutableStateFlow(false)
            val canStart = MutableStateFlow(true)
            val engine = mock<DumbEngine> {
                on { isRunning } doReturn playing
                on { canStartScenario } doReturn canStart
            }
            val tutorial = mock<TutorialRepository> { on { shouldShowTip(any()) } doReturn flowOf(false) }
            val model = DumbMainMenuModel(DumbEditionRepository(mock()), engine, tutorial, mock())
            store.put("test", model)
            val states = mutableListOf<SimpleToolbarPlayback>()
            backgroundScope.launch { model.toolbarPlayback.collect { states.add(it) } }
            runCurrent()
            assertEquals(SimpleToolbarPlayback(isPlaying = false, playPauseEnabled = true), states.last())

            playing.value = true
            canStart.value = false
            runCurrent()
            assertEquals(SimpleToolbarPlayback(isPlaying = true, playPauseEnabled = true), states.last())
            model.toggleScenarioPlay()
            runCurrent()
            verify(engine).stopDumbScenario()

            playing.value = false
            runCurrent()
            assertEquals(SimpleToolbarPlayback(isPlaying = false, playPauseEnabled = false), states.last())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aFailedReadCanBeRetriedWithoutOpeningAnEditorForAnInactiveToolbar() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scenario = DumbScenario(Identifier(databaseId = 1), "Original", emptyList(), 1, false, 1, true, false)
        val repository = mock<IDumbRepository>()
        val edition = DumbEditionRepository(repository)
        val store = ViewModelStore()
        try {
            whenever(repository.getDumbScenario(1))
                .thenThrow(IllegalStateException("Test read failure"))
                .thenReturn(scenario)
            val engine = mock<DumbEngine> {
                on { isRunning } doReturn MutableStateFlow(false)
                on { canStartScenario } doReturn flowOf(false)
            }
            val tutorial = mock<TutorialRepository> { on { shouldShowTip(any()) } doReturn flowOf(false) }
            val model = DumbMainMenuModel(edition, engine, tutorial, mock())
            store.put("test", model)
            var failures = 0
            var openings = 0

            model.startEdition(scenario.id, onFailed = { failures++ }) { openings++ }
            runCurrent()
            assertEquals(1, failures)
            assertEquals(0, openings)
            assertNull(edition.editedDumbScenario.value)

            model.startEdition(scenario.id, isToolbarCurrent = { false }, onFailed = { failures++ }) { openings++ }
            runCurrent()
            assertEquals(1, failures)
            assertEquals(0, openings)

            model.startEdition(scenario.id, onFailed = { failures++ }) { openings++ }
            runCurrent()
            assertEquals(1, failures)
            assertEquals(1, openings)
            assertEquals(scenario, edition.editedDumbScenario.value)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun duplicateOpenIsIgnoredAndFailedSaveKeepsDraftForRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scenario = DumbScenario(Identifier(databaseId = 1), "Original", emptyList(), 1, false, 1, true, false)
        val repository = mock<IDumbRepository>()
        val edition = DumbEditionRepository(repository)
        val store = ViewModelStore()
        try {
            whenever(repository.getDumbScenario(1)).thenReturn(scenario)
            val engine = mock<DumbEngine> {
                on { isRunning } doReturn MutableStateFlow(false)
                on { canStartScenario } doReturn flowOf(false)
            }
            val tutorial = mock<TutorialRepository> { on { shouldShowTip(any()) } doReturn flowOf(false) }
            val model = DumbMainMenuModel(edition, engine, tutorial, mock())
            store.put("test", model)
            var openings = 0
            model.startEdition(scenario.id) { openings++ }
            model.startEdition(scenario.id) { openings++ }
            runCurrent()
            assertEquals(1, openings)

            val draft = scenario.copy(name = "Edited")
            edition.updateDumbScenario(draft)
            whenever(repository.updateDumbScenario(draft))
                .thenThrow(IllegalStateException("Test write failure"))
                .thenReturn(Unit)
            var failures = 0
            model.saveEditions { failures++ }
            runCurrent()
            assertEquals(1, failures)
            assertEquals(draft, edition.editedDumbScenario.value)

            model.startEdition(scenario.id) { openings++ }
            runCurrent()
            assertEquals(2, openings)
            assertEquals(draft, edition.editedDumbScenario.value)
            verify(repository).getDumbScenario(1)

            model.saveEditions { failures++ }
            runCurrent()
            assertEquals(1, failures)
            assertNull(edition.editedDumbScenario.value)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
