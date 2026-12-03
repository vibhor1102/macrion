/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.domain

import android.graphics.Point
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DumbEditionRepositoryTest {
    private val original = DumbScenario(Identifier(databaseId = 1), "Original", emptyList(), 1, false, 1, true, false)

    @Test
    fun copyAvailabilityForAnEmptyDraftDoesNotLoadSavedActionDetails() = runTest {
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original)
        whenever(repository.observeHasActionsInOtherScenarios(1)).thenReturn(flowOf(true))
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))

        assertTrue(edition.canCopyAction.first { it })
        verify(repository, never()).getAllDumbActionsFlowExcept(1)
    }

    @Test
    fun reorderUsesTheCurrentActionsAndIgnoresAnOrderWithRemovedIds() = runTest {
        val first = DumbAction.DumbPause(Identifier(databaseId = 11), original.id, "Wait", pauseDurationMs = 1_000)
        val second = DumbAction.DumbPause(Identifier(databaseId = 12), original.id, "Other Wait", pauseDurationMs = 2_000)
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original.copy(dumbActions = listOf(first, second)))
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        val draft = checkNotNull(edition.currentDraft)
        val changed = first.copy(name = "Edited", pauseDurationMs = 3_000)
        edition.updateDumbAction(changed)

        val order = listOf(second.id, first.id)
        edition.reorderDumbActions(draft, order)
        assertEquals(listOf(second, changed.copy(priority = 1)), edition.editedDumbScenario.value?.dumbActions)

        val confirmed = changed.copy(pauseDurationMs = 4_000)
        edition.updateDumbAction(confirmed)
        assertEquals(listOf(second, confirmed.copy(priority = 1)), edition.editedDumbScenario.value?.dumbActions)

        edition.deleteDumbAction(second)
        edition.reorderDumbActions(draft, order)
        assertEquals(listOf(confirmed), edition.editedDumbScenario.value?.dumbActions)
    }

    @Test
    fun aReopenedScenarioRejectsAnOrderFromItsPreviousDraft() = runTest {
        val first = DumbAction.DumbPause(Identifier(databaseId = 11), original.id, "First", pauseDurationMs = 1_000)
        val second = first.copy(id = Identifier(databaseId = 12), name = "Second", priority = 1)
        val scenario = original.copy(dumbActions = listOf(first, second))
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(scenario)
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        val previousDraft = checkNotNull(edition.currentDraft)
        val reversed = listOf(second.id, first.id)

        edition.stopEdition()
        assertTrue(edition.startEdition(1))
        edition.reorderDumbActions(previousDraft, reversed)
        assertEquals(scenario, edition.editedDumbScenario.value)

        edition.reorderDumbActions(checkNotNull(edition.currentDraft), reversed)
        assertEquals(listOf(second.copy(priority = 0), first.copy(priority = 1)), edition.editedDumbScenario.value?.dumbActions)
    }

    @Test
    fun lateActionAndSettingsEditsCannotChangeAReplacementScenario() = runTest {
        val actionId = Identifier(tempId = 1)
        val lateAction = DumbAction.DumbPause(actionId, original.id, "Old action", pauseDurationMs = 1_000)
        val replacementId = Identifier(databaseId = 2)
        val replacement = original.copy(
            id = replacementId, name = "Replacement",
            dumbActions = listOf(lateAction.copy(scenarioId = replacementId, name = "Current action")),
        )
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original)
        whenever(repository.getDumbScenario(2)).thenReturn(replacement)
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        assertTrue(edition.startEdition(2))

        edition.updateDumbAction(lateAction)
        edition.addNewDumbAction(lateAction.copy(id = Identifier(tempId = 9)))
        edition.updateDumbScenario(original.copy(name = "Late settings edit"))

        assertEquals(replacement, edition.editedDumbScenario.value)
    }

    @Test
    fun aCombinationCannotBringBackAnActionRemovedWhileItWasOpen() = runTest {
        val first = DumbAction.DumbClick(
            Identifier(databaseId = 11), original.id, "First",
            repeatCount = 1, isRepeatInfinite = false, repeatDelayMs = 0,
            position = Point(1, 2), pressDurationMs = 100,
        )
        val second = first.copy(id = Identifier(databaseId = 12), name = "Second", priority = 1)
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original.copy(dumbActions = listOf(first, second)))
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        val draft = checkNotNull(edition.currentDraft)
        val split = checkNotNull(edition.combineActions(first, second))
        assertTrue(split.isValid())
        val sourceIds = setOf(first.id, second.id)

        edition.deleteDumbAction(second)
        edition.saveCombination(draft, split, sourceIds)
        assertEquals(listOf(first), edition.editedDumbScenario.value?.dumbActions)

        edition.addNewDumbAction(second)
        edition.saveCombination(draft, split, sourceIds)
        assertEquals(listOf(split), edition.editedDumbScenario.value?.dumbActions)
    }

    @Test
    fun combiningUsesTheCurrentTargetAndKeepsTheOpenSourceDraft() = runTest {
        val source = DumbAction.DumbClick(
            Identifier(databaseId = 11), original.id, "Source",
            repeatCount = 1, isRepeatInfinite = false, repeatDelayMs = 0,
            position = Point(1, 2), pressDurationMs = 100,
        )
        val oldTarget = source.copy(id = Identifier(databaseId = 12), name = "Target")
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(original.copy(dumbActions = listOf(oldTarget, source)))
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        edition.updateDumbAction(oldTarget.copy(name = "Updated target"))

        val combined = checkNotNull(edition.combineActions(source.copy(name = "Unsaved source"), oldTarget))

        assertEquals(listOf("Updated target", "Unsaved source"), combined.subActions.map { it.name })
    }

    @Test
    fun anOldCombinationCannotReplaceActionsInAReopenedScenario() = runTest {
        val first = DumbAction.DumbClick(
            Identifier(databaseId = 11), original.id, "First",
            repeatCount = 1, isRepeatInfinite = false, repeatDelayMs = 0,
            position = Point(1, 2), pressDurationMs = 100,
        )
        val second = first.copy(id = Identifier(databaseId = 12), name = "Second", priority = 1)
        val scenario = original.copy(dumbActions = listOf(first, second))
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(scenario)
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))
        val draft = checkNotNull(edition.currentDraft)
        val combination = checkNotNull(edition.combineActions(first, second))

        edition.stopEdition()
        assertTrue(edition.startEdition(1))
        edition.saveCombination(draft, combination, setOf(first.id, second.id))

        assertEquals(scenario, edition.editedDumbScenario.value)
    }

    @Test
    fun aWaitCannotBeConsumedByAddingItToAMultiTouchGroup() = runTest {
        val click = DumbAction.DumbClick(
            Identifier(databaseId = 11), original.id, "First",
            repeatCount = 1, isRepeatInfinite = false, repeatDelayMs = 0,
            position = Point(1, 2), pressDurationMs = 100,
        )
        val group = DumbAction.DumbSplitAction(
            Identifier(databaseId = 12), original.id, "Group",
            subActions = listOf(click, click.copy(id = Identifier(databaseId = 13))),
        )
        val wait = DumbAction.DumbPause(Identifier(databaseId = 14), original.id, "Wait", pauseDurationMs = 300)
        val scenario = original.copy(dumbActions = listOf(group, wait))
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(scenario)
        val edition = DumbEditionRepository(repository)
        assertTrue(edition.startEdition(1))

        assertNull(edition.combineActions(group, wait))
        assertNull(edition.combineActionWithNew(group, wait))
        assertEquals(scenario, edition.editedDumbScenario.value)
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
