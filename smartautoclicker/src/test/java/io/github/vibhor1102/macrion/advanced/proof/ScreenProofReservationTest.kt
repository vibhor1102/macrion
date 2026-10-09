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
}
