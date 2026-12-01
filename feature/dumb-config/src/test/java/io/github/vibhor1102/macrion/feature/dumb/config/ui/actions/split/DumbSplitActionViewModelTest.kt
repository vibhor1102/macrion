/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.split

import android.graphics.Point
import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DumbSplitActionViewModelTest {
    @Test
    fun pickerResultFollowsTheStrokeWhenAnotherStrokeIsRemoved() = runTest {
        val scenarioId = Identifier(databaseId = 1)
        val groupId = Identifier(databaseId = 2)
        val original = (0..2).map { index ->
            DumbAction.DumbClick(
                Identifier(tempId = index + 1L), scenarioId, "Click", priority = index,
                repeatCount = 1, repeatDelayMs = 0, isRepeatInfinite = false,
                position = mockk<Point>(), pressDurationMs = 10,
            )
        }
        val (removed, unchanged, target) = original
        val selectedPosition = mockk<Point>()

        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = DumbSplitActionViewModel(mockk(), mockk())
            store.put("editor", model)
            model.setEditedDumbSplit(DumbAction.DumbSplitAction(groupId, scenarioId, "Gesture", subActions = original))

            model.removeSubActionByKey(groupId, removed.id.toString())
            model.updateSubAction(groupId, removed.id) { error("The removed stroke cannot be edited") }
            model.updateSubAction(groupId, target.id) { (it as DumbAction.DumbClick).copy(position = selectedPosition) }

            assertNull(model.getEditedSubAction(groupId, removed.id))
            assertEquals(
                listOf(unchanged.copy(priority = 0), target.copy(priority = 1, position = selectedPosition)),
                model.getEditedDumbSplit()?.subActions,
            )
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
