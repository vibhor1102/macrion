/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.split

import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedElementState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SplitActionViewModelTest {
    @Test
    fun pickerResultUsesTheCurrentStrokeAndRejectsAReplacementAction() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val eventId = Identifier(databaseId = 1)
            val target = Click(
                Identifier(tempId = 2), eventId, "Click", priority = 1, pressDuration = 10,
                positionType = Click.PositionType.USER_SELECTED,
            )
            val other = target.copy(id = Identifier(tempId = 1), priority = 0)
            val parent = SplitAction(Identifier(databaseId = 3), eventId, "Gesture", 0, listOf(other, target))
            val actions = MutableStateFlow(EditedElementState<Action>(parent, false, true))
            val state = mockk<IEditionState>(relaxed = true) {
                every { editedActionState } returns actions
                every { getEditedAction<Action>() } answers { actions.value.value }
            }
            val repository = mockk<EditionRepository> {
                every { editionState } returns state
                every { isEditingAction } returns flowOf(true)
                every { updateEditedAction(any()) } answers {
                    actions.value = EditedElementState(firstArg<Action>(), true, true)
                    Unit
                }
            }
            val model = SplitActionViewModel(mockk(), mockk(), repository)
            store.put("editor", model)

            val reordered = parent.copy(subActions = listOf(target.copy(priority = 0, name = "Edited"), other.copy(priority = 1)))
            actions.value = EditedElementState(reordered, true, true)
            model.updateSubAction(parent.id, target.id) { (it as Click).copy(waitAfterMs = 5) }
            assertEquals(
                (reordered.subActions.first() as Click).copy(waitAfterMs = 5),
                model.getEditedSubAction(parent.id, target.id),
            )

            val replacement = parent.copy(id = Identifier(databaseId = 4))
            actions.value = EditedElementState(replacement, false, true)
            model.updateSubAction(parent.id, target.id) { error("The result belongs to a different gesture") }
            assertEquals(replacement, model.getEditedSplit())
            assertNull(model.getEditedSubAction(parent.id, target.id))

            actions.value = EditedElementState(other, false, true)
            assertNull(model.getEditedSplit())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
