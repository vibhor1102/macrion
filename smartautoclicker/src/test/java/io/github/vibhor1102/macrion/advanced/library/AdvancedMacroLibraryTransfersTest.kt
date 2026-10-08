/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedMacroLibraryTransfersTest {
    @Test
    fun `restored export retains its original immutable identity and is consumed once`() {
        val state = SavedStateHandle()
        val original = AdvancedMacroLibraryTransfers(state)
        assertTrue(original.beginExport("original-id"))
        assertFalse(original.beginExport("other-id"))
        assertFalse(original.beginImport())

        val restored = AdvancedMacroLibraryTransfers(SavedStateHandle(
            state.keys().associateWith { state.get<Any?>(it) },
        ))
        assertTrue(restored.pending)
        assertFalse(restored.takeImport())
        assertEquals("original-id", restored.takeExport())
        assertFalse(restored.pending)
        assertNull(restored.takeExport())
        assertTrue(restored.beginExport("other-id"))
        assertEquals("other-id", restored.takeExport())
    }

    @Test
    fun `import recreation and picker cancellation cannot retain an old export identity`() {
        val state = SavedStateHandle()
        val original = AdvancedMacroLibraryTransfers(state)
        assertFalse(original.beginExport(" "))
        assertTrue(original.beginExport("old-id"))
        original.cancel()
        assertTrue(original.beginImport())

        val restored = AdvancedMacroLibraryTransfers(SavedStateHandle(
            state.keys().associateWith { state.get<Any?>(it) },
        ))
        assertNull(restored.takeExport())
        assertTrue(restored.pending)
        assertTrue(restored.takeImport())
        assertFalse(restored.takeImport())
        assertFalse(restored.pending)
        assertTrue(restored.beginExport("new-id"))
        restored.cancel()
        assertNull(restored.takeExport())
        assertTrue(restored.beginImport())
    }
}
