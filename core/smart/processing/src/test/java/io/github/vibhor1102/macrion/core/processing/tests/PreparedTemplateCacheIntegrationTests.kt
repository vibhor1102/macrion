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
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class PreparedTemplateCacheIntegrationTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val screenBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

    private class FakePreparedDetector(private val maxEntries: Int = 64) : ImageDetector {
        val preparedKeys = linkedMapOf<String, DetectionResult>()
        val prepareCalls = AtomicInteger(0)
        val hitCalls = AtomicInteger(0)
        val missCalls = AtomicInteger(0)
        val clearCalls = AtomicInteger(0)
        var configuredMaxBytes: Long = -1L

        override fun init() {}
        override fun close() { clearPreparedTemplates() }
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}
        override fun supportsPreparedTemplateCache(): Boolean = true

        override fun setTemplateCacheMaxBytes(maxBytes: Long) {
            configuredMaxBytes = maxBytes
        }

        override fun clearPreparedTemplates() {
            clearCalls.incrementAndGet()
            preparedKeys.clear()
        }

        override fun detectPreparedImage(
            cacheKey: String,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult? {
            val cached = preparedKeys[cacheKey]
            if (cached == null) {
                missCalls.incrementAndGet()
                return null
            }
            hitCalls.incrementAndGet()
            return cached
        }

        override fun prepareAndDetectImage(
            cacheKey: String,
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            prepareCalls.incrementAndGet()
            val result = DetectionResult(isDetected = false, confidenceRate = 0.25)
            if (maxEntries > 0) {
                if (preparedKeys.size >= maxEntries) preparedKeys.remove(preparedKeys.keys.first())
                preparedKeys[cacheKey] = result
            }
            return result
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

    private fun imageCond(id: Long, path: String = "cond_$id.png", area: Rect = Rect(0, 0, 400, 400)) =
        ScreenCondition.Image(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = 1L),
            name = "Cond $id",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            path = path,
            area = area,
            detectionType = EXACT,
        )

    @Test
    fun changingFramesAcross24ConditionsDecodeAndPrepareOnlyOnce() = runTest {
        val conditions = (1..24).map { imageCond(it.toLong()) }
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "24 Image Event",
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

        val supplierCalls = AtomicInteger(0)
        val detector = FakePreparedDetector(maxEntries = 64)
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ ->
                supplierCalls.incrementAndGet()
                condBitmap
            },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )

        val ctx = mockk<Context>(relaxed = true)
        processor.onScenarioStart(ctx)
        assertEquals(1, detector.clearCalls.get())

        // 10 CHANGING frames (generation 1..10): frame-reuse cache never helps, prepared cache carries 100%!
        for (gen in 1L..10L) {
            processor.process(screenBitmap, frameGeneration = gen)
        }
        assertEquals(24, supplierCalls.get())
        assertEquals(24, detector.prepareCalls.get())
        assertEquals(24, detector.missCalls.get())
        assertEquals(24 * 9, detector.hitCalls.get())

        // Lifecycle invalidation clears prepared templates.
        processor.onCaptureGeometryChanged()
        assertEquals(2, detector.clearCalls.get())
        processor.process(screenBitmap, frameGeneration = 11L)
        assertEquals(48, supplierCalls.get())
        assertEquals(48, detector.prepareCalls.get())

        processor.onScenarioEnd()
        assertEquals(3, detector.clearCalls.get())
    }

    @Test
    fun samePathAndTargetWithDifferentSourceAreaUseDistinctKeysAndZeroCapFallsBackSafely() = runTest {
        val c1 = imageCond(1L, path = "shared.png", area = Rect(0, 0, 100, 100))
        val c2 = imageCond(2L, path = "shared.png", area = Rect(0, 0, 200, 200))
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "Shared Path",
            conditionOperator = OR,
            priority = 0,
            conditions = listOf(c1, c2),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val scaling = mockk<ScalingManager>(relaxed = true)
        listOf(c1, c2).forEach { c ->
            every { scaling.getScreenConditionScalingInfo(c) } returns ScreenConditionScalingInfo.Image(
                screenCondition = c,
                imageArea = Rect(0, 0, 50, 50),
                detectionArea = Rect(0, 0, 64, 64),
            )
        }
        every { scaling.scaleUpDetectionResult(any()) } answers { firstArg() }

        // Normal cache keeps both keys separately.
        val detector = FakePreparedDetector(maxEntries = 10)
        val supplierCalls = AtomicInteger(0)
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> supplierCalls.incrementAndGet(); condBitmap },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )
        processor.process(screenBitmap, frameGeneration = 1L)
        assertEquals(2, detector.preparedKeys.size)
        assertTrue(detector.preparedKeys.containsKey("shared.png|100x100|50x50"))
        assertTrue(detector.preparedKeys.containsKey("shared.png|200x200|50x50"))

        // Zero-entry fallback still runs cleanly without crashing.
        val zeroDetector = FakePreparedDetector(maxEntries = 0)
        val zeroSupplierCalls = AtomicInteger(0)
        val zeroProcessor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = zeroDetector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> zeroSupplierCalls.incrementAndGet(); condBitmap },
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )
        zeroProcessor.process(screenBitmap, frameGeneration = 1L)
        zeroProcessor.process(screenBitmap, frameGeneration = 2L)
        assertEquals(4, zeroSupplierCalls.get())
        assertEquals(4, zeroDetector.prepareCalls.get())
        assertEquals(0, zeroDetector.hitCalls.get())
    }

    @Test
    fun aggregateJavaAndNativeCacheBudgetsStayWithinSafeTotalCap() = runTest {
        val displayConfig = DisplayConfig(
            sizePx = Point(4000, 4000),
            orientation = Configuration.ORIENTATION_PORTRAIT,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        val mockDisplayConfig = mockk<DisplayConfigManager>(relaxed = true)
        every { mockDisplayConfig.displayConfig } returns displayConfig
        val mockScaling = mockk<ScalingManager>(relaxed = true)
        // Intentionally large scaled screen so screenBytes2x exceeds javaMaxBytes and tests the 1.1x margin cap.
        every { mockScaling.startScaling(any(), any(), any()) } returns Point(4000, 4000)
        val conditions = (1..24).map { imageCond(it.toLong()) }
        conditions.forEach { c ->
            every { mockScaling.getScreenConditionScalingInfo(c) } returns ScreenConditionScalingInfo.Image(
                screenCondition = c,
                imageArea = Rect(0, 0, 233, 233),
                detectionArea = Rect(0, 0, 4000, 4000),
            )
        }
        val mockRecorder = mockk<DisplayRecorder>(relaxed = true)
        coEvery { mockRecorder.startScreenRecord(any()) } returns true
        coEvery { mockRecorder.validateScreenCapture() } returns true
        every { mockRecorder.isCaptureGeometryReady() } returns true
        coEvery { mockRecorder.acquireLatestFrame() } returns null

        // Verify DetectorEngine passes the explicit remaining maxCacheBytes cap (not just requiredBytes).
        var capturedJavaRequired = -1L
        var capturedJavaCap = -1L
        val mockBitmaps = mockk<BitmapRepository>(relaxed = true)
        every { mockBitmaps.resizeCacheForDetection(any(), any()) } answers {
            capturedJavaRequired = firstArg()
            capturedJavaCap = secondArg()
        }

        val detector = FakePreparedDetector()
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
        engine.startScreenRecord(0, mockk<Intent>(relaxed = true))
        advanceTimeBy(1)
        engine.startDetection(
            context = mockk(relaxed = true),
            scenario = Scenario(id = scenarioId, name = "S", detectionQuality = 4000),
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

        val safeTotal = Runtime.getRuntime().maxMemory() / 4L
        val expectedFlatSafeNative = (24L * (233L * 233L * 5L + 256L)).coerceAtMost(safeTotal / 2L)
        assertEquals("native budget should cover flat (gray+RGBA) templates", expectedFlatSafeNative, detector.configuredMaxBytes)
        assertTrue("java cap should be positive", capturedJavaCap > 0L)
        assertTrue("required bytes should exceed cap in this edge-case test", capturedJavaRequired > capturedJavaCap)
        assertTrue(
            "explicit java cap ($capturedJavaCap) + native (${detector.configuredMaxBytes}) must stay within maxMemory/4 ($safeTotal)",
            capturedJavaCap + detector.configuredMaxBytes <= safeTotal,
        )

        engine.stopDetection()
        advanceTimeBy(1)
        engine.stopScreenRecord()
        advanceTimeBy(1)
    }
}
