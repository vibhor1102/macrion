/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.copy

import android.content.Context
import android.graphics.Point
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.feature.dumb.config.domain.DumbEditionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DumbActionCopyModelTest {
    @Test
    fun copyListKeepsGroupsWithDifferentStrokesAndHidesEquivalentCopies() = runTest {
        val current = group(1, 10, strokeX = 100)
        val equivalent = group(2, 20, strokeX = 100)
        val different = group(3, 30, strokeX = 150)
        val scenario = DumbScenario(current.scenarioId, "Test scenario", listOf(current), 1, false, 1, true, false)
        val repository = mock<IDumbRepository>()
        whenever(repository.getDumbScenario(1)).thenReturn(scenario)
        whenever(repository.getAllDumbActionsFlowExcept(1)).thenReturn(flowOf(listOf(equivalent, different)))
        val edition = DumbEditionRepository(repository)
        check(edition.startEdition(1))
        val model = DumbActionCopyModel(ApplicationProvider.getApplicationContext<Context>(), edition)

        val copyable = model.dumbActionList.first().filterIsInstance<DumbActionCopyItem.DumbActionItem>()

        assertEquals(listOf(current, different), copyable.map { it.dumbActionDetails.action })
    }

    @Test
    fun aFailedSavedActionReadKeepsTheDraftActionsAndThenRecovers() = runTest {
        val current = group(1, 10, strokeX = 100)
        val saved = group(2, 20, strokeX = 150)
        val scenario = DumbScenario(current.scenarioId, "Test scenario", listOf(current), 1, false, 1, true, false)
        val repository = mock<IDumbRepository>()
        var reads = 0
        whenever(repository.getDumbScenario(1)).thenReturn(scenario)
        whenever(repository.getAllDumbActionsFlowExcept(1)).thenReturn(flow {
            if (++reads == 1) error("Database temporarily unavailable")
            emit(listOf(saved))
        })
        val edition = DumbEditionRepository(repository)
        check(edition.startEdition(1))
        val model = DumbActionCopyModel(ApplicationProvider.getApplicationContext<Context>(), edition)

        val actions = model.dumbActionList.take(2).toList().map { items ->
            items.filterIsInstance<DumbActionCopyItem.DumbActionItem>().map { it.dumbActionDetails.action }
        }

        assertEquals(listOf(listOf(current), listOf(current, saved)), actions)
    }

    private fun group(scenarioDbId: Long, actionDbId: Long, strokeX: Int): DumbAction.DumbSplitAction {
        val scenarioId = Identifier(databaseId = scenarioDbId)
        return DumbAction.DumbSplitAction(
            id = Identifier(databaseId = actionDbId),
            scenarioId = scenarioId,
            name = "Multi-touch",
            subActions = List(2) { index ->
                DumbAction.DumbClick(
                    id = Identifier(databaseId = actionDbId + index + 1L),
                    scenarioId = scenarioId,
                    name = "Tap ${index + 1}",
                    priority = index,
                    repeatCount = 1,
                    isRepeatInfinite = false,
                    repeatDelayMs = 0,
                    position = Point(strokeX, 10 + index),
                    pressDurationMs = 100,
                )
            },
        )
    }
}
