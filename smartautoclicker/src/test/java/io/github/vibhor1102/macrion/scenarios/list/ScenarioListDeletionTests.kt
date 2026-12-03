/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioDeletion
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class ScenarioListDeletionTests {
    private val smart = mockk<IRepository> {
        every { legacyConditionsCount } returns flowOf(0)
    }
    private val simple = mockk<IDumbRepository>()
    private val factory = viewModelFactory {
        initializer {
            val useCase = mockk<FilteredScenarioListUseCase>()
            every { useCase(any()) } returns flowOf(emptyList())
            ScenarioListViewModel(useCase, mockk(), mockk(), smart, simple)
        }
    }

    @Test
    fun failureStaysInTheDialogAndOneRetryDeletesOnlyTheOriginalScenario() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = ViewModelProvider.create(store, factory)[ScenarioListViewModel::class]
            val scenario = ScenarioListUiState.Item.ScenarioItem.Empty.Smart(17, "Original", 0, 0)
            val originalId = Identifier(databaseId = 17)
            val finishDeletion = CompletableDeferred<Unit>()
            coEvery { smart.deleteScenario(originalId) } throws IllegalStateException("Database unavailable")

            assertTrue(model.requestDeletion(scenario))
            model.confirmDeletion()
            runCurrent()
            assertEquals(ScenarioDeletion.Status.Failed, model.deletion.value?.status)

            coEvery { smart.deleteScenario(originalId) } coAnswers { finishDeletion.await() }
            model.confirmDeletion()
            model.confirmDeletion()
            runCurrent()

            assertFalse(model.requestDeletion(scenario.copy(scenarioId = 18, displayName = "Other")))
            assertFalse(model.dismissDeletion())
            assertEquals(ScenarioDeletion.Status.Deleting, model.deletion.value?.status)
            finishDeletion.complete(Unit)
            runCurrent()

            assertEquals(ScenarioDeletion.Status.Deleted, model.deletion.value?.status)
            assertTrue(model.dismissDeletion())
            assertNull(model.deletion.value)
            coVerify(exactly = 2) { smart.deleteScenario(originalId) }
            coVerify(exactly = 0) { smart.deleteScenario(Identifier(databaseId = 18)) }
            coVerify(exactly = 0) { simple.deleteDumbScenario(any()) }
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aRecreatedHostKeepsTheSamePendingDeletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = ViewModelProvider.create(store, factory)[ScenarioListViewModel::class]
            val scenario = ScenarioListUiState.Item.ScenarioItem.Empty.Dumb(20, "Simple", 0, 0)
            model.requestDeletion(scenario)

            fun host() = ScenarioListHost(
                activity = mockk(),
                scenarioListViewModel = model,
                scenarioCreationViewModel = mockk(),
                scenarioCopyViewModel = mockk(),
                backupViewModel = mockk { every { activeRequest } returns null },
                conditionsMigrationViewModel = mockk(),
                permissionsController = mockk(),
                onLaunchScenario = {},
            )

            val original = host()
            assertTrue(original.hasActiveDialog())
            original.destroy()
            val recreated = host()
            assertTrue(recreated.hasActiveDialog())
            assertEquals(ScenarioDeletion(20, isSmart = false, name = "Simple"), model.deletion.value)
            recreated.destroy()
            coVerify(exactly = 0) { simple.deleteDumbScenario(any()) }
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
