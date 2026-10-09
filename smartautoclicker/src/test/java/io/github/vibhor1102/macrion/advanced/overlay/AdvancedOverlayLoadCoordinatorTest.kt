/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedOverlayLoadCoordinatorTest {
    private var reservation: Any? = null
    private fun coordinator() = AdvancedOverlayLoadCoordinator<String>(
        acquire = { owner -> if (reservation == null) { reservation = owner; true } else false },
        owns = { reservation === it },
        release = { if (reservation === it) reservation = null },
    )

    private fun prepare(controller: AdvancedOverlayLoadCoordinator<String>) {
        assertTrue(controller.begin())
        controller.readyForProjection()
        assertTrue(controller.beginProjection())
    }

    @Test
    fun `consent waits for a host without consuming or releasing capture ownership`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult("grant")
        assertEquals(AdvancedOverlayLoadStage.AWAITING_HOST, controller.state.value.stage)
        assertSame(controller.owner, reservation)
        val received = mutableListOf<String>()
        assertTrue(controller.transferPending { received += it; true })
        assertFalse(controller.transferPending { received += it; true })
        assertEquals(listOf("grant"), received)
        assertEquals(AdvancedOverlayLoadStage.LOADING, controller.state.value.stage)
    }

    @Test
    fun `denial frees the reservation and permits a fresh consent request`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult(null)
        assertNull(reservation)
        assertEquals(AdvancedOverlayLoadFailure.PROJECTION_DENIED, controller.state.value.failure)
        prepare(controller)
        assertSame(controller.owner, reservation)
    }

    @Test
    fun `a rejected host frees the reservation rather than treating consent as transferred`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult("grant")
        assertFalse(controller.transferPending { false })
        assertNull(reservation)
        assertEquals(AdvancedOverlayLoadFailure.HOST_REJECTED, controller.state.value.failure)
        assertTrue(controller.begin())
    }

    @Test
    fun `departing after acceptance preserves the service owned session`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult("grant")
        assertTrue(controller.transferPending { true })
        controller.close()
        assertSame(controller.owner, reservation)
        assertFalse(controller.begin())
    }

    @Test
    fun `departing before acceptance discards buffered consent and frees only its reservation`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult("grant")
        controller.close()
        assertNull(reservation)
        assertFalse(controller.transferPending { error("Departed launchers must not load capture") })
        controller.readyForProjection()
        controller.projectionResult("late grant")
        assertEquals(AdvancedOverlayLoadStage.IDLE, controller.state.value.stage)
    }

    @Test
    fun `attachment only completes an accepted load and cleanup permits a subsequent session`() {
        val controller = coordinator()
        controller.loaded()
        assertEquals(AdvancedOverlayLoadStage.IDLE, controller.state.value.stage)
        prepare(controller)
        controller.projectionResult("grant")
        assertTrue(controller.transferPending { true })
        assertEquals(AdvancedOverlayLoadStage.LOADING, controller.state.value.stage)
        controller.loaded()
        assertEquals(AdvancedOverlayLoadStage.LOADED, controller.state.value.stage)
        assertFalse(controller.begin())
        controller.sessionEnded(failed = false)
        assertNull(reservation)
        prepare(controller)
    }

    @Test
    fun `lost ownership cannot consume a valid grant or release somebody else's capture`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult("grant")
        val other = Any()
        reservation = other
        assertFalse(controller.transferPending { error("Do not reuse a grant without its reservation") })
        assertSame(other, reservation)
        assertEquals(AdvancedOverlayLoadFailure.OWNERSHIP_LOST, controller.state.value.failure)
    }

    @Test
    fun `duplicate projection results cannot replace buffered consent or trigger another load`() {
        val controller = coordinator()
        prepare(controller)
        controller.projectionResult("first")
        controller.projectionResult("duplicate")
        assertTrue(controller.transferPending { assertEquals("first", it); true })
        controller.projectionResult("late")
        assertFalse(controller.transferPending { error("Consent is single use") })
    }
}
