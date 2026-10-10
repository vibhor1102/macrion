/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list.model

import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import org.junit.Assert.*
import org.junit.Test

class ScenarioBackupSelectionTest {
    @Test
    fun `advanced selections toggle independently and select all can clear every mode`() {
        val first = ScenarioListUiState.Item.Advanced(AdvancedMacroSummary("a", "First", 1))
        val second = ScenarioListUiState.Item.Advanced(AdvancedMacroSummary("b", "Second", 1))
        val legacy = ScenarioBackupSelection(smartSelection = setOf(12), dumbSelection = setOf(34))
        val selected = requireNotNull(legacy.toggleScenarioSelectionForBackup(first))
        assertEquals(setOf("a"), selected.advancedSelection)
        assertEquals(legacy.smartSelection, selected.smartSelection)
        assertEquals(legacy.dumbSelection, selected.dumbSelection)
        assertFalse(selected.isEmpty())
        assertEquals(legacy, selected.toggleScenarioSelectionForBackup(first))
        assertTrue(selected.toggleAllScenarioSelectionForBackup(listOf(first, second)).isEmpty())
        val all = ScenarioBackupSelection().toggleAllScenarioSelectionForBackup(listOf(first, second))
        assertEquals(setOf("a", "b"), all.advancedSelection)
    }
}
