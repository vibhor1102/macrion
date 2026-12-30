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
package io.github.vibhor1102.macrion.core.processing.tests

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType as DetectionNumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.max

/**
 * End-to-end differential trace and benchmark comparing:
 * - Baseline (83bce70ba semantics): non-reactive, no CSE, individual native calls, full Bitmap path.
 * - Unified Next-Gen Engine: reactive trigger bitsets + canonical CSE + cost-ordered batched JNI
 *   inside zero-copy borrowed-frame evaluation (actions deferred strictly until after borrow ends).
 */
@RunWith(RobolectricTestRunner::class)
class UnifiedNextGenEngineDifferentialTest {

    private class CountingImageDetector(
        private val frameState: () -> FrameState,
    ) : ImageDetector {
        var individualCalls = 0
        var batchJniCalls = 0
        var batchSlotsEvaluated = 0
        var setScreenBitmapCalls = 0
        var clearTemplateKeysCalls = 0
        var clearTextQueriesCalls = 0
        var clearTileGridCalls = 0
        var clearPreparedCalls = 0

        private val templateKeys = mutableListOf<String>()
        private val textQueries = mutableListOf<Pair<String, String>>()

        fun resetCounters() {
            individualCalls = 0
            batchJniCalls = 0
            batchSlotsEvaluated = 0
            setScreenBitmapCalls = 0
        }

        override fun init() = Unit
        override fun close() = Unit
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun supportsPreparedTemplateCache() = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {
            setScreenBitmapCalls++
        }
        override fun releaseScreenBitmap(screenBitmap: Bitmap) = Unit
        override fun clearPreparedTemplates() { clearPreparedCalls++ }
        override fun clearScreenTileGrid() { clearTileGridCalls++ }
        override fun registerTemplateKey(cacheKey: String, expectedWidth: Int, expectedHeight: Int): Int {
            val idx = templateKeys.indexOf(cacheKey)
            if (idx >= 0) return idx
            templateKeys.add(cacheKey)
            return templateKeys.lastIndex
        }
        override fun clearTemplateKeys() {
            clearTemplateKeysCalls++
            templateKeys.clear()
        }
        override fun registerTextQuery(conditionText: String, recognitionModelId: String): Int {
            val pair = conditionText to recognitionModelId
            val idx = textQueries.indexOf(pair)
            if (idx >= 0) return idx
            textQueries.add(pair)
            return textQueries.lastIndex
        }
        override fun clearTextQueries() {
            clearTextQueriesCalls++
            textQueries.clear()
        }

        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            individualCalls++
            val hit = frameState().activeColors.contains(conditionColor)
            return DetectionResult(isDetected = hit, position = Point(50, 50), size = Point(20, 20), confidenceRate = if (hit) 1.0 else 0.0)
        }

        override fun detectPreparedImage(
            cacheKey: String,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            individualCalls++
            val hit = frameState().activeTemplateKeys.contains(cacheKey)
            return DetectionResult(isDetected = hit, position = Point(100, 100), size = Point(conditionWidth, conditionHeight), confidenceRate = if (hit) 0.99 else 0.0)
        }

