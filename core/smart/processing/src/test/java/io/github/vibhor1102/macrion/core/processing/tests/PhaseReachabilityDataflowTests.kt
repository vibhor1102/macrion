package io.github.vibhor1102.macrion.core.processing.tests

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.CounterDomain
import io.github.vibhor1102.macrion.core.processing.data.processor.PhaseReachabilityCompiler
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.processor.TriBool
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class PhaseReachabilityDataflowTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val testBitmap: Bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun scalingManagerFor(): ScalingManager = mockk(relaxed = true) {
        every { getScreenConditionScalingInfo(any()) } answers {
            when (val cond = firstArg<ScreenCondition>()) {
                is ScreenCondition.Color -> ScreenConditionScalingInfo.Color(cond, cond.detectionArea)
                is ScreenCondition.Image -> ScreenConditionScalingInfo.Image(cond, cond.area, cond.area)
                is ScreenCondition.Text -> ScreenConditionScalingInfo.Text(cond, cond.detectionArea)
                is ScreenCondition.Number -> ScreenConditionScalingInfo.Number(cond, cond.detectionArea)
            }
        }
        every { scaleUpDetectionResult(any()) } answers { firstArg<Point>() }
        every { scaleUpDetectionArea(any()) } answers { firstArg<Rect>() }
    }

    private fun buildProcessor(
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent>,
        counters: List<Counter>,
        detector: ImageDetector,
        phaseReachabilityEnabled: Boolean,
        executor: AndroidActionExecutor = mockk(relaxed = true),
    ): ScenarioProcessor = ScenarioProcessor(
        processingTag = "test",
        imageDetector = detector,
        scalingManager = scalingManagerFor(),
        randomize = false,
        screenEvents = screenEvents,
        triggerEvents = triggerEvents,
        counters = counters,
        bitmapSupplier = { _, _, _ -> condBitmap },
        androidExecutor = executor,
        onStopRequested = {},
        progressListener = null,
        phaseReachabilityEnabled = phaseReachabilityEnabled,
    )

    @Test
    fun staticReachabilityPrunesDeadFsmBranchesAndPropagatesWidenedCounters() {
        val counters = listOf(
            Counter(counterName = "phase", defaultValue = 0.0, scenarioId = scenarioId),
            Counter(counterName = "loop", defaultValue = 0.0, scenarioId = scenarioId),
        )
        val deadTarget = ScreenEvent(
            id = Identifier(databaseId = 100),
            scenarioId = scenarioId,
            name = "Dead target enabled only by impossible guard",
            enabledOnStart = false,
            priority = 0,
            conditions = listOf(
                ScreenCondition.Color(
                    id = Identifier(databaseId = 1001),
                    eventId = Identifier(databaseId = 100),
                    name = "dead color",
                    threshold = 5,
                    shouldBeDetected = true,
                    priority = 0,
                    color = 0xFF0000,
                    detectionArea = Rect(0, 0, 10, 10),
                )
            ),
            actions = emptyList(),
            conditionOperator = AND,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val impossibleTrigger = TriggerEvent(
            id = Identifier(databaseId = 10),
            scenarioId = scenarioId,
            name = "Impossible phase == 99",
            enabledOnStart = true,
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 101),
                    eventId = Identifier(databaseId = 10),
                    name = "phase 99",
                    counterName = "phase",
                    comparisonOperation = ComparisonOperation.EQUALS,
                    counterValue = CounterOperationValue.Number(99.0),
                )
            ),
            actions = listOf(
                ToggleEvent(
                    id = Identifier(databaseId = 201),
                    eventId = Identifier(databaseId = 10),
                    name = "Enable dead target",
                    priority = 0,
                    toggleAll = false,
                    toggleAllType = null,
                    eventToggles = listOf(
                        EventToggle(Identifier(databaseId = 301), Identifier(databaseId = 201), deadTarget.id, ToggleEvent.ToggleType.ENABLE)
                    ),
                )
            ),
        )
        val phaseTransition = TriggerEvent(
            id = Identifier(databaseId = 11),
            scenarioId = scenarioId,
            name = "phase 0 -> 1",
            enabledOnStart = true,
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 111),
                    eventId = Identifier(databaseId = 11),
                    name = "phase 0",
                    counterName = "phase",
                    comparisonOperation = ComparisonOperation.EQUALS,
                    counterValue = CounterOperationValue.Number(0.0),
                )
            ),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 211),
                    eventId = Identifier(databaseId = 11),
                    name = "set phase 1",
                    priority = 0,
                    counterName = "phase",
                    operation = ChangeCounter.OperationType.SET,
                    operationValue = CounterOperationValue.Number(1.0),
                )
            ),
        )
        val loopCounter = TriggerEvent(
            id = Identifier(databaseId = 12),
            scenarioId = scenarioId,
            name = "loop++",
            enabledOnStart = true,
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 121),
                    eventId = Identifier(databaseId = 12),
                    name = "loop >= 0",
                    counterName = "loop",
                    comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
                    counterValue = CounterOperationValue.Number(0.0),
                )
            ),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 221),
                    eventId = Identifier(databaseId = 12),
                    name = "inc loop",
                    priority = 0,
                    counterName = "loop",
                    operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                )
            ),
        )
        val reachableTarget = ScreenEvent(
            id = Identifier(databaseId = 101),
            scenarioId = scenarioId,
            name = "Reachable target enabled by widened loop >= 50",
            enabledOnStart = false,
            priority = 1,
            conditions = deadTarget.conditions.map { it.copyCondition(eventId = Identifier(databaseId = 101)) },
            actions = emptyList(),
            conditionOperator = AND,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val widenedReachable = TriggerEvent(
            id = Identifier(databaseId = 13),
            scenarioId = scenarioId,
            name = "loop >= 50",
            enabledOnStart = true,
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 131),
                    eventId = Identifier(databaseId = 13),
                    name = "loop >= 50",
                    counterName = "loop",
                    comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
                    counterValue = CounterOperationValue.Number(50.0),
                )
            ),
            actions = listOf(
                ToggleEvent(
                    id = Identifier(databaseId = 231),
                    eventId = Identifier(databaseId = 13),
                    name = "Enable reachable target",
                    priority = 0,
                    toggleAll = false,
                    toggleAllType = null,
                    eventToggles = listOf(
                        EventToggle(Identifier(databaseId = 331), Identifier(databaseId = 231), reachableTarget.id, ToggleEvent.ToggleType.ENABLE)
                    ),
                )
            ),
        )
        val negativeLoopUnreachable = TriggerEvent(
            id = Identifier(databaseId = 14),
            scenarioId = scenarioId,
            name = "loop < 0",
            enabledOnStart = true,
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 141),
                    eventId = Identifier(databaseId = 14),
                    name = "loop < 0",
                    counterName = "loop",
                    comparisonOperation = ComparisonOperation.LOWER,
                    counterValue = CounterOperationValue.Number(0.0),
                )
            ),
            actions = listOf(
                ToggleEvent(
                    id = Identifier(databaseId = 241),
                    eventId = Identifier(databaseId = 14),
                    name = "Should not fire",
                    priority = 0,
                    toggleAll = false,
                    toggleAllType = null,
                    eventToggles = listOf(
                        EventToggle(Identifier(databaseId = 341), Identifier(databaseId = 241), deadTarget.id, ToggleEvent.ToggleType.ENABLE)
                    ),
                )
            ),
        )

        val plan = PhaseReachabilityCompiler.compile(
            screenEvents = listOf(deadTarget, reachableTarget),
            triggerEvents = listOf(impossibleTrigger, phaseTransition, loopCounter, widenedReachable, negativeLoopUnreachable),
            counters = counters,
        )

        assertTrue(deadTarget.id in plan.unreachableEventIds)
        assertFalse(reachableTarget.id in plan.unreachableEventIds)
        assertFalse(phaseTransition.id in plan.unreachableEventIds)
        assertTrue(deadTarget.id !in plan.pureCounterTriggerEventIds)
        assertTrue(widenedReachable.id in plan.pureCounterTriggerEventIds)

        // Large-double interval equality (20_000_000.0 + 1e-9 == 20_000_000.0 in IEEE 754) must stay UNKNOWN.
        assertEquals(
            TriBool.UNKNOWN,
            CounterDomain.Interval(20_000_000.0, Double.POSITIVE_INFINITY)
                .evalComparison(ComparisonOperation.EQUALS, CounterDomain.ConstSet(setOf(20_000_000.0))),
        )
    }

    @Test
    fun visualObservationLatticeSharesColorDiffImageMonotonicityTextPolarityAndNumberOcr() = runTest {
        val colorCalls = AtomicInteger()
        val imageCalls = AtomicInteger()
        val textCalls = AtomicInteger()
        val numberCalls = AtomicInteger()

        val colorDiffPercent = 8.0
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { supportsPreparedTemplateCache() } returns false
            every { detectColor(any(), any(), any()) } answers {
                colorCalls.incrementAndGet()
                val threshold = thirdArg<Int>()
                DetectionResult(
                    isDetected = colorDiffPercent <= threshold,
                    confidenceRate = 1.0 - (colorDiffPercent / 100.0),
                    position = Point(5, 5),
                    size = Point(10, 10),
                )
            }
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                imageCalls.incrementAndGet()
                val threshold = arg<Int>(4)
                DetectionResult(
                    isDetected = threshold >= 10,
                    confidenceRate = 0.9,
                    position = Point(12, 12),
                    size = Point(16, 16),
                )
            }
            every { detectText(any(), any(), any(), any()) } answers {
                textCalls.incrementAndGet()
                DetectionResult(isDetected = true, confidenceRate = 0.95, position = Point(20, 20), size = Point(40, 10))
            }
            every { detectNumber(any(), any(), any()) } answers {
                numberCalls.incrementAndGet()
                DetectionResult(isDetected = true, confidenceRate = 0.95, position = Point(30, 30), size = Point(20, 10), numberDetected = 42.0)
            }
        }

        val counters = listOf(
            Counter(counterName = "c1", defaultValue = 0.0, scenarioId = scenarioId),
            Counter(counterName = "c2", defaultValue = 0.0, scenarioId = scenarioId),
            Counter(counterName = "c3", defaultValue = 0.0, scenarioId = scenarioId),
            Counter(counterName = "c4", defaultValue = 0.0, scenarioId = scenarioId),
        )
        val events = listOf(
            ScreenEvent(
                id = Identifier(databaseId = 1), scenarioId = scenarioId, name = "color5", enabledOnStart = true, priority = 0,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Color(Identifier(databaseId = 11), Identifier(databaseId = 1), "c5", 5, true, 0, 0xFF0000, Rect(0, 0, 10, 10))),
                actions = listOf(ChangeCounter(Identifier(databaseId = 111), Identifier(databaseId = 1), "c1", 0, "c1", ChangeCounter.OperationType.SET, CounterOperationValue.Number(1.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 2), scenarioId = scenarioId, name = "color10", enabledOnStart = true, priority = 1,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Color(Identifier(databaseId = 12), Identifier(databaseId = 2), "c10", 10, true, 0, 0xFF0000, Rect(0, 0, 10, 10))),
                actions = listOf(ChangeCounter(Identifier(databaseId = 112), Identifier(databaseId = 2), "c2", 0, "c2", ChangeCounter.OperationType.SET, CounterOperationValue.Number(1.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 3), scenarioId = scenarioId, name = "color10_neg", enabledOnStart = true, priority = 2,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Color(Identifier(databaseId = 13), Identifier(databaseId = 3), "c10n", 10, false, 0, 0xFF0000, Rect(0, 0, 10, 10))),
                actions = listOf(ChangeCounter(Identifier(databaseId = 113), Identifier(databaseId = 3), "c1", 0, "c1", ChangeCounter.OperationType.SET, CounterOperationValue.Number(9.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 4), scenarioId = scenarioId, name = "img8", enabledOnStart = true, priority = 3,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Image(Identifier(databaseId = 14), Identifier(databaseId = 4), "i8", 8, true, 0, "shared.png", Rect(0, 0, 16, 16), EXACT)),
                actions = listOf(ChangeCounter(Identifier(databaseId = 114), Identifier(databaseId = 4), "c3", 0, "c3", ChangeCounter.OperationType.SET, CounterOperationValue.Number(9.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 5), scenarioId = scenarioId, name = "img4", enabledOnStart = true, priority = 4,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Image(Identifier(databaseId = 15), Identifier(databaseId = 5), "i4", 4, true, 0, "shared.png", Rect(0, 0, 16, 16), EXACT)),
                actions = listOf(ChangeCounter(Identifier(databaseId = 115), Identifier(databaseId = 5), "c3", 0, "c3", ChangeCounter.OperationType.SET, CounterOperationValue.Number(8.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 6), scenarioId = scenarioId, name = "txt_neg", enabledOnStart = true, priority = 5,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Text(Identifier(databaseId = 16), Identifier(databaseId = 6), "t", 10, false, 0, "PLAY", Rect(0, 0, 50, 20), OCRAlphabet.LATIN)),
                actions = listOf(ChangeCounter(Identifier(databaseId = 116), Identifier(databaseId = 6), "c4", 0, "c4", ChangeCounter.OperationType.SET, CounterOperationValue.Number(9.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 7), scenarioId = scenarioId, name = "txt_pos", enabledOnStart = true, priority = 6,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Text(Identifier(databaseId = 17), Identifier(databaseId = 7), "t", 10, true, 0, "PLAY", Rect(0, 0, 50, 20), OCRAlphabet.LATIN)),
                actions = listOf(ChangeCounter(Identifier(databaseId = 117), Identifier(databaseId = 7), "c3", 0, "c3", ChangeCounter.OperationType.SET, CounterOperationValue.Number(1.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 8), scenarioId = scenarioId, name = "num_gt", enabledOnStart = true, priority = 7,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Number(Identifier(databaseId = 18), Identifier(databaseId = 8), "n1", 10, true, 0, Rect(0, 0, 40, 20), ComparisonOperation.GREATER, CounterOperationValue.Number(100.0), NumberFormatType.AUTO)),
                actions = listOf(ChangeCounter(Identifier(databaseId = 118), Identifier(databaseId = 8), "c4", 0, "c4", ChangeCounter.OperationType.SET, CounterOperationValue.Number(9.0))),
            ),
            ScreenEvent(
                id = Identifier(databaseId = 9), scenarioId = scenarioId, name = "num_eq", enabledOnStart = true, priority = 8,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Number(Identifier(databaseId = 19), Identifier(databaseId = 9), "n2", 10, true, 0, Rect(0, 0, 40, 20), ComparisonOperation.EQUALS, CounterOperationValue.Number(42.0), NumberFormatType.AUTO)),
                actions = listOf(ChangeCounter(Identifier(databaseId = 119), Identifier(databaseId = 9), "c4", 0, "c4", ChangeCounter.OperationType.SET, CounterOperationValue.Number(42.0))),
            ),
        )

        val opt = buildProcessor(events, emptyList(), counters, detector, phaseReachabilityEnabled = true)
        opt.onScenarioStart(context)
        opt.process(testBitmap, frameGeneration = 1L)

        assertEquals("Color should be called once across all thresholds/polarities", 1, colorCalls.get())
        assertEquals("Image stricter miss should be deduced without a second call", 1, imageCalls.get())
        assertEquals("Text should be called once across both polarities", 1, textCalls.get())
        assertEquals("Number OCR should be called once across comparisons", 1, numberCalls.get())
        assertEquals(0.0, opt.processingState.getCounterValue("c1"))
        assertEquals(1.0, opt.processingState.getCounterValue("c2"))
        assertEquals(1.0, opt.processingState.getCounterValue("c3"))
        assertEquals(42.0, opt.processingState.getCounterValue("c4"))

        // Repeat the same frameGeneration: matched conditions were invalidated from cachedScreenResults
        // and re-share observations within the second pass (1 call per modality, not stale bypass).
        opt.process(testBitmap, frameGeneration = 1L)
        assertEquals("Second pass re-evaluates invalidated color once", 2, colorCalls.get())
        assertEquals("Second pass reuses un-invalidated image miss", 1, imageCalls.get())
        assertEquals("Second pass re-evaluates invalidated text once", 2, textCalls.get())
        assertEquals("Second pass re-evaluates invalidated number once", 2, numberCalls.get())

        val baseDetector = mockk<ImageDetector>(relaxed = true) {
            every { supportsPreparedTemplateCache() } returns false
            every { detectColor(any(), any(), any()) } answers {
                val threshold = thirdArg<Int>()
                DetectionResult(colorDiffPercent <= threshold, 1.0 - (colorDiffPercent / 100.0), Point(5, 5), Point(10, 10))
            }
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                DetectionResult(arg<Int>(4) >= 10, 0.9, Point(12, 12), Point(16, 16))
            }
            every { detectText(any(), any(), any(), any()) } returns DetectionResult(true, 0.95, Point(20, 20), Point(40, 10))
            every { detectNumber(any(), any(), any()) } returns DetectionResult(true, 0.95, Point(30, 30), Point(20, 10), numberDetected = 42.0)
        }
        val base = buildProcessor(events, emptyList(), counters, baseDetector, phaseReachabilityEnabled = false)
        base.onScenarioStart(context)
        base.process(testBitmap, frameGeneration = null)
        for (name in listOf("c1", "c2", "c3", "c4")) {
            assertEquals("Counter $name mismatch", base.processingState.getCounterValue(name), opt.processingState.getCounterValue(name))
        }
    }

    @Test
    fun deterministicCallReductionAndParityCheck() = runTest {
        val frames = 10
        val counters = (0 until 12).map { i ->
            Counter(counterName = "c$i", defaultValue = 0.0, scenarioId = scenarioId)
        }

        val activeScreenEvents = (0 until 16).map { i ->
            val eventId = Identifier(databaseId = 100L + i)
            val cond: ScreenCondition = when (i % 4) {
                0 -> ScreenCondition.Color(Identifier(databaseId = 1000L + i), eventId, "col", 5 + (i / 4) * 2, false, 0, 0x00FF00, Rect(0, 0, 12, 12))
                1 -> ScreenCondition.Image(Identifier(databaseId = 1000L + i), eventId, "img", 10 - (i / 4), true, 0, "btn_${i % 2}.png", Rect(0, 0, 16, 16), EXACT)
                2 -> ScreenCondition.Text(Identifier(databaseId = 1000L + i), eventId, "txt", 10, i % 8 == 2, 0, "CONFIRM", Rect(0, 0, 48, 20), OCRAlphabet.LATIN)
                else -> ScreenCondition.Number(Identifier(databaseId = 1000L + i), eventId, "num", 10, true, 0, Rect(0, 0, 40, 20), ComparisonOperation.GREATER, CounterOperationValue.Number(1000.0 + i), NumberFormatType.AUTO)
            }
            ScreenEvent(
                id = eventId, scenarioId = scenarioId, name = "Screen $i", enabledOnStart = true, priority = i,
                conditionOperator = AND, keepDetecting = true, cooldownMs = 0L,
                conditions = listOf(cond),
                actions = listOf(ChangeCounter(Identifier(databaseId = 2000L + i), eventId, "inc", 0, "c${i % 4}", ChangeCounter.OperationType.ADD, CounterOperationValue.Number(1.0))),
            )
        }

        val deadScreenEvents = (0 until 12).map { i ->
            val eventId = Identifier(databaseId = 300L + i)
            ScreenEvent(
                id = eventId, scenarioId = scenarioId, name = "Dead $i", enabledOnStart = false, priority = 100 + i,
                conditionOperator = AND, keepDetecting = false, cooldownMs = 0L,
                conditions = listOf(ScreenCondition.Text(Identifier(databaseId = 3000L + i), eventId, "dead", 10, true, 0, "NEVER", Rect(0, 0, 48, 20), OCRAlphabet.LATIN)),
                actions = emptyList(),
            )
        }

        val triggerEvents = (0 until 32).map { i ->
            val eventId = Identifier(databaseId = 500L + i)
            TriggerEvent(
                id = eventId, scenarioId = scenarioId, name = "Trigger $i", enabledOnStart = true, conditionOperator = AND,
                conditions = listOf(
                    TriggerCondition.OnCounterCountReached(
                        Identifier(databaseId = 5000L + i), eventId, "guard",
                        "c${4 + (i % 8)}", ComparisonOperation.EQUALS, CounterOperationValue.Number(99.0 + i),
                    )
                ),
                actions = emptyList(),
            )
        }

        fun makeDetector(nativeCalls: AtomicInteger, ocrCalls: AtomicInteger, imgCalls: AtomicInteger, colorCalls: AtomicInteger): ImageDetector =
            mockk(relaxed = true) {
                every { supportsPreparedTemplateCache() } returns false
                every { detectColor(any(), any(), any()) } answers {
                    nativeCalls.incrementAndGet(); colorCalls.incrementAndGet()
                    DetectionResult(2.0 <= thirdArg<Int>(), 0.98, Point(6, 6), Point(12, 12))
                }
                every { detectImage(any(), any(), any(), any(), any()) } answers {
                    nativeCalls.incrementAndGet(); imgCalls.incrementAndGet()
                    DetectionResult(false, 0.4)
                }
                every { detectText(any(), any(), any(), any()) } answers {
                    nativeCalls.incrementAndGet(); ocrCalls.incrementAndGet()
                    DetectionResult(true, 0.92, Point(20, 20), Point(40, 12))
                }
                every { detectNumber(any(), any(), any()) } answers {
                    nativeCalls.incrementAndGet(); ocrCalls.incrementAndGet()
                    DetectionResult(true, 0.95, Point(20, 20), Point(40, 12), numberDetected = 123.0)
                }
            }

        val allScreen = activeScreenEvents + deadScreenEvents
        val baseNative = AtomicInteger(); val baseOcr = AtomicInteger(); val baseImg = AtomicInteger(); val baseColor = AtomicInteger()
        val optNative = AtomicInteger(); val optOcr = AtomicInteger(); val optImg = AtomicInteger(); val optColor = AtomicInteger()

        val base = buildProcessor(allScreen, triggerEvents, counters, makeDetector(baseNative, baseOcr, baseImg, baseColor), phaseReachabilityEnabled = false)
        val opt = buildProcessor(allScreen, triggerEvents, counters, makeDetector(optNative, optOcr, optImg, optColor), phaseReachabilityEnabled = true)

        base.onScenarioStart(context)
        opt.onScenarioStart(context)

        val baseNs = measureNanoTime {
            repeat(frames) { base.process(testBitmap, frameGeneration = null) }
        }
        val optNs = measureNanoTime {
            repeat(frames) { opt.process(testBitmap, frameGeneration = null) }
        }

        for (c in counters) {
            assertEquals(base.processingState.getCounterValue(c.counterName), opt.processingState.getCounterValue(c.counterName))
        }

        println(
            "PHASE_BENCH frames=$frames " +
                "baseNative=${baseNative.get()} optNative=${optNative.get()} " +
                "baseOcr=${baseOcr.get()} optOcr=${optOcr.get()} " +
                "baseImg=${baseImg.get()} optImg=${optImg.get()} " +
                "baseColor=${baseColor.get()} optColor=${optColor.get()} " +
                "baseMs=${baseNs / 1_000_000.0} optMs=${optNs / 1_000_000.0}"
        )

        assertEquals(160, baseNative.get())
        assertEquals(40, optNative.get())
        assertEquals(20, optOcr.get())
        assertEquals(10, optImg.get())
        assertEquals(10, optColor.get())
    }

    @Test
    fun pureCounterTriggerMemoizationWakesOnCounterChange() = runTest {
        val counters = listOf(Counter(counterName = "state", defaultValue = 0.0, scenarioId = scenarioId))
        val target = ScreenEvent(
            id = Identifier(databaseId = 1), scenarioId = scenarioId, name = "mutator", enabledOnStart = true, priority = 0,
            conditionOperator = AND, keepDetecting = false, cooldownMs = 0L,
            conditions = listOf(ScreenCondition.Color(Identifier(databaseId = 10), Identifier(databaseId = 1), "c", 10, true, 0, 0xFF0000, Rect(0, 0, 10, 10))),
            actions = listOf(ChangeCounter(Identifier(databaseId = 100), Identifier(databaseId = 1), "inc", 0, "state", ChangeCounter.OperationType.SET, CounterOperationValue.Number(1.0))),
        )
        val trigger = TriggerEvent(
            id = Identifier(databaseId = 2), scenarioId = scenarioId, name = "on state == 1", enabledOnStart = true, conditionOperator = AND,
            conditions = listOf(TriggerCondition.OnCounterCountReached(Identifier(databaseId = 20), Identifier(databaseId = 2), "eq1", "state", ComparisonOperation.EQUALS, CounterOperationValue.Number(1.0))),
            actions = listOf(ChangeCounter(Identifier(databaseId = 200), Identifier(databaseId = 2), "set2", 0, "state", ChangeCounter.OperationType.SET, CounterOperationValue.Number(2.0))),
        )
        var shouldDetect = false
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { supportsPreparedTemplateCache() } returns false
            every { detectColor(any(), any(), any()) } answers { DetectionResult(shouldDetect, 1.0, Point(5, 5), Point(10, 10)) }
        }

        val opt = buildProcessor(listOf(target), listOf(trigger), counters, detector, phaseReachabilityEnabled = true)
        opt.onScenarioStart(context)

        // Frame 1 & 2: trigger evaluates false and is memoized.
        opt.process(testBitmap, frameGeneration = null)
        opt.process(testBitmap, frameGeneration = null)
        assertEquals(0.0, opt.processingState.getCounterValue("state"))

        // Frame 3: screen mutates state -> 1.
        shouldDetect = true
        opt.process(testBitmap, frameGeneration = null)
        assertEquals(1.0, opt.processingState.getCounterValue("state"))

        // Frame 4: trigger wakes up immediately because counter version changed, sets state -> 2.
        shouldDetect = false
        opt.process(testBitmap, frameGeneration = null)
        assertEquals(2.0, opt.processingState.getCounterValue("state"))
    }
}
