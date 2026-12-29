/*
 * Copyright (C) 2026 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.detection

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.annotation.ColorInt

/**
 * Detects bitmaps within other bitmaps for conditions detection on the screen.
 * All calls should be made on the same thread.
 */
interface ImageDetector : AutoCloseable {

    /** Initialize the detector. Must be called on the same thread as the detection. */
    fun init()


    /**
     * Loads the text detection models for the detector.
     *
     * @param detectionModelPath Path on the filesystem to the detection model folder. Must contain det.ncnn.bin &
     * det.ncnn.param files
     * @param recognitionModels Map of recognition model identifier to their path on the filesystem. Identifier will be
     * used to specify the model to use when detecting with [detectText]. Each model folder must contain rec.ncnn.bin,
     * rec.ncnn.param and dict.txt files.
     */
    fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean

    /**
     * Set the bitmap for the screen.
     * All following calls to [detectImage] methods will be verified against this bitmap.
     *
     * @param screenBitmap the content of the screen as a bitmap.
     */
    fun setScreenBitmap(screenBitmap: Bitmap, metadata: String)

    /**
     * Optional dirty-tile metadata matching the next or active [setScreenBitmap] frame.
     * Zero-copy borrowed frames compute this directly inside native code without extra copies.
     */
    fun setScreenTileGrid(
        frameGen: Long,
        epoch: Long,
        width: Int,
        height: Int,
        gridW: Int,
        gridH: Int,
        frameMaxVersion: Long,
        rowMaxVersion: LongArray,
        tileVersion: LongArray,
    ) {}

    /** Clears any active dirty-tile metadata so subsequent detections fall back to full matching. */
    fun clearScreenTileGrid() {}

    /**
     * Experiment: bind a direct RGBA_8888 ImageReader plane buffer without copying into a Bitmap.
     * Caller must invoke [clearScreenImage] in `finally` before closing the underlying Image.
     */
    fun setScreenBuffer(
        buffer: java.nio.ByteBuffer,
        offset: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        metadata: String,
    ): Boolean = false

    /** Clears a non-owning direct-buffer binding before its backing Image is closed. */
    fun clearScreenImage() {}

    /** Register a template cache key once and receive a compact integer handle for batch calls. */
    fun registerTemplateKey(cacheKey: String, expectedWidth: Int, expectedHeight: Int): Int = -1

    /** Clear registered batch template key handles. */
    fun clearTemplateKeys() {}

    /** Register a text query once and receive a compact integer handle for batch calls. */
    fun registerTextQuery(conditionText: String, recognitionModelId: String): Int = -1

    /** Clear registered batch text query handles. */
    fun clearTextQueries() {}

    /**
     * Evaluate a flat primitive batch of IMAGE (cached), COLOR, NUMBER, and TEXT (registered)
     * conditions in one JNI call.
     * Returns the number of slots inspected (including short-circuit, FLAG_STOP_AFTER_EVAL,
     * or CACHE_MISS stop).
     */
    fun evaluateConditionsBatch(op: Int, descriptors: IntArray, count: Int, outResults: DoubleArray): Int = 0

