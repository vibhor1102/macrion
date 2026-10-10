/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.os.Looper
import androidx.annotation.Keep
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Java-owned response table. Its callbacks only enqueue work on the worker's main looper. */
@Keep
class PythonWorkerCapabilities internal constructor(
    private val submitRequest: (Long, String, String) -> Unit,
    private val cancelRequest: (Long) -> Unit,
) {
    private val submissionLock = Any()
    private val nextRequestId = AtomicLong()
    private val requests = ConcurrentHashMap<Long, Pending>()
    private var closed = false

    @Keep
    fun submit(operation: String, payload: String): Long {
        requireWorkerThread()
        require(operation == "detect_image" || operation == "detect_images" || operation == "detect_color" ||
            operation == "detect_text" || operation == "detect_screen" || operation == "tap" || operation == "swipe" ||
            operation == "gesture" || operation == "read_setting") {
            "Unknown alpha capability: $operation"
        }
        // ID assignment and nonblocking post stay in order across Python routine threads.
        synchronized(submissionLock) {
            check(!closed) { "The capability transport is closed" }
            val id = nextRequestId.incrementAndGet()
            requests[id] = Pending()
            try {
                submitRequest(id, operation, payload)
            } catch (error: Exception) {
                requests.remove(id)
                throw error
            }
            return id
        }
    }

    @Keep
    fun poll(id: Long, waitMs: Long): String? {
        requireWorkerThread()
        require(waitMs >= 0) { "Polling duration must be nonnegative" }
        val request = requireNotNull(requests[id]) { "Unknown capability request: $id" }
        if (request.result.get() == null && waitMs > 0) {
            request.completed.await(waitMs, TimeUnit.MILLISECONDS)
        }
        return request.result.get()
    }

    @Keep
    fun cancel(id: Long) {
        requireWorkerThread()
        val request = requests[id] ?: return
        if (request.result.get() != null || !request.cancelSent.compareAndSet(false, true)) return
        cancelRequest(id)
    }

    @Keep
    fun forget(id: Long) {
        requireWorkerThread()
        requests.remove(id)
    }

    internal fun complete(id: Long, status: String, message: String) {
        val request = requests[id] ?: return
        val knownStatus = status == PythonWorkerProofProtocol.STATUS_OK ||
            status == PythonWorkerProofProtocol.STATUS_ERROR || status == PythonWorkerProofProtocol.STATUS_CANCELLED
        val envelope = JSONObject().apply {
            put(PythonWorkerProofProtocol.STATUS, if (knownStatus) status else PythonWorkerProofProtocol.STATUS_ERROR)
            put(PythonWorkerProofProtocol.MESSAGE, if (knownStatus) message else "Invalid host capability status: $status")
        }.toString()
        if (request.result.compareAndSet(null, envelope)) request.completed.countDown()
    }

    internal fun close() {
        synchronized(submissionLock) {
            closed = true
            requests.keys.forEach { id ->
                complete(id, PythonWorkerProofProtocol.STATUS_CANCELLED, "The Python run ended")
            }
        }
    }

    private fun requireWorkerThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Capability calls cannot block the worker main looper" }
    }

    private class Pending {
        val result = AtomicReference<String?>(null)
        val completed = CountDownLatch(1)
        val cancelSent = AtomicBoolean()
    }
}
