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
}

/** The minimum detection quality for the algorithm. */
const val DETECTION_QUALITY_MIN = 400L