package io.github.vibhor1102.macrion.core.processing.tests

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class PrecompiledTemplateCacheIntegrationTests {

    private val scenarioId = Identifier(databaseId = 1L)
    private val screenBitmap: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
    private val condBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)

    private class FakePrecompiledDetector : ImageDetector {
        val inMemoryKeys = mutableMapOf<String, DetectionResult>()
        val diskDigests = mutableMapOf<String, DetectionResult>()
        val precompiledLookups = AtomicInteger(0)
        val precompiledHits = AtomicInteger(0)
        val prepareCalls = AtomicInteger(0)
        val lastPersistedDigest = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var simulateCorruption = false

        override fun init() {}
        override fun close() { clearPreparedTemplates() }
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>) = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}
        override fun supportsPreparedTemplateCache(): Boolean = true
        override fun clearPreparedTemplates() { inMemoryKeys.clear() }

        override fun detectPreparedImage(
            cacheKey: String,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult? = inMemoryKeys[cacheKey]

        override fun detectPrecompiledImage(
            cacheKey: String,
            sourceSha256Hex: String,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult? {
            precompiledLookups.incrementAndGet()
            if (simulateCorruption) return null
            val hit = diskDigests["$sourceSha256Hex|${conditionWidth}x${conditionHeight}"] ?: return null
            precompiledHits.incrementAndGet()
            inMemoryKeys[cacheKey] = hit
            return hit
        }

        override fun prepareAndDetectImage(
            cacheKey: String,
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
            sourceSha256Hex: String?,
        ): DetectionResult {
            prepareCalls.incrementAndGet()
            lastPersistedDigest.set(sourceSha256Hex)
            val result = DetectionResult(isDetected = false, confidenceRate = 0.25)
            inMemoryKeys[cacheKey] = result
            if (!sourceSha256Hex.isNullOrEmpty()) {
                diskDigests["$sourceSha256Hex|${conditionWidth}x${conditionHeight}"] = result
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

    private fun makeProcessor(
        detector: FakePrecompiledDetector,
        bitmapSupplierCalls: AtomicInteger,
        digestSupplier: (suspend (String) -> String?)?,
    ): ScenarioProcessor {
        val cond = ScreenCondition.Image(
            id = Identifier(databaseId = 10L),
            eventId = Identifier(databaseId = 1L),
            name = "Cond",
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            path = "Condition_10.png",
            area = Rect(0, 0, 100, 100),
            detectionType = EXACT,
        )
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = scenarioId,
            name = "Event",
            conditionOperator = OR,
            priority = 0,
            conditions = listOf(cond),
            actions = emptyList(),
            enabledOnStart = true,
            keepDetecting = false,
            cooldownMs = 0L,
        )
        val scaling = mockk<ScalingManager>(relaxed = true)
        every { scaling.getScreenConditionScalingInfo(cond) } returns ScreenConditionScalingInfo.Image(
            screenCondition = cond,
            imageArea = Rect(0, 0, 64, 64),
            detectionArea = Rect(0, 0, 64, 64),
        )
        every { scaling.scaleUpDetectionResult(any()) } answers { firstArg() }

        return ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = scaling,
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ ->
                bitmapSupplierCalls.incrementAndGet()
                condBitmap
            },
            conditionDigestSupplier = digestSupplier,
            androidExecutor = mockk(relaxed = true),
            onStopRequested = {},
            progressListener = null,
        )
    }

    @Test
    fun defaultOffNeverCallsPrecompiledLookup() = runTest {
        val detector = FakePrecompiledDetector()
        val bitmapCalls = AtomicInteger(0)
        val processor = makeProcessor(detector, bitmapCalls, digestSupplier = null)

        processor.process(screenBitmap)

        assertEquals(0, detector.precompiledLookups.get())
        assertEquals(1, bitmapCalls.get())
        assertEquals(1, detector.prepareCalls.get())
    }

    @Test
    fun warmReopenHitsDiskCacheWithoutDecodingBitmap() = runTest {
        val digest = "a".repeat(64)
        val detector = FakePrecompiledDetector()
        val bitmapCalls = AtomicInteger(0)
        val processor = makeProcessor(detector, bitmapCalls, digestSupplier = { digest })

        // First cold build misses disk cache, decodes bitmap, and persists under SHA-256 digest.
        processor.process(screenBitmap)
        assertEquals(1, detector.precompiledLookups.get())
        assertEquals(0, detector.precompiledHits.get())
        assertEquals(1, bitmapCalls.get())
        assertEquals(1, detector.prepareCalls.get())
        assertEquals(digest, detector.lastPersistedDigest.get())

        // Simulate fresh process reopen: clear in-memory prepared cache, keep disk cache.
        detector.clearPreparedTemplates()
        processor.process(screenBitmap)
        assertEquals(2, detector.precompiledLookups.get())
        assertEquals(1, detector.precompiledHits.get())
        assertEquals(1, bitmapCalls.get()) // Zero additional PNG decode!
        assertEquals(1, detector.prepareCalls.get())
    }

    @Test
    fun corruptDiskEntryFallsBackCleanlyToPngDecode() = runTest {
        val digest = "b".repeat(64)
        val detector = FakePrecompiledDetector()
        val bitmapCalls = AtomicInteger(0)
        val processor = makeProcessor(detector, bitmapCalls, digestSupplier = { digest })

        processor.process(screenBitmap)
        detector.clearPreparedTemplates()
        detector.simulateCorruption = true

        processor.process(screenBitmap)
        assertEquals(2, detector.precompiledLookups.get())
        assertEquals(0, detector.precompiledHits.get())
        assertEquals(2, bitmapCalls.get())
        assertEquals(2, detector.prepareCalls.get())
    }
}
