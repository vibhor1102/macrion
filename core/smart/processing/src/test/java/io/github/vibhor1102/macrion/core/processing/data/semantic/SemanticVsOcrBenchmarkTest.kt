package io.github.vibhor1102.macrion.core.processing.data.semantic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.sun.management.ThreadMXBean
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType as DetectionNumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Host simulator benchmark comparing equal useful work across production [ScenarioProcessor]
 * entry points:
 * - Zero-capture native semantic route (`processSemantic`) with mocked live accessibility tree
 * - Simulated pixel/OCR route (`process`) with a 1080x2400 Bitmap frame + host OCR comparator
 *
 * NOTE: Numbers printed here are HOST SIMULATOR measurements (not on-device neural OCR latency
 * or live IPC latency). Device instrumentation is provided separately.
 */
@RunWith(RobolectricTestRunner::class)
class SemanticVsOcrBenchmarkTest {

    @Test
    fun compareEqualUsefulWork_semanticVsSimulatedPixelOcr() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val iterations = 200
        val area = Rect(0, 0, 1080, 2400)
        val condition = ScreenCondition.Text(
            id = Identifier(databaseId = 1L),
            eventId = Identifier(databaseId = 10L),
            name = "Claim",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            text = "Claim Reward",
            detectionArea = area,
            alphabet = OCRAlphabet.LATIN,
        )
        val event = ScreenEvent(
            id = Identifier(databaseId = 10L),
            scenarioId = Identifier(databaseId = 1L),
            name = "ClaimEvent",
            conditionOperator = AND,
            priority = 0,
            conditions = listOf(condition),
            actions = emptyList(),
            keepDetecting = true,
            enabledOnStart = true,
            cooldownMs = 0L,
        )

        val nodes = buildList {
            repeat(40) { idx ->
                add(
                    SemanticNode(
                        windowId = 42,
                        packageName = "com.example.app",
                        className = "android.widget.TextView",
                        text = "Row item $idx",
                        contentDescription = null,
                        left = 32,
                        top = idx * 48,
                        right = 1048,
                        bottom = idx * 48 + 40,
                        isVisibleToUser = true,
                        isEnabled = true,
                        isClickable = false,
                        isPassword = false,
                    )
                )
            }
            add(
                SemanticNode(
                    windowId = 42,
                    packageName = "com.example.app",
                    className = "android.widget.Button",
                    text = "Claim Reward",
                    contentDescription = null,
                    left = 300,
                    top = 1800,
                    right = 780,
                    bottom = 1940,
                    isVisibleToUser = true,
                    isEnabled = true,
                    isClickable = true,
                    isPassword = false,
                )
            )
        }

        val nowMs = AtomicLong(10_000L)
        val scaling = mock(ScalingManager::class.java)
        `when`(scaling.getScreenConditionScalingInfo(condition))
            .thenReturn(ScreenConditionScalingInfo.Text(screenCondition = condition, detectionArea = area))
        `when`(scaling.scaleUpDetectionResult(Point(540, 1870))).thenReturn(Point(540, 1870))
        `when`(scaling.scaleUpDetectionResult(Point(480, 140))).thenReturn(Point(480, 140))

        val semanticProcessor = ScenarioProcessor(
            processingTag = "bench-semantic",
            imageDetector = ZeroCaptureGuardImageDetector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> throw AssertionError("No bitmaps allowed in semantic mode") },
            androidExecutor = mock(AndroidActionExecutor::class.java),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = nowMs::get,
            elapsedRealtimeNanos = { nowMs.get() * 1_000_000L },
        )

        val ocrCalls = AtomicInteger(0)
        val bitmapBindings = AtomicInteger(0)
        val fakeOcrDetector = object : ImageDetector {
            override fun init() = Unit
            override fun close() = Unit
            override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
            override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {
                bitmapBindings.incrementAndGet()
            }
            override fun detectImage(c: Bitmap, w: Int, h: Int, a: Rect, t: Int) = DetectionResult()
            override fun detectColor(c: Int, a: Rect, t: Int) = DetectionResult()
            override fun detectText(conditionText: String, recognitionModelId: String, detectionArea: Rect, threshold: Int): DetectionResult {
                ocrCalls.incrementAndGet()
                // Simulate minimal host text-line matching comparator work without downloading models.
                val found = nodes.any { it.text?.contains(conditionText, ignoreCase = true) == true }
                return DetectionResult(isDetected = found, confidenceRate = if (found) 0.98 else 0.0, position = Point(540, 1870), size = Point(480, 140))
            }
            override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: DetectionNumberFormatType) = DetectionResult()
            override fun releaseScreenBitmap(screenBitmap: Bitmap) = Unit
        }

        val pixelProcessor = ScenarioProcessor(
            processingTag = "bench-pixel",
            imageDetector = fakeOcrDetector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mock(AndroidActionExecutor::class.java),
            onStopRequested = {},
            progressListener = null,
            elapsedRealtimeMs = nowMs::get,
            elapsedRealtimeNanos = { nowMs.get() * 1_000_000L },
        )

        semanticProcessor.onScenarioStart(context)
        pixelProcessor.onScenarioStart(context)
        val frame = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val snap = SemanticSnapshot(
            windowId = 42,
            packageName = "com.example.app",
            capturedAtElapsedMs = nowMs.get(),
            geometryRevision = 1L,
            displayWidth = 1080,
            displayHeight = 2400,
            nodes = nodes,
        )

        val threadMx = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        val tid = Thread.currentThread().id

        val semAllocBefore = threadMx?.getThreadAllocatedBytes(tid) ?: -1L
        val semStartNs = System.nanoTime()
        repeat(iterations) {
            semanticProcessor.processSemantic(snap, geometryRevision = 1L)
        }
        val semDurationNs = System.nanoTime() - semStartNs
        val semAllocBytes = threadMx?.let { it.getThreadAllocatedBytes(tid) - semAllocBefore } ?: -1L

        val pixAllocBefore = threadMx?.getThreadAllocatedBytes(tid) ?: -1L
        val pixStartNs = System.nanoTime()
        repeat(iterations) {
            pixelProcessor.process(frame, frameGeneration = null)
        }
        val pixDurationNs = System.nanoTime() - pixStartNs
        val pixAllocBytes = threadMx?.let { it.getThreadAllocatedBytes(tid) - pixAllocBefore } ?: -1L

        semanticProcessor.onScenarioEnd()
        pixelProcessor.onScenarioEnd()

        assertEquals(iterations, ocrCalls.get())
        assertEquals(iterations, bitmapBindings.get())
        assertTrue(semDurationNs >= 0L && pixDurationNs >= 0L)

        println(
            "HOST_SIMULATOR_BENCHMARK iterations=$iterations " +
                "semantic_capture_bypassed=$iterations semantic_total_us=${semDurationNs / 1000} semantic_alloc_bytes=$semAllocBytes " +
                "pixel_bitmap_bindings=${bitmapBindings.get()} pixel_ocr_calls=${ocrCalls.get()} pixel_total_us=${pixDurationNs / 1000} pixel_alloc_bytes=$pixAllocBytes"
        )
    }
}
