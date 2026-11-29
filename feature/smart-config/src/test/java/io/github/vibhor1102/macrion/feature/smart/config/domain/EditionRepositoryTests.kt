/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.smart.config.domain

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class EditionRepositoryTests {
    @Test
    fun closingEditorWhileSaveCommitsStillClearsTheSavedDraft() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val started = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Boolean>()
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { updateScenario(scenario, emptyList(), emptyList()) } coAnswers {
                started.complete(Unit)
                finishSave.await()
            }
        }
        val edition = EditionRepository(repository, mockk())
        assertTrue(edition.startEdition(3))
        val saving = launch { edition.saveEditions() }
        started.await()

        saving.cancel()
        finishSave.complete(true)
        saving.join()

        assertNull(edition.editionState.getScenario())
    }

    @Test
    fun discardWaitsForTheInFlightSaveBeforeClearingTheDraft() = runTest {
        val scenario = Scenario(Identifier(databaseId = 3), "Draft", 600)
        val finishSave = CompletableDeferred<Boolean>()
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(3) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
            coEvery { updateScenario(scenario, emptyList(), emptyList()) } coAnswers { finishSave.await() }
        }
        val edition = EditionRepository(repository, mockk())
        assertTrue(edition.startEdition(3))

        val saving = async { edition.saveEditions() }
        runCurrent()
        val discarding = async { edition.stopEdition() }
        runCurrent()

        assertFalse(discarding.isCompleted)
        assertEquals(scenario, edition.editionState.getScenario())
        finishSave.complete(true)
        assertTrue(saving.await())
        discarding.await()
        assertNull(edition.editionState.getScenario())
    }
}
