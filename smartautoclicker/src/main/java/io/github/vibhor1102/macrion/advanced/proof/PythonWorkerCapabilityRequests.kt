/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** An adapter must drain any physical operation before propagating cancellation. */
internal fun interface PythonWorkerCapabilityExecutor {
    suspend fun execute(operation: String, payload: String): String
}

internal data class PythonWorkerCapabilityResult(val requestId: Long, val status: String, val message: String)

/**
 * Bounded, session-owned work. Completing a coroutine, including its cancellation cleanup, precedes
 * its reply. Callbacks may run on a completing job's thread; the controller posts them to its looper
 * and checks session ownership again before delivering anything to the worker.
 */
internal class PythonWorkerCapabilityRequests(
    private val scope: CoroutineScope,
    private val executor: PythonWorkerCapabilityExecutor?,
    private val onResult: (PythonWorkerCapabilityResult) -> Unit,
    private val onDrained: () -> Unit,
) {
    private val lock = Any()
    private val requests = mutableMapOf<Long, Job>()
    private val drained = CompletableDeferred<Unit>()
    private var accepting = true
    private var lastRequestId = 0L

    val isDrained: Boolean
        get() = drained.isCompleted

    /** Worker submission is ordered, so a single watermark rejects replays without retained history. */
    fun submit(requestId: Long, operation: String, payload: String): Boolean {
        val job: Job?
        var result: PythonWorkerCapabilityResult? = null
        synchronized(lock) {
            if (!accepting || requestId <= lastRequestId) return false
            lastRequestId = requestId
            val validationError = when {
                executor == null -> "Host capabilities are not available for this proof."
                operation.isBlank() || operation.length > MAX_OPERATION_LENGTH -> "Invalid host operation."
                payload.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES -> "Host request payload is too large."
                requests.size >= MAX_PENDING_REQUESTS -> "Too many pending host requests."
                else -> null
            }
            if (validationError != null) {
                result = PythonWorkerCapabilityResult(requestId, STATUS_ERROR, validationError)
                job = null
            } else {
                job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val value = requireNotNull(executor).execute(operation, payload)
                        result = if (value.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
                            PythonWorkerCapabilityResult(requestId, STATUS_ERROR, "Host result payload is too large.")
                        } else {
                            PythonWorkerCapabilityResult(requestId, STATUS_OK, value)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        result = PythonWorkerCapabilityResult(requestId, STATUS_ERROR, error.message.orEmpty().take(MAX_ERROR_LENGTH))
                    }
                }
                requests[requestId] = job
            }
        }
        if (job == null) {
            onResult(requireNotNull(result))
            return true
        }
        job.invokeOnCompletion { cause ->
            val reply: PythonWorkerCapabilityResult?
            val finishedDraining: Boolean
            synchronized(lock) {
                requests.remove(requestId)
                reply = if (!accepting) null else when {
                    cause is CancellationException -> PythonWorkerCapabilityResult(requestId, STATUS_CANCELLED, "Host request cancelled.")
                    cause != null -> null // JVM Errors remain uncaught app failures, rather than macro errors.
                    else -> result
                }
                finishedDraining = !accepting && requests.isEmpty() && drained.complete(Unit)
            }
            if (reply != null) onResult(reply)
            if (finishedDraining) onDrained()
        }
        job.start()
        return true
    }

    fun cancel(requestId: Long) {
        synchronized(lock) { requests[requestId] }?.cancel()
    }

    /** Invalidate ownership before cancellation can invoke user adapters or completion callbacks. */
    fun invalidate() {
        val pending: List<Job>
        val finishedDraining: Boolean
        synchronized(lock) {
            if (!accepting) return
            accepting = false
            pending = requests.values.toList()
            finishedDraining = pending.isEmpty() && drained.complete(Unit)
        }
        pending.forEach { it.cancel() }
        if (finishedDraining) onDrained()
    }

    suspend fun awaitDrained() = drained.await()

    companion object {
        const val STATUS_OK = PythonWorkerProofProtocol.STATUS_OK
        const val STATUS_ERROR = PythonWorkerProofProtocol.STATUS_ERROR
        const val STATUS_CANCELLED = PythonWorkerProofProtocol.STATUS_CANCELLED
        const val MAX_PENDING_REQUESTS = 128
        const val MAX_PAYLOAD_BYTES = 65_536
        private const val MAX_OPERATION_LENGTH = 128
        private const val MAX_ERROR_LENGTH = 8_000
    }
}
