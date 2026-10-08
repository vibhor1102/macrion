/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdvancedMacroLibraryCreationRequestTest {
    @Test
    fun `a submitted name is consumed once and completed identity survives restoration`() {
        val state = SavedStateHandle()
        val request = AdvancedMacroLibraryCreationRequest(state)
        assertEquals("Battle", request.take("Battle"))
        request.began("Battle")
        assertNull(request.take("Battle"))
        request.completed("created-id")

        val restored = AdvancedMacroLibraryCreationRequest(SavedStateHandle(
            state.keys().associateWith { state.get<Any?>(it) },
        ))
        assertEquals("created-id", restored.createdId)
        assertNull(restored.interruptedName)
        assertNull(restored.take("Battle"))
    }

    @Test
    fun `interrupted creation exposes the preserved name but never retries automatically`() {
        val state = SavedStateHandle()
        val request = AdvancedMacroLibraryCreationRequest(state)
        assertEquals("Battle", request.take("Battle"))
        request.began("Battle")

        val restored = AdvancedMacroLibraryCreationRequest(SavedStateHandle(
            state.keys().associateWith { state.get<Any?>(it) },
        ))
        assertEquals("Battle", restored.interruptedName)
        assertNull(restored.createdId)
        assertNull(restored.take("Battle"))
        restored.failed()
        assertNull(restored.interruptedName)
        assertNull(restored.take("Battle"))
    }
}
