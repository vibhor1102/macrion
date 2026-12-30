/*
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

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.detection.NumberFormatType as DetectionNumberFormatType
import java.io.PrintWriter
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.CompiledScenarioGraph
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.WakeupSignals
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.getBit
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime

/**
 * Deterministic virtual-clock differential test suite comparing the baseline polling interpreter
 * against the experimental reactive deadline/signal scheduler and compiled trigger dependency graph.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class EventDrivenSchedulerDifferentialTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val testBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeClock(var nowMs: Long = 0L) {
        val elapsedMs: () -> Long = { nowMs }
        val elapsedNs: () -> Long = { nowMs * 1_000_000L }
    }

    private data class SimResult(
        val wakeups: Int,
        val evaluatedTriggers: Int,
        val evaluatedScreens: Int,
        val counters: Map<String, Double>,
        val gestureDispatches: Int,
    )

    private fun imageCondition(id: Long, eventId: Long, computeRate: Double = 0.0) = ScreenCondition.Image(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "Img$id",
        threshold = 10,
        shouldBeDetected = true,
        priority = 0,
        path = "img_$id.png",
        area = Rect(0, 0, 16, 16),
        detectionType = EXACT,
        computeRate = computeRate,
    )

    private fun counterAction(id: Long, eventId: Long, counter: String, op: ChangeCounter.OperationType, value: Double) =
        ChangeCounter(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = eventId),
            name = "CounterOp$id",
            priority = 0,
            counterName = counter,
            operation = op,
            operationValue = CounterOperationValue.Number(value),
        )

    private class FakeDetector(
        var imageResult: () -> DetectionResult = { DetectionResult(isDetected = false) },
        var numberResult: () -> DetectionResult = { DetectionResult(isDetected = false) },
    ) : ImageDetector {
        override fun init() = Unit
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) = Unit
        override fun detectImage(conditionBitmap: Bitmap, conditionWidth: Int, conditionHeight: Int, detectionArea: Rect, threshold: Int) = imageResult()
        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int) = DetectionResult(isDetected = false)
        override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int) = DetectionResult(isDetected = false)
        override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: DetectionNumberFormatType) = numberResult()
        override fun releaseScreenBitmap(screenBitmap: Bitmap) = Unit
        override fun close() = Unit
    }

    private class FakeExecutor(val gestures: AtomicInteger = AtomicInteger(0)) : AndroidActionExecutor {
        override fun init(service: android.accessibilityservice.AccessibilityService, onGestureFailure: (android.accessibilityservice.AccessibilityService) -> Unit) = Unit
        override fun resetState() = Unit
        override fun clear() = Unit
        override suspend fun dispatchGesture(gestureDescription: GestureDescription) { gestures.incrementAndGet() }
        override suspend fun dispatchGesture(gestureDescription: GestureDescription, canDispatch: suspend () -> Boolean): Boolean {
            gestures.incrementAndGet()
            return true
        }
        override fun performGlobalAction(globalAction: Int) = true
        override fun writeTextOnFocusedItem(text: String, validate: Boolean) = true
        override fun startActivity(intent: Intent) = Unit
        override fun sendBroadcast(intent: Intent) = Unit
        override fun postNotification(notificationRequest: ActionNotificationRequest) = Unit
        override fun fireExternalAction(externalActionName: String) = Unit
        override suspend fun playSound(soundUri: String) = Unit
        override suspend fun captureScreenshot(folderUri: String?, folderName: String?) = ScreenshotCaptureResult.SAVED
        override fun dump(writer: PrintWriter, prefix: CharSequence) = Unit
    }

    private fun buildScalingManager(screenEvents: List<ScreenEvent>): ScalingManager =
        ScalingManager().apply {
            startScaling(Point(64, 64), 10000.0, screenEvents)
        }

    private fun buildExecutor(gestureCounter: AtomicInteger = AtomicInteger(0)): AndroidActionExecutor =
        FakeExecutor(gestureCounter)

    private suspend fun simulate(
        reactive: Boolean,
        durationMs: Long,
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent>,
        counters: List<Counter>,
        detector: ImageDetector,
        unblockWorkaround: Boolean = false,
        frameGenAtMs: (Long) -> Long? = { 1L },
        onTick: (Long, ScenarioProcessor) -> Unit = { _, _ -> },
    ): SimResult {
        val clock = FakeClock(0L)
        val gestures = AtomicInteger(0)
        val signals = WakeupSignals()
        val processor = ScenarioProcessor(
            processingTag = "diff",
            imageDetector = detector,
            scalingManager = buildScalingManager(screenEvents),
            randomize = false,
            screenEvents = screenEvents,
            triggerEvents = triggerEvents,
            counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = buildExecutor(gestures),
            unblockWorkaroundEnabled = unblockWorkaround,
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = clock.elapsedMs,
            elapsedRealtimeNanos = clock.elapsedNs,
            enableReactiveScheduler = reactive,
            onReactiveSignal = signals::signal,
        )
        processor.onScenarioStart(context)
        var wakeups = 0
        var evalTriggers = 0
        var evalScreens = 0

        try {
            while (clock.nowMs <= durationMs) {
                onTick(clock.nowMs, processor)
                val outcome = processor.processWithOutcome(testBitmap, frameGenAtMs(clock.nowMs))
                wakeups++
                evalTriggers += outcome.evaluatedTriggers
                evalScreens += outcome.evaluatedScreenEvents

                if (!reactive || outcome.mustRepeatImmediately) {
                    clock.nowMs += 1L
                } else if (outcome.nextWakeupNs == Long.MAX_VALUE) {
                    break
                } else {
                    val nextMs = (outcome.nextWakeupNs + 999_999L) / 1_000_000L
                    clock.nowMs = maxOf(clock.nowMs + 1L, nextMs)
                }
            }
        } finally {
            processor.onScenarioEnd()
        }

        val finalCounters = counters.associate { it.counterName to (processor.processingState.getCounterValue(it.counterName) ?: 0.0) }
        return SimResult(
            wakeups = wakeups,
            evaluatedTriggers = evalTriggers,
            evaluatedScreens = evalScreens,
            counters = finalCounters,
            gestureDispatches = gestures.get(),
        )
    }

    @Test
    fun idle30sWithTimerProducesIdenticalFireAndMassiveWakeupReduction() = runTest {
        val counters = listOf(Counter(scenarioId = scenarioId, counterName = "fired", defaultValue = 0.0))
        val screenEvents = listOf(
            ScreenEvent(
                id = Identifier(databaseId = 10L),
                scenarioId = scenarioId,
                name = "UnmatchedScreen",
                conditionOperator = AND,
                priority = 0,
                conditions = listOf(imageCondition(100L, 10L)),
                actions = emptyList(),
                enabledOnStart = true,
                keepDetecting = false,
                cooldownMs = 0L,
            )
        )
        val triggerEvents = listOf(
            TriggerEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenarioId,
                name = "Timer30s",
                conditionOperator = AND,
                conditions = listOf(
                    TriggerCondition.OnTimerReached(
                        id = Identifier(databaseId = 101L),
                        eventId = Identifier(databaseId = 1L),
                        name = "30s",
                        durationMs = 30_000L,
                        restartWhenReached = false,
                    )
                ),
                actions = listOf(counterAction(1001L, 1L, "fired", ChangeCounter.OperationType.ADD, 1.0)),
                enabledOnStart = true,
            )
        )

        val detector = FakeDetector(imageResult = { DetectionResult(isDetected = false) })

        val baseline = simulate(false, 35_000L, screenEvents, triggerEvents, counters, detector)
        val reactive = simulate(true, 35_000L, screenEvents, triggerEvents, counters, detector)

        assertEquals(baseline.counters, reactive.counters)
        assertEquals(1.0, reactive.counters["fired"])
        assertTrue("Expected >1000x wakeup reduction: baseline=${baseline.wakeups} reactive=${reactive.wakeups}",
            baseline.wakeups / reactive.wakeups >= 1_000)
        println("IDLE_30S_BENCH: baselineWakeups=${baseline.wakeups} reactiveWakeups=${reactive.wakeups}")
    }

    @Test
    fun levelTriggeredCounterRepeatsEveryTickWithoutSuppression() = runTest {
        val counters = listOf(
            Counter(scenarioId = scenarioId, counterName = "hits", defaultValue = 5.0),
            Counter(scenarioId = scenarioId, counterName = "score", defaultValue = 0.0),
        )
        val triggerEvents = listOf(
            TriggerEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenarioId,
                name = "LevelCounter",
                conditionOperator = AND,
                conditions = listOf(
                    TriggerCondition.OnCounterCountReached(
                        id = Identifier(databaseId = 10L),
                        eventId = Identifier(databaseId = 1L),
                        name = "hits>=1",
                        counterName = "hits",
                        comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
                        counterValue = CounterOperationValue.Number(1.0),
                    )
                ),
                actions = listOf(counterAction(100L, 1L, "score", ChangeCounter.OperationType.ADD, 1.0)),
                enabledOnStart = true,
            )
        )
        val detector = FakeDetector()

        val baseline = simulate(false, 25L, emptyList(), triggerEvents, counters, detector)
        val reactive = simulate(true, 25L, emptyList(), triggerEvents, counters, detector)

        assertEquals(baseline.counters, reactive.counters)
        assertEquals(26.0, reactive.counters["score"])
    }

    @Test
    fun unchangedScreenRepeatMatchesBaselineForZeroAndPositiveCooldown() = runTest {
        for (cooldown in listOf(0L, 250L)) {
            val counters = listOf(Counter(scenarioId = scenarioId, counterName = "taps", defaultValue = 0.0))
            val screenEvents = listOf(
                ScreenEvent(
                    id = Identifier(databaseId = 1L),
                    scenarioId = scenarioId,
                    name = "RepeatScreen",
                    conditionOperator = AND,
                    priority = 0,
                    conditions = listOf(imageCondition(10L, 1L)),
                    actions = listOf(counterAction(100L, 1L, "taps", ChangeCounter.OperationType.ADD, 1.0)),
                    enabledOnStart = true,
                    keepDetecting = false,
                    cooldownMs = cooldown,
                )
            )
            val detector = FakeDetector(imageResult = { DetectionResult(isDetected = true) })

            val baseline = simulate(false, 600L, screenEvents, emptyList(), counters, detector)
            val reactive = simulate(true, 600L, screenEvents, emptyList(), counters, detector)

            assertEquals("Mismatch for cooldown=$cooldown", baseline.counters, reactive.counters)
        }
    }

    @Test
    fun shortCircuitedTimerIsNotConsumedUntilEarlierConditionBecomesTrue() = runTest {
        val counters = listOf(
            Counter(scenarioId = scenarioId, counterName = "flag", defaultValue = 0.0),
            Counter(scenarioId = scenarioId, counterName = "fired", defaultValue = 0.0),
        )
        val triggerEvents = listOf(
            TriggerEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenarioId,
                name = "GatedTimer",
                conditionOperator = AND,
                conditions = listOf(
                    TriggerCondition.OnCounterCountReached(
                        id = Identifier(databaseId = 10L),
                        eventId = Identifier(databaseId = 1L),
                        name = "flag==1",
                        counterName = "flag",
                        comparisonOperation = ComparisonOperation.EQUALS,
                        counterValue = CounterOperationValue.Number(1.0),
                    ),
                    TriggerCondition.OnTimerReached(
                        id = Identifier(databaseId = 11L),
                        eventId = Identifier(databaseId = 1L),
                        name = "1s",
                        durationMs = 1_000L,
                        restartWhenReached = true,
                    ),
                ),
                actions = listOf(counterAction(100L, 1L, "fired", ChangeCounter.OperationType.ADD, 1.0)),
                enabledOnStart = true,
            )
        )
        val detector = FakeDetector()

        val flipAt2500: (Long, ScenarioProcessor) -> Unit = { ms, p ->
            if (ms == 2_500L) p.processingState.setCounterValue("flag", 1.0)
        }
        val clock = FakeClock(0L)
        val processor = ScenarioProcessor(
            processingTag = "timer",
            imageDetector = detector,
            scalingManager = mockk(relaxed = true),
            randomize = false,
            screenEvents = emptyList(),
            triggerEvents = triggerEvents,
            counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = buildExecutor(),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = clock.elapsedMs,
            elapsedRealtimeNanos = clock.elapsedNs,
            enableReactiveScheduler = true,
        )
        processor.onScenarioStart(context)
        try {
            processor.processWithOutcome(testBitmap, 1L)
            clock.nowMs = 1_001L
            processor.processWithOutcome(testBitmap, 1L)
            // Timer was short-circuited by flag==0 so it must NOT have fired yet.
            assertEquals(0.0, processor.processingState.getCounterValue("fired"))

            // Flip flag at t=2500ms -> timer must fire immediately and restart to t=3500ms.
            clock.nowMs = 2_500L
            flipAt2500(clock.nowMs, processor)
            processor.processWithOutcome(testBitmap, 1L)
            assertEquals(1.0, processor.processingState.getCounterValue("fired"))
            assertEquals(3_500L, processor.processingState.timersState.getTimerEndMs(Identifier(databaseId = 11L)))
        } finally {
            processor.onScenarioEnd()
        }
    }

    @Test
    fun pixelUnblockWorkaroundStillTriggersEvery10sDuringIdleSuspension() = runTest {
        val screenEvents = listOf(
            ScreenEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenarioId,
                name = "StaticWatch",
                conditionOperator = AND,
                priority = 0,
                conditions = listOf(imageCondition(10L, 1L)),
                actions = emptyList(),
                enabledOnStart = true,
                keepDetecting = false,
                cooldownMs = 0L,
            )
        )
        val detector = FakeDetector(imageResult = { DetectionResult(isDetected = false) })

        val baseline = simulate(false, 31_000L, screenEvents, emptyList(), emptyList(), detector, unblockWorkaround = true)
        val reactive = simulate(true, 31_000L, screenEvents, emptyList(), emptyList(), detector, unblockWorkaround = true)

        assertEquals(3, baseline.gestureDispatches)
        assertEquals(3, reactive.gestureDispatches)
        assertTrue("Expected >1000x wakeup reduction with unblock: baseline=${baseline.wakeups} reactive=${reactive.wakeups}",
            baseline.wakeups / reactive.wakeups >= 1_000)
        println("UNBLOCK_31S_BENCH: baselineWakeups=${baseline.wakeups} reactiveWakeups=${reactive.wakeups} gestures=${reactive.gestureDispatches}")
    }

    @Test
    fun counterMutationInvalidatesDependentNumberScreenConditionOnStaticFrame() = runTest {
        val counters = listOf(
            Counter(scenarioId = scenarioId, counterName = "target", defaultValue = 1.0),
            Counter(scenarioId = scenarioId, counterName = "matched", defaultValue = 0.0),
        )
        val screenEvents = listOf(
            ScreenEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenarioId,
                name = "NumMatch",
                conditionOperator = AND,
                priority = 0,
                conditions = listOf(
                    ScreenCondition.Number(
                        id = Identifier(databaseId = 10L),
                        eventId = Identifier(databaseId = 1L),
                        name = "OCR==target",
                        detectionArea = Rect(0, 0, 64, 64),
                        threshold = 80,
                        shouldBeDetected = true,
                        priority = 0,
                        numberFormatType = NumberFormatType.AUTO,
                        comparisonOperation = ComparisonOperation.EQUALS,
                        counterValue = CounterOperationValue.Counter("target"),
                    )
                ),
                actions = listOf(counterAction(100L, 1L, "matched", ChangeCounter.OperationType.ADD, 1.0)),
                enabledOnStart = true,
                keepDetecting = false,
                cooldownMs = 10_000L,
            )
        )
        val ocrCalls = AtomicInteger(0)
        val detector = FakeDetector(
            numberResult = {
                ocrCalls.incrementAndGet()
                DetectionResult(isDetected = true, numberDetected = 5.0)
            }
        )

        val clock = FakeClock(0L)
        val processor = ScenarioProcessor(
            processingTag = "num",
            imageDetector = detector,
            scalingManager = buildScalingManager(screenEvents),
            randomize = false,
            screenEvents = screenEvents,
            triggerEvents = emptyList(),
            counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = buildExecutor(),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = clock.elapsedMs,
            elapsedRealtimeNanos = clock.elapsedNs,
            enableReactiveScheduler = true,
        )
        processor.onScenarioStart(context)
        try {
            // Tick 1: OCR returns 5.0 != target(1.0) -> cached unfulfilled.
            val out1 = processor.processWithOutcome(testBitmap, 1L)
            assertFalse(out1.mustRepeatImmediately)
            assertEquals(1, ocrCalls.get())
            assertEquals(0.0, processor.processingState.getCounterValue("matched"))

            // Mutate target -> 5.0 on same frame generation -> MUST wake and match without re-running OCR!
            processor.processingState.setCounterValue("target", 5.0)
            processor.processWithOutcome(testBitmap, 1L)
            assertEquals(1, ocrCalls.get())
            assertEquals(1.0, processor.processingState.getCounterValue("matched"))
        } finally {
            processor.onScenarioEnd()
        }
    }

    @Test
    fun compiledGraphReachabilityMarksOnlyReachableEvents() {
        val e1 = TriggerEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "Start",
            conditionOperator = AND,
            conditions = emptyList(),
            actions = listOf(
                ToggleEvent(
                    id = Identifier(databaseId = 10L),
                    eventId = Identifier(databaseId = 1L),
                    name = "Enable2",
                    priority = 0,
                    toggleAll = false,
                    toggleAllType = null,
                    eventToggles = listOf(EventToggle(Identifier(databaseId = 100L), Identifier(databaseId = 10L), Identifier(databaseId = 2L), ToggleEvent.ToggleType.ENABLE)),
                )
            ),
            enabledOnStart = true,
        )
        val e2 = TriggerEvent(
            id = Identifier(databaseId = 2L),
            scenarioId = scenarioId,
            name = "Reachable",
            conditionOperator = AND,
            conditions = emptyList(),
            actions = emptyList(),
            enabledOnStart = false,
        )
        val e3 = TriggerEvent(
            id = Identifier(databaseId = 3L),
            scenarioId = scenarioId,
            name = "Dead",
            conditionOperator = AND,
            conditions = emptyList(),
            actions = emptyList(),
            enabledOnStart = false,
        )
        val graph = CompiledScenarioGraph(listOf(e1, e2, e3), emptyList(), emptyList())
        assertTrue(getBit(graph.reachableTriggerBits, 0))
        assertTrue(getBit(graph.reachableTriggerBits, 1))
        assertFalse(getBit(graph.reachableTriggerBits, 2))
    }

    @Test
    fun largeTriggerGraphBenchmarkShowsOrdersOfMagnitudeFewerChecks() = runTest {
        val counterCount = 50
        val triggerCount = 200
        val counters = (0 until counterCount).map {
            Counter(scenarioId = scenarioId, counterName = "c$it", defaultValue = 0.0)
        }
        val triggers = (0 until triggerCount).map { idx ->
            TriggerEvent(
                id = Identifier(databaseId = (idx + 1).toLong()),
                scenarioId = scenarioId,
                name = "T$idx",
                conditionOperator = AND,
                conditions = listOf(
                    TriggerCondition.OnCounterCountReached(
                        id = Identifier(databaseId = (1000 + idx).toLong()),
                        eventId = Identifier(databaseId = (idx + 1).toLong()),
                        name = "cond$idx",
                        counterName = "c${idx % counterCount}",
                        comparisonOperation = ComparisonOperation.EQUALS,
                        counterValue = CounterOperationValue.Number(999.0),
                    )
                ),
                actions = emptyList(),
                enabledOnStart = true,
            )
        }
        val detector = FakeDetector()
        val clockBase = FakeClock(0L)
        val clockReact = FakeClock(0L)

        val baseline = ScenarioProcessor(
            processingTag = "benchBase",
            imageDetector = detector,
            scalingManager = mockk(relaxed = true),
            randomize = false,
            screenEvents = emptyList(),
            triggerEvents = triggers,
            counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = buildExecutor(),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = clockBase.elapsedMs,
            elapsedRealtimeNanos = clockBase.elapsedNs,
            enableReactiveScheduler = false,
        )
        val reactive = ScenarioProcessor(
            processingTag = "benchReact",
            imageDetector = detector,
            scalingManager = mockk(relaxed = true),
            randomize = false,
            screenEvents = emptyList(),
            triggerEvents = triggers,
            counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = buildExecutor(),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = clockReact.elapsedMs,
            elapsedRealtimeNanos = clockReact.elapsedNs,
            enableReactiveScheduler = true,
        )
        baseline.onScenarioStart(context)
        reactive.onScenarioStart(context)

        val loops = 500
        var reactiveEvalTriggers = 0
        val baseNs = measureNanoTime {
            repeat(loops) { step ->
                if (step % 50 == 0) baseline.processingState.setCounterValue("c0", step.toDouble())
                baseline.processWithOutcome(testBitmap, 1L)
            }
        }
        val reactNs = measureNanoTime {
            repeat(loops) { step ->
                if (step % 50 == 0) reactive.processingState.setCounterValue("c0", step.toDouble())
                reactiveEvalTriggers += reactive.processWithOutcome(testBitmap, 1L).evaluatedTriggers
            }
        }

        val baseEvalTriggers = loops * triggerCount
        println(
            "LARGE_TRIGGER_GRAPH_BENCH[200triggers x 500loops]: " +
                "baseMs=${"%.2f".format(baseNs / 1_000_000.0)} baseTriggerChecks=$baseEvalTriggers | " +
                "reactMs=${"%.2f".format(reactNs / 1_000_000.0)} reactTriggerChecks=$reactiveEvalTriggers"
        )
        assertTrue("Expected >50x fewer trigger evaluations: base=$baseEvalTriggers react=$reactiveEvalTriggers",
            baseEvalTriggers / reactiveEvalTriggers >= 50)
    }
}
