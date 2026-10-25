/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedNumberTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
class ScreenProofTextChecksTest {
    @Test fun `all saved target kinds share reference anchors in one captured observation`() = runTest {
        val number = AdvancedNumberTarget("balance", "Balance", 100, 100, AdvancedScreenRect(10, 20, 80, 90))
        val fixture = fixture(numbers = listOf(number), display = Point(400, 200),
            reference = AdvancedReferenceLayout(100, 100, anchor = "right"))
        try {
            val request = request("image" to spec("image", "image"), "color" to spec("color", "color"),
                "text" to spec("text", "label"), "number" to spec("number", "balance"))
            val matches = JSONObject(fixture.capabilities.execute("detect_screen", request.toString())).getJSONObject("matches")
            assertEquals(listOf(Rect(0, 0, 400, 200), Rect(220, 40, 260, 80), Rect(240, 60, 360, 180),
                Rect(220, 40, 360, 180)), fixture.detector.areas)
            assertEquals(listOf(4 to 6), fixture.detector.imageSizes)
            assertEquals(300, matches.getJSONObject("text").getInt("x"))
            assertEquals(290, matches.getJSONObject("number").getInt("x"))
            assertEquals(400, matches.getJSONObject("number").getInt("frameWidth"))
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.releaseCount)
        } finally { fixture.close() }
    }

    @Test fun `custom layouts and actual region overrides work on every detection kind`() = runTest {
        val number = AdvancedNumberTarget("balance", "Balance", 100, 100, AdvancedScreenRect(10, 20, 80, 90))
        val fixture = fixture(numbers = listOf(number), display = Point(400, 200),
            reference = AdvancedReferenceLayout(100, 100, anchor = "right"))
        val layout = JSONObject().put("policy", "fit").put("anchor", "left").put("deviceWidth", 400).put("deviceHeight", 200)
            .put("viewport", Rect(0, 0, 400, 200).json())
        try {
            val request = request("image" to spec("image", "image").put("layout", layout),
                "color" to spec("color", "color").put("layout", layout),
                "text" to spec("text", "label").put("layout", layout),
                "number" to spec("number", "balance").put("layout", layout))
            fixture.capabilities.execute("detect_screen", request.toString())
            assertEquals(listOf(Rect(0, 0, 400, 200), Rect(20, 40, 60, 80), Rect(40, 60, 160, 180),
                Rect(20, 40, 160, 180)), fixture.detector.areas)
            for ((operation, id) in listOf("detect_image" to "image", "detect_color" to "color", "detect_text" to "label", "detect_number" to "balance")) {
                fixture.capabilities.execute(operation, JSONObject().put("target", id).put("layout", layout)
                    .put("region", Rect(10, 10, 30, 30).json()).toString())
                assertEquals(Rect(10, 10, 30, 30), fixture.detector.areas.last())
            }
            assertEquals(5, fixture.captureCount)
            val stale = JSONObject(layout.toString()).put("deviceWidth", 399)
            assertInvalid { fixture.capabilities.execute("detect_number", JSONObject().put("target", "balance").put("layout", stale).toString()) }
            assertEquals(5, fixture.captureCount)
        } finally { fixture.close() }
    }

    @Test
    fun `number only targets load Latin OCR and preserve zero observations`() = runTest {
        val zero = AdvancedNumberTarget("balance", "Balance", 100, 100, AdvancedScreenRect(10, 20, 80, 90),
            ComparisonOperation.EQUALS, 0.0, NumberFormatType.COMMA_DECIMAL, 85)
        val fixture = fixture(texts = emptyList(), numbers = listOf(zero))
        try {
            assertEquals(listOf(setOf(OCRAlphabet.LATIN)), fixture.requestedAlphabets)
            fixture.detector.numberResult = { DetectionResult(true, 90.0, Point(it.centerX(), it.centerY()), numberDetected = 0.0) }
            val match = JSONObject(fixture.capabilities.execute("detect_number", "{\"target\":\"balance\"}")).getJSONObject("match")
            assertEquals(0.0, match.getDouble("number"), 0.0)
            assertEquals(90.0, match.getDouble("confidence"), 0.0)
            assertEquals(listOf(NumberFormatType.COMMA_DECIMAL), fixture.detector.numberFormats)
            assertEquals(listOf(85), fixture.detector.minimums)
            fixture.detector.numberResult = { DetectionResult(true, 90.0, Point(it.centerX(), it.centerY()), numberDetected = 1.0) }
            assertTrue(JSONObject(fixture.capabilities.execute("detect_number", "{\"target\":\"balance\"}")).isNull("match"))
            fixture.detector.numberResult = { DetectionResult(false) }
            assertTrue(JSONObject(fixture.capabilities.execute("detect_number", "{\"target\":\"balance\"}")).isNull("match"))
            assertEquals(3, fixture.detector.releaseCount)
        } finally { fixture.close() }
    }

    @Test
    fun `mixed numeric conditions use one pinned frame and reject wrong target types before capture`() = runTest {
        val target = AdvancedNumberTarget("balance", "Balance", 100, 100, AdvancedScreenRect(10, 20, 80, 90))
        val fixture = fixture(numbers = listOf(target))
        try {
            val matches = JSONObject(fixture.capabilities.execute("detect_screen", request("image" to spec("image", "image"),
                "text" to spec("text", "label"), "balance" to spec("number", "balance")).toString())).getJSONObject("matches")
            assertEquals(12.0, matches.getJSONObject("balance").getDouble("number"), 0.0)
            assertEquals(listOf("image", "text", "number"), fixture.detector.kinds)
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.releaseCount)
            for (bad in listOf(spec("number", "label"), spec("number", "balance").put("threshold", 5),
                spec("number", "balance").put("region", Rect(0, 0, 0, 1).json()))) {
                assertInvalid { fixture.capabilities.execute("detect_screen", request("image" to spec("image", "image"), "bad" to bad).toString()) }
                assertEquals(1, fixture.captureCount)
            }
            for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY)) {
                fixture.detector.numberResult = { DetectionResult(true, 90.0, Point(it.centerX(), it.centerY()), numberDetected = value) }
                assertStateError { fixture.capabilities.execute("detect_number", "{\"target\":\"balance\"}") }
            }
            assertEquals(3, fixture.detector.releaseCount)
        } finally { fixture.close() }
    }

    @Test
    fun `image color and text checks observe one pinned frame with separate native options`() = runTest {
        val fixture = fixture()
        try {
            val payload = request("image" to spec("image", "image"), "color" to spec("color", "color"),
                "text" to spec("text", "label"))
            val matches = JSONObject(fixture.capabilities.execute("detect_screen", payload.toString())).getJSONObject("matches")
            assertEquals(listOf("image", "color", "text"), fixture.detector.kinds)
            assertEquals(listOf(Color.RED, Color.RED, Color.RED), fixture.detector.frameColors)
            assertEquals(listOf(Rect(0, 0, 100, 100), Rect(10, 20, 30, 40), Rect(20, 30, 80, 90)), fixture.detector.areas)
            assertEquals(listOf(7, 9, 90), fixture.detector.minimums)
            assertEquals(listOf("Play" to "LATIN"), fixture.detector.textQueries)
            val match = matches.getJSONObject("text")
            assertEquals(50, match.getInt("x"))
            assertEquals(60, match.getInt("y"))
            assertEquals(90, match.getInt("minSimilarity"))
            assertEquals(98.25, match.getDouble("similarity"), 0.0)
            assertEquals(setOf("x", "y", "frameWidth", "frameHeight", "minSimilarity", "similarity"), match.keys().asSequence().toSet())
            assertFalse(match.has("text"))
            assertFalse(match.has("threshold"))
            assertEquals(1, fixture.captureCount)
            assertEquals(1, fixture.detector.setCount)
            assertEquals(1, fixture.detector.releaseCount)
        } finally { fixture.close() }
    }

    @Test
    fun `text defaults and per use similarity endpoints preserve stored target options`() = runTest {
        val fixture = fixture(texts = listOf(text(), text("whole", area = null)))
        try {
            for (minimum in listOf(80, 95)) {
                val match = JSONObject(fixture.capabilities.execute("detect_text", JSONObject().put("target", "label")
                    .put("min_similarity", minimum).put("region", Rect(99, 99, 100, 100).json()).toString())).getJSONObject("match")
                assertEquals(minimum, match.getInt("minSimilarity"))
                assertEquals(99, match.getInt("x"))
                assertEquals(Rect(99, 99, 100, 100), fixture.detector.areas.last())
            }
            fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString())
            assertEquals(90, fixture.detector.minimums.last())
            assertEquals(Rect(20, 30, 80, 90), fixture.detector.areas.last())
            fixture.capabilities.execute("detect_text", JSONObject().put("target", "whole").toString())
            assertEquals(Rect(0, 0, 100, 100), fixture.detector.areas.last())
            assertEquals(1, fixture.prepareCount)
            assertEquals(1, fixture.detector.loadCount)
        } finally { fixture.close() }
    }

    @Test
    fun `OCR models prepare and load once for the distinct declared alphabets before any frame`() = runTest {
        val fixture = fixture(initialize = false, texts = listOf(text(), text("another"),
            text("cyrillic", alphabet = OCRAlphabet.CYRILLIC)))
        try {
            fixture.models = ScreenProofOcrModels("detector", mapOf("LATIN" to "latin", "CYRILLIC" to "cyrillic", "ARABIC" to "unused"))
            fixture.capabilities.initialize()
            fixture.capabilities.initialize()
            assertEquals(listOf(setOf(OCRAlphabet.LATIN, OCRAlphabet.CYRILLIC)), fixture.requestedAlphabets)
            assertEquals(listOf("prepare", "init", "load"), fixture.lifecycle)
            assertEquals(1, fixture.prepareCount)
            assertEquals(1, fixture.detector.initCount)
            assertEquals(1, fixture.detector.loadCount)
            assertEquals("detector", fixture.detector.loadedDetection)
            assertEquals(mapOf("LATIN" to "latin", "CYRILLIC" to "cyrillic"), fixture.detector.loadedRecognition)
            assertEquals(0, fixture.captureCount)
            fixture.capabilities.execute("detect_text", JSONObject().put("target", "cyrillic").toString())
            assertEquals("CYRILLIC", fixture.detector.textQueries.last().second)
            assertEquals(1, fixture.detector.loadCount)
        } finally { fixture.close() }
        val imagesOnly = fixture(texts = emptyList())
        try {
            imagesOnly.capabilities.initialize()
            assertEquals(0, imagesOnly.prepareCount)
            assertEquals(0, imagesOnly.detector.loadCount)
            imagesOnly.capabilities.execute("detect_image", JSONObject().put("target", "image").toString())
            assertEquals(1, imagesOnly.captureCount)
        } finally { imagesOnly.close() }
    }

    @Test
    fun `missing invalid and failed OCR models are initialization errors before capture`() = runTest {
        for (failure in listOf("provider", "preparation", "detection", "recognition", "load")) {
            val fixture = fixture(initialize = false, providerAvailable = failure != "provider")
            try {
                when (failure) {
                    "preparation" -> fixture.onPrepare = { error("model preparation failed") }
                    "detection" -> fixture.models = ScreenProofOcrModels("", mapOf("LATIN" to "latin"))
                    "recognition" -> fixture.models = ScreenProofOcrModels("detector", mapOf("latin" to "latin"))
                    "load" -> fixture.detector.loadSuccess = false
                }
                assertStateError { fixture.capabilities.initialize() }
                assertEquals(0, fixture.captureCount)
                assertEquals(0, fixture.detector.setCount)
                assertEquals(if (failure == "load") 1 else 0, fixture.detector.loadCount)
                assertEquals(if (failure == "load") 1 else 0, fixture.detector.initCount)
                assertStateError { fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString()) }
                assertEquals(0, fixture.captureCount)
                fixture.capabilities.close()
                assertEquals(if (failure == "load") 1 else 0, fixture.detector.closeCount)
            } finally { fixture.close() }
        }
    }

    @Test
    fun `cancellation after waiting for preparation prevents native loading and capture`() = runTest {
        val fixture = fixture(initialize = false)
        val releasePreparation = CompletableDeferred<Unit>()
        try {
            // A model provider may finish a non-cancellable file operation after Stop.
            fixture.onPrepare = { withContext(NonCancellable) { releasePreparation.await() } }
            val pending = launch { fixture.capabilities.initialize() }
            runCurrent()
            assertEquals(1, fixture.prepareCount)
            pending.cancel()
            releasePreparation.complete(Unit)
            runCurrent()
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(0, fixture.detector.initCount)
            assertEquals(0, fixture.detector.loadCount)
            assertEquals(0, fixture.captureCount)
        } finally { releasePreparation.complete(Unit); fixture.close() }
    }

    @Test
    fun `native load completion checks cancellation and session validity before becoming ready`() = runTest {
        for (cancel in listOf(true, false)) {
            val fixture = fixture(initialize = false)
            try {
                if (cancel) {
                    lateinit var pending: Job
                    fixture.detector.onLoad = { pending.cancel() }
                    pending = launch { fixture.capabilities.initialize() }
                    runCurrent()
                    pending.join()
                    assertTrue(pending.isCancelled)
                } else {
                    fixture.detector.onLoad = { fixture.usable = false }
                    assertStateError { fixture.capabilities.initialize() }
                }
                assertEquals(1, fixture.detector.loadCount)
                assertEquals(0, fixture.captureCount)
                fixture.capabilities.close()
                assertEquals(1, fixture.detector.closeCount)
            } finally { fixture.close() }
        }
    }

    @Test
    fun `bad later text children and kind specific options fail before any capture`() = runTest {
        val fixture = fixture()
        try {
            val malformed = listOf(
                spec("text", "missing"), spec("text", "image"), spec("text", "label").put("target", true),
                spec("text", "label").put("threshold", 5), spec("text", "label").put("min_similarity", 79),
                spec("text", "label").put("min_similarity", 96), spec("text", "label").put("min_similarity", true),
                spec("text", "label").put("min_similarity", "90"), spec("text", "label").put("min_similarity", 90.5),
                spec("text", "label").put("min_similarity", JSONObject.NULL),
                spec("text", "label").put("region", Rect(0, 0, 101, 100).json()),
                spec("text", "label").put("region", Rect(0, 0, 0, 1).json()),
                spec("text", "label").put("region", Rect(0, 0, 1, 1).json().put("left", false)),
                spec("text", "label").put("region", Rect(0, 0, 1, 1).json().put("right", Long.MAX_VALUE)),
                spec("text", "label").put("region", "screen"), spec("text", "label").put("region", JSONObject.NULL),
                spec("image", "image").put("min_similarity", 90), spec("color", "color").put("min_similarity", 90),
            )
            malformed.forEach { bad ->
                assertInvalid { fixture.capabilities.execute("detect_screen", request("valid" to spec("image", "image"), "bad" to bad).toString()) }
                assertEquals(0, fixture.captureCount)
                if (bad.optString("kind") == "text") {
                    val single = JSONObject(bad.toString()).apply { remove("kind") }
                    assertInvalid { fixture.capabilities.execute("detect_text", single.toString()) }
                    assertEquals(0, fixture.captureCount)
                }
            }
            for (payload in listOf("""{"target":"label","min_similarity":90.0}""",
                """{"target":"label","region":{"left":0.0,"top":0,"right":1,"bottom":1}}""",
                """{"target":"label","region":{"left":0,"top":0,"right":1,"bottom":1,"scale":1}}""")) {
                assertInvalid { fixture.capabilities.execute("detect_text", payload) }
                assertEquals(0, fixture.captureCount)
            }
            assertEquals(0, fixture.detector.setCount)
        } finally { fixture.close() }
    }

    @Test
    fun `text reference sizes adapt and global image color text IDs are validated`() = runTest {
        val mismatch = fixture(initialize = false, texts = listOf(text().copy(frameWidth = 99)))
        try {
            mismatch.capabilities.initialize()
            assertEquals(1, mismatch.prepareCount)
            assertEquals(1, mismatch.detector.initCount)
            assertEquals(0, mismatch.captureCount)
        } finally { mismatch.close() }
        for (texts in listOf(listOf(text("image")), listOf(text("color")), listOf(text(), text()))) {
            assertInvalid { fixture(texts = texts) }
        }
    }

    @Test
    fun `invalid positive OCR scores and centers stay errors while absence remains null`() = runTest {
        val fixture = fixture()
        try {
            for (confidence in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 101.0, 89.999)) {
                fixture.detector.textResult = { region -> DetectionResult(true, confidence, Point(region.centerX(), region.centerY())) }
                assertStateError { fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString()) }
            }
            fixture.detector.textResult = { DetectionResult(true, 98.25, Point(99, 99)) }
            assertStateError { fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString()) }
            fixture.detector.textResult = { DetectionResult(false, Double.NaN) }
            assertTrue(JSONObject(fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString())).isNull("match"))
            assertEquals(7, fixture.captureCount)
            assertEquals(7, fixture.detector.releaseCount)
            assertEquals(1, fixture.detector.loadCount)
        } finally { fixture.close() }
    }

    @Test
    fun `another capture waits for the mixed text frame and cancellation skips later checks`() = runTest {
        val fixture = fixture()
        var next: Job? = null
        try {
            fixture.detector.onDetect = { index ->
                if (index == 0) {
                    next = launch(start = CoroutineStart.UNDISPATCHED) {
                        fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString())
                    }
                    assertEquals(1, fixture.captureCount)
                    assertEquals(0, fixture.detector.releaseCount)
                }
            }
            fixture.capabilities.execute("detect_screen", request("image" to spec("image", "image"), "text" to spec("text", "label")).toString())
            checkNotNull(next).join()
            assertEquals(listOf("image", "text", "text"), fixture.detector.kinds)
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.releaseCount)

            lateinit var pending: Job
            fixture.detector.onDetect = { pending.cancel() }
            pending = launch {
                fixture.capabilities.execute("detect_screen", request("text" to spec("text", "label"), "image" to spec("image", "image")).toString())
            }
            runCurrent()
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(listOf("image", "text", "text", "text"), fixture.detector.kinds)
            assertEquals(3, fixture.detector.releaseCount)
        } finally { next?.cancel(); fixture.close() }
    }

    @Test
    fun `native text and setup failures release pins and close blocks new captures`() = runTest {
        for (failure in listOf("setup", "text", "invalidate")) {
            val fixture = fixture()
            try {
                when (failure) {
                    "setup" -> fixture.detector.onSet = { error("setup failed") }
                    "text" -> fixture.detector.onDetect = { index -> if (index == 1) error("text failed") }
                    "invalidate" -> fixture.detector.onDetect = { fixture.usable = false }
                }
                assertStateError {
                    fixture.capabilities.execute("detect_screen", request("image" to spec("image", "image"), "text" to spec("text", "label")).toString())
                }
                assertEquals(1, fixture.captureCount)
                assertEquals(1, fixture.detector.releaseCount)
                fixture.capabilities.close()
                assertStateError { fixture.capabilities.execute("detect_text", JSONObject().put("target", "label").toString()) }
                assertEquals(1, fixture.captureCount)
                assertEquals(1, fixture.detector.closeCount)
            } finally { fixture.close() }
        }
    }

    @Test
    fun `real worker bridge admits text and mixed text requests and returns host similarity observations`() = runTest {
        val fixture = fixture()
        val worker = Executors.newSingleThreadExecutor()
        val outgoing = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        fun <T> offWorker(block: () -> T): T = worker.submit(Callable(block)).get(3, TimeUnit.SECONDS)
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
            val payloads = listOf("detect_text" to """{"target":"label","min_similarity":80,"region":{"left":20,"top":30,"right":80,"bottom":90}}""",
                "detect_screen" to """{"checks":{"image":{"kind":"image","target":"image"},"color":{"kind":"color","target":"color"},"text":{"kind":"text","target":"label","min_similarity":95}}}""")
            payloads.forEach { (operation, payload) ->
                val id = offWorker { bridge.submit(operation, payload) }
                val forwarded = outgoing.remove()
                assertEquals(Triple(id, operation, payload), forwarded)
                assertNull(offWorker { bridge.poll(id, 0) })
                assertTrue(requests.submit(forwarded.first, forwarded.second, forwarded.third))
                runCurrent()
                val envelope = JSONObject(checkNotNull(offWorker { bridge.poll(id, 0) }))
                assertEquals("ok", envelope.getString("status"))
                val response = JSONObject(envelope.getString("message"))
                val match = if (operation == "detect_text") response.getJSONObject("match") else response.getJSONObject("matches").getJSONObject("text")
                assertEquals(if (operation == "detect_text") 80 else 95, match.getInt("minSimilarity"))
                assertEquals(98.25, match.getDouble("similarity"), 0.0)
                assertFalse(match.has("text"))
            }
            assertEquals(listOf("text", "image", "color", "text"), fixture.detector.kinds)
            assertEquals(2, fixture.captureCount)
            assertEquals(2, fixture.detector.setCount)
            assertEquals(2, fixture.detector.releaseCount)
            assertEquals(1, fixture.prepareCount)
            assertEquals(1, fixture.detector.loadCount)
        } finally {
            requests.invalidate()
            requests.awaitDrained()
            close.invoke(bridge)
            fixture.close()
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    private suspend fun TestScope.fixture(
        initialize: Boolean = true,
        texts: List<AdvancedTextTarget> = listOf(text()),
        numbers: List<AdvancedNumberTarget> = emptyList(),
        providerAvailable: Boolean = true,
        display: Point = Point(100, 100),
        reference: AdvancedReferenceLayout? = null,
    ): Fixture {
        val frame = bitmap(display.x, display.y, Color.RED)
        val image = bitmap(2, 3, Color.RED)
        val fixture = Fixture(frame)
        val recorder = mock<DisplayRecorder>()
        whenever(recorder.acquireLatestBitmapCopy()).thenAnswer {
            fixture.captureCount += 1; checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
        }
        val provider: (suspend (Set<OCRAlphabet>) -> ScreenProofOcrModels)? = if (!providerAvailable) null else { alphabets ->
            fixture.prepareCount += 1
            fixture.requestedAlphabets += alphabets.toSet()
            fixture.lifecycle += "prepare"
            fixture.onPrepare()
            fixture.models
        }
        try {
            fixture.capabilities = ScreenProofCapabilities(recorder, mock<AndroidActionExecutor>(),
                UnconfinedTestDispatcher(testScheduler), null, null, Rect(0, 0, display.x, display.y), display,
                ownedImageTargets = listOf(AdvancedImageTarget("image", "Image", image.png(), 7,
                    AdvancedImageGeometry(100, 100, AdvancedScreenRect(0, 0, 2, 3)))),
                detectorFactory = { fixture.detector }, allowDisplayGestures = true,
                ownedColorTargets = listOf(AdvancedColorTarget("color", "Color", Color.RED and 0xFFFFFF, 100, 100,
                    AdvancedScreenRect(10, 20, 30, 40), 9)), ownedTextTargets = texts, ownedNumberTargets = numbers,
                ocrModelsProvider = provider, referenceLayout = reference,
                ensureSessionUsable = { check(fixture.usable) { "Session ended" } })
            if (initialize) fixture.capabilities.initialize()
            return fixture
        } catch (error: Exception) {
            if (fixture.hasCapabilities()) fixture.capabilities.close()
            frame.recycle()
            throw error
        } finally { image.recycle() }
    }

    private class Fixture(val frame: Bitmap) {
        val lifecycle = mutableListOf<String>()
        val detector = FakeDetector(lifecycle)
        lateinit var capabilities: ScreenProofCapabilities
        var captureCount = 0
        var usable = true
        var prepareCount = 0
        var models = ScreenProofOcrModels("detector", mapOf("LATIN" to "latin"))
        val requestedAlphabets = mutableListOf<Set<OCRAlphabet>>()
        var onPrepare: suspend () -> Unit = {}
        fun hasCapabilities(): Boolean = ::capabilities.isInitialized
        suspend fun close() { capabilities.close(); if (!frame.isRecycled) frame.recycle() }
    }

    private class FakeDetector(private val lifecycle: MutableList<String>) : ImageDetector {
        private var screen: Bitmap? = null
        var initCount = 0
        var closeCount = 0
        var loadCount = 0
        var setCount = 0
        var releaseCount = 0
        var loadSuccess = true
        var loadedDetection = ""
        var loadedRecognition = emptyMap<String, String>()
        val kinds = mutableListOf<String>()
        val frameColors = mutableListOf<Int>()
        val minimums = mutableListOf<Int>()
        val areas = mutableListOf<Rect>()
        val textQueries = mutableListOf<Pair<String, String>>()
        val imageSizes = mutableListOf<Pair<Int, Int>>()
        var onLoad: () -> Unit = {}
        var onSet: () -> Unit = {}
        var onDetect: (Int) -> Unit = {}
        val numberFormats = mutableListOf<NumberFormatType>()
        var numberResult: (Rect) -> DetectionResult = { DetectionResult(true, 90.0, Point(it.centerX(), it.centerY()), numberDetected = 12.0) }
        var textResult: (Rect) -> DetectionResult = { DetectionResult(true, 98.25, Point(it.centerX(), it.centerY())) }
        override fun init() { initCount += 1; lifecycle += "init" }
        override fun close() { closeCount += 1 }
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean {
            loadCount += 1; lifecycle += "load"; loadedDetection = detectionModelPath; loadedRecognition = recognitionModels.toMap()
            onLoad()
            return loadSuccess
        }
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {
            check(screen == null); screen = screenBitmap; setCount += 1; onSet()
        }
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {
            assertSame(screen, screenBitmap); screen = null; releaseCount += 1
        }
        private fun observe(kind: String, region: Rect, minimum: Int) {
            kinds += kind; frameColors += checkNotNull(screen).getPixel(0, 0); areas += Rect(region); minimums += minimum
            onDetect(kinds.lastIndex)
        }
        override fun detectImage(conditionBitmap: Bitmap, conditionWidth: Int, conditionHeight: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            imageSizes += conditionWidth to conditionHeight
            observe("image", detectionArea, threshold)
            return DetectionResult(true, position = Point(detectionArea.centerX(), detectionArea.centerY()))
        }
        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            observe("color", detectionArea, threshold)
            return DetectionResult(true, position = Point(detectionArea.centerX(), detectionArea.centerY()))
        }
        override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int): DetectionResult {
            textQueries += conditionText to recognitionModelId
            observe("text", detectionArea, threshold)
            return textResult(detectionArea)
        }
        override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: NumberFormatType): DetectionResult {
            observe("number", detectionArea, threshold)
            numberFormats += numberFormatType
            return numberResult(detectionArea)
        }
    }

    private fun text(id: String = "label", area: AdvancedScreenRect? = AdvancedScreenRect(20, 30, 80, 90),
        alphabet: OCRAlphabet = OCRAlphabet.LATIN): AdvancedTextTarget = AdvancedTextTarget(id, "Text", "Play", 100, 100, area, alphabet, 90)
    private fun bitmap(width: Int, height: Int, color: Int): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun Bitmap.png(): ByteArray = ByteArrayOutputStream().use { output -> check(compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray() }
    private fun Rect.json(): JSONObject = JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom)
    private fun spec(kind: String, target: String): JSONObject = JSONObject().put("kind", kind).put("target", target)
    private fun request(vararg checks: Pair<String, Any>): JSONObject = JSONObject().put("checks", JSONObject().apply { checks.forEach { (name, check) -> put(name, check) } })
    private suspend fun assertInvalid(action: suspend () -> Unit) {
        try { action(); throw AssertionError("Expected an invalid text request to fail") } catch (_: IllegalArgumentException) { }
    }
    private suspend fun assertStateError(action: suspend () -> Unit) {
        try { action(); throw AssertionError("Expected a host error, not an absent match") } catch (_: IllegalStateException) { }
    }
}
