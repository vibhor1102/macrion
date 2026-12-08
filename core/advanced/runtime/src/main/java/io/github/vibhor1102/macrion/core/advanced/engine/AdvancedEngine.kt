/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.advanced.engine

import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedRunError
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRunOutcome
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRuntime
import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.PrintWriter
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

/**
 * Single Kotlin owner for Advanced mode script execution, capture, native detection, and cleanup.
 *
 * Kotlin owns permissions, MediaProjection lifecycle, gesture dispatch eligibility, timeouts, and
 * resource disposal; Python only decides what action to take next.
 */
@Singleton
class AdvancedEngine internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val screenSource: ScreenFrameSource,
    private val actionExecutor: AndroidActionExecutor,
    private val pythonRuntime: PythonRuntime,
) : Dumpable {

    @Inject
    constructor(
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
        displayConfigManager: DisplayConfigManager,
        displayRecorder: DisplayRecorder,
        actionExecutor: AndroidActionExecutor,
        pythonRuntime: PythonRuntime,
    ) : this(
        ioDispatcher = ioDispatcher,
        screenSource = DisplayRecorderFrameSource(displayConfigManager, displayRecorder),
        actionExecutor = actionExecutor,
        pythonRuntime = pythonRuntime,
    )

    // ImageDetector requires all calls (init, setScreenBitmap, detectImage, close) on one pinned OS thread.
    private val detectorDispatcher = Executors.newSingleThreadExecutor { task ->
        Thread(task, "MacrionAdvDetector").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val lifecycleLock = Any()
    private val runCounter = AtomicLong()

    private val _state = MutableStateFlow<AdvancedExecutionState>(AdvancedExecutionState.Idle)
    val state: StateFlow<AdvancedExecutionState> = _state.asStateFlow()

    @Volatile private var activeRun: ActiveRun? = null
    @Volatile private var lastMetrics: RunMetrics? = null

    data class RunMetrics(
        val runId: String,
        val startupDurationMs: Long,
        val firstFrameDelayMs: Long?,
        val totalCaptures: Long,
        val peakRetainedFrames: Int,
        val totalDurationMs: Long,
    )

    private class ActiveRun(
        val runId: String,
        val script: AdvancedScript,
        val scope: CoroutineScope,
        val startedAtMs: Long,
    ) {
        val stopped = AtomicBoolean(false)
        val geometryGeneration = AtomicLong(0)
        @Volatile var stopReason: AdvancedStopReason? = null
        @Volatile var bridge: AdvancedCapabilityBridgeImpl? = null
        @Volatile var detector: ImageDetector? = null
        @Volatile var geometryListener: ((Context) -> Unit)? = null
        @Volatile var workerThread: Thread? = null
        val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val cleanedUp = CompletableDeferred<Unit>()
    }

    fun isActive(): Boolean = activeRun != null || _state.value.isActive

    fun isIdle(): Boolean = activeRun == null && !_state.value.isActive

    fun getLastMetrics(): RunMetrics? = lastMetrics

    fun start(
        resultCode: Int,
        data: Intent,
        script: AdvancedScript,
        templateProvider: AdvancedTemplateProvider,
        maxDurationMs: Long? = null,
        imageDetectorFactory: () -> ImageDetector? = NativeDetector::newInstance,
        onSessionEnded: () -> Unit = {},
    ): Boolean {
        val run = synchronized(lifecycleLock) {
            if (!isIdle()) return false
            val displaySize = screenSource.displayConfig.sizePx
            if (displaySize.x <= 0 || displaySize.y <= 0) {
                _state.value = AdvancedExecutionState.Failed(
                    runId = "none",
                    scriptId = script.id,
                    scriptName = script.name,
                    error = AdvancedRunError.ProjectionFailed("Display geometry is unavailable"),
                    durationMs = 0L,
                    logs = emptyList(),
                )
                return false
            }

            val runId = "adv-${runCounter.incrementAndGet()}"
            val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
            val created = ActiveRun(
                runId = runId,
                script = script,
                scope = scope,
                startedAtMs = System.currentTimeMillis(),
            )
            activeRun = created
            _state.value = AdvancedExecutionState.Starting(runId, script.id, script.name)
            created
        }

        run.scope.launch(start = CoroutineStart.ATOMIC) {
            runSession(run, resultCode, data, templateProvider, maxDurationMs, imageDetectorFactory, onSessionEnded)
        }
        return true
    }

    fun stop(reason: AdvancedStopReason = AdvancedStopReason.USER_STOP) {
        val run = synchronized(lifecycleLock) { activeRun } ?: return
        signalStop(run, reason)
    }

    suspend fun stopAndAwait(
        reason: AdvancedStopReason = AdvancedStopReason.USER_STOP,
        timeoutMs: Long = STOP_DRAIN_TIMEOUT_MS,
    ): Boolean {
        val run = synchronized(lifecycleLock) { activeRun } ?: return true
        signalStop(run, reason)
        return withTimeoutOrNull(timeoutMs) {
            run.cleanedUp.await()
            true
        } ?: false
    }

    fun stopNowForAccessibilityLoss() {
        stop(AdvancedStopReason.ACCESSIBILITY_LOST)
    }

    fun resetToIdle() {
        synchronized(lifecycleLock) {
            if (activeRun == null) _state.value = AdvancedExecutionState.Idle
        }
    }

    private fun signalStop(run: ActiveRun, reason: AdvancedStopReason) {
        if (!run.stopped.compareAndSet(false, true)) return
        run.stopReason = reason
        synchronized(lifecycleLock) {
            if (activeRun === run) {
                _state.value = AdvancedExecutionState.Stopping(
                    runId = run.runId,
                    scriptId = run.script.id,
                    scriptName = run.script.name,
                    reason = reason,
                )
            }
        }
        run.scope.cancel(CancellationException("Stopped: ${reason.wireName}"))
        try {
            pythonRuntime.stopScript(run.runId, reason.wireName, interrupt = true)
        } catch (error: Exception) {
            Log.w(TAG, "Failed to signal Python runtime stop for ${run.runId}", error)
        }
    }

    private suspend fun runSession(
        run: ActiveRun,
        resultCode: Int,
        data: Intent,
        templateProvider: AdvancedTemplateProvider,
        maxDurationMs: Long?,
        imageDetectorFactory: () -> ImageDetector?,
        onSessionEnded: () -> Unit,
    ) {
        var startupDurationMs = 0L
        var terminalState: AdvancedExecutionState? = null
        try {
            val setupOutcome = withContext(detectorDispatcher) {
                if (run.stopped.get()) return@withContext SetupOutcome.Stopped
                val detector = imageDetectorFactory() ?: return@withContext SetupOutcome.Error(
                    AdvancedRunError.NativeDetectorUnavailable("Native image detector library could not be loaded"),
                )
                run.detector = detector
                detector.init()

                val listener: (Context) -> Unit = { onDisplayGeometryChanged(run) }
                run.geometryListener = listener
                screenSource.addDisplayGeometryListener(listener)

                val ready = withTimeoutOrNull(STARTUP_TIMEOUT_MS) {
                    screenSource.startProjection(
                        resultCode = resultCode,
                        data = data,
                        stoppedListener = {
                            Log.w(TAG, "MediaProjection revoked during Advanced run ${run.runId}")
                            signalStop(run, AdvancedStopReason.PROJECTION_REVOKED)
                        },
                        onContentResize = { onDisplayGeometryChanged(run) },
                        onContentVisibleAgain = { onDisplayGeometryChanged(run) },
                    )
                    if (!screenSource.startScreenRecord(screenSource.displayConfig)) {
                        return@withTimeoutOrNull false
                    }
                    screenSource.validateScreenCapture()
                }
                when (ready) {
                    null -> SetupOutcome.Error(AdvancedRunError.StartupTimeout("Timed out waiting for screen capture"))
                    false -> SetupOutcome.Error(AdvancedRunError.ProjectionFailed("Screen capture failed to start"))
                    true -> SetupOutcome.Ready(detector)
                }
            }

            if (run.stopped.get() || setupOutcome !is SetupOutcome.Ready) {
                val reason = run.stopReason ?: AdvancedStopReason.USER_STOP
                val error = (setupOutcome as? SetupOutcome.Error)?.error
                terminalState = buildTerminalState(
                    run = run,
                    outcome = null,
                    error = if (run.stopped.get()) null else error,
                    stopReason = reason,
                )
                return
            }

            val bridge = AdvancedCapabilityBridgeImpl(
                sessionScope = run.scope,
                detectorDispatcher = detectorDispatcher,
                screenSource = screenSource,
                actionExecutor = actionExecutor,
                imageDetector = setupOutcome.detector,
                templateProvider = templateProvider,
                isStopped = run.stopped,
                stopReasonProvider = { run.stopReason },
                geometryGeneration = run.geometryGeneration,
            )
            run.bridge = bridge
            startupDurationMs = (System.currentTimeMillis() - run.startedAtMs).coerceAtLeast(0L)
            synchronized(lifecycleLock) {
                if (activeRun === run && !run.stopped.get()) {
                    _state.value = AdvancedExecutionState.Running(
                        runId = run.runId,
                        scriptId = run.script.id,
                        scriptName = run.script.name,
                        startedAtMs = run.startedAtMs,
                    )
                }
            }

            val timeoutWatcher = maxDurationMs?.let { limit ->
                run.scope.launch {
                    delay(limit)
                    signalStop(run, AdvancedStopReason.TIMEOUT)
                }
            }

            val pythonDeferred = CompletableDeferred<PythonRunOutcome>()
            run.workerThread = thread(
                start = true,
                isDaemon = true,
                name = "MacrionAdvanced-${run.runId}",
            ) {
                try {
                    val result = pythonRuntime.runScript(
                        runId = run.runId,
                        scriptName = "${run.script.name}.py",
                        source = run.script.source,
                        bridge = bridge,
                        settingsJson = run.script.settingsJson,
                        dataDirPath = run.script.dataDir?.absolutePath,
                        logDirPath = run.script.logDir?.absolutePath,
                        projectDirPath = run.script.projectDir?.absolutePath,
                        onLog = { line ->
                            synchronized(run.logs) {
                                run.logs.add(line)
                                if (run.logs.size > MAX_LOG_LINES) run.logs.removeAt(0)
                            }
                            synchronized(lifecycleLock) {
                                val current = _state.value
                                if (activeRun === run && current is AdvancedExecutionState.Running && !run.stopped.get()) {
                                    _state.value = current.copy(lastLog = line)
                                }
                            }
                        },
                    )
                    pythonDeferred.complete(result)
                } catch (error: Throwable) {
                    pythonDeferred.completeExceptionally(error)
                }
            }

            val outcome = try {
                pythonDeferred.await()
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(PYTHON_CANCEL_GRACE_MS) {
                        pythonDeferred.await()
                    }
                }
            } catch (error: Exception) {
                PythonRunOutcome(
                    status = "error",
                    errorType = error.javaClass.simpleName,
                    errorMessage = error.message ?: "Python execution failed",
                )
            } finally {
                timeoutWatcher?.cancel()
            }

            terminalState = buildTerminalState(
                run = run,
                outcome = outcome,
                error = null,
                stopReason = run.stopReason ?: AdvancedStopReason.USER_STOP,
            )
        } catch (cancelled: CancellationException) {
            if (terminalState == null) {
                terminalState = buildTerminalState(
                    run = run,
                    outcome = null,
                    error = null,
                    stopReason = run.stopReason ?: AdvancedStopReason.USER_STOP,
                )
            }
        } catch (error: Exception) {
            Log.e(TAG, "Advanced run ${run.runId} failed unexpectedly", error)
            if (terminalState == null) {
                terminalState = buildTerminalState(
                    run = run,
                    outcome = null,
                    error = AdvancedRunError.InternalError(error.message ?: error.javaClass.simpleName),
                    stopReason = run.stopReason ?: AdvancedStopReason.USER_STOP,
                )
            }
        } finally {
            withContext(NonCancellable) {
                val resolvedState = terminalState ?: buildTerminalState(
                    run = run,
                    outcome = null,
                    error = null,
                    stopReason = run.stopReason ?: AdvancedStopReason.USER_STOP,
                )
                cleanupRun(run, startupDurationMs, resolvedState)
                try {
                    onSessionEnded()
                } catch (error: Exception) {
                    Log.w(TAG, "onSessionEnded callback failed", error)
                }
            }
        }
    }

    private fun onDisplayGeometryChanged(run: ActiveRun) {
        if (run.stopped.get()) return
        run.geometryGeneration.incrementAndGet()
        run.scope.launch(detectorDispatcher) {
            if (run.stopped.get()) return@launch
            if (screenSource.isCaptureAreaIncompatible()) {
                signalStop(run, AdvancedStopReason.CAPTURE_INCOMPATIBLE)
                return@launch
            }
            try {
                screenSource.resizeDisplay(screenSource.displayConfig)
                run.geometryGeneration.incrementAndGet()
            } catch (error: Exception) {
                Log.w(TAG, "Display resize failed during Advanced run ${run.runId}", error)
                signalStop(run, AdvancedStopReason.CAPTURE_INCOMPATIBLE)
            }
        }
    }

    private fun buildTerminalState(
        run: ActiveRun,
        outcome: PythonRunOutcome?,
        error: AdvancedRunError?,
        stopReason: AdvancedStopReason,
    ): AdvancedExecutionState {
        val durationMs = (System.currentTimeMillis() - run.startedAtMs).coerceAtLeast(0L)
        val logs = synchronized(run.logs) { run.logs.toList() }.ifEmpty { outcome?.logs.orEmpty() }
        return when {
            error != null -> AdvancedExecutionState.Failed(run.runId, run.script.id, run.script.name, error, durationMs, logs)
            run.stopped.get() -> AdvancedExecutionState.Stopped(run.runId, run.script.id, run.script.name, stopReason, durationMs, logs)
            outcome?.status == "completed" -> AdvancedExecutionState.Completed(run.runId, run.script.id, run.script.name, durationMs, logs)
            outcome?.status == "stopped" -> AdvancedExecutionState.Stopped(
                runId = run.runId,
                scriptId = run.script.id,
                scriptName = run.script.name,
                reason = parseStopReason(outcome.reason) ?: AdvancedStopReason.SCRIPT_STOP,
                durationMs = durationMs,
                logs = logs,
            )
            else -> AdvancedExecutionState.Failed(
                runId = run.runId,
                scriptId = run.script.id,
                scriptName = run.script.name,
                error = AdvancedRunError.PythonRuntimeError(
                    errorType = outcome?.errorType ?: "PythonError",
                    message = outcome?.errorMessage ?: "Script failed",
                    line = outcome?.errorLine,
                    traceback = outcome?.traceback,
                ),
                durationMs = durationMs,
                logs = logs,
            )
        }
    }

    private suspend fun cleanupRun(
        run: ActiveRun,
        startupDurationMs: Long,
        terminalState: AdvancedExecutionState,
    ) {
        run.stopped.set(true)
        run.scope.cancel()

        val bridge = run.bridge
        val firstFrameTs = bridge?.firstFrameTimestampMs
        lastMetrics = RunMetrics(
            runId = run.runId,
            startupDurationMs = startupDurationMs,
            firstFrameDelayMs = firstFrameTs?.let { (it - run.startedAtMs).coerceAtLeast(0L) },
            totalCaptures = bridge?.totalCaptures() ?: 0L,
            peakRetainedFrames = bridge?.peakRetainedFrames ?: 0,
            totalDurationMs = (System.currentTimeMillis() - run.startedAtMs).coerceAtLeast(0L),
        )

        run.geometryListener?.let { listener ->
            runCleanup("remove display listener") { screenSource.removeDisplayGeometryListener(listener) }
        }

        withContext(detectorDispatcher) {
            runCleanup("close native image detector") { run.detector?.close() }
            runCleanup("release bridge frames & templates") { bridge?.releaseAllResources() }
            try {
                screenSource.stopProjection()
            } catch (error: Exception) {
                Log.e(TAG, "Could not stop screen projection", error)
            }
        }
        run.detector = null
        run.bridge = null

        synchronized(lifecycleLock) {
            if (activeRun === run) {
                activeRun = null
                _state.value = terminalState
            }
        }
        run.cleanedUp.complete(Unit)
    }

    private inline fun runCleanup(description: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.e(TAG, "Could not $description", error)
        }
    }

    private fun parseStopReason(wireName: String?): AdvancedStopReason? =
        AdvancedStopReason.entries.firstOrNull { it.wireName == wireName }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = "${prefix.addDumpTabulationLvl()}- "
        writer.apply {
            append(prefix).println("* AdvancedEngine:")
            append(contentPrefix).append("State=").append(_state.value.toString()).println()
            append(contentPrefix).append("PythonInitialized=").append(pythonRuntime.isInitialized().toString()).println()
            lastMetrics?.let { m ->
                append(contentPrefix).append("LastRun=${m.runId} startupMs=${m.startupDurationMs} ")
                    .append("firstFrameMs=${m.firstFrameDelayMs} captures=${m.totalCaptures} ")
                    .append("peakFrames=${m.peakRetainedFrames} totalMs=${m.totalDurationMs}")
                    .println()
            }
        }
    }

    private sealed interface SetupOutcome {
        data object Stopped : SetupOutcome
        data class Error(val error: AdvancedRunError) : SetupOutcome
        data class Ready(val detector: ImageDetector) : SetupOutcome
    }

    private companion object {
        const val TAG = "AdvancedEngine"
        const val STARTUP_TIMEOUT_MS = 5_000L
        const val STOP_DRAIN_TIMEOUT_MS = 2_500L
        const val PYTHON_CANCEL_GRACE_MS = 800L
        const val MAX_LOG_LINES = 200
    }
}
