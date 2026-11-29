/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.scenarios.migration

import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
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
}
