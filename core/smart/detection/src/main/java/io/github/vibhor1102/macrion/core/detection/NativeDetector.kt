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
import androidx.annotation.Keep
import io.github.vibhor1102.macrion.core.base.crash.DetectionCrashContext
import io.github.vibhor1102.macrion.core.base.crash.throwWithContext

/**
 * Native implementation of the image detector.
 * It uses OpenCv template matching algorithms to achieve condition detection on the screen.
 *
 * Debug flavour of the library is build against build artifacts of OpenCv in the debug folder.
 * Release flavour of the library is build against the sources of the OpenCv project, downloaded from GitHub.
 */
class NativeDetector private constructor() : ImageDetector {

    companion object {
        fun newInstance(): ImageDetector? = try {
            System.loadLibrary("smartautoclicker")
            NativeDetector()
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    /** Native pointer of the detector object. */
    @Keep
    private var nativePtr: Long = 0

    private var isClosed: Boolean = false
    private var screenDimensions: Point = Point(0, 0)

    override fun init() {
        if (isClosed || nativePtr != 0L) return
        nativePtr = newDetector()
    }

    override fun close() {
        if (isClosed) return

        isClosed = true
        // Detection may be stopped before its queued initialization runs.
        if (nativePtr != 0L) {
            deleteDetector()
            nativePtr = 0L
        }
    }

    override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean {
        if (isClosed) return false

        return loadDetectionModels(
            detectionModelPath = detectionModelPath,
            recognitionModelIds = recognitionModels.keys.toTypedArray(),
            recognitionModelsPaths = recognitionModels.values.toTypedArray(),
        )
    }


    override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {
        if (isClosed) return

        screenDimensions.x = screenBitmap.width
        screenDimensions.y = screenBitmap.height
        setScreenImage(screenBitmap, metadata)
    }

    override fun setScreenTileGrid(
        frameGen: Long,
        epoch: Long,
        width: Int,
        height: Int,
        gridW: Int,
        gridH: Int,
        frameMaxVersion: Long,
        rowMaxVersion: LongArray,
        tileVersion: LongArray,
    ) {
        if (isClosed) return
        setScreenTileGridNative(frameGen, epoch, width, height, gridW, gridH, frameMaxVersion, rowMaxVersion, tileVersion)
    }

    override fun clearScreenTileGrid() {
        if (isClosed) return
        clearScreenTileGridNative()
    }

    override fun supportsPreparedTemplateCache(): Boolean = true

    override fun setTemplateCacheMaxBytes(maxBytes: Long) {
        if (isClosed) return
        setTemplateCacheMaxBytesNative(maxBytes.coerceAtLeast(0L))
    }

    override fun clearPreparedTemplates() {
        if (isClosed) return
        clearPreparedTemplatesNative()
    }

    override fun setSharedTexturedMode(mode: Int) {
        if (isClosed) return
        setSharedTexturedModeNative(mode)
    }

    override fun getSharedTexturedMode(): Int {
        if (isClosed) return 0
        return getSharedTexturedModeNative()
    }

    override fun getLastSharedTexturedPathUsed(): Int {
        if (isClosed) return 0
        return getLastSharedTexturedPathUsedNative()
    }

    override fun detectPreparedImage(
        cacheKey: String,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult? {
        if (isClosed) return null
        return try {
            val raw = detectPreparedImageNative(
                cacheKey,
                conditionWidth,
                conditionHeight,
                detectionArea.left,
                detectionArea.top,
                detectionArea.width(),
                detectionArea.height(),
                threshold,
            ) ?: return null
            raw.toDetectionResult()
        } catch (ex: Exception) {
            ex.throwWithContext(crashContext(DetectionCrashContext.Operation.IMAGE, detectionArea, threshold).copy(
                scaledWidth = conditionWidth, scaledHeight = conditionHeight,
            ))
        }
    }

    override fun prepareAndDetectImage(
        cacheKey: String,
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult {
        if (isClosed) return DetectionResult()
        return try {
            prepareAndDetectImageNative(
                cacheKey,
                conditionBitmap,
                conditionWidth,
                conditionHeight,
                detectionArea.left,
                detectionArea.top,
                detectionArea.width(),
                detectionArea.height(),
                threshold,
            ).toDetectionResult()
        } catch (ex: Exception) {
            ex.throwWithContext(crashContext(DetectionCrashContext.Operation.IMAGE, detectionArea, threshold).copy(
                originalWidth = conditionBitmap.width, originalHeight = conditionBitmap.height,
                scaledWidth = conditionWidth, scaledHeight = conditionHeight,
            ))
        }
    }

    override fun detectImage(
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult {
        if (isClosed) return DetectionResult()

        return try {
            detectImageNative(
                conditionBitmap,
                conditionWidth,
                conditionHeight,
                detectionArea.left,
                detectionArea.top,
                detectionArea.width(),
                detectionArea.height(),
                threshold
            ).toDetectionResult()
        } catch (ex: Exception) {
            ex.throwWithContext(crashContext(DetectionCrashContext.Operation.IMAGE, detectionArea, threshold).copy(
                originalWidth = conditionBitmap.width, originalHeight = conditionBitmap.height,
                scaledWidth = conditionWidth, scaledHeight = conditionHeight,
            ))
        }
    }

    override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
        if (isClosed) return DetectionResult()

        return try {
            detectColorNative(
                conditionColor,
                detectionArea.left,
                detectionArea.top,
                detectionArea.width(),
                detectionArea.height(),
                threshold
            ).toDetectionResult()
        } catch (ex: Exception) {
            ex.throwWithContext(crashContext(DetectionCrashContext.Operation.COLOR, detectionArea, threshold).copy(color = conditionColor))
        }
    }

    override fun detectText(
        conditionText: String,
        recognitionModelId: String,
        detectionArea: Rect,
        threshold: Int,
    ): DetectionResult {

        if (isClosed) return DetectionResult()

        return try {
            detectTextNative(
                conditionText = conditionText,
                recognitionModelId = recognitionModelId,
                x = detectionArea.left,
                y = detectionArea.top,
                width = detectionArea.width(),
                height = detectionArea.height(),
                threshold
            ).toOcrDetectionResult()
        } catch (ex: Exception) {
            ex.throwWithContext(crashContext(DetectionCrashContext.Operation.TEXT, detectionArea, threshold).copy(
                textLength = conditionText.length, modelId = recognitionModelId,
            ))
        }
    }

    override fun detectNumber(detectionArea: Rect, threshold: Int, numberFormatType: NumberFormatType): DetectionResult {
        if (isClosed) return DetectionResult()

        return try {
            detectNumberNative(
                x = detectionArea.left,
                y = detectionArea.top,
                width = detectionArea.width(),
                height = detectionArea.height(),
                threshold = threshold,
                numberFormat = numberFormatType.ordinal,
            ).toOcrDetectionResult()
        } catch (ex: Exception) {
            ex.throwWithContext(crashContext(DetectionCrashContext.Operation.NUMBER, detectionArea, threshold).copy(numberFormat = numberFormatType.ordinal))
        }
    }

    private fun DoubleArray?.toOcrDetectionResult(): DetectionResult {
        val recognizedText = getLastOcrRecognizedTextNative()
        val texts = getLastOcrCandidateTextsNative()
        val metrics = getLastOcrCandidateMetricsNative()
        val candidates = if (texts != null && metrics != null && metrics.size >= texts.size * 6) {
            List(texts.size) { index ->
                val base = index * 6
                val x = metrics[base].toInt()
                val y = metrics[base + 1].toInt()
                val w = metrics[base + 2].toInt().coerceAtLeast(0)
                val h = metrics[base + 3].toInt().coerceAtLeast(0)
                OcrCandidateBox(
                    bounds = Rect(x, y, x + w, y + h),
                    text = texts[index],
                    recognitionConfidence = metrics[base + 4],
                    matchScore = metrics[base + 5],
                )
            }
        } else {
            emptyList()
        }
        return toDetectionResult(recognizedText = recognizedText, ocrCandidates = candidates)
    }

    private fun crashContext(operation: DetectionCrashContext.Operation, area: Rect, threshold: Int) =
        DetectionCrashContext(operation, screenDimensions.x, screenDimensions.y,
            area.left, area.top, area.width(), area.height(), threshold)

    override fun releaseScreenBitmap(screenBitmap: Bitmap) {
        if (isClosed) return
        releaseScreenImage(screenBitmap)
    }

    override fun setScreenBuffer(
        buffer: java.nio.ByteBuffer,
        offset: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        metadata: String,
    ): Boolean {
        if (isClosed || !buffer.isDirect) return false
        val bound = setScreenBufferNative(buffer, offset, width, height, rowStride, pixelStride, metadata)
        if (bound) {
            screenDimensions.set(width, height)
        }
        return bound
    }

    override fun clearScreenImage() {
        if (isClosed) return
        clearScreenImageNative()
    }

    override fun registerTemplateKey(cacheKey: String, expectedWidth: Int, expectedHeight: Int): Int {
        if (isClosed) return -1
        return registerTemplateKeyNative(cacheKey, expectedWidth, expectedHeight)
    }

    override fun clearTemplateKeys() {
        if (isClosed) return
        clearTemplateKeysNative()
    }

    override fun registerTextQuery(conditionText: String, recognitionModelId: String): Int {
        if (isClosed) return -1
        return registerTextQueryNative(conditionText, recognitionModelId)
    }

    override fun clearTextQueries() {
        if (isClosed) return
        clearTextQueryHandlesNative()
    }

    override fun evaluateConditionsBatch(
        op: Int,
        descriptors: IntArray,
        count: Int,
        outResults: DoubleArray,
    ): Int {
        if (isClosed || count <= 0) return 0
        return evaluateConditionsBatchNative(op, descriptors, count, outResults)
    }

    private external fun setScreenBufferNative(
        buffer: java.nio.ByteBuffer,
        offset: Int,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        metricsTag: String,
    ): Boolean

    private external fun clearScreenImageNative()

    private external fun registerTemplateKeyNative(
        cacheKey: String,
        expectedWidth: Int,
        expectedHeight: Int,
    ): Int

    private external fun clearTemplateKeysNative()

    private external fun registerTextQueryNative(
        conditionText: String,
        recognitionModelId: String,
    ): Int

    private external fun clearTextQueryHandlesNative()

    private external fun evaluateConditionsBatchNative(
        op: Int,
        descriptors: IntArray,
        count: Int,
        outResults: DoubleArray,
    ): Int

    override fun setOcrRuntimeFlags(flags: Int) {
        if (isClosed) return
        setOcrRuntimeFlagsNative(flags)
    }

    override fun resetOcrRuntimeStats() {
        if (isClosed) return
        resetOcrRuntimeStatsNative()
    }

    override fun getOcrRuntimeStats(): LongArray {
        if (isClosed) return LongArray(OcrRuntimeStats.SLOT_COUNT)
        return getOcrRuntimeStatsNative() ?: LongArray(OcrRuntimeStats.SLOT_COUNT)
    }

    override fun clearOcrCaches() {
        if (isClosed) return
        clearOcrCachesNative()
    }

    override fun detectTextBatch(queries: List<OcrBatchQuery>): List<DetectionResult> {
        if (isClosed || queries.isEmpty()) return emptyList()
        val n = queries.size
        val isNum = IntArray(n) { if (queries[it].isNumber) 1 else 0 }
        val texts = Array(n) { queries[it].text }
        val models = Array(n) { queries[it].recognitionModelId }
        val rects = IntArray(n * 4)
        val thresholds = IntArray(n)
        val formats = IntArray(n)
        for (i in 0 until n) {
            val r = queries[i].detectionArea
            rects[i * 4 + 0] = r.left
            rects[i * 4 + 1] = r.top
            rects[i * 4 + 2] = r.width()
            rects[i * 4 + 3] = r.height()
            thresholds[i] = queries[i].threshold
            formats[i] = queries[i].numberFormatType.ordinal
        }
        val metrics = DoubleArray(n * 5)
        val recognized = detectTextBatchNative(isNum, texts, models, rects, thresholds, formats, metrics)
            ?: return emptyList()
        return List(n) { i ->
            val b = i * 5
            val detected = metrics[b + 0] != 0.0
            val numVal = metrics[b + 4]
            DetectionResult(
                isDetected = detected,
                position = Point(metrics[b + 2].toInt(), metrics[b + 3].toInt()),
                confidenceRate = metrics[b + 1],
                recognizedText = recognized[i],
                numberDetected = if (numVal == -Double.MAX_VALUE) null else numVal,
            )
        }
    }

    /**
     * Creates the detector. Must be called before any other methods.
     * Call [close] to release resources once the detection process is finished.
     *
     * @return the pointer of the native detector object.
     */
    private external fun newDetector(): Long

    /**
     * Deletes the native detector.
     * Once called, this object can't be used anymore.
     */
    private external fun deleteDetector()

    /**
     *
     */
    private external fun loadDetectionModels(
        detectionModelPath: String,
        recognitionModelIds: Array<String>,
        recognitionModelsPaths: Array<String>,
    ): Boolean

    /**
     * Native method for detection setup.
     *
     * @param screenBitmap the content of the screen as a bitmap.
     */
    private external fun setScreenImage(screenBitmap: Bitmap, metricsTag: String)

    /**
     * Native method for detecting if the bitmap is at a specific position in the current screen bitmap.
     *
     * @param conditionBitmap the condition to detect in the screen.
     * @param conditionWidth the expected width of the condition at detection time.
     * @param conditionHeight the expected height of the condition at detection time.
     * @param x the horizontal position of the condition.
     * @param y the vertical position of the condition.
     * @param width the width of the condition.
     * @param height the height of the condition.
     * @param threshold the allowed error threshold allowed for the condition.
     */
    private external fun detectImageNative(
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        threshold: Int,
    ): DoubleArray?

    /**
     * Native method for detecting if the color is at a specific position in the current screen bitmap.
     *
     * @param conditionColor the condition to detect in the screen.
     * @param x the horizontal position of the condition.
     * @param y the vertical position of the condition.
     * @param width the width of the condition.
     * @param height the height of the condition.
     * @param threshold the allowed error threshold allowed for the condition.
     */
    private external fun detectColorNative(
        conditionColor: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        threshold: Int,
    ): DoubleArray?

    /**
     * Native method for detecting if the text is at a specific position in the current screen bitmap.
     *
     * @param conditionText the condition to detect in the screen.
     * @param recognitionModelId the identifier of the recognition model specified with [init].
     * @param x the horizontal position of the condition.
     * @param y the vertical position of the condition.
     * @param width the width of the condition.
     * @param height the height of the condition.
     * @param threshold the allowed error threshold allowed for the condition.
     */
    private external fun detectTextNative(
        conditionText: String,
        recognitionModelId: String,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        threshold: Int,
    ): DoubleArray?

    /**
     * Native method for detecting if a number is at a specific position in the current screen bitmap.
     *
     * @param x the horizontal position of the condition.
     * @param y the vertical position of the condition.
     * @param width the width of the condition.
     * @param height the height of the condition.
     * @param threshold the allowed error threshold allowed for the condition.
     */
    private external fun detectNumberNative(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        threshold: Int,
        numberFormat: Int,
    ): DoubleArray?

    private external fun getLastOcrRecognizedTextNative(): String?

    private external fun getLastOcrCandidateTextsNative(): Array<String>?

    private external fun getLastOcrCandidateMetricsNative(): DoubleArray?

    /** Native method for releasing the screen image resources set with [setScreenImage]. */
    private external fun releaseScreenImage(screenBitmap: Bitmap)

    private external fun setScreenTileGridNative(
        frameGen: Long,
        epoch: Long,
        width: Int,
        height: Int,
        gridW: Int,
        gridH: Int,
        frameMaxVersion: Long,
        rowMaxVersion: LongArray,
        tileVersion: LongArray,
    )

    private external fun clearScreenTileGridNative()

    private external fun setTemplateCacheMaxBytesNative(maxBytes: Long)

    private external fun clearPreparedTemplatesNative()

    private external fun setSharedTexturedModeNative(mode: Int)

    private external fun getSharedTexturedModeNative(): Int

    private external fun getLastSharedTexturedPathUsedNative(): Int

    private external fun detectPreparedImageNative(
        cacheKey: String,
        conditionWidth: Int,
        conditionHeight: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        threshold: Int,
    ): DoubleArray?

    private external fun prepareAndDetectImageNative(
        cacheKey: String,
        conditionBitmap: Bitmap,
        conditionWidth: Int,
        conditionHeight: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        threshold: Int,
    ): DoubleArray?

    private external fun setOcrRuntimeFlagsNative(flags: Int)

    private external fun resetOcrRuntimeStatsNative()

    private external fun getOcrRuntimeStatsNative(): LongArray?

    private external fun clearOcrCachesNative()

    override fun setSustainedModeEnabled(enabled: Boolean) {
        if (isClosed) return
        setSustainedModeEnabledNative(enabled)
    }

    override fun applySustainedThreadBudget(openCvThreads: Int, ncnnOmpThreads: Int) {
        if (isClosed) return
        applySustainedThreadBudgetNative(openCvThreads, ncnnOmpThreads)
    }

    override fun trimSustainedNativePools(targetBytes: Long, clearCaches: Boolean) {
        if (isClosed) return
        trimSustainedNativePoolsNative(targetBytes, clearCaches)
    }

    override fun getSustainedNativeStats(): LongArray {
        if (isClosed) return LongArray(10)
        return getSustainedNativeStatsNative() ?: LongArray(10)
    }

    private external fun setSustainedModeEnabledNative(enabled: Boolean)

    private external fun applySustainedThreadBudgetNative(openCvThreads: Int, ncnnOmpThreads: Int)

    private external fun trimSustainedNativePoolsNative(targetBytes: Long, clearCaches: Boolean)

    private external fun getSustainedNativeStatsNative(): LongArray?

    private external fun detectTextBatchNative(
        isNumber: IntArray,
        texts: Array<String>,
        modelIds: Array<String>,
        rects: IntArray,
        thresholds: IntArray,
        numberFormats: IntArray,
        outMetrics: DoubleArray,
    ): Array<String?>?
}
