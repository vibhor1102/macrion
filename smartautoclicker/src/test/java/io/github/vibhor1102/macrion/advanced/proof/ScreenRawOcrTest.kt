/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.*
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.OcrTextBlock
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenRawOcrTest {
    @Test fun `target-free reads lazily prepare OCR once and expose raw recognized text`() = runTest {
        val f = fixture()
        try {
            assertTrue(f.requested.isEmpty())
            f.blocks = { listOf(OcrTextBlock("Hello 🌱", Rect(10, 20, 60, 40), .9)) }
            val first = f.read()
            assertEquals("Hello 🌱", first.getJSONArray("blocks").getJSONObject(0).getString("text"))
            assertEquals(.9, first.getJSONArray("blocks").getJSONObject(0).getDouble("confidence"), 0.0)
            f.read()
            assertEquals(listOf(setOf(OCRAlphabet.LATIN)), f.requested)
            assertEquals(2, f.captures)
            assertEquals(2, f.releases)
        } finally { f.close() }
    }

    @Test fun `OCR scale is passed independently of source geometry including retained reads`() = runTest {
        val f = fixture()
        try {
            f.blocks = { area -> listOf(OcrTextBlock("word", Rect(area), .9,
                listOf(OcrTextBlock("word", Rect(area), .9)))) }
            val region = JSONObject().put("left", 10).put("top", 20).put("right", 60).put("bottom", 40)
            val result = f.read(JSONObject().put("scale", 2.5).put("region", region))
            assertEquals(listOf(2.5), f.scales)
            assertEquals(Rect(10, 20, 60, 40), f.areas.single())
            assertEquals(100, result.getInt("width"))
            assertEquals(100, result.getInt("height"))
            val word = result.getJSONArray("blocks").getJSONObject(0).getJSONArray("words").getJSONObject(0)
            assertEquals(10, word.getInt("left"))
            assertEquals(60, word.getInt("right"))
            val id = "c".repeat(32)
            f.capabilities.execute("capture_frame", """{"frame":"$id"}""")
            f.read(JSONObject().put("frame", id).put("scale", .75))
            assertEquals(2, f.captures)
            assertEquals(listOf(2.5, .75), f.scales)
            f.capabilities.execute("release_frame", """{"frame":"$id"}""")
            f.read()
            assertEquals(listOf(2.5, .75, 1.0), f.scales)
        } finally { f.close() }
    }

    @Test fun `invalid OCR scale rejects before capture and model preparation`() = runTest {
        val f = fixture()
        try {
            for (scale in listOf<Any>(true, "2", JSONObject.NULL, 0, -1, 1e-300, 1e300, 100)) {
                assertTrue(scale.toString(), runCatching { f.read(JSONObject().put("scale", scale)) }.isFailure)
            }
            assertTrue(f.requested.isEmpty())
            assertEquals(0, f.captures)
            assertEquals(1.0, resolveScreenOcrInputScale(JSONObject(), 3840, 2160), 0.0)
            assertEquals(.9, resolveScreenOcrInputScale(JSONObject().put("scale", .9), 3840, 2160), 0.0)
            assertTrue(runCatching { resolveScreenOcrInputScale(JSONObject().put("scale", 1.1), 3840, 2160) }.isFailure)
            f.read(JSONObject().put("scale", 2))
            assertEquals(listOf(2.0), f.scales)
        } finally { f.close() }
    }

    @Test fun `raw OCR preserves aligned word bounds and word confidence independently of the parent`() = runTest {
        val f = fixture()
        try {
            f.blocks = { listOf(OcrTextBlock("Start battle", Rect(10, 20, 60, 40), .95,
                listOf(OcrTextBlock("Start", Rect(10, 20, 30, 40), .6), OcrTextBlock("battle", Rect(35, 20, 60, 40), .98)))) }
            val observation = f.read(JSONObject().put("minConfidence", .9)).getJSONArray("blocks").getJSONObject(0)
            val words = observation.getJSONArray("words")
            assertEquals(2, words.length())
            assertEquals("Start", words.getJSONObject(0).getString("text"))
            assertEquals(.6, words.getJSONObject(0).getDouble("confidence"), 0.0)
            assertEquals(30, words.getJSONObject(0).getInt("right"))
            assertEquals(35, words.getJSONObject(1).getInt("left"))
            assertEquals(1, f.captures)
            assertEquals(1, f.releases)
        } finally { f.close() }
    }

    @Test fun `invalid aligned words release the picture and do not silently use a parent position`() = runTest {
        val f = fixture()
        try {
            val invalid = listOf(
                OcrTextBlock("outside", Rect(0, 20, 20, 40), .9),
                OcrTextBlock("empty bounds", Rect(10, 20, 10, 40), .9),
                OcrTextBlock("bad confidence", Rect(10, 20, 20, 40), Double.NaN),
                OcrTextBlock(" ", Rect(10, 20, 20, 40), .9),
                OcrTextBlock("nested", Rect(10, 20, 20, 40), .9, listOf(OcrTextBlock("child", Rect(10, 20, 20, 40), .9))),
            )
            for (word in invalid) {
                f.blocks = { listOf(OcrTextBlock("block", Rect(10, 20, 60, 40), .9, listOf(word))) }
                assertTrue(runCatching { f.read() }.isFailure)
            }
            assertEquals(invalid.size, f.captures)
            assertEquals(invalid.size, f.releases)
        } finally { f.close() }
    }

    @Test fun `oversized word observations fail before worker transport and later reads recover`() = runTest {
        val f = fixture()
        try {
            val word = OcrTextBlock("word", Rect(10, 20, 20, 40), .9)
            f.blocks = { List(512) { OcrTextBlock("word ".repeat(8), Rect(10, 20, 60, 40), .9, List(8) { word }) } }
            val failure = runCatching { f.read() }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure!!.message.orEmpty().contains("too large"))
            assertEquals(1, f.releases)
            f.blocks = { listOf(OcrTextBlock("word", Rect(10, 20, 20, 40), .9, listOf(word))) }
            assertEquals(1, f.read().getJSONArray("blocks").length())
            assertEquals(2, f.releases)
        } finally { f.close() }
    }

    @Test fun `retained OCR reads use the original picture while live reads observe newer pixels`() = runTest {
        val f = fixture()
        try {
            val id = "a".repeat(32)
            f.image.eraseColor(Color.RED)
            f.capabilities.execute("capture_frame", """{"frame":"$id"}""")
            f.image.eraseColor(Color.BLUE)
            f.blocks = { listOf(OcrTextBlock(if (f.pinned!!.getPixel(0, 0) == Color.RED) "old" else "new", Rect(10, 20, 60, 40), .9)) }
            assertEquals("old", f.read(JSONObject().put("frame", id)).getJSONArray("blocks").getJSONObject(0).getString("text"))
            assertEquals(1, f.captures)
            assertEquals("new", f.read().getJSONArray("blocks").getJSONObject(0).getString("text"))
            assertEquals(2, f.captures)
            f.capabilities.execute("release_frame", """{"frame":"$id"}""")
            assertTrue(runCatching { f.read(JSONObject().put("frame", id)) }.isFailure)
            assertEquals(2, f.captures)
        } finally { f.close() }
    }

    @Test fun `numeric targets supply portable area format and confidence but no comparison`() = runTest {
        val target = AdvancedNumberTarget("gold", "Gold", 100, 100, AdvancedScreenRect(10, 20, 60, 70),
            ComparisonOperation.EQUALS, 999.0, NumberFormatType.COMMA_DECIMAL, 85)
        val f = fixture(numbers = listOf(target), size = Point(400, 200), reference = AdvancedReferenceLayout(100, 100, anchor = "right"))
        try {
            f.blocks = { area -> listOf(OcrTextBlock("0", Rect(area.left, area.top, area.left + 20, area.top + 10), .9),
                OcrTextBlock("low confidence", Rect(area.left, area.top + 20, area.left + 40, area.top + 30), .5)) }
            val read = f.read(JSONObject().put("target", "gold"))
            assertEquals(Rect(220, 40, 320, 140), f.areas.single())
            assertEquals("comma_decimal", read.getString("numberFormat"))
            assertEquals(1, read.getJSONArray("blocks").length())
            assertEquals("0", read.getJSONArray("blocks").getJSONObject(0).getString("text"))
            assertEquals(2, f.read(JSONObject().put("target", "gold").put("minConfidence", 0)).getJSONArray("blocks").length())
        } finally { f.close() }
    }

    @Test fun `alphabet expansion keeps previously loaded models available`() = runTest {
        val f = fixture()
        try {
            f.read()
            f.read(JSONObject().put("alphabet", "ARABIC"))
            f.read()
            assertEquals(listOf(setOf(OCRAlphabet.LATIN), setOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC)), f.requested)
            assertEquals(listOf("LATIN", "ARABIC", "LATIN"), f.alphabets)
        } finally { f.close() }
    }

    @Test fun `failed native alphabet expansion keeps old reads available and retries the missing alphabet`() = runTest {
        val f = fixture()
        try {
            f.read()
            f.modelLoadSucceeds = false
            val failure = runCatching { f.read(JSONObject().put("alphabet", "ARABIC")) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("could not be loaded"))
            assertEquals(1, f.captures)
            assertEquals(1, f.releases)
            f.read() // The previous Latin model remains available without another load.
            assertEquals(listOf("LATIN", "LATIN"), f.alphabets)
            assertEquals(2, f.loads.size)

            f.modelLoadSucceeds = true
            f.read(JSONObject().put("alphabet", "ARABIC"))
            f.read()
            assertEquals(listOf(setOf("LATIN"), setOf("LATIN", "ARABIC"), setOf("LATIN", "ARABIC")), f.loads)
            assertEquals(listOf(setOf(OCRAlphabet.LATIN), setOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC),
                setOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC)), f.requested)
            assertEquals(listOf("LATIN", "LATIN", "ARABIC", "LATIN"), f.alphabets)
            assertEquals(4, f.captures)
            assertEquals(4, f.releases)
        } finally { f.close() }
    }

    @Test fun `bad options and unknown targets fail before capture or model preparation`() = runTest {
        val f = fixture()
        try {
            for (args in listOf(JSONObject().put("target", "missing"), JSONObject().put("alphabet", "unknown"),
                JSONObject().put("minConfidence", true), JSONObject().put("minConfidence", 1.1),
                JSONObject().put("extra", 1), JSONObject().put("region", JSONObject().put("left", -1)))) {
                assertTrue(args.toString(), runCatching { f.read(args) }.isFailure)
            }
            assertEquals(0, f.captures)
            assertTrue(f.requested.isEmpty())
            f.modelAvailable = false
            assertTrue(runCatching { f.read() }.isFailure)
            assertEquals(0, f.captures)
        } finally { f.close() }
    }

    @Test fun `native errors and malformed observations release the pinned bitmap`() = runTest {
        val f = fixture()
        try {
            f.blocks = { error("engine failure") }
            assertTrue(runCatching { f.read() }.isFailure)
            assertEquals(1, f.releases)
            f.blocks = { listOf(OcrTextBlock("bad", Rect(0, 0, 200, 200), .9)) }
            assertTrue(runCatching { f.read() }.isFailure)
            assertEquals(2, f.releases)
            f.blocks = { emptyList() }
            assertEquals(0, f.read().getJSONArray("blocks").length())
            f.blocks = { listOf(OcrTextBlock(" \n\t", Rect(10, 20, 60, 40), .9)) }
            assertEquals(0, f.read().getJSONArray("blocks").length())
        } finally { f.close() }
    }

    private suspend fun TestScope.fixture(numbers: List<AdvancedNumberTarget> = emptyList(), size: Point = Point(100, 100),
        reference: AdvancedReferenceLayout? = null): Fixture {
        val f = Fixture(Bitmap.createBitmap(size.x, size.y, Bitmap.Config.ARGB_8888))
        val recorder = mock<DisplayRecorder>()
        val engine = mock<ImageDetector>()
        whenever(recorder.acquireLatestBitmapCopy()).thenAnswer {
            f.captures++; checkNotNull(f.image.copy(Bitmap.Config.ARGB_8888, false))
        }
        whenever(engine.loadTextDetectionModels(any(), any())).thenAnswer { invocation ->
            f.loads += invocation.getArgument<Map<String, String>>(1).keys.toSet()
            f.modelLoadSucceeds
        }
        doAnswer { f.pinned = it.getArgument(0); null }.whenever(engine).setScreenBitmap(any(), any())
        doAnswer { f.releases++; null }.whenever(engine).releaseScreenBitmap(any())
        whenever(engine.readText(any(), any())).thenAnswer { invocation ->
            f.scales += 1.0
            f.alphabets += invocation.getArgument<String>(0)
            val area = Rect(invocation.getArgument<Rect>(1)); f.areas += area
            f.blocks(area)
        }
        whenever(engine.readText(any(), any(), any())).thenAnswer { invocation ->
            f.scales += invocation.getArgument<Double>(2)
            f.alphabets += invocation.getArgument<String>(0)
            val area = Rect(invocation.getArgument<Rect>(1)); f.areas += area
            f.blocks(area)
        }
        f.capabilities = ScreenProofCapabilities(recorder, mock<AndroidActionExecutor>(), UnconfinedTestDispatcher(testScheduler),
            null, null, Rect(0, 0, size.x, size.y), size, ownedImageTargets = emptyList(), detectorFactory = { engine },
            ownedNumberTargets = numbers, referenceLayout = reference,
            ocrModelsProvider = { requested -> f.requested += requested
                ScreenProofOcrModels(if (f.modelAvailable) "detection" else "", requested.associate { it.name to "recognition-${it.name}" }) },
            ensureSessionUsable = {})
        f.capabilities.initialize()
        return f
    }

    private class Fixture(val image: Bitmap) {
        lateinit var capabilities: ScreenProofCapabilities
        var captures = 0
        var releases = 0
        var pinned: Bitmap? = null
        var modelAvailable = true
        var modelLoadSucceeds = true
        val loads = mutableListOf<Set<String>>()
        val requested = mutableListOf<Set<OCRAlphabet>>()
        val areas = mutableListOf<Rect>()
        val alphabets = mutableListOf<String>()
        val scales = mutableListOf<Double>()
        var blocks: (Rect) -> List<OcrTextBlock> = { emptyList() }
        suspend fun read(args: JSONObject = JSONObject()) = JSONObject(capabilities.execute("read_text", args.toString()))
        suspend fun close() { capabilities.close(); image.recycle() }
    }
}