        override fun prepareAndDetectImage(
            cacheKey: String,
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult = detectPreparedImage(cacheKey, conditionWidth, conditionHeight, detectionArea, threshold)

        override fun detectImage(
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            individualCalls++
            return DetectionResult()
        }

        override fun detectNumber(
            detectionArea: Rect,
            threshold: Int,
            numberFormatType: DetectionNumberFormatType,
        ): DetectionResult {
            individualCalls++
            val num = frameState().hudNumber
            return DetectionResult(isDetected = num != null, position = Point(20, 20), size = Point(60, 24), confidenceRate = if (num != null) 0.98 else 0.0, numberDetected = num)
        }

        override fun detectText(
            conditionText: String,
            recognitionModelId: String,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            individualCalls++
            val hit = frameState().activeTexts.contains(conditionText)
            return DetectionResult(isDetected = hit, position = Point(30, 30), size = Point(80, 24), confidenceRate = if (hit) 0.95 else 0.0, recognizedText = if (hit) conditionText else "")
        }

        override fun evaluateConditionsBatch(op: Int, descriptors: IntArray, count: Int, outResults: DoubleArray): Int {
            batchJniCalls++
            val s = frameState()
            for (i in 0 until count) {
                batchSlotsEvaluated++
                val dBase = i * 8
                val rBase = i * 8
                val type = descriptors[dBase]
                val payload = descriptors[dBase + 6]
                val flags = descriptors[dBase + 7]
                val shouldBeDetected = (flags and 1) != 0
                val stopAfter = (flags and 2) != 0

                var detected = false
                var numVal = -Double.MAX_VALUE
                when (type) {
                    0 -> { // IMAGE
                        val key = templateKeys.getOrNull(payload)
                        if (key == null) {
                            outResults[rBase] = 2.0 // CACHE_MISS
                            return i + 1
                        }
                        detected = s.activeTemplateKeys.contains(key)
                    }
                    1 -> detected = s.activeColors.contains(payload) // COLOR
                    2 -> { // NUMBER
                        if (s.hudNumber != null) {
                            detected = true
                            numVal = s.hudNumber
                        }
                    }
                    3 -> { // TEXT
                        val text = textQueries.getOrNull(payload)?.first
                        detected = text != null && s.activeTexts.contains(text)
                    }
                }
                outResults[rBase] = 1.0 // EVALUATED
                outResults[rBase + 1] = if (detected) 1.0 else 0.0
                outResults[rBase + 2] = 50.0
                outResults[rBase + 3] = 50.0
                outResults[rBase + 4] = 24.0
                outResults[rBase + 5] = 24.0
                outResults[rBase + 6] = if (detected) 0.98 else 0.0
                outResults[rBase + 7] = numVal

                if (stopAfter) return i + 1
                val fulfilled = (detected == shouldBeDetected)
                if (op == 1 && fulfilled) return i + 1
                if (op == 0 && !fulfilled) return i + 1
            }
            return count
        }
    }

    private data class FrameState(
        val activeColors: Set<Int>,
        val activeTemplateKeys: Set<String>,
        val activeTexts: Set<String>,
        val hudNumber: Double?,
    )

    private fun makeScalingManager(): ScalingManager = mockk(relaxed = true) {
        every { getScreenConditionScalingInfo(any<ScreenCondition.Color>()) } answers {
            val c = firstArg<ScreenCondition.Color>()
            ScreenConditionScalingInfo.Color(c, c.detectionArea)
        }
        every { getScreenConditionScalingInfo(any<ScreenCondition.Image>()) } answers {
            val c = firstArg<ScreenCondition.Image>()
            ScreenConditionScalingInfo.Image(c, c.area, c.detectionArea ?: c.area)
        }
        every { getScreenConditionScalingInfo(any<ScreenCondition.Number>()) } answers {
            val c = firstArg<ScreenCondition.Number>()
            ScreenConditionScalingInfo.Number(c, c.detectionArea)
        }
        every { getScreenConditionScalingInfo(any<ScreenCondition.Text>()) } answers {
            val c = firstArg<ScreenCondition.Text>()
            ScreenConditionScalingInfo.Text(c, c.detectionArea)
        }
        every { scaleUpDetectionResult(any<Point>()) } answers { firstArg() }
        every { scaleUpDetectionArea(any<Rect>()) } answers { firstArg() }
    }

