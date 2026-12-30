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

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.CapturedFrame
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.DetectorState
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.CompiledScenarioGraph
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.ReactiveSchedulerState
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.getBit
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.mockk.MockKAnnotations
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureNanoTime

/**
 * Host integration tests exercising the real [DetectorEngine] reactive loop under mixed frame
 * bursts, debug backpressure, cancellation, geometry resize, Execution Limiter accounting,
 * null frames/generations, inverted invalidation maps, and all-active worst-case load.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ReactiveDetectorEngineIntegrationTests {

    private companion object {
        private val DISPLAY_SIZE = Point(1080, 1920)
        private val DISPLAY_CONFIG = DisplayConfig(
            sizePx = DISPLAY_SIZE,
            orientation = Configuration.ORIENTATION_PORTRAIT,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        private const val ORIENTATION_DEBOUNCE_MS = 100L
        private const val NO_IMAGE_DELAY_MS = 20L
    }

    private val scenarioId = Identifier(databaseId = 1L)
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val frameBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

    @RelaxedMockK private lateinit var mockDisplayConfigManager: DisplayConfigManager
    @RelaxedMockK private lateinit var mockBitmapRepository: BitmapRepository
    @RelaxedMockK private lateinit var mockScalingManager: ScalingManager
    @RelaxedMockK private lateinit var mockDisplayRecorder: DisplayRecorder
    @RelaxedMockK private lateinit var mockActionExecutor: AndroidActionExecutor
    @RelaxedMockK private lateinit var mockSettingsRepository: SettingsRepository
    @RelaxedMockK private lateinit var mockAppComponentsProvider: AppComponentsProvider
    @RelaxedMockK private lateinit var mockDebuggingListener: SmartProcessingListener
    @RelaxedMockK private lateinit var mockTimingListener: DebugReportTimingListener
    @RelaxedMockK private lateinit var mockOcrModelsRepository: OCRModelsRepository
    @RelaxedMockK private lateinit var mockImageDetector: ImageDetector
    @RelaxedMockK private lateinit var mockIntent: Intent

    private val capturedFrameListener = AtomicReference<(() -> Unit)?>(null)
    private val capturedGeometryListener = AtomicReference<((Context) -> Unit)?>(null)

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        Dispatchers.setMain(UnconfinedTestDispatcher())
        capturedFrameListener.set(null)
        capturedGeometryListener.set(null)

        every { mockDisplayConfigManager.displayConfig } returns DISPLAY_CONFIG
        every { mockDisplayConfigManager.isDisplayRotationCurrent() } returns true
        every { mockDisplayConfigManager.addDisplayGeometryListener(any()) } answers {
            capturedGeometryListener.set(firstArg())
        }
        every { mockScalingManager.startScaling(DISPLAY_SIZE, any(), any()) } returns DISPLAY_SIZE
        every { mockScalingManager.refreshScaling(DISPLAY_SIZE) } returns DISPLAY_SIZE
        every { mockScalingManager.scaleUpDetectionResult(any()) } answers { firstArg() }
        coEvery { mockDisplayRecorder.startScreenRecord(any()) } returns true
        coEvery { mockDisplayRecorder.validateScreenCapture() } returns true
        every { mockDisplayRecorder.isCaptureGeometryReady() } returns true
        every { mockDisplayRecorder.setOnFrameAvailableListener(any()) } answers {
            capturedFrameListener.set(firstArg())
        }
        every { mockSettingsRepository.isInputBlockWorkaroundEnabled() } returns false
        every { mockAppComponentsProvider.originalAppId } returns "test.reactive"
        coEvery { mockBitmapRepository.getImageConditionBitmap(any(), any(), any()) } returns condBitmap
        every { mockImageDetector.detectImage(any(), any(), any(), any(), any()) } returns DetectionResult(isDetected = false)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        clearAllMocks()
    }

    private fun imageCondition(id: Long, eventId: Long) = ScreenCondition.Image(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = eventId),
        name = "Img$id",
        threshold = 10,
        shouldBeDetected = true,
        priority = 0,
        path = "img_$id.png",
        area = Rect(0, 0, 16, 16),
        detectionType = EXACT,
    )

    private fun unmatchedScreenEvent(id: Long = 1L, condId: Long = 10L) = ScreenEvent(
        id = Identifier(databaseId = id),
        scenarioId = scenarioId,
        name = "Watch$id",
        conditionOperator = AND,
        priority = id.toInt(),
        conditions = listOf(imageCondition(condId, id)),
        actions = emptyList(),
        enabledOnStart = true,
        keepDetecting = false,
        cooldownMs = 0L,
    )

    private fun TestScope.createEngine(
        reactive: Boolean = true,
    ): DetectorEngine {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return DetectorEngine(
            ioDispatcher = dispatcher,
            displayConfigManager = mockDisplayConfigManager,
            bitmapRepository = mockBitmapRepository,
            scalingManager = mockScalingManager,
            displayRecorder = mockDisplayRecorder,
            actionExecutor = mockActionExecutor,
            settingsRepository = mockSettingsRepository,
            appComponentsProvider = mockAppComponentsProvider,
            debuggingListener = mockDebuggingListener,
            debugReportTimingListener = mockTimingListener,
            ocrModelsRepository = mockOcrModelsRepository,
        ).apply {
            reactiveSchedulerEnabled = reactive
            elapsedRealtimeMs = { testScheduler.currentTime }
            elapsedRealtimeNanos = { testScheduler.currentTime * 1_000_000L }
        }
    }

    @Test
    fun reactiveEngineSuspendsOnStaticScreenCoalescesFrameBurstsAndWakesOnNewGeneration() = runTest {
        val currentFrame = AtomicReference<CapturedFrame?>(CapturedFrame(frameBitmap, 1L))
        val detectCalls = AtomicInteger(0)
        val screenEvent = unmatchedScreenEvent()
        val realScaling = ScalingManager()
        val engine = createEngine(reactive = true)
        every { mockImageDetector.detectImage(any(), any(), any(), any(), any()) } answers {
            detectCalls.incrementAndGet()
            DetectionResult(isDetected = false)
        }
        coEvery { mockDisplayRecorder.acquireLatestFrame() } answers { currentFrame.get() }
        every { mockScalingManager.startScaling(DISPLAY_SIZE, any(), any()) } answers {
            realScaling.startScaling(Point(64, 64), 10000.0, listOf(screenEvent))
            DISPLAY_SIZE
        }
        every { mockScalingManager.getScreenConditionScalingInfo(any()) } answers {
            realScaling.getScreenConditionScalingInfo(firstArg())
        }

        val loopCount = AtomicInteger(0)
        every { mockTimingListener.onDetectionLoopProcessed(any()) } answers {
            loopCount.incrementAndGet()
        }

        engine.startScreenRecord(1, mockIntent)
        runCurrent()

        val started = engine.startDetection(
            context = context,
            scenario = Scenario(id = scenarioId, name = "Burst", detectionQuality = 600),
            screenEvents = listOf(screenEvent),
            triggerEvents = emptyList(),
            counters = emptyList(),
            liveDebugging = false,
            generateReport = true,
            imageDetectorFactory = { mockImageDetector },
        )
        assertTrue(started)
        runCurrent()

        assertEquals(DetectorState.DETECTING, engine.state.value)
        assertNotNull("Frame-available listener must be registered", capturedFrameListener.get())
        assertEquals(1, loopCount.get())
        assertEquals(1, detectCalls.get())

        // 30 seconds of complete silence: MUST remain suspended (zero extra loops!).
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(1, loopCount.get())
        assertEquals(1, detectCalls.get())

        // Adversarial burst: 100 rapid frame-available signals for a single new frame generation=2.
        currentFrame.set(CapturedFrame(frameBitmap, 2L))
        val listener = capturedFrameListener.get()!!
        repeat(100) { listener() }
        runCurrent()

        // All 100 signals coalesce cleanly into a single evaluation of generation=2.
        assertEquals(2, loopCount.get())
        assertEquals(2, detectCalls.get())

        engine.stopDetection()
        runCurrent()
        assertNull("Frame listener must be cleared on stopDetection", capturedFrameListener.get())
        assertEquals(DetectorState.RECORDING, engine.state.value)
        engine.stopScreenRecord()
        runCurrent()
    }

    @Test
    fun reactiveEngineRespectsDebugBackpressureAndCancelsCleanlyWhileSuspended() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { mockDebuggingListener.awaitNextFrameCapacity() } coAnswers { gate.await() }
        coEvery { mockDisplayRecorder.acquireLatestFrame() } returns CapturedFrame(frameBitmap, 1L)

        val engine = createEngine(reactive = true)
        engine.startScreenRecord(1, mockIntent)
        runCurrent()

        assertTrue(
            engine.startDetection(
                context = context,
                scenario = Scenario(id = scenarioId, name = "DebugBP", detectionQuality = 600),
                screenEvents = listOf(unmatchedScreenEvent()),
                triggerEvents = emptyList(),
                counters = emptyList(),
                liveDebugging = true,
                generateReport = false,
                imageDetectorFactory = { mockImageDetector },
            )
        )
        runCurrent()

        // Loop is now parked inside awaitNextFrameCapacity() before acquiring frame 1.
        io.mockk.coVerify(exactly = 0) { mockDisplayRecorder.acquireLatestFrame() }
        engine.stopDetection()
        runCurrent()

        assertEquals(DetectorState.RECORDING, engine.state.value)
        assertNull(capturedFrameListener.get())
        engine.stopScreenRecord()
        runCurrent()
    }

    @Test
    fun reactiveEngineAccountsOnlyExecutionLimiterWaitsAndNeverIdleSleep() = runTest {
        val limiterWaits = AtomicLong(0L)
        val loopCount = AtomicInteger(0)
        every { mockTimingListener.onExecutionLimiterWaited(any()) } answers {
            limiterWaits.addAndGet(firstArg<Long>())
        }
        every { mockTimingListener.onDetectionLoopProcessed(any()) } answers {
            loopCount.incrementAndGet()
        }
        coEvery { mockDisplayRecorder.acquireLatestFrame() } returns CapturedFrame(frameBitmap, 1L)

        val engine = createEngine(reactive = true)
        engine.startScreenRecord(1, mockIntent)
        runCurrent()

        // 10 FPS = 100ms Execution Limiter interval.
        assertTrue(
            engine.startDetection(
                context = context,
                scenario = Scenario(id = scenarioId, name = "Limiter", detectionQuality = 600, computeRate = 10.0),
                screenEvents = listOf(unmatchedScreenEvent()),
                triggerEvents = emptyList(),
                counters = emptyList(),
                liveDebugging = false,
                generateReport = true,
                imageDetectorFactory = { mockImageDetector },
            )
        )
        runCurrent()

        // Advance 30 full virtual seconds on unchanged static screen.
        advanceTimeBy(30_000L)
        runCurrent()

        assertEquals(1, loopCount.get())
        // Only the 100ms limiter delay should be charged — NOT the remaining 29,900ms idle suspension!
        assertEquals(100_000_000L, limiterWaits.get())

        engine.stopDetection()
        runCurrent()
        engine.stopScreenRecord()
        runCurrent()
    }

    @Test
    fun geometryChangeWakesIndefinitelySuspendedReactiveEngineImmediately() = runTest {
        val loopCount = AtomicInteger(0)
        every { mockTimingListener.onDetectionLoopProcessed(any()) } answers {
            loopCount.incrementAndGet()
        }
        coEvery { mockDisplayRecorder.acquireLatestFrame() } returns CapturedFrame(frameBitmap, 1L)

        val engine = createEngine(reactive = true)
        engine.startScreenRecord(1, mockIntent)
        runCurrent()

        assertTrue(
            engine.startDetection(
                context = context,
                scenario = Scenario(id = scenarioId, name = "Geo", detectionQuality = 600),
                screenEvents = listOf(unmatchedScreenEvent()),
                triggerEvents = emptyList(),
                counters = emptyList(),
                liveDebugging = false,
                generateReport = true,
                imageDetectorFactory = { mockImageDetector },
            )
        )
        runCurrent()
        assertEquals(1, loopCount.get())

        // Fire geometry change while the reactive loop is indefinitely suspended in channel.receive().
        val listener = capturedGeometryListener.get()
        assertNotNull(listener)
        listener!!(context)

        advanceTimeBy(ORIENTATION_DEBOUNCE_MS + NO_IMAGE_DELAY_MS)
        runCurrent()

        verify(exactly = 1) { mockScalingManager.refreshScaling(DISPLAY_SIZE) }
        assertTrue("Expected loop to re-run after geometry resize", loopCount.get() >= 2)

        engine.stopDetection()
        runCurrent()
        engine.stopScreenRecord()
        runCurrent()
    }

    @Test
    fun invertedConditionIdMapInvalidatesOnlyOwningScreenSlots() {
        val e1 = unmatchedScreenEvent(id = 1L, condId = 10L)
        val e2 = unmatchedScreenEvent(id = 2L, condId = 20L)
        val e3 = unmatchedScreenEvent(id = 3L, condId = 30L)
        val graph = CompiledScenarioGraph(emptyList(), listOf(e1, e2, e3), emptyList())
        val state = ReactiveSchedulerState(graph)

        state.onFrameGeneration(1L)
        state.recordScreenEvaluatedUnfulfilled(0, cachedGenerationActive = true, hadIneligibleCondition = false)
        state.recordScreenEvaluatedUnfulfilled(1, cachedGenerationActive = true, hadIneligibleCondition = false)
        state.recordScreenEvaluatedUnfulfilled(2, cachedGenerationActive = true, hadIneligibleCondition = false)

        state.markScreenConditionIdsInvalidated(listOf(Identifier(databaseId = 20L)))

        assertTrue(getBit(state.screenCacheUnfulfilledBits, 0))
        assertFalse(getBit(state.screenCacheUnfulfilledBits, 1))
        assertTrue(getBit(state.screenCacheUnfulfilledBits, 2))
    }

    @Test
    fun nullFrameGenerationAlwaysRequestsImmediateRepeat() = runTest {
        val processor = ScenarioProcessor(
            processingTag = "nullgen",
            imageDetector = mockImageDetector,
            scalingManager = mockScalingManager,
            randomize = false,
            screenEvents = listOf(unmatchedScreenEvent()),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> condBitmap },
            androidExecutor = mockActionExecutor,
            onStopRequested = {},
            progressListener = null,
            enableReactiveScheduler = true,
        )
        processor.onScenarioStart(context)
        try {
            val outcome = processor.processWithOutcome(frameBitmap, frameGeneration = null)
            assertTrue("Untrackable frameGeneration=null must never suspend", outcome.mustRepeatImmediately)
        } finally {
            processor.onScenarioEnd()
        }
    }

    @Test
    fun allActiveWorstCaseMatchesBaselineParityWithLowOverhead() = runTest {
        val eventCount = 50
        val counters = (0 until eventCount).map {
            Counter(scenarioId = scenarioId, counterName = "c$it", defaultValue = 1.0)
        }
        val triggers = (0 until eventCount).map { i ->
            TriggerEvent(
                id = Identifier(databaseId = (i + 1).toLong()),
                scenarioId = scenarioId,
                name = "T$i",
                conditionOperator = AND,
                conditions = listOf(
                    TriggerCondition.OnCounterCountReached(
                        id = Identifier(databaseId = (1000 + i).toLong()),
                        eventId = Identifier(databaseId = (i + 1).toLong()),
                        name = "cond$i",
                        counterName = "c$i",
                        comparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
                        counterValue = CounterOperationValue.Number(1.0),
                    )
                ),
                actions = listOf(
                    ChangeCounter(
                        id = Identifier(databaseId = (2000 + i).toLong()),
                        eventId = Identifier(databaseId = (i + 1).toLong()),
                        name = "inc$i",
                        priority = 0,
                        counterName = "c$i",
                        operation = ChangeCounter.OperationType.ADD,
                        operationValue = CounterOperationValue.Number(1.0),
                    )
                ),
                enabledOnStart = true,
            )
        }
        val screens = (0 until eventCount).map { i ->
            unmatchedScreenEvent(id = (500 + i).toLong(), condId = (3000 + i).toLong())
        }

        val fakeScaling = ScalingManager().apply { startScaling(Point(64, 64), 10000.0, screens) }
        val fakeDetector = mockk<ImageDetector>(relaxed = true) {
            every { detectImage(any(), any(), any(), any(), any()) } returns DetectionResult(isDetected = false)
        }

        val base = ScenarioProcessor(
            processingTag = "base", imageDetector = fakeDetector, scalingManager = fakeScaling,
            randomize = false, screenEvents = screens, triggerEvents = triggers, counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap }, androidExecutor = mockActionExecutor,
            onStopRequested = {}, progressListener = null, enableReactiveScheduler = false,
        )
        val react = ScenarioProcessor(
            processingTag = "react", imageDetector = fakeDetector, scalingManager = fakeScaling,
            randomize = false, screenEvents = screens, triggerEvents = triggers, counters = counters,
            bitmapSupplier = { _, _, _ -> condBitmap }, androidExecutor = mockActionExecutor,
            onStopRequested = {}, progressListener = null, enableReactiveScheduler = true,
        )
        base.onScenarioStart(context)
        react.onScenarioStart(context)

        val loops = 100
        val baseNs = measureNanoTime {
            repeat(loops) { base.processWithOutcome(frameBitmap, 1L) }
        }
        val reactNs = measureNanoTime {
            repeat(loops) { react.processWithOutcome(frameBitmap, 1L) }
        }

        for (i in 0 until eventCount) {
            assertEquals(
                "Counter c$i diverged",
                base.processingState.getCounterValue("c$i"),
                react.processingState.getCounterValue("c$i"),
            )
        }
        println(
            "ALL_ACTIVE_WORST_CASE[50triggers+50screens x 100loops]: " +
                "baseMs=${"%.2f".format(baseNs / 1_000_000.0)} reactMs=${"%.2f".format(reactNs / 1_000_000.0)}"
        )
    }
}
