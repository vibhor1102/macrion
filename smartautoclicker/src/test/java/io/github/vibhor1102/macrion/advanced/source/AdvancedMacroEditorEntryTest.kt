/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdvancedMacroEditorEntryTest {
    @Test
    fun `ordinary entry requires deliberate selection`() {
        assertEquals("selected", AdvancedMacroEditorEntry(true, "selected").selectedMacroId(null))
        assertEquals("restored", AdvancedMacroEditorEntry(true, "selected").selectedMacroId("restored"))
        assertEquals("imported", AdvancedMacroEditorEntry(true, "selected").selectedMacroId("restored", "imported"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `missing ordinary selection cannot fall back to a sample`() {
        AdvancedMacroEditorEntry(true, null).selectedMacroId(null)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `empty ordinary selection cannot fall back to a sample`() {
        AdvancedMacroEditorEntry(true, "").selectedMacroId(null)
    }

    @Test
    fun `diagnostics retain optional sample selection`() {
        assertNull(AdvancedMacroEditorEntry(false, null).selectedMacroId(null))
        assertEquals("saved-proof", AdvancedMacroEditorEntry(false, null).selectedMacroId("saved-proof"))
    }
}
