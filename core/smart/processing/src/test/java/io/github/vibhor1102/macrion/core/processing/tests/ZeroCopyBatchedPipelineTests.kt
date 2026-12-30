/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.tests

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
import io.github.vibhor1102.macrion.core.detection.NumberFormatType as DetNumFormat
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ZeroCopyBatchedPipelineTests {

    private class FakeBatchedDetector : ImageDetector {
        var batchCalls = 0
        var individualCalls = 0
        var clearTemplateKeyCalls = 0
        var clearTextQueryCalls = 0
        var colorResult = true
        var imageCached = true
        var imageResult = true
        var numberDetected = 100.0
        var numberShouldDetect = true
        var textResult = true
        private val templateKeys = mutableMapOf<String, Int>()
        private val textKeys = mutableMapOf<Pair<String, String>, Int>()

        override fun init() {}
        override fun close() {}
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}

        override fun registerTemplateKey(cacheKey: String, expectedWidth: Int, expectedHeight: Int): Int =
            templateKeys.getOrPut(cacheKey) { templateKeys.size }

        override fun clearTemplateKeys() {
            clearTemplateKeyCalls++
            templateKeys.clear()
        }

        override fun registerTextQuery(conditionText: String, recognitionModelId: String): Int =
            textKeys.getOrPut(conditionText to recognitionModelId) { textKeys.size }

        override fun clearTextQueries() {
            clearTextQueryCalls++
            textKeys.clear()
        }

        override fun evaluateConditionsBatch(op: Int, descriptors: IntArray, count: Int, outResults: DoubleArray): Int {
            batchCalls++
            for (i in 0 until count) {
                val dBase = i * 8
                val rBase = i * 8
                val type = descriptors[dBase]
                val flags = descriptors[dBase + 7]
                val shouldDetect = (flags and 1) != 0
                val stopAfter = (flags and 2) != 0

                if (type == 0 && !imageCached) {
                    outResults[rBase] = 2.0 // CACHE_MISS
                    return i + 1
                }

                val isDetected = when (type) {
                    0 -> imageResult
                    1 -> colorResult
                    2 -> numberShouldDetect
                    3 -> textResult
                    else -> return i
                }
                outResults[rBase] = 1.0 // EVALUATED
                outResults[rBase + 1] = if (isDetected) 1.0 else 0.0
                outResults[rBase + 2] = 50.0
                outResults[rBase + 3] = 50.0
                outResults[rBase + 4] = 20.0
                outResults[rBase + 5] = 20.0
                outResults[rBase + 6] = 0.95
                outResults[rBase + 7] = if (type == 2) numberDetected else -Double.MAX_VALUE

                if (stopAfter) return i + 1
                val fulfilled = isDetected == shouldDetect
                if (op == 1 && fulfilled) return i + 1
                if (op == 0 && !fulfilled) return i + 1
            }
            return count
        }

        override fun detectImage(conditionBitmap: Bitmap, conditionWidth: Int, conditionHeight: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            individualCalls++; return DetectionResult(isDetected = imageResult)
        }
        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            individualCalls++; return DetectionResult(isDetected = colorResult)
        }
        override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int): DetectionResult {
            individualCalls++; return DetectionResult(isDetected = textResult)
        }
        override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: DetNumFormat): DetectionResult {
            individualCalls++; return DetectionResult(isDetected = numberShouldDetect, numberDetected = numberDetected)
        }
    }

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
        every { scaleUpDetectionResult(any<Point>()) } answers { firstArg() }
        every { scaleUpDetectionArea(any<Rect>()) } answers { firstArg() }
    }

    private fun colorCond(id: Long, eventId: Long, shouldBeDetected: Boolean = true) = ScreenCondition.Color(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "c$id",
        priority = 0,
        detectionArea = Rect(0, 0, 100, 100),
        shouldBeDetected = shouldBeDetected,
        color = Color.RED,
        threshold = 5,
    )

    private fun imageCond(id: Long, eventId: Long) = ScreenCondition.Image(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "i$id",
        priority = 0,
        area = Rect(10, 10, 60, 60),
        detectionArea = Rect(0, 0, 200, 200),
        shouldBeDetected = true,
        path = "tpl_$id.png",
        threshold = 5,
        detectionType = EXACT,
    )

    private fun numberCond(id: Long, eventId: Long, target: Double, op: ComparisonOperation) = ScreenCondition.Number(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "n$id",
        priority = 0,
        detectionArea = Rect(0, 0, 200, 80),
        shouldBeDetected = true,
        threshold = 80,
        numberFormatType = NumberFormatType.AUTO,
        comparisonOperation = op,
        counterValue = CounterOperationValue.Number(target),
    )

    private fun screenEvent(id: Long, operator: Int, conditions: List<ScreenCondition>, actions: List<Action> = emptyList()) = ScreenEvent(
        id = Identifier(databaseId = id),
        scenarioId = Identifier(databaseId = 1L),
        name = "e$id",
        conditionOperator = operator,
        priority = 0,
        enabledOnStart = true,
        keepDetecting = false,
        cooldownMs = 0L,
        conditions = conditions,
        actions = actions,
    )

    @Test
    fun batchedMixedColorImageNumber_matchesInSingleJniAndExecutesAfterBorrow() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = FakeBatchedDetector()
        val event = screenEvent(
            id = 1L,
            operator = AND,
            conditions = listOf(
                colorCond(1L, 1L),
                imageCond(2L, 1L),
                numberCond(3L, 1L, target = 50.0, op = ComparisonOperation.GREATER),
            ),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 10L),
                    eventId = Identifier(databaseId = 1L),
                    name = "inc",
                    priority = 0,
                    counterName = "hits",
                    operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                ),
            ),
        )
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = listOf(Counter("hits", 0.0, Identifier(databaseId = 1L))),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )
        processor.onScenarioStart(context)
        assertEquals(1, detector.clearTemplateKeyCalls)
        assertEquals(1, detector.clearTextQueryCalls)

        // Frame 1: color + image + number -> 1 batched JNI call (all 3 packed; stops at NUMBER for counter compare).
        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        assertEquals(1, detector.batchCalls)
        assertEquals(0, detector.individualCalls)
        // Counter MUST NOT have changed yet during the synchronous borrowed-Image phase!
        assertEquals(0.0, processor.processingState.getCounterValue("hits")!!, 0.0)

        // Action executes strictly AFTER Image is closed.
        processor.completeBorrowedFrameMatch(eval as ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        assertEquals(1.0, processor.processingState.getCounterValue("hits")!!, 0.0)

        // Frame 2: fresh borrowed generation MUST re-evaluate (never reuse stale frame -1 result).
        detector.colorResult = false
        val eval2 = processor.evaluateBorrowedScreenEvents(frameGeneration = -2L)
        assertTrue(eval2 is ScenarioProcessor.BorrowedFrameEvaluation.NoMatch)
        assertEquals(2, detector.batchCalls)

        // Geometry change & teardown clear all batch handles.
        processor.onCaptureGeometryChanged()
        processor.onScenarioEnd()
        assertEquals(3, detector.clearTemplateKeyCalls)
        assertEquals(3, detector.clearTextQueryCalls)
    }

    @Test
    fun coldTemplateCacheMiss_returnsNeedsFallbackCleanly() {
        val detector = FakeBatchedDetector().apply { imageCached = false }
        val event = screenEvent(1L, AND, listOf(colorCond(1L, 1L), imageCond(2L, 1L)))
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.NeedsFallback)
        assertEquals(1, detector.batchCalls)
    }

    @Test
    fun orShortCircuit_preservesFirstMatchingEventOrder() {
        val detector = FakeBatchedDetector().apply { colorResult = true; imageResult = false }
        val eventA = screenEvent(1L, OR, listOf(colorCond(1L, 1L), imageCond(2L, 1L)))
        val eventB = screenEvent(2L, OR, listOf(colorCond(3L, 2L)))
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(eventA, eventB),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        assertEquals(1L, (eval as ScenarioProcessor.BorrowedFrameEvaluation.Matched).event.id.databaseId)
        assertEquals(1, detector.batchCalls)
    }

    @Test
    fun numberDynamicComparison_falseRejectsEventEvenWhenNumberDetected() {
        val detector = FakeBatchedDetector().apply {
            numberShouldDetect = true
            numberDetected = 25.0
        }
        val event = screenEvent(1L, AND, listOf(numberCond(1L, 1L, target = 50.0, op = ComparisonOperation.GREATER)))
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertFalse(eval is ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.NoMatch)
    }

    @Test
    fun coldTemplateFallback_doesNotCommitPriorConditionRateLimitedResult() = runTest {
        val detector = FakeBatchedDetector().apply {
            colorResult = true
            imageCached = false
            imageResult = false
        }
        val rateLimitedColor = colorCond(1L, 1L).copy(computeRate = 1.0)
        val coldImage = imageCond(2L, 1L)
        val event = screenEvent(1L, AND, listOf(rateLimitedColor, coldImage))
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888) },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        // Frame A: color matches, image is cold -> NeedsFallback with zero committed state.
        val evalA = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(evalA is ScenarioProcessor.BorrowedFrameEvaluation.NeedsFallback)
        assertTrue(processor.requiresSameImageFallback(evalA))

        // Frame B (<1s later): color no longer matches, image now matches -> MUST NOT fire AND event.
        detector.colorResult = false
        detector.imageCached = true
        detector.imageResult = true
        val evalB = processor.evaluateBorrowedScreenEvents(frameGeneration = -2L)
        assertTrue(evalB is ScenarioProcessor.BorrowedFrameEvaluation.NoMatch)
    }

    @Test
    fun keepDetectingMatch_withFollowingDisabledEventWithConditions_requestsSameImageContinuation() {
        val detector = FakeBatchedDetector().apply { colorResult = true }
        val eventA = screenEvent(1L, AND, listOf(colorCond(1L, 1L))).copy(keepDetecting = true)
        val eventB = screenEvent(2L, AND, listOf(colorCond(2L, 2L))).copy(enabledOnStart = false)
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(eventA, eventB),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        assertTrue((eval as ScenarioProcessor.BorrowedFrameEvaluation.Matched).needsSameImageContinuation)
        assertTrue(processor.requiresSameImageFallback(eval))
    }

    @Test
    fun allEventsDisabled_returnsDisabledAndBlocksPreAcquisition() {
        val detector = FakeBatchedDetector()
        val disabledEvent = screenEvent(1L, AND, listOf(colorCond(1L, 1L))).copy(enabledOnStart = false)
        var stopCalled = false
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(disabledEvent),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = { stopCalled = true },
            progressListener = null,
        )

        assertFalse(processor.canAttemptBorrowedEvaluation())
        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.AllEventsDisabled)
        processor.handleAllEventsDisabled()
        assertTrue(stopCalled)
    }

    @Test
    fun noMatch_commitsStagedUpdatesForRateLimitedReuse() = runTest {
        val detector = FakeBatchedDetector().apply { colorResult = false }
        val event = screenEvent(1L, AND, listOf(colorCond(1L, 1L).copy(computeRate = 1.0)))
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.NoMatch)
        processor.completeBorrowedFrameNoMatch(eval as ScenarioProcessor.BorrowedFrameEvaluation.NoMatch)
        assertEquals(1, detector.batchCalls)

        // Second call within 1s reuses the committed rate-limited result without calling native again.
        val eval2 = processor.evaluateBorrowedScreenEvents(frameGeneration = -2L)
        assertTrue(eval2 is ScenarioProcessor.BorrowedFrameEvaluation.NoMatch)
        assertEquals(1, detector.batchCalls)
    }
}
