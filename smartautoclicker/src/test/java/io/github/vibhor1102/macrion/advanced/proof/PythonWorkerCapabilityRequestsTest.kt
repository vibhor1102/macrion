/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PythonWorkerCapabilityRequestsTest {

    @Test
    fun `independent requests return their own results when completion order differs`() = runTest {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, payload ->
            if (payload == "first") first.await() else second.await()
        }, replies::add, {})

        requests.submit(1, "detect_image", "first")
        requests.submit(2, "detect_image", "second")
        runCurrent()
        second.complete("second result")
        runCurrent()
        first.complete("first result")
        runCurrent()

        assertEquals(listOf(2L, 1L), replies.map { it.requestId })
        assertEquals(listOf("second result", "first result"), replies.map { it.message })
        assertTrue(replies.all { it.status == "ok" })
        requests.invalidate()
    }

    @Test
    fun `cancelling queued work does not enter the adapter`() = runTest {
        var called = false
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, _ ->
            called = true
            "{}"
        }, replies::add, {})

        requests.submit(1, "tap", "{}")
        requests.cancel(1)
        runCurrent()

        assertFalse(called)
        assertEquals(listOf(PythonWorkerCapabilityResult(1, "cancelled", "Host request cancelled.")), replies)
        requests.invalidate()
    }

    @Test
    fun `in flight cancellation acknowledges only after physical cleanup finishes`() = runTest {
        val physicalFinish = CompletableDeferred<Unit>()
        var cleanupStarted = false
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, _ ->
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanupStarted = true
                    physicalFinish.await()
                }
            }
        }, replies::add, {})

        requests.submit(1, "tap", "{}")
        runCurrent()
        requests.cancel(1)
        runCurrent()
        assertTrue(cleanupStarted)
        assertTrue(replies.isEmpty())

        physicalFinish.complete(Unit)
        runCurrent()
        assertEquals("cancelled", replies.single().status)
        requests.invalidate()
    }

    @Test
    fun `Stop rejects new work and waits for cancelled work without returning late replies`() = runTest {
        val physicalFinish = CompletableDeferred<Unit>()
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        var drainedCount = 0
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, _ ->
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { physicalFinish.await() }
            }
        }, replies::add, { drainedCount++ })
        requests.submit(1, "tap", "{}")
        runCurrent()

        requests.invalidate()
        requests.invalidate()
        assertFalse(requests.submit(2, "tap", "{}"))
        val waiting = launch { requests.awaitDrained() }
        runCurrent()
        assertFalse(waiting.isCompleted)
        assertFalse(requests.isDrained)
        assertTrue(replies.isEmpty())

        physicalFinish.complete(Unit)
        runCurrent()
        assertTrue(waiting.isCompleted)
        assertTrue(requests.isDrained)
        assertEquals(1, drainedCount)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun `a missing match remains success while a real adapter failure is an error`() = runTest {
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, payload ->
            if (payload == "missing") "{\"matched\":false}" else error("Screen capture is unavailable")
        }, replies::add, {})

        requests.submit(1, "detect_image", "missing")
        requests.submit(2, "detect_image", "failure")
        runCurrent()

        assertEquals("ok", replies.single { it.requestId == 1L }.status)
        assertEquals("{\"matched\":false}", replies.single { it.requestId == 1L }.message)
        assertEquals("error", replies.single { it.requestId == 2L }.status)
        assertEquals("Screen capture is unavailable", replies.single { it.requestId == 2L }.message)
        requests.invalidate()
    }

    @Test
    fun `a completed request cannot be replayed and IDs need no retained history`() = runTest {
        var callCount = 0
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, _ ->
            callCount++
            "{}"
        }, replies::add, {})

        assertTrue(requests.submit(1, "tap", "{}"))
        runCurrent()
        assertFalse(requests.submit(1, "tap", "{}"))
        assertFalse(requests.submit(0, "tap", "{}"))
        assertTrue(requests.submit(2, "tap", "{}"))
        runCurrent()

        assertEquals(2, callCount)
        assertEquals(listOf(1L, 2L), replies.map { it.requestId })
        requests.invalidate()
    }

    @Test
    fun `pending request limit returns an error and capacity is restored after cancellation`() = runTest {
        var callCount = 0
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, _ ->
            callCount++
            awaitCancellation()
        }, replies::add, {})
        repeat(PythonWorkerCapabilityRequests.MAX_PENDING_REQUESTS) { index ->
            requests.submit(index + 1L, "tap", "{}")
        }
        val rejectedId = PythonWorkerCapabilityRequests.MAX_PENDING_REQUESTS + 1L
        requests.submit(rejectedId, "tap", "{}")
        runCurrent()
        assertEquals(PythonWorkerCapabilityRequests.MAX_PENDING_REQUESTS, callCount)
        assertEquals("error", replies.single { it.requestId == rejectedId }.status)

        requests.cancel(1)
        runCurrent()
        requests.submit(rejectedId + 1, "tap", "{}")
        runCurrent()
        assertEquals(PythonWorkerCapabilityRequests.MAX_PENDING_REQUESTS + 1, callCount)
        requests.invalidate()
        runCurrent()
        assertTrue(requests.isDrained)
    }

    @Test
    fun `unsupported capability and oversized payload fail without entering an adapter`() = runTest {
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val unavailable = PythonWorkerCapabilityRequests(this, null, replies::add, {})
        unavailable.submit(1, "tap", "{}")
        assertEquals("error", replies.single().status)
        unavailable.invalidate()

        var called = false
        val requests = PythonWorkerCapabilityRequests(this, PythonWorkerCapabilityExecutor { _, _ ->
            called = true
            "{}"
        }, replies::add, {})
        requests.submit(1, "tap", "a".repeat(PythonWorkerCapabilityRequests.MAX_PAYLOAD_BYTES + 1))
        runCurrent()
        assertFalse(called)
        assertEquals("Host request payload is too large.", replies.last().message)
        requests.invalidate()
    }

    @Test
    fun `JVM Errors reach the coroutine exception handler rather than a macro error reply`() = runTest {
        val appFailure = AssertionError("Engine failure")
        val failures = mutableListOf<Throwable>()
        val replies = mutableListOf<PythonWorkerCapabilityResult>()
        val owner = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + owner + CoroutineExceptionHandler { _, error -> failures += error })
        val requests = PythonWorkerCapabilityRequests(scope, PythonWorkerCapabilityExecutor { _, _ ->
            throw appFailure
        }, replies::add, {})

        requests.submit(1, "tap", "{}")
        runCurrent()
        assertTrue(replies.isEmpty())
        assertSame(appFailure, failures.single())
        requests.invalidate()
        owner.cancel()
    }
}
