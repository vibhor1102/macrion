/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.domain

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DumbEditionRepositoryTest {
    private val original = DumbScenario(Identifier(databaseId = 1), "Original", emptyList(), 1, false, 1, true, false)

    @Test
    fun reorderUsesTheCurrentActionsAndIgnoresAnOrderWithRemovedIds() = runTest {
        val first = DumbAction.DumbPause(Identifier(databaseId = 11), original.id, "Wait", pauseDurationMs = 1_000)
        val second = DumbAction.DumbPause(Identifier(databaseId = 12), original.id, "Other Wait", pauseDurationMs = 2_000)
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original.copy(dumbActions = listOf(first, second)))
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        val changed = first.copy(name = "Edited", pauseDurationMs = 3_000)
        edition.updateDumbAction(changed)

        val order = listOf(second.id, first.id)
        edition.reorderDumbActions(order)
        assertEquals(listOf(second, changed.copy(priority = 1)), edition.editedDumbScenario.value?.dumbActions)

        edition.deleteDumbAction(second)
        edition.reorderDumbActions(order)
        assertEquals(listOf(changed), edition.editedDumbScenario.value?.dumbActions)
    }

    @Test
    fun aWithdrawnOpenRequestDoesNotReplaceTheCurrentDraft() = runTest {
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original)
        val replacement = original.copy(id = Identifier(databaseId = 2), name = "Replacement")
        val pendingRead = CompletableDeferred<DumbScenario>()
        whenever(repository.getDumbScenario(2)).doSuspendableAnswer { pendingRead.await() }
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        var requestIsCurrent = true

        val opening = async { edition.startEdition(2) { requestIsCurrent } }
        runCurrent()
        requestIsCurrent = false
        pendingRead.complete(replacement)

        assertFalse(opening.await())
        assertEquals(original, edition.editedDumbScenario.value)
    }

    @Test
    fun toolbarTeardownLetsTheSaveFinishBeforeAnotherToolbarReopensTheDraft() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val allowCommit = CompletableDeferred<Unit>()
        try {
            val repository = mock<IDumbRepository>()
            val draft = original.copy(name = "Edited")
            var saved = original
            whenever(repository.getDumbScenario(1)).doSuspendableAnswer { saved }
            whenever(repository.updateDumbScenario(draft)).doSuspendableAnswer {
                allowCommit.await()
                saved = draft
            }

            val edition = DumbEditionRepository(repository)
            assertTrue(edition.startEdition(1))
            edition.updateDumbScenario(draft)
            val saving = launch { edition.saveEditions() }
            runCurrent()

            saving.cancel()
            edition.closeOnToolbarDestroyed()
            val reopening = async { edition.startEdition(1) }
            runCurrent()
            assertFalse(reopening.isCompleted)
            assertEquals(original, saved)

            allowCommit.complete(Unit)
            assertTrue(reopening.await())
            assertEquals(draft, saved)
            assertEquals(draft, edition.editedDumbScenario.value)

            edition.stopEdition()
            assertNull(edition.editedDumbScenario.value)
        } finally {
            allowCommit.complete(Unit)
            Dispatchers.resetMain()
        }
    }
}
