/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.scenarios.list.copy

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScenarioCopyViewModelTests {

    private val smartRepository = mockk<IRepository>()
    private val dumbRepository = mockk<IDumbRepository>()
    private val viewModel = ScenarioCopyViewModel(smartRepository, dumbRepository)

    @Test
    fun smartCopyFailureKeepsNameAndCanRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            coEvery { smartRepository.addScenarioCopy(3, "My copy") } returnsMany listOf(null, 12L)
            viewModel.open(scenarioId = 3, isSmart = true, defaultName = "Default name")
            viewModel.setCopyName("My copy")

            viewModel.copyScenario()
            advanceUntilIdle()
            assertEquals(ScenarioCopyState(3, true, "My copy", CopyStatus.Failed), viewModel.state.value)

            viewModel.copyScenario()
            advanceUntilIdle()
            assertEquals(ScenarioCopyState(3, true, "My copy", CopyStatus.Copied), viewModel.state.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun simpleCopyRejectsDuplicateSubmissionAndReportsFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val result = CompletableDeferred<Long?>()
            coEvery { dumbRepository.addDumbScenarioCopy(7, "Simple copy") } coAnswers { result.await() }
            viewModel.open(scenarioId = 7, isSmart = false, defaultName = "Simple copy")

            viewModel.copyScenario()
            assertEquals(CopyStatus.Copying, viewModel.state.value?.status)
            viewModel.copyScenario()
            assertFalse(viewModel.open(scenarioId = 18, isSmart = true, defaultName = "Another scenario"))
            result.complete(null)
            advanceUntilIdle()

            coVerify(exactly = 1) { dumbRepository.addDumbScenarioCopy(7, "Simple copy") }
            assertEquals(ScenarioCopyState(7, false, "Simple copy", CopyStatus.Failed), viewModel.state.value)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
