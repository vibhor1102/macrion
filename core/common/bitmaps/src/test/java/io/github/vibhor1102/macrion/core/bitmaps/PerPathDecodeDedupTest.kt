package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PerPathDecodeDedupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun differentKeysDecodeConcurrently() = runBlocking {
        val dir = tempFolder.newFolder("concurrent")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val entered = AtomicInteger(0)
        val allEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val repo = BitmapRepositoryImpl(BitmapLRUCache(), dataSource, maxConcurrentDecodes = 4) { path, w, h ->
            if (entered.incrementAndGet() == 4) allEntered.complete(Unit)
            release.await()
            Bitmap.createBitmap(w.coerceAtLeast(1), h.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        }

        withTimeout(5_000) {
            val jobs = (1..4).map { idx ->
                async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_$idx.png", 32, 32) }
            }
            // Would deadlock under a single global decode mutex.
            allEntered.await()
            release.complete(Unit)
            val results = jobs.awaitAll()
            assertEquals(4, results.count { it != null })
        }
    }

    @Test
    fun sameKeyDecodesExactlyOnceAcrossConcurrentCallers() = runBlocking {
        val dir = tempFolder.newFolder("coalesce")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val decodeCalls = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val expected = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)

        val repo = BitmapRepositoryImpl(BitmapLRUCache(), dataSource, maxConcurrentDecodes = 4) { _, _, _ ->
            decodeCalls.incrementAndGet()
            started.complete(Unit)
            release.await()
            expected
        }

        withTimeout(5_000) {
            val jobs = (1..16).map {
                async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_1.png", 32, 32) }
            }
            started.await()
            release.complete(Unit)
            val results = jobs.awaitAll()
            assertEquals(1, decodeCalls.get())
            results.forEach { assertSame(expected, it) }
        }
    }

    @Test
    fun cancellingOneOfTwoWaitersDoesNotCancelSharedDecode() = runBlocking {
        val dir = tempFolder.newFolder("cancel-one")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val decodeCalls = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val expected = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)

        val repo = BitmapRepositoryImpl(BitmapLRUCache(), dataSource, maxConcurrentDecodes = 4) { _, _, _ ->
            decodeCalls.incrementAndGet()
            started.complete(Unit)
            release.await()
            expected
        }

        val waiter1 = async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_1.png", 24, 24) }
        val waiter2 = async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_1.png", 24, 24) }
        started.await()

        waiter1.cancel()
        waiter1.join()
        assertTrue(waiter1.isCancelled)

        release.complete(Unit)
        assertSame(expected, waiter2.await())
        assertEquals(1, decodeCalls.get())
    }

    @Test
    fun cancellingQueuedWaiterBeforePermitAcquisitionNeverStartsDecode() = runBlocking {
        val dir = tempFolder.newFolder("queued-cancel")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondInvoked = AtomicInteger(0)

        val repo = BitmapRepositoryImpl(BitmapLRUCache(), dataSource, maxConcurrentDecodes = 1) { path, w, h ->
            if (path == "Condition_1.png") {
                firstStarted.complete(Unit)
                releaseFirst.await()
            } else {
                secondInvoked.incrementAndGet()
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        val first = async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_1.png", 32, 32) }
        firstStarted.await()

        val queued = async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_2.png", 32, 32) }
        // Give the coroutine a brief moment to block on the single semaphore permit, then cancel.
        kotlinx.coroutines.delay(50)
        queued.cancel()
        queued.join()

        releaseFirst.complete(Unit)
        assertNotNull(first.await())
        assertEquals("Cancelled queued waiter must never enter decodeLoader", 0, secondInvoked.get())
        assertEquals(0L, repo.activeInFlightDecodeBytes)
    }

    @Test
    fun deletingOnePathMidDecodeDoesNotBlockOtherAndPreventsCaching() = runBlocking {
        val dir = tempFolder.newFolder("delete-race")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val fileA = File(dir, "Condition_A.png").apply { writeText("stub") }
        val aStarted = CompletableDeferred<Unit>()
        val aRelease = CompletableDeferred<Unit>()
        val bStarted = CompletableDeferred<Unit>()
        val cache = BitmapLRUCache()
        val repo = BitmapRepositoryImpl(cache, dataSource, maxConcurrentDecodes = 4) { path, w, h ->
            if (path == "Condition_A.png") {
                aStarted.complete(Unit)
                aRelease.await()
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            } else {
                bStarted.complete(Unit)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            }
        }

        val decodeA = async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_A.png", 16, 16) }
        aStarted.await()

        // Start deleting A (will wait for A's in-flight decode).
        val deleteA = launch(Dispatchers.IO) { repo.deleteImageConditionBitmaps(listOf("Condition_A.png")) }
        // B must complete immediately even while A is mid-decode and deleting.
        withTimeout(2_000) {
            assertNotNull(repo.getImageConditionBitmap("Condition_B.png", 16, 16))
        }
        assertTrue(bStarted.isCompleted)

        aRelease.complete(Unit)
        assertNull(decodeA.await())
        deleteA.join()
        assertFalse(fileA.exists())
        assertNull(cache.getImageConditionBitmap("Condition_A.png", 16, 16))
        assertNotNull(cache.getImageConditionBitmap("Condition_B.png", 16, 16))
    }

    @Test
    fun clearCachePreventsStaleInFlightDecodeFromRepopulatingCache() = runBlocking {
        val dir = tempFolder.newFolder("clear-race")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cache = BitmapLRUCache()

        val repo = BitmapRepositoryImpl(cache, dataSource, maxConcurrentDecodes = 4) { _, w, h ->
            started.complete(Unit)
            release.await()
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        val load = async(Dispatchers.IO) { repo.getImageConditionBitmap("Condition_1.png", 16, 16) }
        started.await()
        repo.clearCache()
        release.complete(Unit)
        assertNotNull(load.await())
        assertNull(cache.getImageConditionBitmap("Condition_1.png", 16, 16))
    }

    @Test
    fun memoryCapIsPreservedUnderConcurrentLoads() = runBlocking {
        val dir = tempFolder.newFolder("mem-cap")
        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val cache = BitmapLRUCache()
        val capBytes = 128L * 1024L // 128 KiB cap
        cache.resizeForWorkingSet(requiredBytes = capBytes, maxCacheBytes = capBytes)

        val repo = BitmapRepositoryImpl(cache, dataSource, maxConcurrentDecodes = 4) { _, w, h ->
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        // Each 128x128 ARGB_8888 bitmap is 64 KiB -> max 2 fit in 128 KiB.
        coroutineScope {
            (1..12).map { idx ->
                async(Dispatchers.IO) {
                    assertNotNull(repo.getImageConditionBitmap("Condition_$idx.png", 128, 128))
                }
            }.awaitAll()
        }
        assertTrue("Cache used ${cache.size()} KiB exceeding cap ${cache.maxSize()} KiB", cache.size() <= cache.maxSize())
    }

    @Test
    fun benchmarkConcurrentDistinctAndDuplicateColdDecodes() = runBlocking {
        val dir = tempFolder.newFolder("bench-pngs")
        val pngCount = 48
        val size = 512
        val paths = (1..pngCount).map { idx ->
            val name = "Condition_$idx.png"
            val file = File(dir, name)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size) { p ->
                val x = p % size
                val y = p / size
                Color.argb(255, (x * 3 + idx * 17) and 0xFF, (y * 5 + idx * 13) and 0xFF, ((x xor y) + idx * 29) and 0xFF)
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            FileOutputStream(file).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            bmp.recycle()
            name
        }

        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)

        // Baseline: single global mutex around cache miss + decode (matching 83bce70ba BitmapRepositoryImpl).
        suspend fun runBaseline(requests: List<String>): Triple<Double, Int, Int> {
            val cache = BitmapLRUCache()
            val mutex = Mutex()
            val decodes = AtomicInteger(0)
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val ns = measureNanoTime {
                coroutineScope {
                    requests.map { p ->
                        async(Dispatchers.IO) {
                            cache.getImageConditionBitmap(p, 256, 256) ?: mutex.withLock {
                                cache.getImageConditionBitmapOrDefault(p, 256, 256) {
                                    decodes.incrementAndGet()
                                    val now = active.incrementAndGet()
                                    peak.updateAndGet { max(it, now) }
                                    try {
                                        dataSource.loadBitmap(p, 256, 256)
                                    } finally {
                                        active.decrementAndGet()
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            cache.evictAll()
            return Triple(ns / 1_000_000.0, decodes.get(), peak.get())
        }

        suspend fun runDedup(requests: List<String>, maxConcurrent: Int): Triple<Double, Int, Int> {
            val cache = BitmapLRUCache()
            val decodes = AtomicInteger(0)
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val peakBytes = AtomicInteger(0)
            val repo = BitmapRepositoryImpl(cache, dataSource, maxConcurrentDecodes = maxConcurrent) { p, w, h ->
                decodes.incrementAndGet()
                val now = active.incrementAndGet()
                peak.updateAndGet { max(it, now) }
                // Track worst-case active ARGB_8888 bytes for requested target dimensions.
                peakBytes.updateAndGet { max(it, now * w * h * 4) }
                try {
                    dataSource.loadBitmap(p, w, h)
                } finally {
                    active.decrementAndGet()
                }
            }
            val ns = measureNanoTime {
                coroutineScope {
                    requests.map { p ->
                        async(Dispatchers.IO) {
                            assertNotNull(repo.getImageConditionBitmap(p, 256, 256))
                        }
                    }.awaitAll()
                }
            }
            assertEquals("Active in-flight decode bytes must return to 0", 0L, repo.activeInFlightDecodeBytes)
            assertTrue("Peak concurrency $peak exceeded bound $maxConcurrent", peak.get() <= maxConcurrent)
            repo.clearCache()
            return Triple(ns / 1_000_000.0, decodes.get(), peak.get())
        }

        // Warm OS file cache once so timings reflect CPU/locking rather than initial disk write flush.
        runBaseline(paths.take(4))

        val (baseDistinctMs, baseDistinctDecodes, baseDistinctPeak) = runBaseline(paths)
        val (bound2Ms, bound2Decodes, bound2Peak) = runDedup(paths, maxConcurrent = 2)
        val (bound4Ms, bound4Decodes, bound4Peak) = runDedup(paths, maxConcurrent = 4)
        val (unboundedMs, unboundedDecodes, unboundedPeak) = runDedup(paths, maxConcurrent = 48)

        val dupStorm = List(4) { paths.take(4) }.flatten()
        val (baseStormMs, baseStormDecodes, baseStormPeak) = runBaseline(dupStorm)
        val (newStormMs, newStormDecodes, newStormPeak) = runDedup(dupStorm, maxConcurrent = 4)

        val cores = Runtime.getRuntime().availableProcessors()
        val perDecodeKb = (256 * 256 * 4) / 1024
        println(
            "BITMAP_BENCH[distinct count=$pngCount size=${size}x$size cores=$cores]:\n" +
                "  serial(mutex):  ${"%.2f".format(baseDistinctMs)}ms decodes=$baseDistinctDecodes peak=$baseDistinctPeak estPeakInFlight=${baseDistinctPeak * perDecodeKb}KB\n" +
                "  bounded(max=2): ${"%.2f".format(bound2Ms)}ms decodes=$bound2Decodes peak=$bound2Peak estPeakInFlight=${bound2Peak * perDecodeKb}KB speedup=${"%.2f".format(baseDistinctMs / bound2Ms)}x\n" +
                "  bounded(max=4): ${"%.2f".format(bound4Ms)}ms decodes=$bound4Decodes peak=$bound4Peak estPeakInFlight=${bound4Peak * perDecodeKb}KB speedup=${"%.2f".format(baseDistinctMs / bound4Ms)}x\n" +
                "  unbounded(48):  ${"%.2f".format(unboundedMs)}ms decodes=$unboundedDecodes peak=$unboundedPeak estPeakInFlight=${unboundedPeak * perDecodeKb}KB speedup=${"%.2f".format(baseDistinctMs / unboundedMs)}x"
        )
        println(
            "BITMAP_BENCH[dup_storm reqs=${dupStorm.size} unique=4 cores=$cores]: " +
                "baseline=${"%.2f".format(baseStormMs)}ms decodes=$baseStormDecodes peak=$baseStormPeak | " +
                "bounded(4)=${"%.2f".format(newStormMs)}ms decodes=$newStormDecodes peak=$newStormPeak | " +
                "speedup=${"%.2f".format(baseStormMs / newStormMs)}x"
        )

        assertEquals(pngCount, bound4Decodes)
        assertEquals(pngCount, unboundedDecodes)
        assertEquals(4, newStormDecodes)
        assertEquals(1, baseDistinctPeak)
        assertTrue(bound2Peak <= 2)
        assertTrue(bound4Peak <= 4)
        if (cores > 1) {
            assertTrue("Expected concurrent decodes > 1 on $cores-core host, got $bound4Peak", bound4Peak > 1)
        }
    }
}
