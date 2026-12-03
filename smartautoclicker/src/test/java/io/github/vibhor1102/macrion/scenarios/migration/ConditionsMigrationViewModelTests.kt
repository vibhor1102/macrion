/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.scenarios.migration

import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.ui.bindings.buttons.LoadableButtonState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ConditionsMigrationViewModelTests {
    @Test
    fun onlyOneConversionStartsAndAFailedAttemptCanBeAcknowledged() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val finishAttempt = CompletableDeferred<Unit>()
        val repository = mockk<IRepository> {
            every { legacyConditionsCount } returns flowOf(2)
            coEvery { migrateLegacyImageConditions() } coAnswers {
                finishAttempt.await()
                throw IllegalStateException("Interrupted")
            }
        }
        Dispatchers.setMain(dispatcher)
        try {
            val model = ConditionsMigrationViewModel(ApplicationProvider.getApplicationContext(), dispatcher, repository)
            model.startMigration()
            model.startMigration()
            assertEquals(MigrationState.STARTED, model.uiState.first().migrationState)

            finishAttempt.complete(Unit)
            runCurrent()
            coVerify(exactly = 1) { repository.migrateLegacyImageConditions() }
            assertEquals(MigrationState.FINISHED_WITH_ERROR, model.uiState.first().migrationState)

            model.acknowledgeResult()
            coEvery { repository.migrateLegacyImageConditions() } returns true
            model.startMigration()
            runCurrent()
            assertEquals(MigrationState.FINISHED, model.uiState.first().migrationState)
        } finally {
            finishAttempt.complete(Unit)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aCountReadFailureDoesNotBlockAcknowledgingTheCompletedMigration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val finishAttempt = CompletableDeferred<Boolean>()
        val repository = mockk<IRepository> {
            every { legacyConditionsCount } returns flow { throw IllegalStateException("Database unavailable") }
            coEvery { migrateLegacyImageConditions() } coAnswers { finishAttempt.await() }
        }
        Dispatchers.setMain(dispatcher)
        try {
            val model = ConditionsMigrationViewModel(ApplicationProvider.getApplicationContext(), dispatcher, repository)
            val states = mutableListOf<ConditionsMigrationUiState>()
            val observer = backgroundScope.launch { model.uiState.collect(states::add) }
            runCurrent()
            assertTrue(states.last().buttonState is LoadableButtonState.Loading)

            model.startMigration()
            runCurrent()
            assertEquals(MigrationState.STARTED, states.last().migrationState)

            finishAttempt.complete(true)
            runCurrent()
            assertEquals(MigrationState.FINISHED, states.last().migrationState)
            assertTrue(states.last().buttonState is LoadableButtonState.Loaded.Enabled)
            assertTrue(model.hasUnacknowledgedMigration())

            model.acknowledgeResult()
            assertFalse(model.hasUnacknowledgedMigration())
            observer.cancel()
        } finally {
            finishAttempt.complete(true)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

}
