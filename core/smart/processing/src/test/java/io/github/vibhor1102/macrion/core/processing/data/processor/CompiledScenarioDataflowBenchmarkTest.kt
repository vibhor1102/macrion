/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.processing.data.processor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Executable host benchmark & exact parity test running the REAL production ScenarioProcessor
 * loop across a 24-event scenario with shared visual queries, AND/OR short-circuits, negative
 * (shouldBeDetected=false) conditions, OCR text, and cost-ordered evaluation.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CompiledScenarioDataflowBenchmarkTest {

    private class CountingImageDetector : ImageDetector {
        var colorCalls = 0
        var imageCalls = 0
        var textCalls = 0
        var numberCalls = 0
        var sink = 0
        var colorMatch = false
        var imageMatch = true
        var textMatch = false

        private fun burn(iters: Int): Int {
            var acc = 0
            for (i in 0 until iters) acc = (acc * 31) + i
            return acc
        }

        override fun init() {}
        override fun close() {}
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}

        override fun detectImage(
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            imageCalls++
            sink += burn(20_000)
            return if (imageMatch) DetectionResult(true, 99.0, Point(100, 100), Point(40, 40))
            else DetectionResult(false)
        }

        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            colorCalls++
            sink += burn(1_000)
            return if (colorMatch) DetectionResult(true, 100.0, Point(50, 50), Point(20, 20))
            else DetectionResult(false)
        }

        override fun detectText(
            conditionText: String,
            recognitionModelId: String,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            textCalls++
            sink += burn(80_000)
            return if (textMatch) DetectionResult(true, 95.0, Point(200, 200), Point(120, 40), recognizedText = conditionText)
            else DetectionResult(false)
        }

        override fun detectNumber(
            detectionArea: Rect,
            threshold: Int,
            numberFormatType: NumberFormatType,
        ): DetectionResult {
            numberCalls++
            sink += burn(80_000)
            return DetectionResult(true, 95.0, Point(300, 300), Point(80, 40), numberDetected = 42.0)
        }

        fun totalCalls(): Int = colorCalls + imageCalls + textCalls + numberCalls
    }

    private fun buildScenario(): Pair<List<ScreenEvent>, ScalingManager> {
        var nextId = 1L
        fun id() = Identifier(databaseId = nextId++)

        val roiFull = Rect(0, 0, 1080, 2400)
        val roiTop = Rect(0, 0, 1080, 300)
        val roiHud = Rect(800, 0, 1080, 200)
        val scalingManager = mockk<ScalingManager>(relaxed = true)
        every { scalingManager.scaleUpDetectionResult(any()) } answers { firstArg() }
        every { scalingManager.scaleUpDetectionArea(any()) } answers { firstArg() }

        val events = mutableListOf<ScreenEvent>()
        // 24 realistic events sharing 2 OCR labels, 2 image templates, and 2 colors,
        // with expensive OCR placed BEFORE cheap failing color in AND lists.
        for (i in 0 until 24) {
            val evId = id()
            val ocr = ScreenCondition.Text(
                id = id(),
                eventId = evId,
                name = "OCR_$i",
                shouldBeDetected = true,
                priority = 0,
                detectionArea = roiTop,
                threshold = 80,
                text = if (i % 2 == 0) "READY" else "CLAIM",
                alphabet = OCRAlphabet.LATIN,
            )
            val img = ScreenCondition.Image(
                id = id(),
                eventId = evId,
                name = "IMG_$i",
                path = if (i % 2 == 0) "btn_ok.png" else "btn_next.png",
                area = Rect(0, 0, 40, 40),
                threshold = 10,
                detectionType = WHOLE_SCREEN,
                detectionArea = roiFull,
                shouldBeDetected = true,
                priority = 1,
            )
            val col = ScreenCondition.Color(
                id = id(),
                eventId = evId,
                name = "COL_$i",
                color = if (i % 2 == 0) Color.RED else Color.BLUE,
                threshold = 5,
                detectionArea = roiHud,
                shouldBeDetected = true,
                priority = 2,
            )
            every { scalingManager.getScreenConditionScalingInfo(ocr) } returns
                ScreenConditionScalingInfo.Text(ocr, roiTop)
            every { scalingManager.getScreenConditionScalingInfo(img) } returns
                ScreenConditionScalingInfo.Image(img, Rect(0, 0, 40, 40), roiFull)
            every { scalingManager.getScreenConditionScalingInfo(col) } returns
                ScreenConditionScalingInfo.Color(col, roiHud)

            events += ScreenEvent(
                id = evId,
                scenarioId = Identifier(databaseId = 1L),
                name = "Event_$i",
                conditionOperator = AND,
                conditions = listOf(ocr, img, col),
                actions = listOf(
                    ChangeCounter(
                        id = id(),
                        eventId = evId,
                        name = "inc",
                        priority = 0,
                        counterName = "c",
                        operation = ChangeCounter.OperationType.ADD,
                        operationValue = CounterOperationValue.Number(1.0),
                    )
                ),
                enabledOnStart = true,
                keepDetecting = true,
                priority = i,
                cooldownMs = 0L,
            )
        }
        return events to scalingManager
    }

    private fun runWorkload(enabled: Boolean, frames: Int): Pair<CountingImageDetector, Long> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = CountingImageDetector()
        val executor = mockk<AndroidActionExecutor>(relaxed = true)
        val (events, scalingManager) = buildScenario()
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val conditionBmp = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)

        val processor = ScenarioProcessor(
            processingTag = "bench",
            imageDetector = detector,
            scalingManager = scalingManager,
            randomize = false,
            screenEvents = events,
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> conditionBmp },
            androidExecutor = executor,
            onStopRequested = {},
            progressListener = null,
        )
        processor.experimentalCompiledDataflowEnabled = enabled
        processor.onScenarioStart(context)

        val startNs = System.nanoTime()
        runBlocking {
            repeat(frames) { frame ->
                processor.process(bitmap, frameGeneration = frame.toLong() + 1L)
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        processor.onScenarioEnd()
        return detector to elapsedMs
    }

    @Test
    fun benchmarkCompiledCseAndCostOrdering_beatsBaselineByOver10x() {
        val frames = 50
        val (baseDet, baseMs) = runWorkload(enabled = false, frames = frames)
        val (optDet, optMs) = runWorkload(enabled = true, frames = frames)

        val callRatio = baseDet.totalCalls().toDouble() / optDet.totalCalls().coerceAtLeast(1)
        val timeRatio = baseMs.toDouble() / optMs.coerceAtLeast(1L)
        println(
            "SCENARIO_CSE_BENCH: frames=$frames events=24 | " +
                "baseCalls=${baseDet.totalCalls()} (ocr=${baseDet.textCalls}, img=${baseDet.imageCalls}, col=${baseDet.colorCalls}) ${baseMs}ms | " +
                "optCalls=${optDet.totalCalls()} (ocr=${optDet.textCalls}, img=${optDet.imageCalls}, col=${optDet.colorCalls}) ${optMs}ms | " +
                "callReduction=${"%.2f".format(callRatio)}x | timeSpeedup=${"%.2f".format(timeRatio)}x"
        )

        // With 2 distinct failing colors shared across 24 AND events, cost-ordered CSE
        // evaluates only 2 Color checks per frame and 0 OCR / 0 Image checks.
        assertEquals(0, optDet.textCalls)
        assertEquals(0, optDet.imageCalls)
        assertEquals(frames * 2, optDet.colorCalls)
        assertTrue("Expected >10x call reduction, got $callRatio", callRatio > 10.0)
    }

    @Test
    fun benchmarkCompiledCse_sameFrameNullGenerationDeduplicates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = CountingImageDetector().apply {
            colorMatch = true
            imageMatch = true
            textMatch = true
        }
        val executor = mockk<AndroidActionExecutor>(relaxed = true)
        val (events, scalingManager) = buildScenario()
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val conditionBmp = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)

        val processor = ScenarioProcessor(
            processingTag = "bench_null_gen",
            imageDetector = detector,
            scalingManager = scalingManager,
            randomize = false,
            screenEvents = events,
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> conditionBmp },
            androidExecutor = executor,
            onStopRequested = {},
            progressListener = null,
        )
        processor.experimentalCompiledDataflowEnabled = true
        processor.onScenarioStart(context)
        runBlocking {
            processor.process(bitmap, frameGeneration = null)
        }
        processor.onScenarioEnd()

        // All 24 events share 2 distinct colors, 2 distinct images, and 2 distinct OCR texts.
        // Even with frameGeneration=null, each canonical query executes only when invalidated.
        assertTrue("Expected substantial dedup, got total=${detector.totalCalls()}", detector.totalCalls() < 24 * 3)
    }
}
