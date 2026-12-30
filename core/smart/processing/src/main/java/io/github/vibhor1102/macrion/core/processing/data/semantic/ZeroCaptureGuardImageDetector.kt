package io.github.vibhor1102.macrion.core.processing.data.semantic

import android.graphics.Bitmap
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType

/**
 * Guard [ImageDetector] used during zero-capture semantic sessions.
 *
 * Guarantees at runtime that no MediaProjection bitmap, template matching, or neural OCR
 * operation can accidentally execute while in native semantic mode.
 */
object ZeroCaptureGuardImageDetector : ImageDetector {
    override fun init() = Unit
    override fun close() = Unit
    override fun clearPreparedTemplates() = Unit

    override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean =
        throw UnsupportedOperationException("OCR models must not be loaded in zero-capture semantic mode")

    override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String): Unit =
        throw UnsupportedOperationException("Screen bitmaps must not be bound in zero-capture semantic mode")

    override fun detectImage(
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult =
        throw UnsupportedOperationException("Image detection is disabled in zero-capture semantic mode")

    override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult =
        throw UnsupportedOperationException("Color detection is disabled in zero-capture semantic mode")

    override fun detectText(
        conditionText: String,
        recognitionModelId: String,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult =
        throw UnsupportedOperationException("Neural OCR text detection is disabled in zero-capture semantic mode")

    override fun detectNumber(
        detectionArea: Rect,
        threshold: Int,
        numberFormatType: NumberFormatType,
    ): DetectionResult =
        throw UnsupportedOperationException("Neural OCR number detection is disabled in zero-capture semantic mode")

    override fun releaseScreenBitmap(screenBitmap: Bitmap): Unit =
        throw UnsupportedOperationException("Screen bitmaps must not be released in zero-capture semantic mode")
}
