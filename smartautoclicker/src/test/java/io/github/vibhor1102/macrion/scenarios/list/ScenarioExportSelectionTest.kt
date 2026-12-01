/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list

import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.feature.backup.ui.BackupRequest
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScenarioExportSelectionTest {
    private val id = Identifier(databaseId = 4)
    private val smart = ScenarioListUiState.Item.ScenarioItem.Valid.Smart(
        scenario = Scenario(id, "Smart", detectionQuality = 600, eventCount = 1),
        lastStartTimestamp = 0, startCount = 0, eventsItems = emptyList(),
        triggerEventCount = 1, detectionQuality = 600,
    )
    private val simple = ScenarioListUiState.Item.ScenarioItem.Valid.Dumb(
        scenario = DumbScenario(
            id, "Simple", listOf(DumbAction.DumbPause(Identifier(databaseId = 1), id, "Wait", pauseDurationMs = 100L)),
            repeatCount = 1, isRepeatInfinite = false, maxDurationMin = 1,
            isDurationInfinite = true, randomize = false,
        ),
        lastStartTimestamp = 0, startCount = 0, clickCount = 0, swipeCount = 0, pauseCount = 1,
        repeatText = "", maxDurationText = "",
    )
    private val items = MutableStateFlow<List<ScenarioListUiState.Item>>(listOf(smart, simple))

    @Test
    fun filteringAndRemovingRowsUpdatesTheRequestAndToolbarTogether() = runTest {
        withExportList { model ->
            model.toggleAllScenarioSelectionForBackup()
            runCurrent()
            assertEquals(BackupRequest.Export(listOf(4), listOf(4)), model.createExportRequest())

            items.value = listOf(simple)
            runCurrent()
            assertEquals(BackupRequest.Export(listOf(4), emptyList()), model.createExportRequest())

            items.value = listOf(ScenarioListUiState.Item.ScenarioItem.Empty.Dumb(
                simple.scenario.copy(dumbActions = emptyList()), lastStartTimestamp = 0, startCount = 0,
            ))
            runCurrent()
            model.toggleScenarioSelectionForBackup(simple)

            assertNull(model.createExportRequest())
            val menu = checkNotNull(model.uiState.value).menuUiState
            assertFalse(menu.importExportItemState.enabled)
            assertFalse(menu.selectAllItemState.enabled)
        }
    }

    @Test
    fun selectAllUsesVisibleRowsWhenPreviousSelectionIsFilteredOut() = runTest {
        withExportList { model ->
            model.toggleScenarioSelectionForBackup(smart)
            runCurrent()
            items.value = listOf(simple)
            runCurrent()
            assertNull(model.createExportRequest())

            model.toggleAllScenarioSelectionForBackup()
            assertEquals(BackupRequest.Export(listOf(4), emptyList()), model.createExportRequest())
            model.setUiState(ScenarioListUiState.Type.SELECTION)
            assertNull(model.createExportRequest())
        }
    }

    private fun TestScope.withExportList(check: (ScenarioListViewModel) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var observation: Job? = null
        try {
            val useCase = mockk<FilteredScenarioListUseCase>()
            every { useCase(any()) } returns items
            val repository = mockk<IRepository> { every { legacyConditionsCount } returns flowOf(0) }
            val model = ScenarioListViewModel(useCase, mockk(), mockk(), repository, mockk())
            store.put("scenario-list", model)
            observation = backgroundScope.launch { model.uiState.collect {} }
            model.setUiState(ScenarioListUiState.Type.EXPORT)
            runCurrent()
            check(model)
        } finally {
            observation?.cancel()
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
