package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SingleTierTemplateMemoryTests {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writePng(dir: File, name: String, width: Int = 64, height: Int = 64): String {
        val file = File(dir, name)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.argb(255, 80, 120, 200))
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
        return name
    }

    @Test
    fun uncachedLoadBypassesLruCacheAndRecyclesImmediately() = runBlocking {
        val dir = tempFolder.newFolder("uncached")
        val name = writePng(dir, "Condition_1.png")
        val cache = BitmapLRUCache()
        val repo = BitmapRepositoryImpl(cache, ConditionBitmapsDataSource(Dispatchers.IO, dir))

        var seenBitmap: Bitmap? = null
        val result = repo.withUncachedConditionBitmap(name, 32, 32) { bmp ->
            seenBitmap = bmp
            assertFalse(bmp.isRecycled)
            "ok"
        }

        assertEquals("ok", result)
        assertTrue("temporary decoded bitmap must be recycled after block", seenBitmap!!.isRecycled)
        assertEquals("JVM LRU cache must stay empty", 0, cache.size())
    }

    @Test
    fun uncachedLoadRecyclesOnExceptionAndCancellationAndDoesNotRecycleSharedUiBitmap() = runBlocking {
        val dir = tempFolder.newFolder("safety")
        val name = writePng(dir, "Condition_shared.png")
        val cache = BitmapLRUCache()
        val repo = BitmapRepositoryImpl(cache, ConditionBitmapsDataSource(Dispatchers.IO, dir))

        // Populate shared UI cache entry first.
        val shared = requireNotNull(repo.getImageConditionBitmap(name, 32, 32))
        assertFalse(shared.isRecycled)

        // Exception inside block still recycles the fresh uncached bitmap, leaving shared intact.
        var thrownBitmap: Bitmap? = null
        try {
            repo.withUncachedConditionBitmap(name, 32, 32) { bmp ->
                thrownBitmap = bmp
                throw IllegalStateException("boom")
            }
        } catch (_: IllegalStateException) {
            // expected
        }
        assertTrue(thrownBitmap!!.isRecycled)
        assertFalse("shared UI bitmap must NEVER be recycled", shared.isRecycled)

        // Cancellation inside block also recycles the fresh uncached bitmap.
        var cancelledBitmap: Bitmap? = null
        try {
            repo.withUncachedConditionBitmap(name, 32, 32) { bmp ->
                cancelledBitmap = bmp
                throw CancellationException("cancelled")
            }
        } catch (_: CancellationException) {
            // expected
        }
        assertTrue(cancelledBitmap!!.isRecycled)
        assertFalse(shared.isRecycled)
    }

    @Test
    fun uncachedLoadReturnsNullForMissingFileAndSurvivesConcurrentDelete() = runBlocking {
        val dir = tempFolder.newFolder("concurrent")
        val name = writePng(dir, "Condition_race.png")
        val cache = BitmapLRUCache()
        val repo = BitmapRepositoryImpl(cache, ConditionBitmapsDataSource(Dispatchers.IO, dir))

        assertNull(repo.withUncachedConditionBitmap("missing.png", 16, 16) { it.width })

        coroutineScope {
            val loader = async(Dispatchers.IO) {
                repo.withUncachedConditionBitmap(name, 32, 32) { bmp -> bmp.width }
            }
            val deleter = async(Dispatchers.IO) {
                repo.deleteImageConditionBitmaps(listOf(name))
            }
            val loaded = loader.await()
            deleter.await()
            // Serialized by mutex: either loaded cleanly before delete, or returned null after delete.
            assertTrue(loaded == null || loaded == 32)
        }
        assertEquals(0, cache.size())
    }

    @Test
    fun trimIdleUiCacheIsOptInAndCapsIdleSize() {
        val cache = BitmapLRUCache()
        val defaultIdleKb = cache.getIdleCacheSizeKb()
        assertEquals(defaultIdleKb, cache.maxSize())

        cache.setTrimIdleUiCache(true)
        cache.resetSize()
        val trimmedKb = cache.getIdleCacheSizeKb()
        assertTrue("trimmed idle cap ($trimmedKb KiB) must be <= 8 MiB", trimmedKb <= 8 * 1024)
        assertTrue("trimmed idle cap ($trimmedKb KiB) must be <= default ($defaultIdleKb KiB)", trimmedKb <= defaultIdleKb)

        cache.setTrimIdleUiCache(false)
        cache.resetSize()
        assertEquals(defaultIdleKb, cache.maxSize())
    }
}
