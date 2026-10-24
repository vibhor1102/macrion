/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deferred host work exercises cleanup races without Python, capture, or physical gestures. */
@OptIn(ExperimentalCoroutinesApi::class)
class OverlayMacroProofRunCoordinatorTest {

    @Test
    fun `Stop during snapshot rejects its late result and holds Play until preparation finishes`() = runTest {
        val snapshotResult = CompletableDeferred<AdvancedMacroDocument>()
        var snapshotReads = 0
        val proof = Proof(this, snapshot = {
            snapshotReads++
            // Disk work may finish despite coroutine cancellation; its result must not start a run.
            withContext(NonCancellable) { snapshotResult.await() }
        })

        assertTrue(proof.coordinator.play())
        runCurrent()
        assertEquals(1, snapshotReads)
        proof.coordinator.stop()
        val stopped = launch { proof.coordinator.stopAndDrain() }
        runCurrent()

        assertEquals(PythonWorkerProofStatus.STOPPING, proof.state.worker.status)
        assertFalse(stopped.isCompleted)
        assertFalse(proof.coordinator.play())
        assertTrue(proof.runners.isEmpty())

        snapshotResult.complete(document(1))
        runCurrent()
        assertTrue(stopped.isCompleted)
        assertTrue(proof.runners.isEmpty())
        assertEquals(null, proof.state.document)
        assertEquals(PythonWorkerProofStatus.STOPPED, proof.state.worker.status)
        assertTrue(proof.coordinator.play())
        runCurrent()
        assertEquals(2, snapshotReads)
        assertEquals(1, proof.runners.size)
        proof.coordinator.close()
    }

    @Test
    fun `Stop invalidates host permission before stopping an initializing runner`() = runTest {
        val initialization = CompletableDeferred<Unit>()
        val proof = Proof(this, startGate = initialization)
        assertTrue(proof.coordinator.play())
        runCurrent()
        val runner = proof.runners.single()
        assertTrue(runner.isAllowed())
        assertFalse(runner.startFinished)

        proof.coordinator.stop()
        val stopped = launch { proof.coordinator.stopAndDrain() }
        runCurrent()
        assertEquals(listOf(false), runner.permissionAtStop)
        assertFalse(runner.isAllowed())
        assertFalse(stopped.isCompleted)
        assertFalse(proof.coordinator.play())

        initialization.complete(Unit)
        runCurrent()
        assertTrue(runner.startFinished)
        assertEquals(listOf(false), runner.permissionAfterInitialization)
        assertFalse(runner.hostWorkStarted)
        assertTrue(stopped.isCompleted)
        assertEquals(1, runner.closeCalls)
        assertEquals(PythonWorkerProofStatus.STOPPED, proof.state.worker.status)
        proof.coordinator.close()
    }

    @Test
    fun `natural completion drains the old run and each later Play reads a fresh saved revision`() = runTest {
        val first = document(1)
        val second = document(2)
        var saved = first
        var snapshotReads = 0
        val firstDrain = CompletableDeferred<Unit>()
        val proof = Proof(this, snapshot = { snapshotReads++; saved }, drainGate = firstDrain)

        assertTrue(proof.coordinator.play())
        runCurrent()
        val firstRunner = proof.runners.single()
        assertSame(first, proof.state.document)
        saved = second
        assertSame(first, proof.state.document)
        assertEquals(1, snapshotReads)

        firstRunner.mutableState.value = PythonWorkerProofState(status = PythonWorkerProofStatus.COMPLETED)
        runCurrent()
        assertFalse(firstRunner.isAllowed())
        assertFalse(proof.coordinator.play())
        assertEquals(PythonWorkerProofStatus.STOPPING, proof.state.worker.status)
        firstDrain.complete(Unit)
        runCurrent()
        assertEquals(PythonWorkerProofStatus.COMPLETED, proof.state.worker.status)
        assertEquals(1, firstRunner.closeCalls)
        assertEquals(PythonWorkerProofStatus.COMPLETED, firstRunner.closedOutcome)

        assertTrue(proof.coordinator.play())
        runCurrent()
        assertEquals(2, snapshotReads)
        assertSame(second, proof.state.document)
        assertSame(second, proof.runners.last().document)
        assertEquals("proof_revision = 2\n", proof.runners.last().document.draft.source)
        assertFalse(firstRunner.isAllowed())
        assertTrue(proof.runners.last().isAllowed())
        proof.coordinator.close()
    }

