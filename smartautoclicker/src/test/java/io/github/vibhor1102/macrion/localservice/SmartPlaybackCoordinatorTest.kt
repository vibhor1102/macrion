/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import android.content.Context
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.localservice.SmartPlaybackCoordinator.StartMode
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SmartPlaybackCoordinatorTest {
    private val phase = MutableStateFlow(DetectionPhase.PROJECTION_TRANSITION)
    private val scenario = MutableStateFlow<Identifier?>(Identifier(databaseId = 11L))
    private val processing = mockk<SmartProcessingRepository>(relaxed = true) {
        every { detectionPhase } returns phase
        every { scenarioId } returns scenario
        every { isDetectionActive() } answers { phase.value == DetectionPhase.DETECTING }
        every { stopDetection() } answers { phase.value = DetectionPhase.STOPPING }
    }
    private val overlays = mockk<OverlayManager>(relaxed = true)
    private val debugging = mockk<DebuggingRepository> {
        every { isDebugViewEnabled() } returns true
        every { isDebugReportEnabled() } returns false
    }
    private val context = mockk<Context>()
    private var session: Long? = 1

    private fun coordinator(scope: CoroutineScope) =
        SmartPlaybackCoordinator(context, scope, processing, debugging, overlays) { session }

    @Test
    fun `repeated play requests wait for capture and start detection once`() = runTest {
        val playback = coordinator(this)
        playback.requestStart(StartMode.AFTER_CAPTURE_GRANT)
        playback.requestStart(StartMode.NOTIFICATION)
        runCurrent()
        coVerify(exactly = 0) { processing.startDetection(any(), any(), any(), any()) }

        phase.value = DetectionPhase.RECORDING
        runCurrent()

        coVerify(exactly = 1) { processing.startDetection(context, liveDebugging = true, generateReport = false, canStart = any()) }
        assertFalse(playback.transitionMutex.isLocked)
    }

    @Test
    fun `a waiting request cannot start a replacement service session`() = runTest {
        val playback = coordinator(this)
        playback.requestStart(StartMode.NOTIFICATION)
        runCurrent()
        session = 2

        phase.value = DetectionPhase.RECORDING
        runCurrent()

        coVerify(exactly = 0) { processing.startDetection(any(), any(), any(), any()) }
    }

    @Test
    fun `queued play cannot start a different scenario installed before it runs`() = runTest {
        val playback = coordinator(this)
        phase.value = DetectionPhase.RECORDING
        playback.transitionMutex.lock()
        playback.requestStart(StartMode.NOTIFICATION)
        scenario.value = Identifier(databaseId = 12L)
        playback.transitionMutex.unlock()
        runCurrent()

        coVerify(exactly = 0) { processing.startDetection(any(), any(), any(), any()) }
    }

    @Test
    fun `notification play rechecks whether the root is obstructed`() = runTest {
        val playback = coordinator(this)
        playback.requestStart(StartMode.NOTIFICATION)
        runCurrent()

        every { overlays.hasOverlayAboveRoot() } returns true
        phase.value = DetectionPhase.RECORDING
        runCurrent()

        coVerify(exactly = 0) { processing.startDetection(any(), any(), any(), any()) }
    }

    @Test
    fun `a notification switcher reserves playback through startup and pausing`() = runTest {
        val playback = coordinator(this)
        val started = CompletableDeferred<Unit>()
        var openings = 0
        phase.value = DetectionPhase.DETECTING
        playback.openSwitcherAfterPause({ started.await() }) { openings++ }
        playback.openSwitcherAfterPause({ started.await() }) { openings++ }
        playback.requestStart(StartMode.NOTIFICATION)
        runCurrent()
        assertEquals(0, openings)

        started.complete(Unit)
        runCurrent()
        assertTrue(playback.transitionMutex.isLocked)
        assertEquals(DetectionPhase.STOPPING, phase.value)
        playback.requestStart(StartMode.NOTIFICATION)
        phase.value = DetectionPhase.RECORDING
        runCurrent()

        assertEquals(1, openings)
        assertFalse(playback.transitionMutex.isLocked)
        verify(exactly = 1) { processing.stopDetection() }
        coVerify(exactly = 0) { processing.startDetection(any(), any(), any(), any()) }
    }

    @Test
    fun `stopping a session cancels pending switcher work and releases its lock`() = runTest {
        val playback = coordinator(this)
        phase.value = DetectionPhase.DETECTING
        var openings = 0
        playback.openSwitcherAfterPause({}) { openings++ }
        runCurrent()
        assertTrue(playback.transitionMutex.isLocked)

        playback.cancelPendingRequests()
        phase.value = DetectionPhase.RECORDING
        runCurrent()

        assertEquals(0, openings)
        assertFalse(playback.transitionMutex.isLocked)
    }
}
