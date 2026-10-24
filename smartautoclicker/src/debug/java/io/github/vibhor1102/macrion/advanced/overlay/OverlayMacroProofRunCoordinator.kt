/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** A loaded overlay owns capture; each Play owns only these disposable worker/detection resources. */
internal interface OverlayMacroProofRun {
    val state: StateFlow<PythonWorkerProofState>
    suspend fun start()
    fun stop()
    suspend fun stopAndDrain()
    suspend fun close(outcome: PythonWorkerProofStatus)
}

internal data class OverlayMacroProofRunState(
    val document: AdvancedMacroDocument? = null,
    val worker: PythonWorkerProofState = PythonWorkerProofState(),
)

/** Main-thread coordinator. Late preparation/results cannot resurrect a stopped run. */
internal class OverlayMacroProofRunCoordinator(
    private val scope: CoroutineScope,
    private val snapshot: suspend () -> AdvancedMacroDocument,
    private val factory: (AdvancedMacroDocument, () -> Boolean) -> OverlayMacroProofRun,
) {
    private val mutableState = MutableStateFlow(OverlayMacroProofRunState())
    val state: StateFlow<OverlayMacroProofRunState> = mutableState.asStateFlow()
    @Volatile private var active: Run? = null
    @Volatile private var closed = false

    fun play(): Boolean {
        if (closed || active != null) return false
        val run = Run()
        active = run
        mutableState.value = mutableState.value.copy(worker = PythonWorkerProofState(
            status = PythonWorkerProofStatus.STARTING,
            events = listOf("Loading the latest saved revision for this Play."),
        ))
        run.preparation = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val document = snapshot()
                if (!isAllowed(run)) return@launch
                mutableState.value = mutableState.value.copy(document = document)
                val runner = factory(document) { isAllowed(run) }
                run.runner = runner
                run.observation = scope.launch(start = CoroutineStart.LAZY) {
                    runner.state.collect { worker ->
                        if (!isAllowed(run) || worker.status == PythonWorkerProofStatus.IDLE) return@collect
                        mutableState.value = mutableState.value.copy(worker = worker)
                        when (worker.status) {
                            PythonWorkerProofStatus.COMPLETED, PythonWorkerProofStatus.STOPPED,
                            PythonWorkerProofStatus.ERROR -> finish(run, worker.status, "The run ended; draining its host work.")
                            else -> Unit
                        }
                    }
                }
                run.observation?.start()
                runner.start()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isAllowed(run)) finish(run, PythonWorkerProofStatus.ERROR, "Unable to run the saved macro: ${error.message}")
            }
        }
        run.preparation?.start()
        return true
    }

    fun stop() {
        active?.let { run ->
            if (run.allowed.get()) finish(run, PythonWorkerProofStatus.STOPPED, "Stop requested; rejecting further host commands.")
            else if (run.cleanup?.isActive != true) beginCleanup(run)
        }
    }

    /** Close of the loaded session calls this before releasing its shared capture/overlay reservation. */
    suspend fun stopAndDrain() {
        val run = active ?: return
        stop()
        run.cleanup?.join()
        check(active !== run) { "The macro run has not finished its cleanup." }
    }

    suspend fun reset() {
        check(!closed)
        stopAndDrain()
        mutableState.value = OverlayMacroProofRunState()
    }

    suspend fun close() {
        closed = true
        stopAndDrain()
    }

    private fun isAllowed(run: Run): Boolean = !closed && active === run && run.allowed.get()

    private fun finish(run: Run, outcome: PythonWorkerProofStatus, event: String) {
        if (active !== run || !run.allowed.compareAndSet(true, false)) return
        run.outcome = outcome
        // The guard is invalidated before asking Python/host jobs to stop.
        run.runner?.stop()
        updateWorker(PythonWorkerProofStatus.STOPPING, event)
        beginCleanup(run)
    }

    private fun beginCleanup(run: Run) {
        run.cleanup = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(NonCancellable) {
                    run.preparation?.cancelAndJoin()
                    run.runner?.stopAndDrain()
                    run.observation?.cancelAndJoin()
                    run.runner?.close(run.outcome)
                    if (active === run) {
                        active = null
                        updateWorker(run.outcome, "Run resources released; the loaded overlay is ready for another Play.")
                    }
                }
            } catch (error: Exception) {
                // Keep Play blocked: no new worker may reuse capture before old physical work drains.
                updateWorker(PythonWorkerProofStatus.STOPPING, "Run cleanup failed: ${error.message}. Stop can retry.")
            }
        }
        run.cleanup?.start()
    }

    private fun updateWorker(status: PythonWorkerProofStatus, event: String) {
        mutableState.value = mutableState.value.copy(worker = mutableState.value.worker.copy(
            status = status, events = (mutableState.value.worker.events + event).takeLast(60),
        ))
    }

    private class Run {
        val allowed = AtomicBoolean(true)
        var runner: OverlayMacroProofRun? = null
        var preparation: Job? = null
        var observation: Job? = null
        var cleanup: Job? = null
        var outcome = PythonWorkerProofStatus.STOPPED
    }
}
