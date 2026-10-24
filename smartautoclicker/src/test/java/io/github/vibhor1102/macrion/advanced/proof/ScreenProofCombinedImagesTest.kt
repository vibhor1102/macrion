/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import java.io.ByteArrayOutputStream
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Uses the real host adapter with a fake detector; no native library or screen service is started. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofCombinedImagesTest {
    @Test
    fun `captured targets use natural crop sizes and independent regions on one frame`() = runTest {
        val fixture = fixture(capturedTargets = true)
        try {
            fixture.detector.position = { Point(it.centerX(), it.centerY()) }
            val override = Rect(5, 5, 25, 25)
            val request = request(
                "normal" to image("ready"),
                "override" to image("ready", 3).put("region", override.json()),
                "finished" to image("done"),
            )
            val matches = JSONObject(fixture.capabilities.execute("detect_images", request.toString())).getJSONObject("matches")

            assertEquals(listOf(
                Search(2, 3, Rect(60, 50, 90, 80)),
                Search(2, 3, override),
                Search(4, 5, Rect(0, 0, 100, 100)),
            ), fixture.detector.searches)
            assertEquals(75, matches.getJSONObject("normal").getInt("x"))
            assertEquals(65, matches.getJSONObject("normal").getInt("y"))
            assertEquals(15, matches.getJSONObject("override").getInt("x"))
            assertEquals(listOf(7, 3, 11), fixture.detector.thresholds)
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.setCount)
            assertEquals(1, fixture.detector.releaseCount)

            // The single-image path uses the same geometry rules, without changing the target default.
            val single = JSONObject(fixture.capabilities.execute("detect_image", image("ready").toString())).getJSONObject("match")
            assertEquals(75, single.getInt("x"))
            assertEquals(Search(2, 3, Rect(60, 50, 90, 80)), fixture.detector.searches.last())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `a portable captured target can initialize on another display size`() = runTest {
        val fixture = fixture(capturedTargets = true, readyGeometry = AdvancedImageGeometry(200, 200,
            AdvancedScreenRect(10, 10, 12, 13)))
        try {
            // The new search API maps this reference later. Legacy detect_image
            // still requires equal geometry instead of silently changing its contract.
            assertIllegalArgument("legacy display mismatch") {
                fixture.capabilities.execute("detect_image", image("ready").toString())
            }
            assertEquals(0, fixture.captureCount)
            assertEquals(1, fixture.detector.initCount)
        } finally { fixture.close() }
    }

    @Test
    fun `invalid image regions fail the complete batch and single request before capture`() = runTest {
        val fixture = fixture(capturedTargets = true)
        try {
            val invalid = listOf(
                JSONObject.NULL, true, "whole screen", Rect(-1, 0, 100, 100).json(),
                Rect(0, 0, 101, 100).json(), Rect(0, 0, 1, 3).json(), Rect(0, 0, 2, 2).json(),
                Rect(0, 0, 100, 100).json().put("right", Long.MAX_VALUE),
                Rect(0, 0, 100, 100).json().put("left", false),
            )
            for (region in invalid) {
                val options = image("ready").put("region", region)
                val batch = request("first" to image("ready"), "invalid" to options).toString()
                assertIllegalArgument(batch) { fixture.capabilities.execute("detect_images", batch) }
                assertIllegalArgument(options.toString()) { fixture.capabilities.execute("detect_image", options.toString()) }
                assertEquals(0, fixture.captureCount)
                assertEquals(0, fixture.detector.setCount)
                assertTrue(fixture.detector.searches.isEmpty())
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `asset and reference geometry must agree before the image engine starts`() = runTest {
        for (geometry in listOf(
            AdvancedImageGeometry(11, 100, AdvancedScreenRect(10, 10, 12, 13)),
            AdvancedImageGeometry(100, 12, AdvancedScreenRect(10, 10, 12, 13)),
            AdvancedImageGeometry(100, 100, AdvancedScreenRect(10, 10, 13, 13)),
        )) {
            val fixture = fixture(capturedTargets = true, initialize = false, readyGeometry = geometry)
            try {
                assertIllegalArgument("incompatible asset geometry") { fixture.capabilities.initialize() }
                assertEquals(0, fixture.captureCount)
                assertEquals(0, fixture.detector.initCount)
                assertEquals(0, fixture.detector.setCount)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a detected position outside the selected search region stays an engine error`() = runTest {
        val fixture = fixture(capturedTargets = true)
        try {
            fixture.detector.position = { Point(99, 99) }
            assertIllegalState { fixture.capabilities.execute("detect_image", image("ready").toString()) }
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.releaseCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `one batch uses one frame with independent aliases and inherited or explicit thresholds`() = runTest {
        val fixture = fixture()
        try {
            val request = request(
                "normal" to image("ready"),
                "strict" to image("ready", 3),
                "finished" to image("done"),
            )
            val matches = JSONObject(fixture.capabilities.execute("detect_images", request.toString())).getJSONObject("matches")

            assertEquals(setOf("normal", "strict", "finished"), matches.keys().asSequence().toSet())
            assertEquals(7, matches.getJSONObject("normal").getInt("threshold"))
            assertEquals(3, matches.getJSONObject("strict").getInt("threshold"))
            assertTrue(matches.isNull("finished"))
            assertEquals(15, matches.getJSONObject("normal").getInt("x"))
            assertEquals(100, matches.getJSONObject("normal").getInt("frameWidth"))
            assertEquals(listOf(7, 3, 11), fixture.detector.thresholds)
            assertEquals(listOf(Color.RED, Color.RED, Color.RED), fixture.detector.observedFrameColors)
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.setCount)
            assertEquals(1, fixture.detector.releaseCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `successive batches do not merge images that appeared on different frames`() = runTest {
        val fixture = fixture(listOf(Color.RED, Color.BLUE))
        try {
            val request = request("ready" to image("ready"), "done" to image("done")).toString()
            val first = JSONObject(fixture.capabilities.execute("detect_images", request)).getJSONObject("matches")
            val second = JSONObject(fixture.capabilities.execute("detect_images", request)).getJSONObject("matches")

            assertFalse(first.isNull("ready"))
            assertTrue(first.isNull("done"))
            assertTrue(second.isNull("ready"))
            assertFalse(second.isNull("done"))
            // Both acquisitions return the same reused Bitmap object with updated pixels.
            assertEquals(listOf(Color.RED, Color.RED, Color.BLUE, Color.BLUE), fixture.detector.observedFrameColors)
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.setCount)
            assertEquals(2, fixture.detector.releaseCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `another request cannot recapture the reused bitmap before a batch releases it`() = runTest {
        val fixture = fixture(listOf(Color.RED, Color.BLUE))
        var next: Job? = null
        try {
            fixture.detector.onDetect = { index ->
                if (index == 0) {
                    next = launch(start = CoroutineStart.UNDISPATCHED) {
                        fixture.capabilities.execute("detect_image", image("done").toString())
                    }
                    assertEquals(1, fixture.captureCount)
                    assertEquals(0, fixture.detector.releaseCount)
                }
            }
            fixture.capabilities.execute("detect_images", request("ready" to image("ready"), "done" to image("done")).toString())
            checkNotNull(next).join()

            assertEquals(listOf(Color.RED, Color.RED, Color.BLUE), fixture.detector.observedFrameColors)
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.releaseCount)
        } finally {
            next?.cancel()
            fixture.close()
        }
    }

    @Test
    fun `the entire bounded request is validated before acquiring a screen frame`() = runTest {
        val fixture = fixture()
        try {
            val malformed = mutableListOf(
                JSONObject(),
                JSONObject().put("images", JSONObject()),
                JSONObject().put("images", "ready"),
                request("ready" to image("ready")).put("extra", true),
                request("" to image("ready")),
                request("first" to image("ready"), "bad" to "ready"),
                request("first" to image("ready"), "bad" to JSONObject()),
                request("first" to image("ready"), "bad" to image("missing")),
                request("first" to image("ready"), "bad" to JSONObject().put("target", 12)),
                request("first" to image("ready"), "bad" to image("ready").put("timeout", 5)),
                request(*(0..64).map { "image$it" to image("ready") }.toTypedArray()),
            )
            for (threshold in listOf(JSONObject.NULL, true, "5", 5.5, 0, 21, Long.MAX_VALUE)) {
                malformed += request("first" to image("ready"), "bad" to image("ready", threshold))
            }
            // JSONObject serializes 5.0 as the integer token 5. Preserve the actual
            // decimal/exponent wire tokens when checking strict numeric validation.
            val malformedPayloads = malformed.map(JSONObject::toString) + listOf(
                """{"images":{"first":{"target":"ready"},"bad":{"target":"ready","threshold":5.0}}}""",
                """{"images":{"first":{"target":"ready"},"bad":{"target":"ready","threshold":5e0}}}""",
            )
            for (payload in malformedPayloads) {
                assertIllegalArgument(payload) { fixture.capabilities.execute("detect_images", payload) }
                assertEquals("Invalid request captured a frame: $payload", 0, fixture.captureCount)
            }
            assertEquals(0, fixture.captureCount)
            assertEquals(0, fixture.detector.setCount)
            assertTrue(fixture.detector.thresholds.isEmpty())

            val maximum = request(*(0..63).map { "image$it" to image("ready") }.toTypedArray())
            val reply = JSONObject(fixture.capabilities.execute("detect_images", maximum.toString()))
            assertEquals(64, reply.getJSONObject("matches").length())
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.releaseCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `cancellation between image checks releases the frame without searching the next image`() = runTest {
        val fixture = fixture()
        try {
            lateinit var pending: Job
            fixture.detector.onDetect = { pending.cancel() }
            pending = launch {
                fixture.capabilities.execute("detect_images", request("ready" to image("ready"), "done" to image("done")).toString())
            }
            runCurrent()
            pending.join()

            assertTrue(pending.isCancelled)
            assertEquals(1, fixture.detector.thresholds.size)
            assertEquals(1, fixture.detector.releaseCount)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `session invalidation is checked between images and after the final image`() = runTest {
        for (invalidateAt in listOf(0, 1)) {
            val fixture = fixture()
            try {
                fixture.detector.onDetect = { index -> if (index == invalidateAt) fixture.usable = false }
                assertIllegalState {
                    fixture.capabilities.execute("detect_images", request("ready" to image("ready"), "done" to image("done")).toString())
                }
                assertEquals(invalidateAt + 1, fixture.detector.thresholds.size)
                assertEquals(1, fixture.detector.releaseCount)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `setup and detection failures both release the frame and remain errors`() = runTest {
        for (failSetup in listOf(true, false)) {
            val fixture = fixture()
            try {
                if (failSetup) fixture.detector.onSet = { error("setup failed") }
                else fixture.detector.onDetect = { error("detection failed") }
                assertIllegalState {
                    fixture.capabilities.execute("detect_images", request("ready" to image("ready"), "done" to image("done")).toString())
                }
                assertEquals(1, fixture.captureCount)
                assertEquals(1, fixture.detector.setCount)
                assertEquals(1, fixture.detector.releaseCount)
            } finally {
                fixture.close()
            }
        }
    }

    private suspend fun TestScope.fixture(
        frameColors: List<Int> = listOf(Color.RED),
        capturedTargets: Boolean = false,
        initialize: Boolean = true,
        readyGeometry: AdvancedImageGeometry? = null,
    ): Fixture {
        val frame = bitmap(100, 100, frameColors.first())
        val ready = bitmap(2, if (capturedTargets) 3 else 2, Color.RED)
        val done = bitmap(if (capturedTargets) 4 else 2, if (capturedTargets) 5 else 2, Color.BLUE)
        val detector = FakeImageDetector()
        val recorder = mock<DisplayRecorder>()
        val result = Fixture(frame, detector)
        whenever(recorder.acquireLatestBitmap()).thenAnswer {
            frame.eraseColor(frameColors[result.captureCount.coerceAtMost(frameColors.lastIndex)])
            result.captureCount += 1
            frame
        }
        result.capabilities = ScreenProofCapabilities(
            recorder = recorder,
            actions = mock<AndroidActionExecutor>(),
            nativeDispatcher = UnconfinedTestDispatcher(testScheduler),
            readyBitmap = ready,
            doneBitmap = done,
            targetArea = Rect(10, 20, 30, 40),
            displaySize = Point(100, 100),
            ownedImageTargets = listOf(
                AdvancedImageTarget("ready", "Ready", ready.png(), threshold = 7,
                    geometry = readyGeometry ?: if (capturedTargets) AdvancedImageGeometry(100, 100,
                        AdvancedScreenRect(10, 10, 12, 13), AdvancedScreenRect(60, 50, 90, 80)) else null),
                AdvancedImageTarget("done", "Done", done.png(), threshold = 11,
                    geometry = if (capturedTargets) AdvancedImageGeometry(100, 100, AdvancedScreenRect(20, 20, 24, 25)) else null),
            ),
            detectorFactory = { detector },
            ensureSessionUsable = { check(result.usable) { "The session ended." } },
        )
        try {
            if (initialize) result.capabilities.initialize()
        } finally {
            ready.recycle()
            done.recycle()
        }
        return result
    }

    private class Fixture(val frame: Bitmap, val detector: FakeImageDetector) {
        lateinit var capabilities: ScreenProofCapabilities
        var captureCount = 0
        var usable = true

        suspend fun close() {
            capabilities.close()
            frame.recycle()
        }
    }

    private class FakeImageDetector : ImageDetector {
        private var screen: Bitmap? = null
        var initCount = 0
        var setCount = 0
        var releaseCount = 0
        val thresholds = mutableListOf<Int>()
        val observedFrameColors = mutableListOf<Int>()
        val searches = mutableListOf<Search>()
        var position: (Rect) -> Point = { Point(15, 25) }
        var onSet: () -> Unit = {}
        var onDetect: (Int) -> Unit = {}

        override fun init() { initCount += 1 }
        override fun close() = Unit
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {
            check(screen == null)
            screen = screenBitmap
            setCount += 1
            onSet()
        }
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {
            assertSame(screen, screenBitmap)
            screen = null
            releaseCount += 1
        }
        override fun detectImage(conditionBitmap: Bitmap, conditionWidth: Int, conditionHeight: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            val color = checkNotNull(screen).getPixel(0, 0)
            thresholds += threshold
            observedFrameColors += color
            searches += Search(conditionWidth, conditionHeight, Rect(detectionArea))
            onDetect(thresholds.lastIndex)
            return DetectionResult(isDetected = conditionBitmap.getPixel(0, 0) == color, position = position(detectionArea))
        }
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean = error("unused")
        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult = error("unused")
        override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int): DetectionResult = error("unused")
        override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: NumberFormatType): DetectionResult = error("unused")
    }

    private data class Search(val width: Int, val height: Int, val area: Rect)

    private fun Rect.json(): JSONObject =
        JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom)

    private fun bitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun Bitmap.png(): ByteArray = ByteArrayOutputStream().use { output ->
        check(compress(Bitmap.CompressFormat.PNG, 100, output))
        output.toByteArray()
    }

    private fun image(target: String, threshold: Any? = null): JSONObject =
        JSONObject().put("target", target).apply { if (threshold != null) put("threshold", threshold) }

    private fun request(vararg checks: Pair<String, Any>): JSONObject =
        JSONObject().put("images", JSONObject().apply { checks.forEach { (alias, options) -> put(alias, options) } })

    private suspend fun assertIllegalArgument(payload: String, operation: suspend () -> Unit) {
        try {
            operation()
            throw AssertionError("Expected an invalid image request to fail: $payload")
        } catch (_: IllegalArgumentException) {
            // Expected; absence would instead be an ordinary successful null result.
        }
    }

    private suspend fun assertIllegalState(operation: suspend () -> Unit) {
        try {
            operation()
            throw AssertionError("Expected the failed session or detector to stay an error")
        } catch (_: IllegalStateException) {
            // Expected; do not turn this failure into absent image matches.
        }
    }
}
