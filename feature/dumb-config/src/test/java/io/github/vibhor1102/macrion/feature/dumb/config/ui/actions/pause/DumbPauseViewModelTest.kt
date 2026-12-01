/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.pause

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.TimeUnitDropDownItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DumbPauseViewModelTest {
    private val wait = DumbAction.DumbPause(
        id = Identifier(databaseId = 2),
        scenarioId = Identifier(databaseId = 1),
        name = "Wait",
        pauseDurationMs = 2_000,
    )

    @Test
    fun recreatingTheEditorKeepsPendingInputAndTheSaveValue() {
        val model = DumbPauseViewModel()
        model.initializeDraft(wait)
        model.setTimeUnit(TimeUnitDropDownItem.Milliseconds)
        model.setDuration("03000")
        model.setName("Longer wait")

        model.initializeDraft(wait)

        assertEquals(wait.copy(name = "Longer wait", pauseDurationMs = 3_000), model.getEditedDumbPause())
        assertEquals(TimeUnitDropDownItem.Milliseconds, model.draft.value?.duration?.unit)
        assertEquals("03000", model.draft.value?.duration?.text)
    }

    @Test
    fun unitChangeFormatsValidInputAndKeepsAnEmptyDraftVisible() {
        val model = DumbPauseViewModel()
        model.initializeDraft(wait)
        model.setTimeUnit(TimeUnitDropDownItem.Milliseconds)

        assertEquals("2000", model.draft.value?.duration?.text)
        assertEquals(wait, model.getEditedDumbPause())

        model.setDuration("")
        model.setTimeUnit(TimeUnitDropDownItem.Seconds)

        assertEquals("", model.draft.value?.duration?.text)
        assertFalse(checkNotNull(model.getEditedDumbPause()).isValid())
    }
}