    /**
     * Detect if the bitmap is at a specific position in the current screen bitmap.
     * [setScreenBitmap] must have been called first with the content of the screen.
     *
     * @param conditionBitmap the condition to detect in the screen.
     * @param conditionWidth the expected width of the condition at detection time.
     * @param conditionHeight the expected height of the condition at detection time.
     * @param detectionArea the position on the screen where the condition should be detected.
     * @param threshold the allowed error threshold allowed for the condition.
     *
     * @return the results of the detection.
     */
    fun detectImage(
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult

    /**
     * Detect if the average color of the provided area match the condition color.
     * [setScreenBitmap] must have been called first with the content of the screen.
     *
     * @param conditionColor the color to detect.
     * @param detectionArea the area of the detected color.
     * @param threshold the allowed error threshold allowed for the condition.
     *
     * @return the results of the detection.
     */
    fun detectColor(
        @ColorInt conditionColor: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult

    /**
     * Detect if a text is visible the provided area.
     * [setScreenBitmap] must have been called first with the content of the screen.
     *
     * @param conditionText the text to detect.
     * @param recognitionModelId the identifier of the model to use, as specified during [loadTextDetectionModels] call.
     * @param detectionArea the area to search for the text.
     * @param threshold the allowed error threshold allowed for the condition.
     *
     * @return the results of the detection.
     */
    fun detectText(
        conditionText: String,
        recognitionModelId: String,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult

    /**
     * Detect if a number is visible in the provided area.
     * [setScreenBitmap] must have been called first with the content of the screen.
     *
     * @param detectionArea the area to search for the number.
     * @param threshold the allowed error threshold allowed for the condition.
     *
     * @return the numeric value detected, or Double.MIN_VALUE if none.
     */
    fun detectNumber(
        detectionArea: Rect,
        threshold: Int,
        numberFormatType: NumberFormatType = NumberFormatType.AUTO,
    ): DetectionResult

    /** Release the resources of the screen image set with [setScreenBitmap]. */
    fun releaseScreenBitmap(screenBitmap: Bitmap)

    /** True if this detector supports caching preprocessed condition templates natively. */
    fun supportsPreparedTemplateCache(): Boolean = false

    /** Set the maximum byte budget for the native prepared-template cache. */
    fun setTemplateCacheMaxBytes(maxBytes: Long) {}

    /** Evict all entries from the native prepared-template cache. */
    fun clearPreparedTemplates() {}

    /**
     * Opt-in textured-template search mode:
     * - 0: Disabled (baseline OpenCV matching, default)
     * - 1: ExactIntegral (provably exact zero-downsampling shared-integral search)
     * - 2: FastPyramid4Tier (opt-in 8x->4x->2x->exact-1x register-tiled pyramid with verified fallback)
     */
    fun setSharedTexturedMode(mode: Int) {}

    /** Returns the active opt-in textured-template search mode (0, 1, or 2). */
    fun getSharedTexturedMode(): Int = 0

    /** Returns the path code executed by the most recent textured template match (for diagnostics/tests). */
    fun getLastSharedTexturedPathUsed(): Int = 0

    /**
     * Try detecting a previously prepared template by [cacheKey].
     * Returns `null` on cache miss so the caller can load the bitmap and call [prepareAndDetectImage].
     */
    fun detectPreparedImage(
        cacheKey: String,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult? = null

    /**
     * Preprocess [conditionBitmap] using the exact native pipeline, cache it under [cacheKey] if it fits the
     * configured budget, and run template matching against the current screen image.
     */
    fun prepareAndDetectImage(
        cacheKey: String,
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult = detectImage(conditionBitmap, conditionWidth, conditionHeight, detectionArea, threshold)

    /** Configure independent experimental OCR runtime flags (0 = original baseline path). */
    fun setOcrRuntimeFlags(flags: Int) {}

    /** Reset native OCR instrumentation counters. */
    fun resetOcrRuntimeStats() {}

    /** Read native OCR instrumentation counters (length = [OcrRuntimeStats.SLOT_COUNT]). */
    fun getOcrRuntimeStats(): LongArray = LongArray(OcrRuntimeStats.SLOT_COUNT)

    /** Clear all native OCR caches (shared digest LRU, crop LRU, adaptive HUD glyph bank). */
    fun clearOcrCaches() {}

    /**
     * Execute a batch of text/number OCR queries against the current screen image.
     * Deduplicates identical-pixel ROIs, optionally runs DBNet-Atlas, SVTR dynamic-width / packing,
     * and the teacher-bootstrapped adaptive HUD glyph bank.
     */
    fun detectTextBatch(queries: List<OcrBatchQuery>): List<DetectionResult> =
        queries.map { q ->
            if (q.isNumber) detectNumber(q.detectionArea, q.threshold, q.numberFormatType)
            else detectText(q.text, q.recognitionModelId, q.detectionArea, q.threshold)
        }

    /** Opt-in sustained-performance native controls (default off / no-op). */
    fun setSustainedModeEnabled(enabled: Boolean) {}

    /** Apply dynamic OpenCV and ncnn OpenMP thread budgets safely (never mutates ncnn::Net::opt post-load). */
    fun applySustainedThreadBudget(openCvThreads: Int, ncnnOmpThreads: Int) {}

    /** Trim native scratch/image/ncnn tensor allocator pools on Android memory pressure. */
    fun trimSustainedNativePools(targetBytes: Long, clearCaches: Boolean = false) {}

    /** Read live native arena, pool, and thread counters (10 slots). */
    fun getSustainedNativeStats(): LongArray = LongArray(10)
}

/** Independent OCR runtime feature flags matching native `OcrRuntimeFlags`. Default 0 = baseline. */
object OcrRuntimeFlags {
    const val NONE: Int = 0
    const val EXACT_SHARED_CACHE: Int = 1 shl 0
    const val EXACT_FUZZY_MATCHER: Int = 1 shl 1
    const val NCNN_TUNING: Int = 1 shl 2
    const val FLAT_ROI_SKIP: Int = 1 shl 3
    const val DIRECT_PLANE_PREPROCESS: Int = 1 shl 4
    const val FAST_POSTPROC: Int = 1 shl 5
    const val DBNET_ATLAS: Int = 1 shl 6
    const val SVTR_DYNAMIC_WIDTH: Int = 1 shl 7
    const val SVTR_PACK: Int = 1 shl 8
    const val ADAPTIVE_HUD_GLYPH_BANK: Int = 1 shl 9
}

data class OcrBatchQuery(
    val isNumber: Boolean,
    val text: String,
    val recognitionModelId: String,
    val detectionArea: Rect,
    val threshold: Int,
    val numberFormatType: NumberFormatType = NumberFormatType.AUTO,
)

data class OcrRuntimeStats(
    val queriesTotal: Long = 0,
    val sharedCacheHits: Long = 0,
    val flatRoiSkips: Long = 0,
    val hudBankHits: Long = 0,
    val hudBankFallbacks: Long = 0,
    val hudBankTeacherLearns: Long = 0,
    val dbnetCalls: Long = 0,
    val dbnetAtlasBatches: Long = 0,
    val dbnetAtlasFallbacks: Long = 0,
    val svtrCalls: Long = 0,
    val svtrDynamicWidthCalls: Long = 0,
    val svtrPackedBatches: Long = 0,
    val svtrPackedFallbacks: Long = 0,
    val batchDedupHits: Long = 0,
) {
    companion object {
        const val SLOT_COUNT = 14
        fun fromLongArray(raw: LongArray): OcrRuntimeStats = OcrRuntimeStats(
            queriesTotal = raw.getOrElse(0) { 0 },
            sharedCacheHits = raw.getOrElse(1) { 0 },
            flatRoiSkips = raw.getOrElse(2) { 0 },
            hudBankHits = raw.getOrElse(3) { 0 },
            hudBankFallbacks = raw.getOrElse(4) { 0 },
            hudBankTeacherLearns = raw.getOrElse(5) { 0 },
            dbnetCalls = raw.getOrElse(6) { 0 },
            dbnetAtlasBatches = raw.getOrElse(7) { 0 },
            dbnetAtlasFallbacks = raw.getOrElse(8) { 0 },
            svtrCalls = raw.getOrElse(9) { 0 },
            svtrDynamicWidthCalls = raw.getOrElse(10) { 0 },
            svtrPackedBatches = raw.getOrElse(11) { 0 },
            svtrPackedFallbacks = raw.getOrElse(12) { 0 },
            batchDedupHits = raw.getOrElse(13) { 0 },
        )
    }
}

/** The minimum detection quality for the algorithm. */
const val DETECTION_QUALITY_MIN = 400L