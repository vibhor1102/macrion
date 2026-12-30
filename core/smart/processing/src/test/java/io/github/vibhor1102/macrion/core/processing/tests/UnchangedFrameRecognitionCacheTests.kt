package io.github.vibhor1102.macrion.core.processing.tests

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.OR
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
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class UnchangedFrameRecognitionCacheTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val testBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

    private fun imageCondition(id: Long, eventId: Long): ScreenCondition.Image = ScreenCondition.Image(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "Cond $id",
        threshold = 10,
        shouldBeDetected = true,
        priority = 0,
        path = "cond_$id.png",
        area = Rect(0, 0, 16, 16),
        detectionType = EXACT,
    )

    private fun buildProcessor(
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent> = emptyList(),
        counters: List<Counter> = emptyList(),
        detector: ImageDetector,
        scalingManager: ScalingManager,
        bitmapSupplier: suspend (String, Int, Int) -> Bitmap? = { _, _, _ -> condBitmap },
        executor: AndroidActionExecutor = mockk(relaxed = true),
    ): ScenarioProcessor = ScenarioProcessor(
        processingTag = "test",
        imageDetector = detector,
        scalingManager = scalingManager,
        randomize = false,
        screenEvents = screenEvents,
        triggerEvents = triggerEvents,
        counters = counters,
        bitmapSupplier = bitmapSupplier,
        androidExecutor = executor,
        onStopRequested = {},
        progressListener = null,
    )

    @Test
    fun unchangedFramesReuseScreenRecognitionAndNewFrameOrGeometryChangeRecomputes() = runTest {
        val setCalls = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)
        val detectCalls = AtomicInteger(0)
        val bitmapCalls = AtomicInteger(0)

        val cond1 = imageCondition(1L, 1L)
        val cond2 = imageCondition(2L, 1L)
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "Unmatched Event",
            conditionOperator = OR,
            priority = 0,
            conditions = listOf(cond1, cond2),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )

        val scalingManager = mockk<ScalingManager>(relaxed = true)
        listOf(cond1, cond2).forEach { c ->
            every { scalingManager.getScreenConditionScalingInfo(c) } returns ScreenConditionScalingInfo.Image(
                screenCondition = c,
                imageArea = Rect(0, 0, 16, 16),
                detectionArea = Rect(0, 0, 64, 64),
            )
        }
        every { scalingManager.scaleUpDetectionResult(any()) } answers { firstArg() }

        val detector = mockk<ImageDetector>(relaxed = true)
        every { detector.setScreenBitmap(any(), any()) } answers { setCalls.incrementAndGet() }
        every { detector.releaseScreenBitmap(any()) } answers { releaseCalls.incrementAndGet() }
        every { detector.detectImage(any(), any(), any(), any(), any()) } answers {
            detectCalls.incrementAndGet()
            DetectionResult(isDetected = false)
        }

        val processor = buildProcessor(
            screenEvents = listOf(event),
            detector = detector,
            scalingManager = scalingManager,
            bitmapSupplier = { _, _, _ ->
                bitmapCalls.incrementAndGet()
                condBitmap
            },
        )

        // Frame gen 1 (first evaluation).
        processor.process(testBitmap, frameGeneration = 1L)
        assertEquals(1, setCalls.get())
        assertEquals(1, releaseCalls.get())
        assertEquals(2, detectCalls.get())
        assertEquals(2, bitmapCalls.get())

        // Repeat 9 times on the exact same unchanged frame generation.
        repeat(9) { processor.process(testBitmap, frameGeneration = 1L) }
        assertEquals(1, setCalls.get())
        assertEquals(1, releaseCalls.get())
        assertEquals(2, detectCalls.get())
        assertEquals(2, bitmapCalls.get())

        // New frame generation 2 forces fresh detection.
        processor.process(testBitmap, frameGeneration = 2L)
        assertEquals(2, setCalls.get())
        assertEquals(2, releaseCalls.get())
        assertEquals(4, detectCalls.get())
        assertEquals(4, bitmapCalls.get())

        // Geometry change clears cache even if generation id were reused.
        processor.onCaptureGeometryChanged()
        processor.process(testBitmap, frameGeneration = 2L)
        assertEquals(3, setCalls.get())
        assertEquals(3, releaseCalls.get())
        assertEquals(6, detectCalls.get())
        assertEquals(6, bitmapCalls.get())

        // Unknown generation (legacy overload) never stale-caches.
        processor.process(testBitmap)
        processor.process(testBitmap)
        assertEquals(5, setCalls.get())
        assertEquals(5, releaseCalls.get())
        assertEquals(10, detectCalls.get())
        assertEquals(10, bitmapCalls.get())
    }

    @Test
    fun nonVisualTriggerStillFiresAndUpdatesNumberConditionCounterCheckOnUnchangedFrame() = runTest {
        val numberDetectCalls = AtomicInteger(0)
        val counter = Counter(counterName = "hits", defaultValue = 0.0, scenarioId = scenarioId)

        val numberCond = ScreenCondition.Number(
            id = Identifier(databaseId = 10L),
            eventId = Identifier(databaseId = 2L),
            name = "Number == hits",
            detectionArea = Rect(0, 0, 64, 64),
            threshold = 80,
            shouldBeDetected = true,
            priority = 0,
            numberFormatType = NumberFormatType.AUTO,
            comparisonOperation = ComparisonOperation.EQUALS,
            counterValue = CounterOperationValue.Counter("hits"),
        )
        val screenEvent = ScreenEvent(
            id = Identifier(databaseId = 2L),
            scenarioId = scenarioId,
            name = "Screen Number Event",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(numberCond),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 20L),
                    eventId = Identifier(databaseId = 2L),
                    name = "Inc",
                    priority = 0,
                    counterName = "hits",
                    operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(10.0),
                ),
            ),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val triggerCond = TriggerCondition.OnCounterCountReached(
            id = Identifier(databaseId = 30L),
            eventId = Identifier(databaseId = 3L),
            name = "hits == 0",
            counterName = "hits",
            comparisonOperation = ComparisonOperation.EQUALS,
            counterValue = CounterOperationValue.Number(0.0),
        )
        val triggerEvent = TriggerEvent(
            id = Identifier(databaseId = 3L),
            scenarioId = scenarioId,
            name = "Bump hits to 5",
            conditionOperator = AND,
            conditions = listOf(triggerCond),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 31L),
                    eventId = Identifier(databaseId = 3L),
                    name = "Set to 5",
                    priority = 0,
                    counterName = "hits",
                    operation = ChangeCounter.OperationType.SET,
                    operationValue = CounterOperationValue.Number(5.0),
                ),
            ),
            enabledOnStart = true,
        )

        val scalingManager = mockk<ScalingManager>(relaxed = true)
        every { scalingManager.getScreenConditionScalingInfo(numberCond) } returns ScreenConditionScalingInfo.Number(
            screenCondition = numberCond,
            detectionArea = Rect(0, 0, 64, 64),
        )
        every { scalingManager.scaleUpDetectionResult(any()) } answers { firstArg() }

        val detector = mockk<ImageDetector>(relaxed = true)
        every { detector.detectNumber(any(), any(), any()) } answers {
            numberDetectCalls.incrementAndGet()
            DetectionResult(isDetected = true, numberDetected = 5.0)
        }

        val processor = buildProcessor(
            screenEvents = listOf(screenEvent),
            triggerEvents = listOf(triggerEvent),
            counters = listOf(counter),
            detector = detector,
            scalingManager = scalingManager,
        )

        // Frame 1: trigger fires first (hits 0 -> 5), then number condition OCR runs once and matches 5 == 5 -> hits 15.
        processor.process(testBitmap, frameGeneration = 1L)
        assertEquals(1, numberDetectCalls.get())
        assertEquals(15.0, processor.processingState.getCounterValue("hits"))

        // Second loop on unchanged frame 1: screenEvent's own conditions were invalidated on match, so OCR runs once more
        // and now 5 != 15 (unfulfilled).
        processor.process(testBitmap, frameGeneration = 1L)
        assertEquals(2, numberDetectCalls.get())

        // Third loop on unchanged frame 1: now cached as unmatched -> ZERO extra OCR calls.
        processor.process(testBitmap, frameGeneration = 1L)
        assertEquals(2, numberDetectCalls.get())
    }

    @Test
    fun benchmarkStaticFrameWorkloadWithSimulatedDetectionCost() = runTest {
        org.junit.Assume.assumeTrue(
            "Opt-in benchmark (set MACRION_RUN_BENCHMARKS=true)",
            System.getenv("MACRION_RUN_BENCHMARKS") == "true",
        )
        val conditionCount = 20
        val loopCount = 20
        val conditions = (1..conditionCount).map { imageCondition(it.toLong(), 1L) }
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "20-Condition Static Watch",
            conditionOperator = OR,
            priority = 0,
            conditions = conditions,
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val scalingManager = mockk<ScalingManager>(relaxed = true)
        conditions.forEach { c ->
            every { scalingManager.getScreenConditionScalingInfo(c) } returns ScreenConditionScalingInfo.Image(
                screenCondition = c,
                imageArea = Rect(0, 0, 16, 16),
                detectionArea = Rect(0, 0, 64, 64),
            )
        }
        every { scalingManager.scaleUpDetectionResult(any()) } answers { firstArg() }

        val detector = mockk<ImageDetector>(relaxed = true)
        val detectCalls = AtomicInteger(0)
        every { detector.detectImage(any(), any(), any(), any(), any()) } answers {
            detectCalls.incrementAndGet()
            // Simulate deterministic 0.5ms per condition native match.
            val until = System.nanoTime() + 500_000L
            while (System.nanoTime() < until) { /* busy spin */ }
            DetectionResult(isDetected = false)
        }

        // Baseline: unknown generation (simulates old always-recompute path).
        val uncachedProcessor = buildProcessor(listOf(event), detector = detector, scalingManager = scalingManager)
        val beforeNs = measureNanoTime {
            repeat(loopCount) { uncachedProcessor.process(testBitmap, frameGeneration = null) }
        }
        val beforeCalls = detectCalls.get()

        // Optimized: static unchanged frame generation = 1L across all 20 loops.
        detectCalls.set(0)
        val cachedProcessor = buildProcessor(listOf(event), detector = detector, scalingManager = scalingManager)
        val afterNs = measureNanoTime {
            repeat(loopCount) { cachedProcessor.process(testBitmap, frameGeneration = 1L) }
        }
        val afterCalls = detectCalls.get()

        println(
            "STATIC_FRAME_BENCH[20conds x 20loops, 0.5ms/cond]: " +
                "beforeMs=${"%.2f".format(beforeNs / 1_000_000.0)} beforeDetectCalls=$beforeCalls | " +
                "afterMs=${"%.2f".format(afterNs / 1_000_000.0)} afterDetectCalls=$afterCalls"
        )
        assertEquals(conditionCount * loopCount, beforeCalls)
        assertEquals(conditionCount, afterCalls)
    }

    @Test
    fun colorAndTextConditionsReuseCacheAndSkipDebugTimingOnCacheHits() = runTest {
        val colorCalls = AtomicInteger(0)
        val textCalls = AtomicInteger(0)
        val timingCalls = AtomicInteger(0)

        val colorCond = ScreenCondition.Color(
            id = Identifier(databaseId = 100L),
            eventId = Identifier(databaseId = 10L),
            name = "Color",
            detectionArea = Rect(0, 0, 16, 16),
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            color = 0xFF00FF00.toInt(),
        )
        val textCond = ScreenCondition.Text(
            id = Identifier(databaseId = 101L),
            eventId = Identifier(databaseId = 10L),
            name = "Text",
            detectionArea = Rect(0, 0, 64, 32),
            threshold = 80,
            shouldBeDetected = true,
            priority = 1,
            text = "OK",
            alphabet = OCRAlphabet.LATIN,
        )
        val event = ScreenEvent(
            id = Identifier(databaseId = 10L),
            scenarioId = scenarioId,
            name = "Color+Text",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(colorCond, textCond),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )

        val scalingManager = mockk<ScalingManager>(relaxed = true)
        every { scalingManager.getScreenConditionScalingInfo(colorCond) } returns ScreenConditionScalingInfo.Color(
            screenCondition = colorCond,
            detectionArea = Rect(0, 0, 16, 16),
        )
        every { scalingManager.getScreenConditionScalingInfo(textCond) } returns ScreenConditionScalingInfo.Text(
            screenCondition = textCond,
            detectionArea = Rect(0, 0, 64, 32),
        )
        every { scalingManager.scaleUpDetectionResult(any()) } answers { firstArg() }

        val detector = mockk<ImageDetector>(relaxed = true)
        every { detector.detectColor(any(), any(), any()) } answers {
            colorCalls.incrementAndGet()
            DetectionResult(isDetected = true)
        }
        every { detector.detectText(any(), any(), any(), any()) } answers {
            textCalls.incrementAndGet()
            DetectionResult(isDetected = false)
        }

        val timingListener = mockk<DebugReportTimingListener>(relaxed = true)
        every { timingListener.onConditionChecked(any(), any(), any()) } answers {
            timingCalls.incrementAndGet()
        }

        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = scalingManager,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            debugReportTimingListener = timingListener,
        )

        processor.process(testBitmap, frameGeneration = 1L)
        assertEquals(1, colorCalls.get())
        assertEquals(1, textCalls.get())
        assertEquals(2, timingCalls.get())

        // Repeated loops on same frame reuse results and do NOT pollute recognition timing stats.
        repeat(4) { processor.process(testBitmap, frameGeneration = 1L) }
        assertEquals(1, colorCalls.get())
        assertEquals(1, textCalls.get())
        assertEquals(2, timingCalls.get())

        // New frame runs both checks and records both timings again.
        processor.process(testBitmap, frameGeneration = 2L)
        assertEquals(2, colorCalls.get())
        assertEquals(2, textCalls.get())
        assertEquals(4, timingCalls.get())
    }

    @Test
    fun setScreenBitmapFailureNeverCallsReleaseAndCleansUpOnBothLegacyAndTrackedPaths() = runTest {
        val releaseCalls = AtomicInteger(0)
        val cond = imageCondition(1L, 1L)
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "Throw Event",
            conditionOperator = OR,
            priority = 0,
            conditions = listOf(cond),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val scalingManager = mockk<ScalingManager>(relaxed = true)
        every { scalingManager.getScreenConditionScalingInfo(cond) } returns ScreenConditionScalingInfo.Image(
            screenCondition = cond,
            imageArea = Rect(0, 0, 16, 16),
            detectionArea = Rect(0, 0, 64, 64),
        )
        val detector = mockk<ImageDetector>(relaxed = true)
        every { detector.setScreenBitmap(any(), any()) } throws IllegalStateException("bind failed")
        every { detector.releaseScreenBitmap(any()) } answers { releaseCalls.incrementAndGet() }

        val processor = buildProcessor(listOf(event), detector = detector, scalingManager = scalingManager)
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { processor.process(testBitmap, frameGeneration = null) }
        }
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { processor.process(testBitmap, frameGeneration = 1L) }
        }
        assertEquals(0, releaseCalls.get())
    }
}
