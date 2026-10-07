/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.core.common.overlays.base.Overlay
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayMacroProofOverlayDrainTest {
    @Test
    fun `delayed removal ending in null permits capture cleanup and reservation release`() = runTest {
        val proof = Proof()
        val cleanup = launch { proof.closeLoadedSession() }
        runCurrent()
        advanceTimeBy(100L)

        assertFalse(cleanup.isCompleted)
        assertFalse(proof.captureStopped)
        assertTrue(proof.reservationHeld)

        proof.removeOverlay()
        runCurrent()

        assertTrue(cleanup.isCompleted)
        assertTrue(proof.captureStopped)
        assertFalse(proof.reservationHeld)
    }

    @Test
    fun `already empty stack permits cleanup without another navigation emission`() = runTest {
        val proof = Proof()
        proof.removeOverlay()

        proof.closeLoadedSession()

        assertTrue(proof.captureStopped)
        assertFalse(proof.reservationHeld)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun `removal timeout does not release capture or reservation ownership`() = runTest {
        val proof = Proof()
        val cleanup = async { runCatching { proof.closeLoadedSession() } }
        runCurrent()
        advanceTimeBy(TIMEOUT_MS)
        runCurrent()

        val failure = cleanup.await().exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("The live overlay has not confirmed removal.", failure?.message)
        assertFalse(proof.captureStopped)
        assertTrue(proof.reservationHeld)
    }

    private class Proof {
        private val stackTop = MutableStateFlow<Overlay?>(mockk<Overlay>())
        private var empty = false
        private val overlays = mockk<OverlayManager> {
            every { isEmpty() } answers { empty }
            every { backStackTopFlow } returns stackTop
        }
        var captureStopped = false
            private set
        var reservationHeld = true
            private set

        fun removeOverlay() {
            empty = true
            stackTop.value = null
        }

        suspend fun closeLoadedSession() {
            overlays.awaitEmptyForProof(TIMEOUT_MS)
            captureStopped = true
            reservationHeld = false
        }
    }

    private companion object {
        const val TIMEOUT_MS = 500L
    }
}
