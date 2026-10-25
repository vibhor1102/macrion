/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.accessibilityservice.GestureDescription
import android.app.Application
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Android submission is fake, but these exercise the real shared gesture lane and stop boundaries. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofGesturesTest {
    @Test
    fun `worker bridge forwards held taps and swipes to Android and replies only after their callbacks`() = runTest {
        val fixture = fixture(allowDisplayGestures = true)
        val worker = Executors.newSingleThreadExecutor()
        val outgoing = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        fun <T> offWorker(block: () -> T): T = worker.submit(Callable(block)).get(3, TimeUnit.SECONDS)
        // The real worker transport belongs to the runtime dependency. Keep its
        // lifecycle entry points internal rather than widening them for tests.
        val constructor = PythonWorkerCapabilities::class.java.declaredConstructors.single { it.parameterCount == 2 }
        constructor.isAccessible = true
        val submit: (Long, String, String) -> Unit = { id, operation, payload -> outgoing.add(Triple(id, operation, payload)) }
        val cancel: (Long) -> Unit = {}
        val bridge = constructor.newInstance(submit, cancel) as PythonWorkerCapabilities
        val complete = PythonWorkerCapabilities::class.java.declaredMethods.single {
            it.name.startsWith("complete") && it.parameterCount == 3
        }.apply { isAccessible = true }
        val close = PythonWorkerCapabilities::class.java.declaredMethods.single {
            it.name.startsWith("close") && it.parameterCount == 0
        }.apply { isAccessible = true }
        val requests = PythonWorkerCapabilityRequests(this, fixture.capabilities, { reply ->
            complete.invoke(bridge, reply.requestId, reply.status, reply.message)
        }, {})
        try {
            // Same payload representations as the shipped Python facade. Both
            // real bridge admission and real host dispatch must accept swipe.
            val tapPayload = "{\"x\":15.0,\"y\":25.0,\"durationMs\":1000}"
            val swipePayload = "{\"startX\":15.0,\"startY\":25.0,\"endX\":85.0,\"endY\":25.0,\"durationMs\":600}"
            val tapId = offWorker { bridge.submit("tap", tapPayload) }
            val swipeId = offWorker { bridge.submit("swipe", swipePayload) }
            assertEquals(listOf(Triple(tapId, "tap", tapPayload), Triple(swipeId, "swipe", swipePayload)), outgoing.toList())
            outgoing.forEach { (id, operation, payload) -> assertTrue(requests.submit(id, operation, payload)) }
            runCurrent()

            assertEquals(1, fixture.submissions.size)
            assertEquals(1000L, fixture.submissions[0].gesture.getStroke(0).duration)
            assertNull(offWorker { bridge.poll(tapId, 0) })
            assertNull(offWorker { bridge.poll(swipeId, 0) })
            fixture.submissions[0].finish(true)
            runCurrent()
            val tapReply = JSONObject(offWorker { bridge.poll(tapId, 0) }!!)
            assertEquals("ok", tapReply.getString("status"))
            assertTrue(JSONObject(tapReply.getString("message")).getBoolean("completed"))

            assertEquals(2, fixture.submissions.size)
            assertEquals(600L, fixture.submissions[1].gesture.getStroke(0).duration)
            val swipeBounds = RectF()
            fixture.submissions[1].gesture.getStroke(0).path.computeBounds(swipeBounds, true)
            assertEquals(RectF(15f, 25f, 85f, 25f), swipeBounds)
            assertNull(offWorker { bridge.poll(swipeId, 0) })
            fixture.submissions[1].finish(true)
            runCurrent()
            val swipeReply = JSONObject(offWorker { bridge.poll(swipeId, 0) }!!)
            assertEquals("ok", swipeReply.getString("status"))
            assertTrue(JSONObject(swipeReply.getString("message")).getBoolean("completed"))
            assertEquals(0, fixture.captureCount)
        } finally {
            requests.invalidate()
            fixture.submissions.forEach { it.finish(false) }
            requests.awaitDrained()
            close.invoke(bridge)
            fixture.close()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `tap holds and swipes use one lane with their requested durations and no screen capture`() = runTest {
        val fixture = fixture()
        try {
            val tapRun = async { fixture.execute("tap", tap(duration = 120L)) }
            val swipeRun = async { fixture.execute("swipe", swipe(duration = 460L)) }
            runCurrent()
            assertEquals(1, fixture.submissions.size)
            assertEquals(120L, fixture.submissions[0].gesture.getStroke(0).duration)
            assertFalse(tapRun.isCompleted)
            assertFalse(swipeRun.isCompleted)

            fixture.submissions[0].finish(true)
            runCurrent()
            assertTrue(JSONObject(tapRun.await()).getBoolean("completed"))
            assertEquals(2, fixture.submissions.size)
            assertEquals(460L, fixture.submissions[1].gesture.getStroke(0).duration)
            assertEquals(1, fixture.submissions[1].gesture.strokeCount)
            assertEquals(0L, fixture.submissions[1].gesture.getStroke(0).startTime)
            val swipeBounds = RectF()
            fixture.submissions[1].gesture.getStroke(0).path.computeBounds(swipeBounds, true)
            assertEquals(RectF(15f, 25f, 25f, 35f), swipeBounds)
            assertFalse(swipeRun.isCompleted)
            fixture.submissions[1].finish(true)
            assertTrue(JSONObject(swipeRun.await()).getBoolean("completed"))

            val defaultTap = async { fixture.execute("tap", tap()) }
            runCurrent()
            assertEquals(80L, fixture.submissions[2].gesture.getStroke(0).duration)
            fixture.submissions[2].finish(true)
            defaultTap.await()
            assertEquals(0, fixture.captureCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `Stop prevents queued submission and drains the already submitted gesture before freeing its lane`() = runTest {
        val fixture = fixture()
        try {
            val submitted = async { fixture.execute("swipe", swipe()) }
            val queued = async { fixture.execute("tap", tap()) }
            runCurrent()
            assertEquals(1, fixture.submissions.size)

            submitted.cancel()
            queued.cancel()
            runCurrent()
            assertFalse(submitted.isCompleted)
            assertTrue(queued.isCancelled)
            assertEquals(1, fixture.submissions.size)

            // Another run's request cannot overtake a stroke which Android has not finished.
            val next = async { fixture.execute("tap", tap()) }
            runCurrent()
            assertEquals(1, fixture.submissions.size)
            assertFalse(next.isCompleted)

            fixture.submissions[0].finish(true)
            runCurrent()
            submitted.join()
            queued.join()
            assertTrue(submitted.isCancelled)
            assertEquals(2, fixture.submissions.size)
            fixture.submissions[1].finish(true)
            assertTrue(JSONObject(next.await()).getBoolean("completed"))
            assertEquals(0, fixture.captureCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `session invalidation while waiting prevents a later Android submission`() = runTest {
        val fixture = fixture()
        try {
            val submitted = async { runCatching { fixture.execute("tap", tap()) } }
            val queued = async { runCatching { fixture.execute("swipe", swipe()) } }
            runCurrent()
            fixture.usable = false
            fixture.submissions[0].finish(true)
            runCurrent()

            assertTrue(submitted.await().exceptionOrNull() is IllegalStateException)
            assertTrue(queued.await().exceptionOrNull() is IllegalStateException)
            assertEquals(1, fixture.submissions.size)
            assertEquals(0, fixture.captureCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `cancelled Android callback stays an error and releases the action lane`() = runTest {
        val fixture = fixture()
        try {
            val failed = async { runCatching { fixture.execute("swipe", swipe()) } }
            runCurrent()
            fixture.submissions[0].finish(false)
            assertTrue(failed.await().exceptionOrNull() is IllegalStateException)

            val next = async { fixture.execute("tap", tap()) }
            runCurrent()
            assertEquals(2, fixture.submissions.size)
            fixture.submissions[1].finish(true)
            assertTrue(JSONObject(next.await()).getBoolean("completed"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `invalid gesture requests do not submit or capture`() = runTest {
        val fixture = fixture()
        try {
            val requests = listOf(
                "tap" to tap(x = 0),
                "tap" to tap(x = 30),
                "tap" to tap().put("durationMs", 0),
                "tap" to tap().put("durationMs", Long.MAX_VALUE),
                "tap" to tap().put("durationMs", true),
                "tap" to tap().put("x", 15.5),
                "tap" to tap().put("extra", true),
                "swipe" to swipe().put("endY", 40),
                "swipe" to swipe().put("endX", 15).put("endY", 25),
                "swipe" to swipe().put("durationMs", JSONObject.NULL),
                "swipe" to swipe().put("x", 15),
            )
            for ((operation, request) in requests) {
                val error = runCatching { fixture.execute(operation, request) }.exceptionOrNull()
                assertTrue("Request was accepted: $request", error is IllegalArgumentException)
            }
            assertTrue(fixture.submissions.isEmpty())
            assertEquals(0, fixture.captureCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `explicit screen route uses full display bounds while diagnostic route remains restricted`() = runTest {
        val fullDisplay = fixture(allowDisplayGestures = true)
        try {
            val tapRun = async { fullDisplay.execute("tap", tap(x = 0, y = 0)) }
            runCurrent()
            fullDisplay.submissions[0].finish(true)
            tapRun.await()
            val swipeRun = async { fullDisplay.execute("swipe", swipe().put("endX", 99).put("endY", 99)) }
            runCurrent()
            fullDisplay.submissions[1].finish(true)
            swipeRun.await()
            assertTrue(runCatching { fullDisplay.execute("tap", tap(x = 100, y = 0)) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(2, fullDisplay.submissions.size)
        } finally {
            fullDisplay.close()
        }
        val diagnostic = fixture()
        try {
            assertTrue(runCatching { diagnostic.execute("tap", tap(x = 0, y = 0)) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(diagnostic.submissions.isEmpty())
        } finally {
            diagnostic.close()
        }
    }

    @Test
    fun `real screen route rejects legacy stretched diagnostic targets before starting`() = runTest {
        val error = runCatching {
            ScreenProofCapabilities(
                recorder = mock(), actions = mock(), nativeDispatcher = UnconfinedTestDispatcher(testScheduler),
                readyBitmap = null, doneBitmap = null, targetArea = Rect(10, 20, 30, 40), displaySize = Point(100, 100),
                ownedImageTargets = listOf(AdvancedImageTarget("ready", "Ready", byteArrayOf(1))),
                allowDisplayGestures = true, ensureSessionUsable = {},
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `closed screen route cannot submit another gesture`() = runTest {
        val fixture = fixture()
        try {
            fixture.capabilities.close()
            assertTrue(runCatching { fixture.execute("tap", tap()) }.exceptionOrNull() is IllegalStateException)
            assertTrue(fixture.submissions.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `named portable gesture reaches the shared lane once and waits for Android completion`() = runTest {
        val strokes = """[{"path":{"nodes":[{"position":{"x":10,"y":20}},{"position":{"x":30,"y":40}}]},"duration":0.5,"start":0.1}]"""
        val fixture = fixture(allowDisplayGestures = true,
            ownedGestures = listOf(AdvancedGestureResource("recorded", "Recorded", strokes, AdvancedGestureGeometry(50, 50))))
        try {
            val run = async { fixture.execute("gesture", JSONObject().put("resource", "recorded")) }
            runCurrent()
            assertEquals(1, fixture.submissions.size)
            assertFalse(run.isCompleted)
            val stroke = fixture.submissions.single().gesture.getStroke(0)
            val bounds = RectF()
            stroke.path.computeBounds(bounds, true)
            assertEquals(RectF(20f, 40f, 60f, 80f), bounds)
            assertEquals(100L, stroke.startTime)
            assertEquals(500L, stroke.duration)
            fixture.submissions.single().finish(true)
            assertTrue(JSONObject(run.await()).getBoolean("completed"))
            assertEquals(0, fixture.captureCount)
        } finally { fixture.close() }
    }

    @Test fun `a cancelled waypoint swipe keeps the shared input lane until held fingers are released`() = runTest {
        val fixture = fixture(allowDisplayGestures = true)
        try {
            val run = async { fixture.execute("timed_swipe", timedSwipe()) }
            val next = async { fixture.execute("tap", tap()) }
            runCurrent()
            assertEquals(1, fixture.submissions.size)
            assertTrue(fixture.submissions[0].gesture.getStroke(0).willContinue())
            run.cancel()
            fixture.submissions[0].finish(true)
            runCurrent()
            assertEquals(2, fixture.submissions.size)
            assertEquals(1L, fixture.submissions[1].gesture.getStroke(0).duration)
            assertFalse(fixture.submissions[1].gesture.getStroke(0).willContinue())
            assertFalse(run.isCompleted)
            assertFalse(next.isCompleted)
            fixture.submissions[1].finish(true)
            runCurrent()
            run.join()
            assertEquals(3, fixture.submissions.size)
            fixture.submissions[2].finish(true)
            assertTrue(JSONObject(next.await()).getBoolean("completed"))
            assertEquals(0, fixture.captureCount)
        } finally { fixture.close() }
    }

    @Test fun `two waypoint paths start together and the host waits through their shared final release`() = runTest {
        val fixture = fixture(allowDisplayGestures = true)
        try {
            val query = timedSwipe()
            val paths = query.getJSONArray("paths")
            paths.put(JSONArray(paths.getJSONArray(0).toString()))
            val run = async { fixture.execute("timed_swipe", query) }
            runCurrent()
            assertFalse(run.isCompleted)
            // Initial hold, movement, final hold: three submitted intervals.
            repeat(3) { index ->
                assertEquals(index + 1, fixture.submissions.size)
                val gesture = fixture.submissions[index].gesture
                assertEquals(2, gesture.strokeCount)
                repeat(2) { finger ->
                    assertEquals(0L, gesture.getStroke(finger).startTime)
                    assertEquals(index < 2, gesture.getStroke(finger).willContinue())
                }
                fixture.submissions[index].finish(true)
                runCurrent()
            }
            assertTrue(JSONObject(run.await()).getBoolean("completed"))
            assertEquals(3, fixture.submissions.size)
            assertEquals(0, fixture.captureCount)
        } finally { fixture.close() }
    }

    @Test fun `unconfirmed waypoint release blocks later input until the run is reloaded`() = runTest {
        val fixture = fixture(allowDisplayGestures = true)
        try {
            val run = async { fixture.execute("timed_swipe", timedSwipe()) }
            runCurrent()
            run.cancel()
            fixture.submissions[0].finish(true)
            runCurrent()
            fixture.submissions[1].finish(false)
            run.join()
            assertTrue(runCatching { fixture.execute("tap", tap()) }.exceptionOrNull() is IllegalStateException)
            assertEquals(2, fixture.submissions.size)
        } finally { fixture.close() }
    }

    @Test fun `invalid waypoint geometry is rejected before any Android input`() = runTest {
        val fixture = fixture()
        try {
            for (query in listOf(timedSwipe(x = 1000), timedSwipe(hold = -1), timedSwipe(hold = 60_000), timedSwipe(speed = 0))) {
                assertTrue(runCatching { fixture.execute("timed_swipe", query) }.exceptionOrNull() is IllegalArgumentException)
            }
            assertTrue(fixture.submissions.isEmpty())
            assertEquals(0, fixture.captureCount)
        } finally { fixture.close() }
    }

    private suspend fun TestScope.fixture(allowDisplayGestures: Boolean = false,
        ownedGestures: List<AdvancedGestureResource> = emptyList()): Fixture {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val actions = mock<AndroidActionExecutor>()
        val recorder = mock<DisplayRecorder>()
        val fixture = Fixture()
        whenever(recorder.acquireLatestBitmapCopy()).thenAnswer { fixture.captureCount += 1; null }
        whenever(actions.dispatchGestureResult(any())) doSuspendableAnswer { invocation ->
            val submission = Submission(invocation.getArgument(0))
            fixture.submissions += submission
            submission.result.await()
        }
        fixture.capabilities = ScreenProofCapabilities(
            recorder = recorder, actions = actions, nativeDispatcher = UnconfinedTestDispatcher(testScheduler),
            readyBitmap = null, doneBitmap = null, targetArea = Rect(10, 20, 30, 40), displaySize = Point(100, 100),
            ownedImageTargets = emptyList(), detectorFactory = { mock<ImageDetector>() },
            ownedGestures = ownedGestures,
            allowDisplayGestures = allowDisplayGestures, ensureSessionUsable = { check(fixture.usable) { "The session ended." } },
        )
        fixture.capabilities.initialize()
        return fixture
    }

    private class Fixture {
        lateinit var capabilities: ScreenProofCapabilities
        val submissions = mutableListOf<Submission>()
        var captureCount = 0
        var usable = true
        suspend fun execute(operation: String, request: JSONObject) = capabilities.execute(operation, request.toString())
        suspend fun close() {
            submissions.forEach { it.finish(false) }
            capabilities.close()
            Dispatchers.resetMain()
        }
    }

    private class Submission(val gesture: GestureDescription) {
        val result = CompletableDeferred<Boolean>()
        fun finish(completed: Boolean) { result.complete(completed) }
    }

    private fun tap(x: Int = 15, y: Int = 25, duration: Long? = null) = JSONObject().put("x", x).put("y", y).apply {
        if (duration != null) put("durationMs", duration)
    }
    private fun swipe(duration: Long? = null) = JSONObject()
        .put("startX", 15).put("startY", 25).put("endX", 25).put("endY", 35).apply {
            if (duration != null) put("durationMs", duration)
        }

    private fun timedSwipe(x: Int = 15, hold: Long = 20, speed: Int = 20) = JSONObject().put("paths", JSONArray().put(JSONArray()
        .put(JSONObject().put("x", x).put("y", 25).put("holdMs", hold).put("speed", speed))
        .put(JSONObject().put("x", 25).put("y", 25).put("holdMs", 30).put("speed", speed))))
}
