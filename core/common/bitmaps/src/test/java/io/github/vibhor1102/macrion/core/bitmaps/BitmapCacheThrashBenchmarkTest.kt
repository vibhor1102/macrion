package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime

/**
 * Deterministic measurement harness for the 24-condition bitmap cache working set
 * on a 1080x2400 display at detectionQuality=1400 (scale ratio 0.5833 -> target 233x233).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class BitmapCacheThrashBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun measureRepresentativeWorkload() = runBlocking {
        val dir = tempFolder.newFolder("conditions")
        val conditionCount = 24
        val sourceW = 400
        val sourceH = 400
        val targetW = 233
        val targetH = 233
        val scaledScreenW = 630
        val scaledScreenH = 1400
        val steadyFrames = 6

        // Write 24 distinct realistic non-uniform PNGs to disk.
        val paths = (1..conditionCount).map { idx ->
            val name = "Condition_$idx.png"
            val file = File(dir, name)
            val bmp = Bitmap.createBitmap(sourceW, sourceH, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(sourceW * sourceH) { p ->
                val x = p % sourceW
                val y = p / sourceW
                Color.argb(255, (x + idx * 11) and 0xFF, (y + idx * 7) and 0xFF, ((x xor y) + idx * 19) and 0xFF)
            }
            bmp.setPixels(pixels, 0, sourceW, 0, 0, sourceW, sourceH)
            FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
            name
        }

        val dataSource = ConditionBitmapsDataSource(Dispatchers.IO, dir)
        val screenBytes2x = 2L * scaledScreenW * scaledScreenH * 4L

        // Verify actual decoded dimensions on disk.
        val probe = dataSource.loadBitmap(paths.first(), targetW, targetH)!!
        val actualW = probe.width
        val actualH = probe.height
        val actualBytesEach = probe.byteCount.toLong()
        probe.recycle()

        println(
            "WORKLOAD: count=$conditionCount source=${sourceW}x${sourceH} target=${targetW}x${targetH} " +
                "actualDecoded=${actualW}x${actualH} actualEachKB=${actualBytesEach / 1024} " +
                "targetEachKB=${(targetW.toLong() * targetH * 4L) / 1024} " +
                "screen2xKB=${screenBytes2x / 1024}"
        )

        suspend fun runScenario(label: String, requiredBytes: Long, overrideMaxKb: Int? = null): Triple<Int, Int, Double> {
            val cache = BitmapLRUCache()
            val repo = BitmapRepositoryImpl(cache, dataSource)
            repo.clearCache()
            if (overrideMaxKb != null) {
                cache.resize(overrideMaxKb)
            } else {
                repo.resizeCacheForDetection(requiredBytes)
            }
            // Hold one recorder frame in cache as DetectorEngine does.
            repo.getDisplayRecorderBitmap(scaledScreenW, scaledScreenH)

            // Warm-up pass (frame 0). Access recorder bitmap every frame as DetectorEngine does.
            val warmupNs = measureNanoTime {
                repo.getDisplayRecorderBitmap(scaledScreenW, scaledScreenH)
                for (p in paths) {
                    checkNotNull(repo.getImageConditionBitmap(p, targetW, targetH))
                }
            }
            val hitsAfterWarmup = cache.hitCount()
            val missesAfterWarmup = cache.missCount()

            // Steady-state frames.
            val frameTimesMs = mutableListOf<Double>()
            for (f in 1..steadyFrames) {
                val ns = measureNanoTime {
                    repo.getDisplayRecorderBitmap(scaledScreenW, scaledScreenH)
                    for (p in paths) {
                        checkNotNull(repo.getImageConditionBitmap(p, targetW, targetH))
                    }
                }
                frameTimesMs += ns / 1_000_000.0
            }
            val steadyHits = cache.hitCount() - hitsAfterWarmup
            val steadyMisses = cache.missCount() - missesAfterWarmup
            val avgMs = frameTimesMs.average()
            println(
                "RESULT[$label]: maxCacheKB=${cache.maxSize()} usedKB=${cache.size()} " +
                    "warmupMs=${"%.2f".format(warmupNs / 1_000_000.0)} " +
                    "steadyAvgMs=${"%.2f".format(avgMs)} " +
                    "steadyFrameMs=${frameTimesMs.joinToString(",") { "%.2f".format(it) }} " +
                    "steadyHits=$steadyHits steadyMisses=$steadyMisses"
            )
            repo.clearCache()
            return@runScenario Triple(steadyHits, steadyMisses, avgMs)
        }

        // 1. Old (scaled-target) budget — expected to thrash.
        val oldTargetBytes = conditionCount.toLong() * targetW * targetH * 4L + screenBytes2x
        val (oldHits, oldMisses, oldAvgMs) = runScenario("target_budget_old", oldTargetBytes)
        assertEquals(0, oldHits)
        assertTrue("Expected thrashing misses for old target budget", oldMisses > 0)

        // 2. Actual sampled budget (using production estimateDecodedConditionBitmapBytes + per-entry KiB rounding).
        val sampledBytesEach = ((estimateDecodedConditionBitmapBytes(sourceW, sourceH, targetW, targetH) + 1023L) / 1024L) * 1024L
        val screen2xRounded = 2L * (((scaledScreenW.toLong() * scaledScreenH * 4L) + 1023L) / 1024L) * 1024L
        val newSampledBytes = conditionCount.toLong() * sampledBytesEach + screen2xRounded
        val (newHits, newMisses, newAvgMs) = runScenario("sampled_budget_new", newSampledBytes)
        val expectedSteadyLookups = (conditionCount + 1) * steadyFrames
        assertEquals(expectedSteadyLookups, newHits)
        assertEquals(0, newMisses)
        // Wall-clock ratio check is opt-in so slow CI/laptop runners do not flake; hit/miss invariants always run.
        if (System.getenv("MACRION_RUN_BENCHMARKS") == "true") {
            assertTrue("Aligned cache (${newAvgMs}ms) should be dramatically faster than thrashing (${oldAvgMs}ms)", newAvgMs < oldAvgMs / 10.0)
        }

        // 3. Cache-constrained older-device case (16 MB cap < 18.9 MB actual working set).
        val (constrainedHits, constrainedMisses, _) = runScenario("constrained_16mb_cap", newSampledBytes, overrideMaxKb = 16 * 1024)
        assertEquals(0, constrainedHits)
        assertTrue("Expected thrashing under 16MB cap when actual working set exceeds cap", constrainedMisses > 0)
    }
}
