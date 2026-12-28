package io.github.vibhor1102.macrion.core.bitmaps

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import android.graphics.Bitmap
import android.os.Build
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
@OptIn(ExperimentalCoroutinesApi::class)
class BitmapLRUCacheTests {
    @Test fun cacheMissSuspendsWithoutBlockingOtherUiWorkAndCachesResult() = kotlinx.coroutines.test.runTest {
        val cache = BitmapLRUCache()
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val loaded = kotlinx.coroutines.CompletableDeferred<Bitmap?>()
        var uiRan = false
        val pending = async {
            cache.getImageConditionBitmapOrDefault("image", 32, 32) { loaded.await() }
        }
        launch { uiRan = true }
        runCurrent()
        assertTrue(uiRan)
        assertFalse(pending.isCompleted)
        loaded.complete(image)
        assertSame(image, pending.await())
        assertSame(image, cache.getImageConditionBitmapOrDefault("image", 32, 32) { error("cache miss") })
    }

    @Test fun workingSetBudgetEvictsStaleImagesAndResetsAfterDetection() {
        val cache = BitmapLRUCache()
        val defaultSize = cache.maxSize()
        cache.resizeForWorkingSet(16 * 1024)
        cache.putImageConditionBitmap("first", 64, 64, Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        cache.putImageConditionBitmap("second", 64, 64, Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        assertEquals(1, cache.snapshot().size)
        assertEquals(BitmapCacheKey.Condition("second", 64, 64), cache.snapshot().keys.single())
        cache.resetSize()
        assertEquals(defaultSize, cache.maxSize())
    }

    @Test fun smallBitmapsStillCountTowardTheBudget() {
        val cache = BitmapLRUCache()
        cache.resizeForWorkingSet(0)
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        cache.putImageConditionBitmap("first", 1, 1, pixel)
        cache.putImageConditionBitmap("second", 1, 1, pixel)

        assertEquals(1, cache.size())
        assertNull(cache.getImageConditionBitmap("first", 1, 1))
        assertSame(pixel, cache.getImageConditionBitmap("second", 1, 1))
    }

    @Test fun budgetRemainsValidForEmptyAndOversizedWorkingSets() {
        val cache = BitmapLRUCache()
        cache.resizeForWorkingSet(0)
        assertEquals(1, cache.maxSize())
        cache.resizeForWorkingSet(Long.MAX_VALUE)
        assertTrue(cache.maxSize().toLong() <= Runtime.getRuntime().maxMemory() / 1024 / 4)
        assertTrue(cache.maxSize() > 1)
    }

    @Test fun perEntryKiBRoundingAllowsManyTinyBitmapsWithoutEviction() {
        val cache = BitmapLRUCache()
        val count = 200
        val roundedPerEntryBytes = ((8L * 8L * 4L + 1023L) / 1024L) * 1024L
        cache.resizeForWorkingSet(count * roundedPerEntryBytes)

        repeat(count) { idx ->
            cache.putImageConditionBitmap("tiny_$idx.png", 8, 8, Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }
        assertEquals(count, cache.snapshot().size)
        repeat(count) { idx ->
            assertNotNull("tiny_$idx.png should remain cached", cache.getImageConditionBitmap("tiny_$idx.png", 8, 8))
        }
    }

    @Test fun sampleSizeAndEstimateHandleOddNonSquareAndEdgeDimensions() {
        // Odd dimensions: 401x401 -> 200x200 uses inSampleSize=2; ceil(401/2)=201.
        assertEquals(2, calculateBitmapInSampleSize(401, 401, 200, 200))
        assertEquals(201L * 201L * 4L, estimateDecodedConditionBitmapBytes(401, 401, 200, 200))

        // Non-square where narrow axis limits inSampleSize (800x200 -> 200x110 stays at inSampleSize=1).
        assertEquals(1, calculateBitmapInSampleSize(800, 200, 200, 110))
        assertEquals(800L * 200L * 4L, estimateDecodedConditionBitmapBytes(800, 200, 200, 110))

        // Zero target requests full image.
        assertEquals(1, calculateBitmapInSampleSize(300, 200, 0, 0))
        assertEquals(300L * 200L * 4L, estimateDecodedConditionBitmapBytes(300, 200, 0, 0))

        // Empty/negative source dimensions produce zero bytes.
        assertEquals(0L, estimateDecodedConditionBitmapBytes(0, 100, 50, 50))
        assertEquals(0L, estimateDecodedConditionBitmapBytes(-10, 100, 50, 50))
    }

    @Test fun explicitMaxCacheBytesCapsWorkingSetEvenAfterMargin() {
        val cache = BitmapLRUCache()
        val maxCapBytes = 44L * 1024L * 1024L
        val maxCapKb = (maxCapBytes / 1024L).toInt()
        // Without explicit cap, 44 MiB * 1.1 = 48.4 MiB would overshoot a 44 MiB remaining share.
        cache.resizeForWorkingSet(requiredBytes = maxCapBytes, maxCacheBytes = maxCapBytes)
        assertTrue(
            "cache.maxSize() (${cache.maxSize()} KiB) must not exceed explicit cap ($maxCapKb KiB)",
            cache.maxSize() <= maxCapKb,
        )
        assertEquals(maxCapKb, cache.maxSize())

        // Even larger requiredBytes still stays clamped at maxCapKb.
        cache.resizeForWorkingSet(requiredBytes = maxCapBytes * 4L, maxCacheBytes = maxCapBytes)
        assertEquals(maxCapKb, cache.maxSize())
    }
}
