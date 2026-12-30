package io.github.vibhor1102.macrion.core.processing.tests

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.BorrowedMatchOutcome
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class LowRamBorrowedProcessingTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val frameBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

    private fun imageCond(id: Long, eventId: Long, computeRate: Double = 0.0): ScreenCondition.Image =
        ScreenCondition.Image(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = eventId),
            name = "Img $id",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            path = "img_$id.png",
            area = Rect(0, 0, 16, 16),
            detectionType = EXACT,
            computeRate = computeRate,
        )

    private fun colorCond(id: Long, eventId: Long, computeRate: Double = 0.0): ScreenCondition.Color =
        ScreenCondition.Color(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = eventId),
            name = "Color $id",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            color = 0xFF00FF00.toInt(),
            detectionArea = Rect(0, 0, 16, 16),
            computeRate = computeRate,
        )

    private fun textCond(id: Long, eventId: Long): ScreenCondition.Text =
        ScreenCondition.Text(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = eventId),
            name = "Text $id",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            text = "Play",
            detectionArea = Rect(0, 0, 32, 16),
            alphabet = OCRAlphabet.LATIN,
        )

    private fun scalingFor(rect: Rect = Rect(0, 0, 16, 16)): ScalingManager = mockk(relaxed = true) {
        every { getScreenConditionScalingInfo(any()) } answers {
            when (val cond = firstArg<ScreenCondition>()) {
                is ScreenCondition.Image -> ScreenConditionScalingInfo.Image(
                    screenCondition = cond,
                    imageArea = rect,
                    detectionArea = rect,
                )
                is ScreenCondition.Color -> ScreenConditionScalingInfo.Color(
                    screenCondition = cond,
                    detectionArea = rect,
                )
                is ScreenCondition.Text -> ScreenConditionScalingInfo.Text(
                    screenCondition = cond,
                    detectionArea = rect,
                )
                is ScreenCondition.Number -> ScreenConditionScalingInfo.Number(
                    screenCondition = cond,
                    detectionArea = rect,
                )
            }
        }
        every { scaleUpDetectionResult(any<Point>()) } answers { firstArg() }
    }

    private fun buildProcessor(
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent> = emptyList(),
        counters: List<Counter> = emptyList(),
        detector: ImageDetector,
    ): ScenarioProcessor = ScenarioProcessor(
        processingTag = "test",
        imageDetector = detector,
        scalingManager = scalingFor(),
        randomize = false,
        screenEvents = screenEvents,
        triggerEvents = triggerEvents,
        counters = counters,
        bitmapSupplier = { _, _, _ -> condBitmap },
        androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
        onStopRequested = {},
        progressListener = null,
    )

    @Test
    fun prepareBorrowedFrameCycleRunsTriggersAndFallbackSkipsDoubleFire() = runTest {
        val counter = Counter(counterName = "hits", defaultValue = 0.0, scenarioId = scenarioId)
        val triggerCond = TriggerCondition.OnCounterCountReached(
            id = Identifier(databaseId = 10L),
            eventId = Identifier(databaseId = 100L),
            name = "Always hits >= 0",
            counterName = "hits",
            comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
            counterValue = CounterOperationValue.Number(0.0),
        )
        val incAction = ChangeCounter(
            id = Identifier(databaseId = 1000L),
            eventId = Identifier(databaseId = 100L),
            name = "Inc",
            priority = 0,
            counterName = "hits",
            operation = ChangeCounter.OperationType.ADD,
            operationValue = CounterOperationValue.Number(1.0),
        )
        val triggerEvent = TriggerEvent(
            id = Identifier(databaseId = 100L),
            scenarioId = scenarioId,
            name = "Trigger",
            conditionOperator = AND,
            conditions = listOf(triggerCond),
            actions = listOf(incAction),
            enabledOnStart = true,
        )
        val screenEvent = ScreenEvent(
            id = Identifier(databaseId = 200L),
            scenarioId = scenarioId,
            name = "Screen",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(imageCond(20L, 200L)),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { supportsPreparedTemplateCache() } returns true
            every { detectPreparedImage(any(), any(), any(), any(), any()) } returns null
            every { prepareAndDetectImage(any(), any(), any(), any(), any(), any()) } returns DetectionResult()
        }
        val processor = buildProcessor(listOf(screenEvent), listOf(triggerEvent), listOf(counter), detector)

        assertTrue(processor.prepareBorrowedFrameCycle())
        assertEquals(1.0, processor.processingState.getCounterValue("hits"))

        // Cache miss triggers fallback with skipTriggers = true so trigger must NOT run twice.
        assertNull(processor.evaluateBorrowedScreenEventsSync(frameGeneration = -1L))
        processor.process(frameBitmap, frameGeneration = 1L, skipTriggers = true)
        assertEquals(1.0, processor.processingState.getCounterValue("hits"))
    }

    @Test
    fun midLoopCacheMissDoesNotCommitEarlierConditionRunIntoFallback() = runTest {
        val colorCalls = AtomicInteger(0)
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "ColorThenImage",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(
                // Low computeRate so committing during the aborted sync pass would suppress fallback re-eval.
                colorCond(id = 1L, eventId = 1L, computeRate = 1.0),
                imageCond(id = 2L, eventId = 1L),
            ),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { supportsPreparedTemplateCache() } returns true
            every { detectColor(any(), any(), any()) } answers {
                colorCalls.incrementAndGet()
                DetectionResult(isDetected = true, position = Point(0, 0), size = Point(16, 16), confidenceRate = 1.0)
            }
            every { detectPreparedImage(any(), any(), any(), any(), any()) } returns null
            every { prepareAndDetectImage(any(), any(), any(), any(), any(), any()) } returns DetectionResult()
        }
        val processor = buildProcessor(listOf(event), detector = detector)

        val syncOutcome = processor.evaluateBorrowedScreenEventsSync(frameGeneration = -1L)
        assertNull(syncOutcome)
        assertEquals(1, colorCalls.get())

        // Fallback on fresh generation MUST re-evaluate the color condition because sync aborted.
        processor.process(frameBitmap, frameGeneration = 2L, skipTriggers = true)
        assertEquals(2, colorCalls.get())
    }

    @Test
    fun keepDetectingStopsAfterFirstMatchedEventInBorrowedSyncPass() = runTest {
        val secondChecked = AtomicInteger(0)
        val event1 = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "First",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(colorCond(id = 1L, eventId = 1L)),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = true,
            cooldownMs = 0L,
        )
        val event2 = ScreenEvent(
            id = Identifier(databaseId = 2L),
            scenarioId = scenarioId,
            name = "Second",
            conditionOperator = AND,
            priority = 1,
            conditions = listOf(imageCond(id = 2L, eventId = 2L)),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { supportsPreparedTemplateCache() } returns true
            every { detectColor(any(), any(), any()) } returns
                DetectionResult(isDetected = true, position = Point(0, 0), size = Point(16, 16), confidenceRate = 1.0)
            every { detectPreparedImage(any(), any(), any(), any(), any()) } answers {
                secondChecked.incrementAndGet()
                DetectionResult()
            }
        }
        val processor = buildProcessor(listOf(event1, event2), detector = detector)

        val outcome = processor.evaluateBorrowedScreenEventsSync(frameGeneration = -1L)
        assertTrue(outcome is BorrowedMatchOutcome.Matched)
        assertEquals(event1.id, (outcome as BorrowedMatchOutcome.Matched).event.id)
        assertEquals(0, secondChecked.get())
    }

    @Test
    fun textConditionReturnsNullFromBorrowedSyncPassToAvoidStallingMutex() = runTest {
        val textCalls = AtomicInteger(0)
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "TextEvent",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(textCond(id = 1L, eventId = 1L)),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { detectText(any(), any(), any(), any()) } answers {
                textCalls.incrementAndGet()
                DetectionResult()
            }
        }
        val processor = buildProcessor(listOf(event), detector = detector)

        assertNull(processor.evaluateBorrowedScreenEventsSync(frameGeneration = -1L))
        assertEquals(0, textCalls.get())
    }
}
