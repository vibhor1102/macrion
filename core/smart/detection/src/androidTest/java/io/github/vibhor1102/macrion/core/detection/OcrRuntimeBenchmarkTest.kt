/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import io.github.vibhor1102.macrion.core.detection.utils.extractTestOcrModels
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.ceil

/**
 * Side-by-side instrumented Android OCR runtime benchmark comparing the original baseline path
 * against every independently opt-in experimental mode on Macrion's real local ncnn models
 * (`det.ncnn` and `latin/rec.ncnn`) using real PNG fixtures and dynamic multi-ROI HUD frames.
 *
 * Emits structured logcat rows under tag `OcrRuntimeBench`:
 *   mode, coldMs, warmMeanMs, warmP50Ms, warmP95Ms, agreementPct,
 *   dbnetCalls, atlasBatches, atlasFallbacks, svtrCalls, dynamicCalls, packedBatches, packedFallbacks,
 *   cacheHits, dedupHits, flatSkips, hudHits, hudFallbacks, hudLearns,
 *   javaHeapDeltaKb, nativeHeapDeltaKb
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class OcrRuntimeBenchmarkTest {

    private companion object {
        const val TAG = "OcrRuntimeBench"
        const val WARM_ITERS = 5
        const val DYNAMIC_FRAMES = 20
    }

    private lateinit var context: Context
    private lateinit var detector: ImageDetector
    private lateinit var latinModelId: String

    private data class ModeSpec(val name: String, val flags: Int)

    private val modes = listOf(
        ModeSpec("baseline", OcrRuntimeFlags.NONE),
        ModeSpec(
            "exact_opt",
            OcrRuntimeFlags.EXACT_SHARED_CACHE or OcrRuntimeFlags.EXACT_FUZZY_MATCHER,
        ),
        ModeSpec(
            "direct_fastpp_tuned",
            OcrRuntimeFlags.NCNN_TUNING or
                OcrRuntimeFlags.DIRECT_PLANE_PREPROCESS or
                OcrRuntimeFlags.FAST_POSTPROC or
                OcrRuntimeFlags.FLAT_ROI_SKIP,
        ),
        ModeSpec("svtr_dynamic_width", OcrRuntimeFlags.SVTR_DYNAMIC_WIDTH),
        ModeSpec("dbnet_atlas", OcrRuntimeFlags.DBNET_ATLAS),
        ModeSpec("svtr_pack", OcrRuntimeFlags.SVTR_PACK),
        ModeSpec("hud_glyph_bank", OcrRuntimeFlags.ADAPTIVE_HUD_GLYPH_BANK),
        ModeSpec(
            "combined_nextgen",
            OcrRuntimeFlags.EXACT_SHARED_CACHE or
                OcrRuntimeFlags.EXACT_FUZZY_MATCHER or
                OcrRuntimeFlags.NCNN_TUNING or
                OcrRuntimeFlags.DIRECT_PLANE_PREPROCESS or
                OcrRuntimeFlags.FAST_POSTPROC or
                OcrRuntimeFlags.FLAT_ROI_SKIP or
                OcrRuntimeFlags.DBNET_ATLAS or
                OcrRuntimeFlags.SVTR_DYNAMIC_WIDTH or
                OcrRuntimeFlags.ADAPTIVE_HUD_GLYPH_BANK,
        ),
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        detector = NativeDetector.newInstance()
            ?: error("Failed to load native smartautoclicker library")
        detector.init()
        val (detectModelPath, recognitionModels) = context.extractTestOcrModels()
        latinModelId = recognitionModels.keys.first()
        assertTrue(
            "Failed to load local OCR models",
            detector.loadTextDetectionModels(detectModelPath, recognitionModels),
        )
    }

    @After
    fun tearDown() {
        detector.close()
    }

    @Test
    fun benchmarkRealFixturesMultiRoiSideBySide() {
        val fixture = loadFixture("01_sizes_weights_fonts.png")
        try {
            val queries = listOf(
                OcrBatchQuery(false, "Play Round 18px START", latinModelId, Rect(36, 230, 320, 270), 75),
                OcrBatchQuery(false, "Play Round 24px START", latinModelId, Rect(36, 265, 370, 315), 80),
                OcrBatchQuery(false, "Play Round 44px START", latinModelId, Rect(36, 365, 600, 440), 85),
                // Duplicate ROI query to measure intra-batch deduplication / shared results
                OcrBatchQuery(false, "Play Round 24px START", latinModelId, Rect(36, 265, 370, 315), 80),
                OcrBatchQuery(false, "Serif Regular: Chapter IV - Victory", latinModelId, Rect(27, 869, 918, 939), 90),
                OcrBatchQuery(false, "Thin Condensed: Collect 250 Coins", latinModelId, Rect(36, 700, 520, 754), 80),
            )

            Log.i(TAG, "=== REAL FIXTURE MULTI-ROI BENCHMARK (6 queries, 1 duplicate) ===")
            var baselineResults: List<DetectionResult>? = null

            for (mode in modes) {
                detector.clearOcrCaches()
                detector.setOcrRuntimeFlags(mode.flags)
                detector.resetOcrRuntimeStats()

                val javaBefore = usedJavaHeapKb()
                val nativeBefore = Debug.getNativeHeapAllocatedSize() / 1024L

                // Cold pass
                detector.setScreenBitmap(fixture, "bench_fixture_cold")
                val coldStart = SystemClock.elapsedRealtimeNanos()
                val coldRes = detector.detectTextBatch(queries)
                val coldMs = (SystemClock.elapsedRealtimeNanos() - coldStart) / 1e6
                detector.releaseScreenBitmap(fixture)

                if (baselineResults == null) {
                    baselineResults = coldRes
                }

                // Warm passes
                val warmSamples = DoubleArray(WARM_ITERS)
                for (i in 0 until WARM_ITERS) {
                    detector.setScreenBitmap(fixture, "bench_fixture_warm_$i")
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    detector.detectTextBatch(queries)
                    warmSamples[i] = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
                    detector.releaseScreenBitmap(fixture)
                }

                val javaDelta = usedJavaHeapKb() - javaBefore
                val nativeDelta = (Debug.getNativeHeapAllocatedSize() / 1024L) - nativeBefore
                val stats = OcrRuntimeStats.fromLongArray(detector.getOcrRuntimeStats())
                val agree = agreementPercent(baselineResults, coldRes)
                logRow("fixture", mode.name, coldMs, warmSamples, agree, stats, javaDelta, nativeDelta)
            }
        } finally {
            fixture.recycle()
        }
    }

    @Test
    fun benchmarkDynamicChangingHudNumbersSideBySide() {
        val frames = List(DYNAMIC_FRAMES) { idx -> renderDynamicHudFrame(10000 + idx * 37, 800 - idx * 3, idx) }
        val queries = listOf(
            OcrBatchQuery(true, "", latinModelId, Rect(24, 24, 260, 88), 80),
            OcrBatchQuery(true, "", latinModelId, Rect(24, 108, 260, 172), 80),
            OcrBatchQuery(false, "READY", latinModelId, Rect(24, 192, 220, 256), 80),
        )
        try {
            Log.i(TAG, "=== DYNAMIC CHANGING HUD BENCHMARK ($DYNAMIC_FRAMES unique frames x 3 ROIs) ===")
            var baselineAll: List<List<DetectionResult>>? = null

            for (mode in modes) {
                detector.clearOcrCaches()
                detector.setOcrRuntimeFlags(mode.flags)
                detector.resetOcrRuntimeStats()

                val javaBefore = usedJavaHeapKb()
                val nativeBefore = Debug.getNativeHeapAllocatedSize() / 1024L
                val perFrameMs = DoubleArray(frames.size)
                val outputs = ArrayList<List<DetectionResult>>(frames.size)

                for (i in frames.indices) {
                    val bmp = frames[i]
                    detector.setScreenBitmap(bmp, "dyn_$i")
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    val res = detector.detectTextBatch(queries)
                    perFrameMs[i] = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
                    detector.releaseScreenBitmap(bmp)
                    outputs.add(res)
                }

                if (baselineAll == null) baselineAll = outputs
                val flatBase = baselineAll.flatten()
                val flatCur = outputs.flatten()
                val agree = agreementPercent(flatBase, flatCur)
                val javaDelta = usedJavaHeapKb() - javaBefore
                val nativeDelta = (Debug.getNativeHeapAllocatedSize() / 1024L) - nativeBefore
                val stats = OcrRuntimeStats.fromLongArray(detector.getOcrRuntimeStats())
                val warmOnly = if (perFrameMs.size > 2) perFrameMs.copyOfRange(2, perFrameMs.size) else perFrameMs
                logRow("dynamic", mode.name, perFrameMs.first(), warmOnly, agree, stats, javaDelta, nativeDelta)
            }
        } finally {
            frames.forEach { it.recycle() }
        }
    }

    private fun renderDynamicHudFrame(score: Int, hp: Int, tick: Int): Bitmap {
        val bmp = Bitmap.createBitmap(540, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(18, 22, 34))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(245, 245, 245)
            textSize = 36f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        canvas.drawText(score.toString(), 40f, 68f, paint)
        canvas.drawText(hp.toString(), 40f, 152f, paint)
        canvas.drawText(if (tick % 4 == 0) "WAIT" else "READY", 40f, 236f, paint)
        return bmp
    }

    private fun loadFixture(name: String): Bitmap {
        val opts = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return context.assets.open("fixtures/$name").use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
                ?: error("Failed to decode fixture $name")
        }
    }

    private fun agreementPercent(base: List<DetectionResult>, cur: List<DetectionResult>): Double {
        if (base.isEmpty()) return 100.0
        var matches = 0
        val n = minOf(base.size, cur.size)
        for (i in 0 until n) {
            val b = base[i]
            val c = cur[i]
            val numOk = if (b.numberDetected == null && c.numberDetected == null) {
                true
            } else if (b.numberDetected != null && c.numberDetected != null) {
                kotlin.math.abs(b.numberDetected - c.numberDetected) < 1e-3
            } else {
                false
            }
            if (b.isDetected == c.isDetected && numOk) matches++
        }
        return (100.0 * matches) / base.size
    }

    private fun usedJavaHeapKb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / 1024L
    }

    private fun percentile(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun logRow(
        suite: String,
        mode: String,
        coldMs: Double,
        warmSamples: DoubleArray,
        agreementPct: Double,
        s: OcrRuntimeStats,
        javaDeltaKb: Long,
        nativeDeltaKb: Long,
    ) {
        val sorted = warmSamples.sortedArray()
        val mean = if (sorted.isNotEmpty()) sorted.average() else 0.0
        val p50 = percentile(sorted, 0.50)
        val p95 = percentile(sorted, 0.95)
        Log.i(
            TAG,
            "suite=$suite mode=$mode coldMs=${"%.2f".format(coldMs)} " +
                "warmMeanMs=${"%.2f".format(mean)} p50Ms=${"%.2f".format(p50)} p95Ms=${"%.2f".format(p95)} " +
                "agree=${"%.1f".format(agreementPct)}% " +
                "dbnet=${s.dbnetCalls} atlasBatches=${s.dbnetAtlasBatches} atlasFb=${s.dbnetAtlasFallbacks} " +
                "svtr=${s.svtrCalls} dynSvtr=${s.svtrDynamicWidthCalls} packBatches=${s.svtrPackedBatches} packFb=${s.svtrPackedFallbacks} " +
                "cacheHits=${s.sharedCacheHits} dedupHits=${s.batchDedupHits} flatSkips=${s.flatRoiSkips} " +
                "hudHits=${s.hudBankHits} hudFb=${s.hudBankFallbacks} hudLearns=${s.hudBankTeacherLearns} " +
                "javaDeltaKb=$javaDeltaKb nativeDeltaKb=$nativeDeltaKb",
        )
    }
}
