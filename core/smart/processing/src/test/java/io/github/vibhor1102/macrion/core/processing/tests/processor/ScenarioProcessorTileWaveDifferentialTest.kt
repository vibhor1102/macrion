package io.github.vibhor1102.macrion.core.processing.tests.processor

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PathMeasure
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
import io.github.vibhor1102.macrion.core.detection.TileWaveBatchResult
import io.github.vibhor1102.macrion.core.detection.TileWaveEventSpec
import io.github.vibhor1102.macrion.core.detection.TileWaveEventState
import io.github.vibhor1102.macrion.core.detection.TileWaveQueryResult
import io.github.vibhor1102.macrion.core.detection.TileWaveQuerySpec
import io.github.vibhor1102.macrion.core.detection.TileWaveQueryType
import io.github.vibhor1102.macrion.core.detection.TileWaveRuntimeMode
import io.github.vibhor1102.macrion.core.detection.TileWaveSlotContract
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter.OperationType
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.processor.TileWaveScenarioBatch
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScenarioProcessorTileWaveDifferentialTest {

    private val scenarioId = Identifier(databaseId = 1L)
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeDetector(
        private val mode: TileWaveRuntimeMode,
        private val colorResults: Map<Int, DetectionResult>,
        private val returnNullBatch: Boolean = false,
        private val invalidateQueryIndex: Int? = null,
    ) : ImageDetector {
        var batchCalls = 0
        var singleColorCalls = 0
        var lastQueries: List<TileWaveQuerySpec> = emptyList()
        var lastEvents: List<TileWaveEventSpec> = emptyList()
        var onBeforeBatch: (() -> Unit)? = null

        override fun init() {}
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}
        override fun close() {}

        override fun getTileWaveMode(): TileWaveRuntimeMode = mode

        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            singleColorCalls++
            return colorResults[conditionColor and 0x00FFFFFF] ?: DetectionResult()
        }

        override fun detectImage(
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ) = DetectionResult()

        override fun detectText(
            conditionText: String,
            recognitionModelId: String,
            detectionArea: Rect,
            threshold: Int,
        ) = DetectionResult()

        override fun detectNumber(
            detectionArea: Rect,
            threshold: Int,
            numberFormatType: NumberFormatType,
        ) = DetectionResult()

        override fun evaluateTileWaveBatch(
            queries: List<TileWaveQuerySpec>,
            events: List<TileWaveEventSpec>,
        ): TileWaveBatchResult? {
            batchCalls++
            lastQueries = queries
            lastEvents = events
            onBeforeBatch?.invoke()
            if (returnNullBatch) return null

            val qRes = queries.mapIndexed { idx, q ->
                if (invalidateQueryIndex == idx || q.type != TileWaveQueryType.COLOR) {
                    TileWaveQueryResult(
                        valid = false,
                        detected = false,
                        confidence = 0.0,
                        diff = 1.0,
                        centerX = 0,
                        centerY = 0,
                        width = 0,
                        height = 0,
                        parsedNumber = null,
                    )
                } else {
                    val d = colorResults[q.targetDigest.toInt() and 0x00FFFFFF] ?: DetectionResult()
                    TileWaveQueryResult(
                        valid = true,
                        detected = d.isDetected,
                        confidence = d.confidenceRate,
                        diff = 1.0 - d.confidenceRate,
                        centerX = d.position.x,
                        centerY = d.position.y,
                        width = d.size.x,
                        height = d.size.y,
                        parsedNumber = null,
                    )
                }
            }
            val evStates = events.map { ev ->
                val ok = if (ev.isAnd) {
                    ev.conditions.all { ref ->
                        val r = qRes[ref.queryIndex]
                        if (ref.negated) !r.detected else r.detected
                    }
                } else {
                    ev.conditions.any { ref ->
                        val r = qRes[ref.queryIndex]
                        if (ref.negated) !r.detected else r.detected
                    }
                }
                if (ok) TileWaveEventState.MATCHED else TileWaveEventState.REJECTED
            }
            return TileWaveBatchResult(evStates, qRes)
        }
    }

    private fun colorCondition(
        id: Long,
        eventId: Long,
        color: Int,
        detectionArea: Rect,
        shouldBeDetected: Boolean = true,
        priority: Int = 0,
    ) = ScreenCondition.Color(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "c$id",
        threshold = 5,
        shouldBeDetected = shouldBeDetected,
        priority = priority,
        color = color,
        detectionArea = detectionArea,
    )

    private fun screenEvent(
        id: Long,
        name: String,
        operator: Int,
        priority: Int,
        conditions: List<ScreenCondition>,
        actions: List<io.github.vibhor1102.macrion.core.domain.model.action.Action> = emptyList(),
        enabledOnStart: Boolean = true,
        keepDetecting: Boolean = false,
        cooldownMs: Long = 0L,
    ) = ScreenEvent(
        id = Identifier(databaseId = id),
        scenarioId = scenarioId,
        name = name,
        conditionOperator = operator,
        actions = actions,
        conditions = conditions,
        enabledOnStart = enabledOnStart,
        priority = priority,
        keepDetecting = keepDetecting,
        cooldownMs = cooldownMs,
    )

    private fun fixedScalingManager(colorConditions: List<ScreenCondition.Color>): ScalingManager {
        val sm = mock<ScalingManager>()
        for (c in colorConditions) {
            whenever(sm.getScreenConditionScalingInfo(c))
                .thenReturn(ScreenConditionScalingInfo.Color(c, c.detectionArea))
        }
        whenever(sm.scaleUpDetectionResult(any<Point>())).thenAnswer { inv ->
            val p = inv.getArgument<Point>(0)
            Point(p.x, p.y)
        }
        return sm
    }

    private fun detectedAt(x: Int, y: Int, w: Int = 40, h: Int = 40, conf: Double = 0.99) =
        DetectionResult(
            isDetected = true,
            position = Point(x, y),
            size = Point(w, h),
            confidenceRate = conf,
        )

    private fun dummyBitmap(): Bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)

    private fun mockExecutor(executedLog: MutableList<String> = mutableListOf()): AndroidActionExecutor =
        object : AndroidActionExecutor {
            override fun init(service: android.accessibilityservice.AccessibilityService, onGestureFailure: (android.accessibilityservice.AccessibilityService) -> Unit) {}
            override fun resetState() {}
            override fun clear() {}
            override suspend fun dispatchGesture(gestureDescription: GestureDescription) {
                val path = gestureDescription.getStroke(0).path
                val bounds = android.graphics.RectF()
                @Suppress("DEPRECATION")
                path.computeBounds(bounds, true)
                executedLog.add("click:${bounds.left.toInt()},${bounds.top.toInt()}")
            }
            override suspend fun dispatchGesture(gestureDescription: GestureDescription, canDispatch: suspend () -> Boolean): Boolean {
                if (!canDispatch()) return false
                dispatchGesture(gestureDescription)
                return true
            }
            override fun performGlobalAction(globalAction: Int) = true
            override fun writeTextOnFocusedItem(text: String, validate: Boolean) = true
            override fun startActivity(intent: android.content.Intent) {}
            override fun sendBroadcast(intent: android.content.Intent) {}
            override fun postNotification(notificationRequest: io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest) {}
            override fun fireExternalAction(externalActionName: String) {}
            override suspend fun playSound(soundUri: String) {}
            override suspend fun captureScreenshot(folderUri: String?, folderName: String?): io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult =
                io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.FAILED
            override fun dump(writer: java.io.PrintWriter, prefix: CharSequence) {}
        }

    @Test
    fun baselineAndApproxFastNeverInvokeBatch() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val c1 = colorCondition(1, 10, 0x00FF0000, Rect(10, 10, 50, 50))
        val ev = screenEvent(
            id = 10,
            name = "e1",
            operator = AND,
            priority = 0,
            conditions = listOf(c1),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 100),
                    eventId = Identifier(databaseId = 10),
                    name = "inc",
                    priority = 0,
                    counterName = "hits",
                    operation = OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                ),
            ),
        )

        for (mode in listOf(TileWaveRuntimeMode.BASELINE, TileWaveRuntimeMode.APPROX_FAST_VISION)) {
            val det = FakeDetector(mode, mapOf(0x00FF0000 to detectedAt(30, 30)))
            val proc = ScenarioProcessor(
                processingTag = "t",
                imageDetector = det,
                scalingManager = fixedScalingManager(listOf(c1)),
                randomize = false,
                screenEvents = listOf(ev),
                triggerEvents = emptyList(),
                counters = listOf(Counter("hits", 0.0, scenarioId)),
                bitmapSupplier = { _, _, _ -> null },
                androidExecutor = mockExecutor(),
                onStopRequested = {},
                progressListener = null,
            )
            proc.onScenarioStart(ctx)
            proc.process(dummyBitmap())
            assertEquals("Mode $mode must never call evaluateTileWaveBatch", 0, det.batchCalls)
            assertTrue(det.singleColorCalls > 0)
            assertEquals(1.0, proc.processingState.getCounterValue("hits"))
        }
    }

    @Test
    fun exactFullAndDecisionOnlyMatchBaselineOnAndOrNegationAndCse() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val roiA = Rect(0, 0, 40, 40)
        val roiB = Rect(50, 0, 90, 40)
        val red = 0x00FF0000
        val blue = 0x000000FF
        val green = 0x0000FF00

        val c1a = colorCondition(1, 10, red, roiA, shouldBeDetected = true, priority = 0)
        val c1b = colorCondition(2, 10, green, roiB, shouldBeDetected = false, priority = 1)
        val c2a = colorCondition(3, 20, red, roiA, shouldBeDetected = true, priority = 0)
        val c2b = colorCondition(4, 20, blue, roiB, shouldBeDetected = true, priority = 1)

        val ev1 = screenEvent(
            id = 10,
            name = "e1",
            operator = AND,
            priority = 0,
            conditions = listOf(c1a, c1b),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 101),
                    eventId = Identifier(databaseId = 10),
                    name = "hit1",
                    priority = 0,
                    counterName = "c1",
                    operation = OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                ),
            ),
        )
        val ev2 = screenEvent(
            id = 20,
            name = "e2",
            operator = OR,
            priority = 1,
            conditions = listOf(c2a, c2b),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 102),
                    eventId = Identifier(databaseId = 20),
                    name = "hit2",
                    priority = 0,
                    counterName = "c2",
                    operation = OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                ),
            ),
        )

        val colorMap = mapOf(
            red to detectedAt(20, 20),
            green to detectedAt(70, 20), // falsifies ev1 because shouldBeDetected=false
            blue to DetectionResult(),
        )

        suspend fun runWithMode(mode: TileWaveRuntimeMode): Pair<FakeDetector, Pair<Double?, Double?>> {
            val det = FakeDetector(mode, colorMap)
            val proc = ScenarioProcessor(
                processingTag = "t",
                imageDetector = det,
                scalingManager = fixedScalingManager(listOf(c1a, c1b, c2a, c2b)),
                randomize = false,
                screenEvents = listOf(ev1, ev2),
                triggerEvents = emptyList(),
                counters = listOf(Counter("c1", 0.0, scenarioId), Counter("c2", 0.0, scenarioId)),
                bitmapSupplier = { _, _, _ -> null },
                androidExecutor = mockExecutor(),
                onStopRequested = {},
                progressListener = null,
            )
            proc.onScenarioStart(ctx)
            proc.process(dummyBitmap())
            return det to (proc.processingState.getCounterValue("c1") to proc.processingState.getCounterValue("c2"))
        }

        val (_, baseCounters) = runWithMode(TileWaveRuntimeMode.BASELINE)
        assertEquals(0.0 to 1.0, baseCounters)

        for (mode in listOf(TileWaveRuntimeMode.EXACT_FULL, TileWaveRuntimeMode.DECISION_ONLY)) {
            val (det, counters) = runWithMode(mode)
            assertEquals("Counters must match baseline for $mode", baseCounters, counters)
            assertEquals("Must issue exactly 1 batch crossing", 1, det.batchCalls)
            assertEquals("Must not fall back to single detectColor", 0, det.singleColorCalls)
            assertEquals(3, det.lastQueries.size)
            if (mode == TileWaveRuntimeMode.DECISION_ONLY) {
                assertTrue(det.lastQueries.all { it.contract == TileWaveSlotContract.DECISION_ONLY })
                assertTrue(det.lastEvents.all { !it.requireAllConditions })
            } else {
                assertTrue(det.lastQueries.all { it.contract == TileWaveSlotContract.FULL_METADATA })
                assertTrue(det.lastEvents.all { it.requireAllConditions })
            }
        }
    }

    @Test
    fun metadataConsumerPromotesToFullMetadataEvenInDecisionOnly() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val c1 = colorCondition(1, 10, 0x00FF0000, Rect(10, 20, 90, 80))
        val clickAction = Click(
            id = Identifier(databaseId = 100),
            eventId = Identifier(databaseId = 10),
            name = "tap",
            priority = 0,
            pressDuration = 50L,
            positionType = Click.PositionType.ON_DETECTED_CONDITION,
            position = null,
            clickOnConditionId = c1.id,
        )
        assertTrue(TileWaveScenarioBatch.observesMetadata(listOf(clickAction)))

        val ev = screenEvent(
            id = 10,
            name = "click_ev",
            operator = AND,
            priority = 0,
            conditions = listOf(c1),
            actions = listOf(clickAction),
        )

        val log = mutableListOf<String>()
        val det = FakeDetector(TileWaveRuntimeMode.DECISION_ONLY, mapOf(0x00FF0000 to detectedAt(42, 55)))
        val proc = ScenarioProcessor(
            processingTag = "t",
            imageDetector = det,
            scalingManager = fixedScalingManager(listOf(c1)),
            randomize = false,
            screenEvents = listOf(ev),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockExecutor(log),
            onStopRequested = {},
            progressListener = null,
        )
        proc.onScenarioStart(ctx)
        proc.process(dummyBitmap())

        assertEquals(1, det.batchCalls)
        assertEquals(TileWaveSlotContract.FULL_METADATA, det.lastQueries[0].contract)
        assertTrue(det.lastEvents[0].requireAllConditions)
        assertEquals(listOf("click:42,55"), log)
    }

    @Test
    fun debugListenerFallsBackToBaselineWithOrderedTrace() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val c1 = colorCondition(1, 10, 0x00FF0000, Rect(0, 0, 20, 20))
        val ev = screenEvent(
            id = 10,
            name = "e1",
            operator = AND,
            priority = 0,
            conditions = listOf(c1),
        )
        val trace = mutableListOf<String>()
        val listener = object : SmartProcessingListener {
            override fun onEventProcessingStarted(event: Event) {
                trace.add("evStart:${event.id.databaseId}")
            }

            override fun onScreenConditionProcessingCompleted(conditionResult: ProcessedConditionResult.Screen) {
                trace.add("cond:${conditionResult.condition.id.databaseId}:${conditionResult.isFulfilled}")
            }

            override fun onEventProcessingCompleted(
                event: Event,
                isFulfilled: Boolean,
                conditionResults: List<ProcessedConditionResult>,
            ) {
                trace.add("evEnd:${event.id.databaseId}:$isFulfilled")
            }
        }
        val det = FakeDetector(TileWaveRuntimeMode.EXACT_FULL, mapOf(0x00FF0000 to detectedAt(10, 10)))
        val proc = ScenarioProcessor(
            processingTag = "t",
            imageDetector = det,
            scalingManager = fixedScalingManager(listOf(c1)),
            randomize = false,
            screenEvents = listOf(ev),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockExecutor(),
            onStopRequested = {},
            progressListener = listener,
        )
        proc.onScenarioStart(ctx)
        proc.process(dummyBitmap())

        assertEquals(0, det.batchCalls)
        assertEquals(1, det.singleColorCalls)
        assertEquals(listOf("evStart:10", "cond:1:true", "evEnd:10:true"), trace)
    }

    @Test
    fun counterTriggerRunsBeforeScreenBatch() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val c1 = colorCondition(1, 10, 0x00FF0000, Rect(0, 0, 20, 20))
        val screenEv = screenEvent(
            id = 10,
            name = "s1",
            operator = AND,
            priority = 0,
            conditions = listOf(c1),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 101),
                    eventId = Identifier(databaseId = 10),
                    name = "inc",
                    priority = 0,
                    counterName = "score",
                    operation = OperationType.ADD,
                    operationValue = CounterOperationValue.Number(10.0),
                ),
            ),
            enabledOnStart = false,
        )
        val triggerEv = TriggerEvent(
            id = Identifier(databaseId = 5),
            scenarioId = scenarioId,
            name = "unlock",
            conditionOperator = AND,
            conditions = listOf(
                TriggerCondition.OnCounterCountReached(
                    id = Identifier(databaseId = 50),
                    eventId = Identifier(databaseId = 5),
                    name = "ready",
                    counterName = "ready",
                    comparisonOperation = ComparisonOperation.EQUALS,
                    counterValue = CounterOperationValue.Number(1.0),
                ),
            ),
            actions = listOf(
                ToggleEvent(
                    id = Identifier(databaseId = 51),
                    eventId = Identifier(databaseId = 5),
                    name = "enable_s1",
                    priority = 0,
                    toggleAll = false,
                    toggleAllType = null,
                    eventToggles = listOf(
                        EventToggle(
                            id = Identifier(databaseId = 52),
                            actionId = Identifier(databaseId = 51),
                            targetEventId = screenEv.id,
                            toggleType = ToggleEvent.ToggleType.ENABLE,
                        ),
                    ),
                ),
            ),
            enabledOnStart = true,
        )

        val det = FakeDetector(TileWaveRuntimeMode.EXACT_FULL, mapOf(0x00FF0000 to detectedAt(10, 10)))
        val proc = ScenarioProcessor(
            processingTag = "t",
            imageDetector = det,
            scalingManager = fixedScalingManager(listOf(c1)),
            randomize = false,
            screenEvents = listOf(screenEv),
            triggerEvents = listOf(triggerEv),
            counters = listOf(Counter("ready", 1.0, scenarioId), Counter("score", 0.0, scenarioId)),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockExecutor(),
            onStopRequested = {},
            progressListener = null,
        )
        proc.onScenarioStart(ctx)
        proc.process(dummyBitmap())

        assertEquals(1, det.batchCalls)
        assertEquals(10.0, proc.processingState.getCounterValue("score"))
    }

    @Test
    fun nullBatchOrInvalidQueryFallsBackCleanlyToBaseline() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val c1 = colorCondition(1, 10, 0x00FF0000, Rect(0, 0, 20, 20))
        val ev = screenEvent(
            id = 10,
            name = "e1",
            operator = AND,
            priority = 0,
            conditions = listOf(c1),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 101),
                    eventId = Identifier(databaseId = 10),
                    name = "hit",
                    priority = 0,
                    counterName = "hits",
                    operation = OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                ),
            ),
        )

        for (det in listOf(
            FakeDetector(TileWaveRuntimeMode.EXACT_FULL, mapOf(0x00FF0000 to detectedAt(10, 10)), returnNullBatch = true),
            FakeDetector(TileWaveRuntimeMode.EXACT_FULL, mapOf(0x00FF0000 to detectedAt(10, 10)), invalidateQueryIndex = 0),
        )) {
            val proc = ScenarioProcessor(
                processingTag = "t",
                imageDetector = det,
                scalingManager = fixedScalingManager(listOf(c1)),
                randomize = false,
                screenEvents = listOf(ev),
                triggerEvents = emptyList(),
                counters = listOf(Counter("hits", 0.0, scenarioId)),
                bitmapSupplier = { _, _, _ -> null },
                androidExecutor = mockExecutor(),
                onStopRequested = {},
                progressListener = null,
            )
            proc.onScenarioStart(ctx)
            proc.process(dummyBitmap())
            assertEquals(1, det.batchCalls)
            assertEquals(1, det.singleColorCalls)
            assertEquals(1.0, proc.processingState.getCounterValue("hits"))
        }
    }

    @Test
    fun cancellationDuringBatchPreventsActionExecution() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val c1 = colorCondition(1, 10, 0x00FF0000, Rect(0, 0, 20, 20))
        val ev = screenEvent(
            id = 10,
            name = "e1",
            operator = AND,
            priority = 0,
            conditions = listOf(c1),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 101),
                    eventId = Identifier(databaseId = 10),
                    name = "hit",
                    priority = 0,
                    counterName = "hits",
                    operation = OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                ),
            ),
        )

        val det = FakeDetector(TileWaveRuntimeMode.EXACT_FULL, mapOf(0x00FF0000 to detectedAt(10, 10)))
        det.onBeforeBatch = { throw CancellationException("cancelled") }
        val proc = ScenarioProcessor(
            processingTag = "t",
            imageDetector = det,
            scalingManager = fixedScalingManager(listOf(c1)),
            randomize = false,
            screenEvents = listOf(ev),
            triggerEvents = emptyList(),
            counters = listOf(Counter("hits", 0.0, scenarioId)),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockExecutor(),
            onStopRequested = {},
            progressListener = null,
        )
        proc.onScenarioStart(ctx)
        var cancelled = false
        try {
            proc.process(dummyBitmap())
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(0.0, proc.processingState.getCounterValue("hits"))
    }

    @Test
    fun keepDetectingHandoffToBaselineAndMidEventFallbackDoesNotPolluteRateState() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val roiA = Rect(0, 0, 20, 20)
        val roiB = Rect(30, 0, 50, 20)
        val red = 0x00FF0000
        val blue = 0x000000FF

        // 1) keepDetecting = true on Event 0 hands off Event 1 to fresh baseline evaluation.
        val c0 = colorCondition(1, 10, red, roiA)
        val c1 = colorCondition(2, 20, blue, roiB)
        val ev0 = screenEvent(
            id = 10, name = "ev0", operator = AND, priority = 0, conditions = listOf(c0),
            actions = listOf(
                ChangeCounter(Identifier(databaseId = 101), Identifier(databaseId = 10), "h0", 0, "hits", OperationType.ADD, CounterOperationValue.Number(1.0)),
            ),
            keepDetecting = true,
        )
        val ev1 = screenEvent(
            id = 20, name = "ev1", operator = AND, priority = 1, conditions = listOf(c1),
            actions = listOf(
                ChangeCounter(Identifier(databaseId = 102), Identifier(databaseId = 20), "h1", 0, "hits", OperationType.ADD, CounterOperationValue.Number(10.0)),
            ),
            keepDetecting = false,
        )
        val detHandoff = FakeDetector(TileWaveRuntimeMode.EXACT_FULL, mapOf(red to detectedAt(10, 10), blue to detectedAt(40, 10)))
        val procHandoff = ScenarioProcessor(
            processingTag = "t", imageDetector = detHandoff, scalingManager = fixedScalingManager(listOf(c0, c1)),
            randomize = false, screenEvents = listOf(ev0, ev1), triggerEvents = emptyList(),
            counters = listOf(Counter("hits", 0.0, scenarioId)), bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockExecutor(), onStopRequested = {}, progressListener = null,
        )
        procHandoff.onScenarioStart(ctx)
        procHandoff.process(dummyBitmap())
        assertEquals(1, detHandoff.batchCalls)
        assertEquals(1, detHandoff.singleColorCalls) // Event 1 ran fresh via baseline after ev0 matched with keepDetecting=true.
        assertEquals(11.0, procHandoff.processingState.getCounterValue("hits"))

        // 2) Mid-event fallback (cond 0 valid, cond 1 invalid) must not pollute recordConditionRun for cond 0.
        val cA = colorCondition(10, 30, red, roiA).copy(computeRate = 1.0)
        val cB = colorCondition(11, 30, blue, roiB)
        val evMid = screenEvent(
            id = 30, name = "mid", operator = AND, priority = 0, conditions = listOf(cA, cB),
            actions = listOf(
                ChangeCounter(Identifier(databaseId = 103), Identifier(databaseId = 30), "hm", 0, "hits", OperationType.ADD, CounterOperationValue.Number(5.0)),
            ),
        )
        val detMid = FakeDetector(
            TileWaveRuntimeMode.EXACT_FULL,
            mapOf(red to detectedAt(10, 10), blue to detectedAt(40, 10)),
            invalidateQueryIndex = 1,
        )
        val procMid = ScenarioProcessor(
            processingTag = "t", imageDetector = detMid, scalingManager = fixedScalingManager(listOf(cA, cB)),
            randomize = false, screenEvents = listOf(evMid), triggerEvents = emptyList(),
            counters = listOf(Counter("hits", 0.0, scenarioId)), bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockExecutor(), onStopRequested = {}, progressListener = null,
        )
        procMid.onScenarioStart(ctx)
        procMid.process(dummyBitmap())
        assertEquals(1, detMid.batchCalls)
        assertEquals(2, detMid.singleColorCalls) // BOTH cA and cB ran fresh on baseline fallback!
        assertEquals(5.0, procMid.processingState.getCounterValue("hits"))
    }
}
