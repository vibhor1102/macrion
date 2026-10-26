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
import android.graphics.Point
import android.graphics.Rect
import androidx.annotation.ColorInt

/**
 * Detects bitmaps within other bitmaps for conditions detection on the screen.
 * All calls should be made on the same thread.
 */
interface ImageDetector : AutoCloseable {

    /** Initialize the detector. Must be called on the same thread as the detection. */
    fun init()

    /** Final native canvas after rotating scaled pixels; no bitmap or screen capture is needed. */
    fun rotatedTemplateSize(width: Int, height: Int, rotation: Double): Point =
        throw UnsupportedOperationException("Rotated template inspection is unavailable")


    /**
     * Loads the text detection models for the detector.
     * Replace the OCR pipeline only after every requested model loads successfully.
     * A false result or model-load exception preserves any previously working pipeline.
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
     * Scored image search, color-preserving by default. All methods report
     * higher-is-better scores; SQDIFF uses (1 - normalized distance)^3.
     * Optional HSV verification is independent of method and grayscale.
     * A mask is scaled to the already-validated template dimensions; its own
     * preprocessing applies first. RGB-black excludes every matching channel
     * and HSV sample regardless of mask alpha. Empty selections are errors.
     * Threshold 0 disables binary preprocessing; positive values through 255
     * apply to template channels after sizing/grayscale, never to the screen.
     * Optional HSV verification continues using original template colors.
     * conditionWidth/Height specify the pre-rotation size. Rotation is radians,
     * positive counterclockwise; returned bounds include its native canvas.
     */
    fun findImages(
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        similarity: Double,
        colorTolerance: Double?,
        limit: Int,
        method: ImageMatchMethod = ImageMatchMethod.CCOEFF,
        grayscale: Boolean = false,
        mask: ImageMatchMask? = null,
        threshold: Double = 0.0,
        rotation: Double = 0.0,
    ): List<DetectionResult> = throw UnsupportedOperationException("Scored image search is unavailable")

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

    /** Recognize text without an expected string, preserving individual blocks and their positions. */
    fun readText(recognitionModelId: String, detectionArea: Rect): List<OcrTextBlock> =
        throw UnsupportedOperationException("Raw text reading is unavailable")

    /** Scale only the OCR input; returned block/word positions still use the original screenshot. */
    fun readText(recognitionModelId: String, detectionArea: Rect, inputScale: Double): List<OcrTextBlock> {
        require(inputScale == 1.0) { "Scaled text reading is unavailable" }
        return readText(recognitionModelId, detectionArea)
    }

    /**
     * Detect if a number is visible in the provided area.
     * [setScreenBitmap] must have been called first with the content of the screen.
     *
     * @param detectionArea the area to search for the number.
     * @param threshold the allowed error threshold allowed for the condition.
     *
     * @return a positive result with its numeric value, including zero, or an undetected result.
     * Ambiguous Auto separators, malformed grouping and nonfinite values are not detections.
     */
    fun detectNumber(
        detectionArea: Rect,
        threshold: Int,
        numberFormatType: NumberFormatType = NumberFormatType.AUTO,
    ): DetectionResult

    /** Release the resources of the screen image set with [setScreenBitmap]. */
    fun releaseScreenBitmap(screenBitmap: Bitmap)
}

/** The minimum detection quality for the algorithm. */
const val DETECTION_QUALITY_MIN = 400L
