/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import android.content.Context
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters.isRequestingNotificationPermission
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters.requestScreenCapture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal class SmartPlaybackCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val processing: SmartProcessingRepository,
    private val debugging: DebuggingRepository,
    private val overlays: OverlayManager,
    private val activeSessionId: () -> Long?,
) {
    enum class StartMode {
        NOTIFICATION,
        VISIBLE_ROOT,
        AFTER_CAPTURE_GRANT,
    }

    val transitionMutex = Mutex()
    private var startJob: Job? = null
    private var switcherJob: Job? = null

    fun requestStart(mode: StartMode) {
        val sessionId = activeSessionId() ?: return
        if (startJob?.isActive == true || switcherJob?.isActive == true) return
        val scenarioId = processing.scenarioId.value

        CrashDiagnostics.record(CrashDiagnostics.Event.SCENARIO_START_REQUESTED)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // A delayed Play must not start a different scenario after the switch releases the lock.
            if (!transitionMutex.tryLock()) return@launch
            try {
                val phase = processing.detectionPhase.first {
                    it != DetectionPhase.PROJECTION_TRANSITION && it != DetectionPhase.STOPPING
                }
                if (activeSessionId() != sessionId || switcherJob?.isActive == true ||
                    (scenarioId != null && processing.scenarioId.value != scenarioId) ||
                    processing.isDetectionActive()
                ) return@launch
                val rootAllowsStart = {
                    !overlays.hasOverlayAboveRoot() &&
                        (mode == StartMode.NOTIFICATION || !overlays.isOverlayStackHidden())
                }
                if (!rootAllowsStart()) return@launch

                if (phase == DetectionPhase.INACTIVE && mode != StartMode.AFTER_CAPTURE_GRANT) {
                    if (overlays.isOverlayStackHidden()) overlays.restoreVisibility()
                    overlays.requestScreenCapture(context)
                }
                if (phase != DetectionPhase.RECORDING) return@launch

                processing.startDetection(
                    context = context,
                    liveDebugging = debugging.isDebugViewEnabled(),
                    generateReport = debugging.isDebugReportEnabled(),
                    canStart = rootAllowsStart,
                )
            } finally {
                transitionMutex.unlock()
            }
        }
        startJob = job
        job.start()
    }

    fun openSwitcherAfterPause(awaitStartup: suspend () -> Unit, openSwitcher: () -> Unit) {
        val sessionId = activeSessionId() ?: return
        if (switcherJob?.isActive == true) return

        val job = scope.launch(start = CoroutineStart.LAZY) {
            awaitStartup()
            if (activeSessionId() != sessionId || overlays.isRequestingNotificationPermission()) return@launch

            cancelPendingStart()
            transitionMutex.withLock {
                if (activeSessionId() != sessionId || overlays.isRequestingNotificationPermission()) return@withLock
                if (pauseForScenarioSwitch() && activeSessionId() == sessionId && processing.scenarioId.value != null) {
                    openSwitcher()
                }
            }
        }
        switcherJob = job
        job.start()
    }

    suspend fun pauseForScenarioSwitch(): Boolean {
        if (processing.isDetectionActive()) processing.stopDetection()
        val settledPhase = withTimeoutOrNull(SCENARIO_SWITCHER_PAUSE_TIMEOUT_MS) {
            processing.detectionPhase.first { phase ->
                phase == DetectionPhase.RECORDING || phase == DetectionPhase.INACTIVE || phase == DetectionPhase.ERROR
            }
        }
        return settledPhase == DetectionPhase.RECORDING
    }

    fun cancelPendingStart() {
        startJob?.cancel()
        startJob = null
    }

    fun cancelPendingRequests() {
        switcherJob?.cancel()
        switcherJob = null
        cancelPendingStart()
    }
}

private const val SCENARIO_SWITCHER_PAUSE_TIMEOUT_MS = 5_000L