    private fun buildMixedScenario(): Triple<List<TriggerEvent>, List<ScreenEvent>, List<Counter>> {
        val sharedRoi = Rect(0, 0, 100, 100)
        val counters = listOf(Counter(scenarioId = Identifier(databaseId = 1L), counterName = "hits", defaultValue = 0.0))

        // Trigger that reacts to counter "hits" reaching 3
        val trigger = TriggerEvent(
            id = Identifier(databaseId = 100L),
            scenarioId = Identifier(databaseId = 1L),
            name = "HitsReached3",
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 101L),
                    eventId = Identifier(databaseId = 100L),
                    name = "Hits>=3",
                    counterName = "hits",
                    comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
                    counterValue = CounterOperationValue.Number(3.0),
                )
            ),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 102L),
                    eventId = Identifier(databaseId = 100L),
                    name = "ResetHits",
                    priority = 0,
                    counterName = "hits",
                    operation = ChangeCounter.OperationType.SET,
                    operationValue = CounterOperationValue.Number(0.0),
                )
            ),
            enabledOnStart = true,
        )

        // 8 screen events sharing canonical ROIs across positive/negated color and OCR conditions
        val screenEvents = (1..8).map { idx ->
            val negateColor = (idx % 2 == 1)
            val colorCond = ScreenCondition.Color(
                id = Identifier(databaseId = (idx * 10 + 1).toLong()),
                eventId = Identifier(databaseId = idx.toLong()),
                name = "SharedColor_$idx",
                priority = 2,
                detectionArea = sharedRoi,
                color = 0xFF112233.toInt(),
                threshold = 5,
                shouldBeDetected = !negateColor,
            )
            val numCond = ScreenCondition.Number(
                id = Identifier(databaseId = (idx * 10 + 2).toLong()),
                eventId = Identifier(databaseId = idx.toLong()),
                name = "HudNumber_$idx",
                priority = 1,
                detectionArea = Rect(10, 10, 90, 40),
                threshold = 80,
                shouldBeDetected = true,
                comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
                counterValue = CounterOperationValue.Number(50.0),
                numberFormatType = NumberFormatType.AUTO,
            )
            val textCond = ScreenCondition.Text(
                id = Identifier(databaseId = (idx * 10 + 3).toLong()),
                eventId = Identifier(databaseId = idx.toLong()),
                name = "SharedText_$idx",
                priority = 0,
                detectionArea = Rect(0, 50, 120, 90),
                text = "START",
                alphabet = OCRAlphabet.LATIN,
                threshold = 80,
                shouldBeDetected = (idx == 8),
            )
            ScreenEvent(
                id = Identifier(databaseId = idx.toLong()),
                scenarioId = Identifier(databaseId = 1L),
                name = "MixedEvent_$idx",
                conditionOperator = AND,
                conditions = listOf(textCond, numCond, colorCond), // Expensive TEXT placed first on purpose!
                actions = listOf(
                    ChangeCounter(
                        id = Identifier(databaseId = (idx * 10 + 9).toLong()),
                        eventId = Identifier(databaseId = idx.toLong()),
                        name = "IncHits_$idx",
                        priority = 0,
                        counterName = "hits",
                        operation = ChangeCounter.OperationType.ADD,
                        operationValue = CounterOperationValue.Number(1.0),
                    )
                ),
                priority = idx,
                enabledOnStart = true,
                keepDetecting = false,
                cooldownMs = 0L,
            )
        }
        return Triple(listOf(trigger), screenEvents, counters)
    }

    @Test
    fun differentialParity_mixedScenario_traceAndNativeCallReduction() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dummyBitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val scalingManager = makeScalingManager()

        var currentFrame = FrameState(activeColors = emptySet(), activeTemplateKeys = emptySet(), activeTexts = emptySet(), hudNumber = null)
        val (triggers, screens, counters) = buildMixedScenario()

        val baseDetector = CountingImageDetector { currentFrame }
        val baseProcessor = ScenarioProcessor(
            processingTag = "base",
            bitmapSupplier = { _, _, _ -> dummyBitmap },
            androidExecutor = mockk(relaxed = true),
            imageDetector = baseDetector,
            scalingManager = scalingManager,
            randomize = false,
            screenEvents = screens,
            triggerEvents = triggers,
            counters = counters,
            onStopRequested = {},
            onScreenshotRateLimitExceeded = {},
            progressListener = null,
            enableReactiveScheduler = false,
        ).also {
            it.experimentalCompiledDataflowEnabled = false
        }

        val unifiedDetector = CountingImageDetector { currentFrame }
        val unifiedProcessor = ScenarioProcessor(
            processingTag = "unified",
            bitmapSupplier = { _, _, _ -> dummyBitmap },
            androidExecutor = mockk(relaxed = true),
            imageDetector = unifiedDetector,
            scalingManager = scalingManager,
            randomize = false,
            screenEvents = screens,
            triggerEvents = triggers,
            counters = counters,
            onStopRequested = {},
            onScreenshotRateLimitExceeded = {},
            progressListener = null,
            enableReactiveScheduler = true,
        ).also {
            it.experimentalCompiledDataflowEnabled = true
        }

        baseProcessor.onScenarioStart(context)
        unifiedProcessor.onScenarioStart(context)

        val frames = 40
        val baseCounterTrace = mutableListOf<Double>()
        val unifiedCounterTrace = mutableListOf<Double>()

        val baseStartNs = System.nanoTime()
        for (f in 0 until frames) {
            currentFrame = if (f % 4 == 0) {
                FrameState(activeColors = setOf(0xFF112233.toInt()), activeTemplateKeys = emptySet(), activeTexts = setOf("START"), hudNumber = 75.0)
            } else {
                FrameState(activeColors = setOf(0xFF112233.toInt()), activeTemplateKeys = emptySet(), activeTexts = emptySet(), hudNumber = 20.0)
            }
            baseProcessor.process(dummyBitmap, f.toLong())
            baseCounterTrace.add(baseProcessor.processingState.getCounterValue("hits") ?: -1.0)
        }
        val baseElapsedMs = (System.nanoTime() - baseStartNs) / 1e6

        val unifiedStartNs = System.nanoTime()
        for (f in 0 until frames) {
            currentFrame = if (f % 4 == 0) {
                FrameState(activeColors = setOf(0xFF112233.toInt()), activeTemplateKeys = emptySet(), activeTexts = setOf("START"), hudNumber = 75.0)
            } else {
                FrameState(activeColors = setOf(0xFF112233.toInt()), activeTemplateKeys = emptySet(), activeTexts = emptySet(), hudNumber = 20.0)
            }
            val borrowedGen = -(f + 1L)
            when (val eval = unifiedProcessor.evaluateBorrowedFrame(borrowedGen)) {
                is ScenarioProcessor.BorrowedFrameEvaluation.Matched ->
                    unifiedProcessor.completeBorrowedFrameMatch(eval)
                is ScenarioProcessor.BorrowedFrameEvaluation.NeedsFallback ->
                    unifiedProcessor.processWithOutcome(dummyBitmap, borrowedGen)
                is ScenarioProcessor.BorrowedFrameEvaluation.NoMatch -> Unit
            }
            unifiedCounterTrace.add(unifiedProcessor.processingState.getCounterValue("hits") ?: -1.0)
        }
        val unifiedElapsedMs = (System.nanoTime() - unifiedStartNs) / 1e6

        // Exact differential trace parity across every frame!
        assertEquals("Counter trace mismatch between baseline and unified engine", baseCounterTrace, unifiedCounterTrace)

        // Non-fallback frames use zero-copy batched JNI; only trigger-matched frames intentionally
        // fall back to the owned bitmap path so recurring triggers never starve screen events (S6).
        assertTrue(
            "Only trigger-firing frames should fall back to individual calls (got ${unifiedDetector.individualCalls})",
            unifiedDetector.individualCalls <= frames / 4,
        )
        assertTrue(
            "Unified should execute drastically fewer native evaluations (base=${baseDetector.individualCalls}, unifiedSlots=${unifiedDetector.batchSlotsEvaluated})",
            unifiedDetector.batchSlotsEvaluated < baseDetector.individualCalls / 2,
        )

        // Verify geometry change / rotation cleanly resets handles, CSE slots, and tile grid.
        val clearsBefore = unifiedDetector.clearTemplateKeysCalls + unifiedDetector.clearTextQueriesCalls + unifiedDetector.clearTileGridCalls
        unifiedProcessor.onCaptureGeometryChanged()
        val clearsAfter = unifiedDetector.clearTemplateKeysCalls + unifiedDetector.clearTextQueriesCalls + unifiedDetector.clearTileGridCalls
        assertTrue("onCaptureGeometryChanged must clear batch handles and tile grid", clearsAfter >= clearsBefore + 3)

        val slotReduction = baseDetector.individualCalls.toDouble() / max(1, unifiedDetector.batchSlotsEvaluated)
        val jniReduction = baseDetector.individualCalls.toDouble() / max(1, unifiedDetector.batchJniCalls)
        println(
            "UnifiedDifferentialBenchmark (${frames}f x 8e + trigger): " +
                "baseNativeCalls=${baseDetector.individualCalls} " +
                "unifiedBatchJni=${unifiedDetector.batchJniCalls} (${String.format("%.2f", jniReduction)}x fewer JNI) " +
                "unifiedSlots=${unifiedDetector.batchSlotsEvaluated} (${String.format("%.2f", slotReduction)}x fewer evals) " +
                "baseMs=${String.format("%.2f", baseElapsedMs)} unifiedMs=${String.format("%.2f", unifiedElapsedMs)} " +
                "traceParity=EXACT (${frames}/${frames})"
        )
    }
}
