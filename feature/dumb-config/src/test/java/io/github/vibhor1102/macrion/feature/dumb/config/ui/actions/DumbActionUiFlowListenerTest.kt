/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import org.junit.Assert.assertEquals
import org.junit.Test

class DumbActionUiFlowListenerTest {
    @Test
    fun saveDeleteAndUnsplitOnlyReachTheOpenDraft() {
        val action = DumbAction.DumbSplitAction(Identifier(tempId = 1), Identifier(databaseId = 1), "Group")
        val changes = mutableListOf<String>()
        var draftOpen = true
        val listener = DumbActionUiFlowListener(
            isDraftOpen = { draftOpen },
            onDumbActionSaved = { changes += "save ${it.name}" },
            onDumbActionDeleted = { changes += "delete ${it.name}" },
            onDumbActionCreationCancelled = {},
            onDumbActionUnsplit = { changes += "unsplit ${it.name}" },
        )

        listener.onDumbActionSaved(action)
        listener.onDumbActionDeleted(action)
        checkNotNull(listener.onDumbActionUnsplit)(action)
        draftOpen = false
        listener.onDumbActionSaved(action)
        listener.onDumbActionDeleted(action)
        checkNotNull(listener.onDumbActionUnsplit)(action)

        assertEquals(listOf("save Group", "delete Group", "unsplit Group"), changes)
    }
}
