/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.tests

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build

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
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.DetectorState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository

import io.mockk.MockKAnnotations
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class WarmDetectionSessionTest {

    private companion object {
        private val DISPLAY_SIZE = Point(1080, 1920)
        private val SCALED_SIZE_600 = Point(338, 600)
        private val SCALED_SIZE_800 = Point(450, 800)
        private val DISPLAY_CONFIG = DisplayConfig(
            sizePx = DISPLAY_SIZE,
            orientation = Configuration.ORIENTATION_PORTRAIT,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        private val SCENARIO_A = Scenario(
            id = Identifier(databaseId = 1L),
            name = "Scenario A",
            detectionQuality = 600,
        )
        private val SCENARIO_B = Scenario(
            id = Identifier(databaseId = 2L),
            name = "Scenario B",
            detectionQuality = 600,
        )
        private val SCENARIO_HIGH_Q = Scenario(
            id = Identifier(databaseId = 3L),
            name = "Scenario High Q",
            detectionQuality = 800,
        )
    }

    @RelaxedMockK private lateinit var mockDisplayConfigManager: DisplayConfigManager
    @RelaxedMockK private lateinit var mockBitmapRepository: BitmapRepository
    @RelaxedMockK private lateinit var mockScalingManager: ScalingManager
    @RelaxedMockK private lateinit var mockDisplayRecorder: DisplayRecorder
    @RelaxedMockK private lateinit var mockActionExecutor: AndroidActionExecutor
    @RelaxedMockK private lateinit var mockSettingsRepository: SettingsRepository
    @RelaxedMockK private lateinit var mockAppComponentsProvider: AppComponentsProvider
    @RelaxedMockK private lateinit var mockDebuggingListener: SmartProcessingListener
    @RelaxedMockK private lateinit var mockDebugReportTimingListener: DebugReportTimingListener
    @RelaxedMockK private lateinit var mockOcrModelsRepository: OCRModelsRepository
    @RelaxedMockK private lateinit var mockContext: Context
    @RelaxedMockK private lateinit var mockIntent: Intent

    private class CountingImageDetector : ImageDetector {
        var initCalls = 0
        var closeCalls = 0
        var loadOcrCalls = 0
        var clearTemplatesCalls = 0
        var prepareAndDetectCalls = 0
        var detectPreparedHits = 0
        var lastLoadedModels: Map<String, String> = emptyMap()
        val preparedKeys = mutableSetOf<String>()
        var failNextLoadOcr = false

        override fun init() { initCalls++ }
        override fun close() { closeCalls++ }
        override fun supportsPreparedTemplateCache(): Boolean = true
        override fun setTemplateCacheMaxBytes(maxBytes: Long) = Unit

        override fun clearPreparedTemplates() {
            clearTemplatesCalls++
            preparedKeys.clear()
        }

        override fun loadTextDetectionModels(
            detectionModelPath: String,
            recognitionModels: Map<String, String>,
        ): Boolean {
            loadOcrCalls++
            if (failNextLoadOcr) return false
            lastLoadedModels = recognitionModels.toMap()
            return true
        }

        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) = Unit
        override fun releaseScreenBitmap(screenBitmap: Bitmap) = Unit

        override fun detectPreparedImage(
            cacheKey: String,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult? {
            if (cacheKey !in preparedKeys) return null
            detectPreparedHits++
            return DetectionResult(isDetected = false)
        }

        override fun prepareAndDetectImage(
            cacheKey: String,
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            prepareAndDetectCalls++
            preparedKeys.add(cacheKey)
            return DetectionResult(isDetected = false)
        }

        override fun detectImage(
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult = DetectionResult()

        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult =
            DetectionResult()

        override fun detectText(
            conditionText: String,
            recognitionModelId: String,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult = DetectionResult()

        override fun detectNumber(
            detectionArea: Rect,
            threshold: Int,
            numberFormatType: io.github.vibhor1102.macrion.core.detection.NumberFormatType,
        ): DetectionResult = DetectionResult()
    }

    @Before
    fun setUp() {
        MockKAnnotations.init(this)
        every { mockDisplayConfigManager.displayConfig } returns DISPLAY_CONFIG
        every { mockDisplayConfigManager.isDisplayRotationCurrent() } returns true
        every { mockScalingManager.startScaling(DISPLAY_SIZE, 600.0, any()) } returns SCALED_SIZE_600
        every { mockScalingManager.startScaling(DISPLAY_SIZE, 800.0, any()) } returns SCALED_SIZE_800
        every { mockScalingManager.refreshScaling(DISPLAY_SIZE) } returns SCALED_SIZE_600
        coEvery { mockDisplayRecorder.startScreenRecord(any()) } returns true
        coEvery { mockDisplayRecorder.validateScreenCapture() } returns true
        coEvery { mockDisplayRecorder.resizeDisplayIfNeeded(any(), any()) } returns false
        every { mockDisplayRecorder.isCaptureGeometryReady() } returns true
        every { mockDisplayRecorder.isCaptureAreaIncompatible() } returns false
        every { mockSettingsRepository.isInputBlockWorkaroundEnabled() } returns false
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns false
        every { mockAppComponentsProvider.originalAppId } returns "test.app"
        coEvery { mockOcrModelsRepository.getDetectionModelPath() } returns "/models/det"
        coEvery { mockOcrModelsRepository.getRecognitionModelPath(OCRAlphabet.LATIN) } returns "/models/rec/latin"
        coEvery { mockOcrModelsRepository.getRecognitionModelPath(OCRAlphabet.CYRILLIC) } returns "/models/rec/cyrillic"
        coEvery { mockDisplayRecorder.acquireLatestFrame() } returns null
    }

    @After
    fun tearDown() {
        clearAllMocks()
    }

    private fun TestScope.createEngine(): DetectorEngine = DetectorEngine(
        ioDispatcher = StandardTestDispatcher(testScheduler),
        displayConfigManager = mockDisplayConfigManager,
        bitmapRepository = mockBitmapRepository,
        scalingManager = mockScalingManager,
        displayRecorder = mockDisplayRecorder,
        actionExecutor = mockActionExecutor,
        settingsRepository = mockSettingsRepository,
        appComponentsProvider = mockAppComponentsProvider,
        debuggingListener = mockDebuggingListener,
        debugReportTimingListener = mockDebugReportTimingListener,
        ocrModelsRepository = mockOcrModelsRepository,
    )

    private fun TestScope.startRecording(engine: DetectorEngine) {
        engine.startScreenRecord(resultCode = 1, data = mockIntent)
        runCurrent()
        assertEquals(DetectorState.RECORDING, engine.state.value)
    }

    private fun imageAndTextEvents(eventId: Long, alphabet: OCRAlphabet? = OCRAlphabet.LATIN): List<ScreenEvent> {
        val img = ScreenCondition.Image(
            id = Identifier(databaseId = eventId * 10 + 1),
            eventId = Identifier(databaseId = eventId),
            name = "img-$eventId",
            priority = 0,
            area = Rect(0, 0, 100, 100),
            path = "Condition_$eventId.png",
            threshold = 10,
            detectionType = WHOLE_SCREEN,
            detectionArea = null,
            shouldBeDetected = true,
        )
        val conditions = buildList {
            add(img)
            if (alphabet != null) {
                add(
                    ScreenCondition.Text(
                        id = Identifier(databaseId = eventId * 10 + 2),
                        eventId = Identifier(databaseId = eventId),
                        name = "txt-$eventId",
                        priority = 1,
                        detectionArea = Rect(0, 0, 200, 80),
                        threshold = 10,
                        shouldBeDetected = true,
                        text = "OK",
                        alphabet = alphabet,
                    ),
                )
            }
        }
        return listOf(
            ScreenEvent(
                id = Identifier(databaseId = eventId),
                scenarioId = Identifier(databaseId = eventId),
                name = "event-$eventId",
                conditionOperator = AND,
                priority = 0,
                enabledOnStart = true,
                keepDetecting = false,
                cooldownMs = 0L,
                conditions = conditions,
                actions = emptyList(),
            ),
        )
    }

    @Test
    fun `default-off mode preserves full cold teardown and rebuild on pause resume`() = runTest {
        var factoryCalls = 0
        val detectors = mutableListOf<CountingImageDetector>()
        val engine = createEngine()
        startRecording(engine)

        val events = imageAndTextEvents(1L)
        repeat(3) {
            assertTrue(
                engine.startDetection(
                    context = mockContext,
                    scenario = SCENARIO_A,
                    screenEvents = events,
                    triggerEvents = emptyList(),
                    counters = emptyList(),
                    liveDebugging = false,
                    generateReport = false,
                    imageDetectorFactory = {
                        factoryCalls++
                        CountingImageDetector().also(detectors::add)
                    },
                ),
            )
            runCurrent()
            assertEquals(DetectorState.DETECTING, engine.state.value)
            engine.stopDetection()
            runCurrent()
            assertEquals(DetectorState.RECORDING, engine.state.value)
        }

        assertEquals(3, factoryCalls)
        assertEquals(3, detectors.sumOf { it.initCalls })
        assertEquals(3, detectors.sumOf { it.loadOcrCalls })
        assertEquals(3, detectors.sumOf { it.closeCalls })
        // Cold mode clears templates on start + end of every cycle.
        assertEquals(6, detectors.sumOf { it.clearTemplatesCalls })
        coVerify(exactly = 6) { mockDisplayRecorder.resizeDisplay(any(), any()) }
        coVerify(exactly = 0) { mockDisplayRecorder.resizeDisplayIfNeeded(any(), any()) }

        engine.stopScreenRecord()
        runCurrent()
        assertEquals(DetectorState.CREATED, engine.state.value)
    }

    @Test
    fun `warm mode eliminates detector rebuild, OCR reload, template clear, and resize across pause resume`() = runTest {
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns true
        var factoryCalls = 0
        val detectors = mutableListOf<CountingImageDetector>()
        val engine = createEngine()
        startRecording(engine)

        val events = imageAndTextEvents(1L)
        var bitmapClearCount = 0
        every { mockBitmapRepository.clearCache() } answers { bitmapClearCount++ }

        repeat(5) {
            assertTrue(
                engine.startDetection(
                    context = mockContext,
                    scenario = SCENARIO_A,
                    screenEvents = events,
                    triggerEvents = emptyList(),
                    counters = emptyList(),
                    liveDebugging = false,
                    generateReport = false,
                    imageDetectorFactory = {
                        factoryCalls++
                        CountingImageDetector().also(detectors::add)
                    },
                ),
            )
            runCurrent()
            assertEquals(DetectorState.DETECTING, engine.state.value)
            engine.stopDetection()
            runCurrent()
            assertEquals(DetectorState.RECORDING, engine.state.value)
        }

        assertEquals("Warm mode should create only 1 detector across 5 pause/resume cycles", 1, factoryCalls)
        val detector = detectors.single()
        assertEquals(1, detector.initCalls)
        assertEquals(1, detector.loadOcrCalls)
        assertEquals(0, detector.closeCalls)
        assertEquals(0, detector.clearTemplatesCalls)
        assertEquals(0, bitmapClearCount)
        coVerify(exactly = 0) { mockDisplayRecorder.resizeDisplay(any(), any()) }
        coVerify(exactly = 5) { mockDisplayRecorder.resizeDisplayIfNeeded(DISPLAY_CONFIG, SCALED_SIZE_600) }

        // Final stopScreenRecord must close the retained detector and clear the bitmap cache.
        engine.stopScreenRecord()
        runCurrent()
        assertEquals(DetectorState.CREATED, engine.state.value)
        assertEquals(1, detector.closeCalls)
        assertEquals(1, bitmapClearCount)
    }

    @Test
    fun `warm mode preserves OCR models across non-OCR scenario switch and reloads only when alphabet changes`() = runTest {
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns true
        val detector = CountingImageDetector()
        val engine = createEngine()
        startRecording(engine)

        // Scenario A: Image + LATIN OCR
        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, OCRAlphabet.LATIN),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()

        // Scenario B: Image-only (no OCR) — must keep LATIN loaded without reloading
        engine.startDetection(
            mockContext, SCENARIO_B, imageAndTextEvents(2L, alphabet = null),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()

        // Back to Scenario A: LATIN still cached -> 0 extra loads
        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, OCRAlphabet.LATIN),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()
        assertEquals(1, detector.loadOcrCalls)

        // Now request CYRILLIC -> must reload once
        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, OCRAlphabet.CYRILLIC),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        assertEquals(2, detector.loadOcrCalls)

        engine.stopScreenRecord()
        runCurrent()
        assertEquals(1, detector.closeCalls)
    }

    @Test
    fun `warm mode clears prepared templates when scaled geometry changes`() = runTest {
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns true
        val detector = CountingImageDetector()
        val engine = createEngine()
        startRecording(engine)

        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, alphabet = null),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()
        assertEquals(0, detector.clearTemplatesCalls)

        // Switching to a different detectionQuality changes scaledScreenSize -> must clear stale templates.
        engine.startDetection(
            mockContext, SCENARIO_HIGH_Q, imageAndTextEvents(3L, alphabet = null),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        assertEquals(1, detector.clearTemplatesCalls)

        engine.stopScreenRecord()
        runCurrent()
    }

    @Test
    fun `toggling warm mode off closes retained detector and falls back to cold lifecycle`() = runTest {
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns true
        val warm = CountingImageDetector()
        val cold = CountingImageDetector()
        val engine = createEngine()
        startRecording(engine)

        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, alphabet = null),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { warm },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()
        assertEquals(0, warm.closeCalls)

        // Disable warm mode before next startDetection.
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns false
        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, alphabet = null),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { cold },
        )
        runCurrent()
        assertEquals(1, warm.closeCalls)
        assertEquals(1, cold.initCalls)

        engine.stopScreenRecord()
        runCurrent()
        assertEquals(1, cold.closeCalls)
    }

    @Test
    fun `warm mode closes detector and clears OCR state if model reload fails`() = runTest {
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns true
        val detector = CountingImageDetector()
        val engine = createEngine()
        startRecording(engine)

        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, OCRAlphabet.LATIN),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()

        detector.failNextLoadOcr = true
        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, OCRAlphabet.CYRILLIC),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        assertEquals(DetectorState.ERROR_OCR_MODEL_NOT_FOUND, engine.state.value)
        assertEquals(1, detector.closeCalls)

        engine.stopScreenRecord()
        runCurrent()
    }

    @Test
    fun `warm mode skips full decode work on pause resume when orientation listener fires only while paused`() = runTest {
        every { mockSettingsRepository.isWarmDetectionSessionEnabled() } returns true
        var orientationListener: ((Context) -> Unit)? = null
        every { mockDisplayConfigManager.addDisplayGeometryListener(any()) } answers {
            orientationListener = firstArg()
        }
        val detector = CountingImageDetector()
        val engine = createEngine()
        startRecording(engine)

        engine.startDetection(
            mockContext, SCENARIO_A, imageAndTextEvents(1L, alphabet = null),
            emptyList(), emptyList(), false, false, imageDetectorFactory = { detector },
        )
        runCurrent()
        engine.stopDetection()
        runCurrent()
        assertEquals(0, detector.clearTemplatesCalls)

        // Orientation change while paused must clear prepared templates on the retained detector.
        orientationListener!!.invoke(mockContext)
        advanceTimeBy(200L)
        assertEquals(1, detector.clearTemplatesCalls)

        engine.stopScreenRecord()
        runCurrent()
    }
}