    @Test fun `known execution failures pass their error outcome into final run cleanup`() = runTest {
        val proof = Proof(this)
        assertTrue(proof.coordinator.play())
        runCurrent()
        val runner = proof.runners.single()
        runner.mutableState.value = PythonWorkerProofState(status = PythonWorkerProofStatus.ERROR,
            events = listOf("Known Python error"))
        runCurrent()
        assertEquals(PythonWorkerProofStatus.ERROR, runner.closedOutcome)
        assertEquals(PythonWorkerProofStatus.ERROR, proof.state.worker.status)
        proof.coordinator.close()
    }

    @Test
    fun `Stop waits for host drain and runner close before another Play can start`() = runTest {
        val drained = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val proof = Proof(this, drainGate = drained, closeGate = closed)
        assertTrue(proof.coordinator.play())
        runCurrent()
        val runner = proof.runners.single()

        val stopped = launch { proof.coordinator.stopAndDrain() }
        runCurrent()
        assertEquals(listOf(false), runner.permissionAtStop)
        assertEquals(1, runner.drainCalls)
        assertEquals(0, runner.closeCalls)
        assertFalse(stopped.isCompleted)
        assertFalse(proof.coordinator.play())

        drained.complete(Unit)
        runCurrent()
        assertEquals(1, runner.closeCalls)
        assertFalse(stopped.isCompleted)
        assertFalse(proof.coordinator.play())
        assertEquals(PythonWorkerProofStatus.STOPPING, proof.state.worker.status)

        closed.complete(Unit)
        runCurrent()
        assertTrue(stopped.isCompleted)
        assertEquals(PythonWorkerProofStatus.STOPPED, proof.state.worker.status)
        assertTrue(proof.coordinator.play())
        runCurrent()
        assertEquals(2, proof.runners.size)
        proof.coordinator.close()
    }

    @Test
    fun `Close permanently rejects Play and waits for drain without cancelling its caller scope`() = runTest {
        val drained = CompletableDeferred<Unit>()
        val proof = Proof(this, drainGate = drained)
        assertTrue(proof.coordinator.play())
        runCurrent()
        val runner = proof.runners.single()

        val closed = launch { proof.coordinator.close() }
        runCurrent()
        assertFalse(runner.isAllowed())
        assertEquals(listOf(false), runner.permissionAtStop)
        assertFalse(proof.coordinator.play())
        assertFalse(closed.isCompleted)

        drained.complete(Unit)
        runCurrent()
        assertTrue(closed.isCompleted)
        assertEquals(1, runner.closeCalls)
        assertFalse(proof.coordinator.play())
        assertEquals(PythonWorkerProofStatus.STOPPED, proof.state.worker.status)
        var unrelatedWorkFinished = false
        launch { unrelatedWorkFinished = true }
        runCurrent()
        assertTrue(unrelatedWorkFinished)
        proof.coordinator.close()
    }

    @Test
    fun `terminal replies from a disposed earlier run cannot stop or replace a later Play`() = runTest {
        var saved = document(1)
        val proof = Proof(this, snapshot = { saved })
        assertTrue(proof.coordinator.play())
        runCurrent()
        val oldRunner = proof.runners.single()
        proof.coordinator.stopAndDrain()
        assertEquals(1, oldRunner.closeCalls)
        assertEquals(PythonWorkerProofStatus.STOPPED, oldRunner.closedOutcome)
        assertFalse(oldRunner.isAllowed())

        saved = document(2)
        assertTrue(proof.coordinator.play())
        runCurrent()
        val currentRunner = proof.runners.last()
        val currentState = proof.state
        assertSame(saved, currentState.document)
        assertEquals(PythonWorkerProofStatus.RUNNING, currentState.worker.status)
        assertTrue(currentRunner.isAllowed())

        for (status in listOf(PythonWorkerProofStatus.ERROR, PythonWorkerProofStatus.COMPLETED)) {
            oldRunner.mutableState.value = PythonWorkerProofState(
                status = status, events = listOf("Late terminal reply from the earlier worker."),
            )
            runCurrent()
            assertEquals(currentState, proof.state)
            assertTrue(currentRunner.isAllowed())
            assertTrue(currentRunner.permissionAtStop.isEmpty())
            assertEquals(0, currentRunner.closeCalls)
        }
        proof.coordinator.close()
    }

