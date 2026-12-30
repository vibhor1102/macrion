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
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SingleTierTemplateMemoryTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val screenBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)

    private class FakeSingleTierDetector : ImageDetector {
        val preparedKeys = mutableSetOf<String>()
        var singleTierEnabled = false
        var configuredMaxBytes = -1L
        val prepareCalls = AtomicInteger(0)
        val hitCalls = AtomicInteger(0)

        override fun init() {}
        override fun close() { preparedKeys.clear() }
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}
        override fun supportsPreparedTemplateCache(): Boolean = true
        override fun setSingleTierTemplateMemory(enabled: Boolean) { singleTierEnabled = enabled }
        override fun setTemplateCacheMaxBytes(maxBytes: Long) { configuredMaxBytes = maxBytes }
        override fun clearPreparedTemplates() { preparedKeys.clear() }
        override fun removePreparedTemplate(cacheKey: String): Boolean = preparedKeys.remove(cacheKey)

        override fun detectPreparedImage(
            cacheKey: String,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult? = if (cacheKey in preparedKeys) {
            hitCalls.incrementAndGet()
            DetectionResult(isDetected = false, confidenceRate = 0.1)
        } else null

        override fun prepareAndDetectImage(
            cacheKey: String,
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            prepareCalls.incrementAndGet()
            preparedKeys.add(cacheKey)
            return DetectionResult(isDetected = false, confidenceRate = 0.1)
        }

        override fun detectImage(
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ) = DetectionResult()

        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int) = DetectionResult()
        override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int) = DetectionResult()
        override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: NumberFormatType) = DetectionResult()
    }

    private fun imageCond(id: Long) = ScreenCondition.Image(
        id = Identifier(databaseId = id),
        eventId = Identifier(databaseId = 1L),
        name = "Cond $id",
        threshold = 10,
        shouldBeDetected = true,
        priority = 0,
        path = "cond_$id.png",
        area = Rect(0, 0, 400, 400),
        detectionType = EXACT,
    )

    @Test
    fun processorUsesUncachedLoaderOnlyOnMissAndRecyclesTemporaryBitmaps() = runTest {
        val conditions = (1..4).map { imageCond(it.toLong()) }
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "Single Tier Event",
            conditionOperator = OR,
            priority = 0,
            conditions = conditions,
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val scaling = mockk<ScalingManager>(relaxed = true)
        conditions.forEach { c ->
            every { scaling.getScreenConditionScalingInfo(c) } returns ScreenConditionScalingInfo.Image(
                screenCondition = c,
                imageArea = Rect(0, 0, 233, 233),
                detectionArea = Rect(0, 0, 630, 1400),
            )
        }
        every { scaling.scaleUpDetectionResult(any()) } answers { firstArg() }

        val cachedSupplierCalls = AtomicInteger(0)
        val uncachedCalls = AtomicInteger(0)
        val recycledCount = AtomicInteger(0)
        val detector = FakeSingleTierDetector()

        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ ->
                cachedSupplierCalls.incrementAndGet()
                null
            },
            uncachedBitmapLoader = { _, _, _, block ->
                uncachedCalls.incrementAndGet()
                val temp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                try {
                    block(temp)
                } finally {
                    temp.recycle()
                    recycledCount.incrementAndGet()
                }
            },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        processor.process(screenBitmap, frameGeneration = 1L)
        processor.process(screenBitmap, frameGeneration = 2L)
        processor.process(screenBitmap, frameGeneration = 3L)

        assertEquals("cached bitmapSupplier must never be called", 0, cachedSupplierCalls.get())
        assertEquals(4, uncachedCalls.get())
        assertEquals(4, recycledCount.get())
        assertEquals(4, detector.prepareCalls.get())
        assertEquals(8, detector.hitCalls.get())
    }

    @Test
    fun detectorEngineSingleTierBudgetAccountsFor1BytePerPixelAndCapsJavaToScreen2x() = runTest {
        val displayConfig = DisplayConfig(
            sizePx = Point(1080, 2400),
            orientation = Configuration.ORIENTATION_PORTRAIT,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        val mockDisplayConfig = mockk<DisplayConfigManager>(relaxed = true)
        every { mockDisplayConfig.displayConfig } returns displayConfig
        val mockScaling = mockk<ScalingManager>(relaxed = true)
        every { mockScaling.startScaling(any(), any(), any()) } returns Point(630, 1400)
        val conditions = (1..40).map { imageCond(it.toLong()) }
        conditions.forEach { c ->
            every { mockScaling.getScreenConditionScalingInfo(c) } returns ScreenConditionScalingInfo.Image(
                screenCondition = c,
                imageArea = Rect(0, 0, 233, 233),
                detectionArea = Rect(0, 0, 630, 1400),
            )
        }
        val mockRecorder = mockk<DisplayRecorder>(relaxed = true)
        coEvery { mockRecorder.startScreenRecord(any()) } returns true
        coEvery { mockRecorder.validateScreenCapture() } returns true
        every { mockRecorder.isCaptureGeometryReady() } returns true
        coEvery { mockRecorder.acquireLatestFrame() } returns null

        var capturedJavaCap = -1L
        var trimmedIdle = false
        val mockBitmaps = mockk<BitmapRepository>(relaxed = true)
        every { mockBitmaps.resizeCacheForDetection(any(), any()) } answers {
            capturedJavaCap = secondArg()
        }
        every { mockBitmaps.setTrimIdleUiCache(any()) } answers {
            trimmedIdle = firstArg()
        }

        val detector = FakeSingleTierDetector()
        val mockSettings = mockk<SettingsRepository>(relaxed = true)
        every { mockSettings.isInputBlockWorkaroundEnabled() } returns false
        val mockApp = mockk<AppComponentsProvider>(relaxed = true)
        every { mockApp.originalAppId } returns "test.app"

        val engine = DetectorEngine(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            displayConfigManager = mockDisplayConfig,
            bitmapRepository = mockBitmaps,
            scalingManager = mockScaling,
            displayRecorder = mockRecorder,
            actionExecutor = mockk(relaxed = true),
            settingsRepository = mockSettings,
            appComponentsProvider = mockApp,
            debuggingListener = mockk<SmartProcessingListener>(relaxed = true),
            debugReportTimingListener = mockk<DebugReportTimingListener>(relaxed = true),
            ocrModelsRepository = mockk<OCRModelsRepository>(relaxed = true),
        )
        engine.setSingleTierTemplateMemory(true)
        assertTrue(trimmedIdle)

        engine.startScreenRecord(0, mockk<Intent>(relaxed = true))
        advanceTimeBy(1)
        engine.startDetection(
            context = mockk(relaxed = true),
            scenario = Scenario(id = scenarioId, name = "S", detectionQuality = 1400),
            screenEvents = listOf(
                ScreenEvent(
                    id = Identifier(databaseId = 1L),
                    scenarioId = scenarioId,
                    name = "E",
                    conditionOperator = OR,
                    priority = 0,
                    conditions = conditions,
                    actions = emptyList(),
                    enabledOnStart = true,
                    keepDetecting = false,
                    cooldownMs = 0L,
                ),
            ),
            triggerEvents = emptyList(),
            counters = emptyList(),
            liveDebugging = false,
            generateReport = false,
            imageDetectorFactory = { detector },
        )
        advanceTimeBy(1)

        val expected1BytePerPx = 40L * (233L * 233L * 1L + 256L)
        val expectedScreen2x = 2L * (((630L * 1400L * 4L) + 1023L) / 1024L) * 1024L
        assertTrue("native detector should enable single-tier mode", detector.singleTierEnabled)
        assertEquals("single-tier native budget should be 1 B/px", expected1BytePerPx, detector.configuredMaxBytes)
        assertEquals("JVM cache cap should be screen2x only", expectedScreen2x, capturedJavaCap)

        engine.stopDetection()
        advanceTimeBy(1)
        engine.stopScreenRecord()
        advanceTimeBy(1)

        // Default toggle-off restores untouched state.
        engine.setSingleTierTemplateMemory(false)
        assertFalse(trimmedIdle)
    }
}
