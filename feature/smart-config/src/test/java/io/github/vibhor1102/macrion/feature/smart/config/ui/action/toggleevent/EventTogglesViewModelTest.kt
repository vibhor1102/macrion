/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.toggleevent

import android.content.Context
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent.ToggleType
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditedItemsBuilder
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EventTogglesViewModelTest {
    @Test
    fun pickerRetainsSelectionsAndCreatesTogglesForItsOwnAction() {
        val builder = EditedItemsBuilder(mockk(), mockk())
        val repository = mockk<EditionRepository> {
            every { editedItemsBuilder } returns builder
        }
        val viewModel = EventTogglesViewModel(mockk<Context>(), repository)
        val parent = screenEvent(1)
        val existingTarget = screenEvent(2)
        val newTarget = screenEvent(3)
        val actionId = Identifier(tempId = 4)
        val existingToggle = EventToggle(
            id = Identifier(databaseId = 5),
            actionId = actionId,
            targetEventId = existingTarget.id,
            toggleType = ToggleType.ENABLE,
        )
        val action = ToggleEvent(
            id = actionId,
            eventId = parent.id,
            priority = 0,
            eventToggles = listOf(existingToggle),
        )
        val events = listOf(parent, existingTarget, newTarget)

        viewModel.setDialogArgs(action, parent, events)
        viewModel.changeEventToggleState(existingTarget.id, ToggleType.DISABLE)
        viewModel.changeEventToggleState(newTarget.id, ToggleType.TOGGLE)
        viewModel.setDialogArgs(action, parent, events)

        val (reused, added) = viewModel.getEditedEventToggleList()
        assertEquals(existingToggle.copy(toggleType = ToggleType.DISABLE), reused)
        assertEquals(actionId, added.actionId)
        assertEquals(newTarget.id, added.targetEventId)
        assertEquals(ToggleType.TOGGLE, added.toggleType)
        assertNotEquals(reused.id, added.id)
    }

    private fun screenEvent(databaseId: Long): ScreenEvent = mockk<ScreenEvent> {
        every { id } returns Identifier(databaseId = databaseId)
    }
}