    @Test
    fun `switch reset drains the old runner and starts the next selected document`() = runTest {
        var selected = document(1)
        val proof = Proof(this, snapshot = { selected })
        proof.coordinator.play()
        runCurrent()
        val old = proof.runners.single()
        proof.coordinator.reset()
        assertEquals(1, old.closeCalls)
        assertFalse(old.isAllowed())
        assertEquals(null, proof.state.document)
        assertEquals(PythonWorkerProofStatus.IDLE, proof.state.worker.status)
        selected = document(1).copy(id = "another-macro")
        assertTrue(proof.coordinator.play())
        runCurrent()
        assertSame(selected, proof.state.document)
        assertEquals(2, proof.runners.size)
        old.mutableState.value = PythonWorkerProofState(status = PythonWorkerProofStatus.ERROR)
        runCurrent()
        assertEquals(PythonWorkerProofStatus.RUNNING, proof.state.worker.status)
        proof.coordinator.close()
    }

    private class Proof(
        scope: CoroutineScope,
        snapshot: suspend () -> AdvancedMacroDocument = { document(1) },
        startGate: CompletableDeferred<Unit> = completedGate(),
        drainGate: CompletableDeferred<Unit> = completedGate(),
        closeGate: CompletableDeferred<Unit> = completedGate(),
    ) {
        val runners = mutableListOf<ControlledRun>()
        val coordinator = OverlayMacroProofRunCoordinator(scope, snapshot) { document, isAllowed ->
            ControlledRun(document, isAllowed, startGate, drainGate, closeGate).also(runners::add)
        }
        val state: OverlayMacroProofRunState get() = coordinator.state.value
    }

    private class ControlledRun(
        val document: AdvancedMacroDocument,
        val isAllowed: () -> Boolean,
        private val startGate: CompletableDeferred<Unit>,
        private val drainGate: CompletableDeferred<Unit>,
        private val closeGate: CompletableDeferred<Unit>,
    ) : OverlayMacroProofRun {
        val mutableState = MutableStateFlow(PythonWorkerProofState())
        override val state: StateFlow<PythonWorkerProofState> = mutableState
        val permissionAtStop = mutableListOf<Boolean>()
        val permissionAfterInitialization = mutableListOf<Boolean>()
        var startFinished = false
        var hostWorkStarted = false
        var drainCalls = 0
        var closeCalls = 0
        var closedOutcome: PythonWorkerProofStatus? = null

        override suspend fun start() {
            withContext(NonCancellable) {
                startGate.await()
                startFinished = true
                permissionAfterInitialization += isAllowed()
                if (isAllowed()) {
                    hostWorkStarted = true
                    mutableState.value = PythonWorkerProofState(status = PythonWorkerProofStatus.RUNNING)
                }
            }
        }

        override fun stop() {
            permissionAtStop += isAllowed()
        }

        override suspend fun stopAndDrain() {
            drainCalls++
            drainGate.await()
        }

        override suspend fun close(outcome: PythonWorkerProofStatus) {
            closeCalls++
            closedOutcome = outcome
            closeGate.await()
        }
    }

    private companion object {
        fun document(revision: Long) = AdvancedMacroDocument(
            id = "saved-macro", revision = revision,
            draft = AdvancedMacroDraft(name = "Saved macro", source = "proof_revision = $revision\n"),
            chosenValues = emptyMap(),
        )

        fun completedGate() = CompletableDeferred(Unit)
    }
}
