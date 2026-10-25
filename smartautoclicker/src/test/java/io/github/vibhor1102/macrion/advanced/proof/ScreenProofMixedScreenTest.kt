/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import java.io.ByteArrayOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofMixedScreenTest {
    @Test
    fun `real worker bridge admits color and mixed requests and returns same frame host observations`() = runTest {
        val fixture = fixture()
        val worker = Executors.newSingleThreadExecutor()
        val outgoing = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        fun <T> offWorker(block: () -> T): T = worker.submit(Callable(block)).get(3, TimeUnit.SECONDS)
        // Exercise the actual runtime admission table without exposing its internal lifecycle API.
        val constructor = PythonWorkerCapabilities::class.java.declaredConstructors.single { it.parameterCount == 2 }
            .apply { isAccessible = true }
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
            // These exact wire payloads match the shipped Python facade, including per-use color options.
            val colorPayload = """{"target":"color"}"""
            val mixedPayload = """{"checks":{"image":{"kind":"image","target":"image"},"pixel":{"kind":"color","target":"color","threshold":3,"region":{"left":99,"top":99,"right":100,"bottom":100}}}}"""
            val colorId = offWorker { bridge.submit("detect_color", colorPayload) }
            val colorRequest = outgoing.remove()
            assertEquals(Triple(colorId, "detect_color", colorPayload), colorRequest)
            assertNull(offWorker { bridge.poll(colorId, 0) })
            assertTrue(requests.submit(colorRequest.first, colorRequest.second, colorRequest.third))
            runCurrent()
            val colorEnvelope = JSONObject(checkNotNull(offWorker { bridge.poll(colorId, 0) }))
            assertEquals("ok", colorEnvelope.getString("status"))
            val color = JSONObject(colorEnvelope.getString("message")).getJSONObject("match")
            assertEquals(20, color.getInt("x"))
            assertEquals(30, color.getInt("y"))
            assertEquals(9, color.getInt("threshold"))
            assertEquals(1, fixture.captureCount)

            val mixedId = offWorker { bridge.submit("detect_screen", mixedPayload) }
            val mixedRequest = outgoing.remove()
            assertEquals(Triple(mixedId, "detect_screen", mixedPayload), mixedRequest)
            assertNull(offWorker { bridge.poll(mixedId, 0) })
            assertTrue(requests.submit(mixedRequest.first, mixedRequest.second, mixedRequest.third))
            runCurrent()
            val mixedEnvelope = JSONObject(checkNotNull(offWorker { bridge.poll(mixedId, 0) }))
            assertEquals("ok", mixedEnvelope.getString("status"))
            val matches = JSONObject(mixedEnvelope.getString("message")).getJSONObject("matches")
            assertFalse(matches.isNull("image"))
            assertEquals(99, matches.getJSONObject("pixel").getInt("x"))
            assertEquals(99, matches.getJSONObject("pixel").getInt("y"))
            assertEquals(3, matches.getJSONObject("pixel").getInt("threshold"))
            assertEquals(listOf("color", "image", "color"), fixture.detector.kinds)
            assertEquals(listOf(Color.RED, Color.RED, Color.RED), fixture.detector.frameColors)
            // The standalone color request acquired one frame; both mixed checks acquired just one more.
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.setCount)
            assertEquals(2, fixture.detector.releaseCount)
        } finally {
            requests.invalidate()
            requests.awaitDrained()
            close.invoke(bridge)
            fixture.close()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `mixed checks use one actual frame with each target's options and common match shape`() = runTest {
        val fixture = fixture()
        try {
            val payload = request("image" to check("image", "image"), "color" to check("color", "color"),
                "pixel" to check("color", "color").put("threshold", 3).put("region", Rect(99, 99, 100, 100).json()))
            val matches = JSONObject(fixture.capabilities.execute("detect_screen", payload.toString())).getJSONObject("matches")
            assertEquals(listOf("image", "color", "color"), fixture.detector.kinds)
            assertEquals(listOf(Color.RED, Color.RED, Color.RED), fixture.detector.frameColors)
            assertEquals(listOf(7, 9, 3), fixture.detector.thresholds)
            assertEquals(listOf(Rect(0, 0, 100, 100), Rect(10, 20, 30, 40), Rect(99, 99, 100, 100)), fixture.detector.areas)
            assertEquals(Color.RED, fixture.detector.colors.last())
            assertEquals(20, matches.getJSONObject("color").getInt("x"))
            assertEquals(30, matches.getJSONObject("color").getInt("y"))
            assertEquals(99, matches.getJSONObject("pixel").getInt("x"))
            assertEquals(setOf("x", "y", "frameWidth", "frameHeight", "threshold"),
                matches.getJSONObject("color").keys().asSequence().toSet())
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.setCount)
            assertEquals(1, fixture.detector.releaseCount)
            val single = JSONObject(fixture.capabilities.execute("detect_color", JSONObject().put("target", "color").toString()))
                .getJSONObject("match")
            assertEquals(9, single.getInt("threshold"))
            assertEquals(Rect(10, 20, 30, 40), fixture.detector.areas.last())
        } finally { fixture.close() }
    }

    @Test
    fun `successive frames cannot combine old image and color observations`() = runTest {
        val fixture = fixture(listOf(Color.RED, Color.BLUE), rgb = Color.BLUE and 0xFFFFFF)
        try {
            val payload = request("image" to check("image", "image"), "color" to check("color", "color")).toString()
            val first = JSONObject(fixture.capabilities.execute("detect_screen", payload)).getJSONObject("matches")
            val second = JSONObject(fixture.capabilities.execute("detect_screen", payload)).getJSONObject("matches")
            assertFalse(first.isNull("image"))
            assertTrue(first.isNull("color"))
            assertTrue(second.isNull("image"))
            assertFalse(second.isNull("color"))
            assertEquals(listOf(Color.RED, Color.RED, Color.BLUE, Color.BLUE), fixture.detector.frameColors)
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.releaseCount)
        } finally { fixture.close() }
    }

    @Test
    fun `malformed later mixed children fail before capture and unknown kinds are errors`() = runTest {
        val fixture = fixture()
        try {
            val badChildren = listOf(
                JSONObject(), "color", check("unknown", "color"), check("color", "missing"),
                check("color", "image"), check("image", "color"), check("color", "color").put("kind", 1),
                check("color", "color").put("target", true), check("color", "color").put("timeout", 1),
                check("color", "color").put("threshold", 0), check("color", "color").put("region", Rect(0, 0, 101, 100).json()),
            )
            val payloads = badChildren.map { bad -> request("valid" to check("image", "image"), "bad" to bad) } + listOf(
                JSONObject(), JSONObject().put("checks", JSONObject()), JSONObject().put("checks", "bad"),
                request("" to check("color", "color")), request("valid" to check("image", "image")).put("extra", true),
                request(*(0..64).map { "check$it" to check("color", "color") }.toTypedArray()),
            )
            payloads.forEach { payload ->
                assertInvalid { fixture.capabilities.execute("detect_screen", payload.toString()) }
                assertEquals(0, fixture.captureCount)
            }
            for (payload in listOf(JSONObject(), JSONObject().put("target", 1),
                JSONObject().put("target", "color").put("kind", "color"))) {
                assertInvalid { fixture.capabilities.execute("detect_color", payload.toString()) }
                assertEquals(0, fixture.captureCount)
            }
            assertEquals(0, fixture.detector.setCount)
            val maximum = request(*(0..63).map { "check$it" to check("color", "color") }.toTypedArray())
            assertEquals(64, JSONObject(fixture.capabilities.execute("detect_screen", maximum.toString())).getJSONObject("matches").length())
            assertEquals(1, fixture.captureCount)
        } finally { fixture.close() }
    }

    @Test
    fun `color reference size adapts without recapturing the saved target`() = runTest {
        val fixture = fixture(initialize = false, colorFrameWidth = 99)
        try {
            fixture.capabilities.initialize()
            assertEquals(1, fixture.detector.initCount)
            assertEquals(0, fixture.captureCount)
        } finally { fixture.close() }
    }

    @Test
    fun `global target keys reject image color collision and duplicate colors`() = runTest {
        for (ids in listOf(listOf("image"), listOf("color", "color"))) {
            assertInvalid { fixture(colorIds = ids) }
        }
    }

    @Test
    fun `another detection cannot recapture during the mixed request`() = runTest {
        val fixture = fixture(listOf(Color.RED, Color.BLUE))
        var next: Job? = null
        try {
            fixture.detector.onDetect = { index ->
                if (index == 0) {
                    next = launch(start = CoroutineStart.UNDISPATCHED) {
                        fixture.capabilities.execute("detect_color", JSONObject().put("target", "color").toString())
                    }
                    assertEquals(1, fixture.captureCount)
                    assertEquals(0, fixture.detector.releaseCount)
                }
            }
            fixture.capabilities.execute("detect_screen", request("image" to check("image", "image"), "color" to check("color", "color")).toString())
            checkNotNull(next).join()
            assertEquals(listOf(Color.RED, Color.RED, Color.BLUE), fixture.detector.frameColors)
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.releaseCount)
        } finally { next?.cancel(); fixture.close() }
    }

    @Test
    fun `cancellation between mixed checks releases the pin and skips remaining checks`() = runTest {
        val fixture = fixture()
        try {
            lateinit var pending: Job
            fixture.detector.onDetect = { pending.cancel() }
            pending = launch {
                fixture.capabilities.execute("detect_screen", request("image" to check("image", "image"), "color" to check("color", "color")).toString())
            }
            runCurrent()
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(1, fixture.detector.kinds.size)
            assertEquals(1, fixture.detector.releaseCount)
        } finally { fixture.close() }
    }

    @Test
    fun `capture setup native color failure and invalidation stay errors with proper pin release`() = runTest {
        for (failure in listOf("capture", "setup", "color", "invalidate-between", "invalidate-final", "position")) {
            val fixture = fixture()
            try {
                when (failure) {
                    "capture" -> fixture.noFrame = true
                    "setup" -> fixture.detector.onSet = { error("native setup failed") }
                    "color" -> fixture.detector.onDetect = { index -> if (index == 1) error("native color failed") }
                    "invalidate-between", "invalidate-final" -> fixture.detector.onDetect = { fixture.usable = false }
                    "position" -> fixture.detector.position = { Point(99, 99) }
                }
                assertStateError {
                    if (failure == "color" || failure == "invalidate-between") {
                        fixture.capabilities.execute("detect_screen", request("image" to check("image", "image"),
                            "color" to check("color", "color")).toString())
                    } else fixture.capabilities.execute("detect_color", JSONObject().put("target", "color").toString())
                }
                assertEquals(1, fixture.captureCount)
                assertEquals(if (failure == "capture") 0 else 1, fixture.detector.releaseCount)
                if (failure == "color") assertEquals(listOf("image", "color"), fixture.detector.kinds)
                if (failure == "invalidate-between") assertEquals(listOf("image"), fixture.detector.kinds)
            } finally { fixture.close() }
        }
    }

    @Test
    fun `closing prevents new image and color captures and closes engine only once`() = runTest {
        val fixture = fixture()
        try {
            fixture.capabilities.close()
            fixture.capabilities.close()
            assertStateError { fixture.capabilities.execute("detect_color", JSONObject().put("target", "color").toString()) }
            assertStateError { fixture.capabilities.execute("detect_screen", request("color" to check("color", "color")).toString()) }
            assertEquals(0, fixture.captureCount)
            assertEquals(1, fixture.detector.closeCount)
        } finally { fixture.close() }
    }

    private suspend fun TestScope.fixture(
        frameColors: List<Int> = listOf(Color.RED),
        rgb: Int = Color.RED and 0xFFFFFF,
        initialize: Boolean = true,
        colorFrameWidth: Int = 100,
        colorIds: List<String> = listOf("color"),
    ): Fixture {
        val frame = bitmap(100, 100, frameColors.first())
        val image = bitmap(2, 3, Color.RED)
        val detector = FakeDetector()
        val fixture = Fixture(frame, detector)
        val recorder = mock<DisplayRecorder>()
        whenever(recorder.acquireLatestBitmapCopy()).thenAnswer {
            frame.eraseColor(frameColors[fixture.captureCount.coerceAtMost(frameColors.lastIndex)])
            fixture.captureCount += 1
            if (fixture.noFrame) null else checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
        }
        try {
            fixture.capabilities = ScreenProofCapabilities(recorder, mock<AndroidActionExecutor>(),
                UnconfinedTestDispatcher(testScheduler), null, null, Rect(0, 0, 100, 100), Point(100, 100),
                ownedImageTargets = listOf(AdvancedImageTarget("image", "Image", image.png(), 7,
                    AdvancedImageGeometry(100, 100, AdvancedScreenRect(0, 0, 2, 3)))),
                detectorFactory = { detector }, allowDisplayGestures = true,
                ownedColorTargets = colorIds.map { AdvancedColorTarget(it, "Color", rgb, colorFrameWidth, 100,
                    AdvancedScreenRect(10, 20, 30, 40), 9) },
                ensureSessionUsable = { check(fixture.usable) { "Session ended" } })
            if (initialize) fixture.capabilities.initialize()
            return fixture
        } catch (error: Exception) {
            if (fixture.hasCapabilities()) fixture.capabilities.close()
            frame.recycle()
            throw error
        } finally { image.recycle() }
    }

    private class Fixture(val frame: Bitmap, val detector: FakeDetector) {
        lateinit var capabilities: ScreenProofCapabilities
        var captureCount = 0
        var usable = true
        var noFrame = false
        fun hasCapabilities(): Boolean = ::capabilities.isInitialized
        suspend fun close() { capabilities.close(); if (!frame.isRecycled) frame.recycle() }
    }

    private class FakeDetector : ImageDetector {
        var screen: Bitmap? = null
        var initCount = 0
        var closeCount = 0
        var setCount = 0
        var releaseCount = 0
        val kinds = mutableListOf<String>()
        val frameColors = mutableListOf<Int>()
        val colors = mutableListOf<Int>()
        val thresholds = mutableListOf<Int>()
        val areas = mutableListOf<Rect>()
        var onSet: () -> Unit = {}
        var onDetect: (Int) -> Unit = {}
        var position: (Rect) -> Point = { Point(it.centerX(), it.centerY()) }
        override fun init() { initCount += 1 }
        override fun close() { closeCount += 1 }
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {
            check(screen == null); screen = screenBitmap; setCount += 1; onSet()
        }
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {
            assertSame(screen, screenBitmap); screen = null; releaseCount += 1
        }
        private fun observe(kind: String, region: Rect, threshold: Int, expected: Int): DetectionResult {
            val actual = checkNotNull(screen).getPixel(0, 0)
            kinds += kind; frameColors += actual; areas += Rect(region); thresholds += threshold
            onDetect(kinds.lastIndex)
            return DetectionResult(isDetected = actual == expected, position = position(region))
        }
        override fun detectImage(conditionBitmap: Bitmap, conditionWidth: Int, conditionHeight: Int, detectionArea: Rect, threshold: Int): DetectionResult =
            observe("image", detectionArea, threshold, conditionBitmap.getPixel(0, 0))
        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            colors += conditionColor
            return observe("color", detectionArea, threshold, conditionColor)
        }
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean = error("unused")
        override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int): DetectionResult = error("unused")
        override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: NumberFormatType): DetectionResult = error("unused")
    }

    private fun bitmap(width: Int, height: Int, color: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun Bitmap.png(): ByteArray = ByteArrayOutputStream().use { output -> check(compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray() }
    private fun Rect.json(): JSONObject = JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom)
    private fun check(kind: String, target: String): JSONObject = JSONObject().put("kind", kind).put("target", target)
    private fun request(vararg checks: Pair<String, Any>): JSONObject = JSONObject().put("checks", JSONObject().apply { checks.forEach { (name, check) -> put(name, check) } })
    private suspend fun assertInvalid(action: suspend () -> Unit) {
        try { action(); throw AssertionError("Expected a malformed screen request to fail") } catch (_: IllegalArgumentException) { }
    }
    private suspend fun assertStateError(action: suspend () -> Unit) {
        try { action(); throw AssertionError("Expected a host error, not an absent match") } catch (_: IllegalStateException) { }
    }
}
