/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ScreenProofReservationTest {
    private val owner = Any()

    @After
    fun release() { ScreenProofReservation.release(owner) }

    @Test
    fun `a pending macro load protects its live files but permits deleting another macro`() {
        assertTrue(ScreenProofReservation.tryAcquire(owner, "macro-a"))
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-a"))
        assertTrue(ScreenProofReservation.state.value.canDeleteMacro("macro-b"))
        assertThrows(IllegalStateException::class.java) {
            ScreenProofReservation.withMacroDeletionAllowed("macro-a") { error("Must not delete loaded files") }
        }
        assertEquals("deleted", ScreenProofReservation.withMacroDeletionAllowed("macro-b") { "deleted" })
    }

    @Test
    fun `an unidentified diagnostic reservation conservatively protects every macro`() {
        assertTrue(ScreenProofReservation.tryAcquire(owner))
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-a"))
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-b"))
    }

    @Test
    fun `only the owner can release the macro deletion guard`() {
        assertTrue(ScreenProofReservation.tryAcquire(owner, "macro-a"))
        ScreenProofReservation.release(Any())
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-a"))
        assertFalse(ScreenProofReservation.tryAcquire(Any(), "macro-b"))
        ScreenProofReservation.release(owner)
        assertTrue(ScreenProofReservation.state.value.canDeleteMacro("macro-a"))
        assertEquals(null, ScreenProofReservation.state.value.macroId)
    }
    @Test
    fun `switch pins both macros until commit and failed switches preserve the original`() {
        assertTrue(ScreenProofReservation.tryAcquire(owner, "macro-a"))
        assertFalse(ScreenProofReservation.beginMacroSwitch(Any(), "macro-b"))
        assertTrue(ScreenProofReservation.beginMacroSwitch(owner, "macro-b"))
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-a"))
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-b"))
        assertTrue(ScreenProofReservation.state.value.canDeleteMacro("macro-c"))
        assertFalse(ScreenProofReservation.completeMacroSwitch(owner, "macro-c"))
        ScreenProofReservation.cancelMacroSwitch(owner)
        assertEquals("macro-a", ScreenProofReservation.state.value.macroId)
        assertTrue(ScreenProofReservation.state.value.canDeleteMacro("macro-b"))
        assertTrue(ScreenProofReservation.beginMacroSwitch(owner, "macro-b"))
        assertTrue(ScreenProofReservation.completeMacroSwitch(owner, "macro-b"))
        assertTrue(ScreenProofReservation.state.value.canDeleteMacro("macro-a"))
        assertFalse(ScreenProofReservation.state.value.canDeleteMacro("macro-b"))
    }

    @Test
    fun `late switch cannot acquire or alter a replacement session`() {
        assertTrue(ScreenProofReservation.tryAcquire(owner, "macro-a"))
        assertTrue(ScreenProofReservation.beginMacroSwitch(owner, "macro-b"))
        ScreenProofReservation.release(owner)
        val replacement = Any()
        try {
            assertTrue(ScreenProofReservation.tryAcquire(replacement, "macro-c"))
            assertFalse(ScreenProofReservation.completeMacroSwitch(owner, "macro-b"))
            ScreenProofReservation.cancelMacroSwitch(owner)
            assertEquals("macro-c", ScreenProofReservation.state.value.macroId)
        } finally { ScreenProofReservation.release(replacement) }
    }

}
