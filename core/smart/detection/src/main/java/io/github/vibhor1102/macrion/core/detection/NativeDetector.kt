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

    override fun supportsPreparedTemplateCache(): Boolean = true

    override fun setTemplateCacheMaxBytes(maxBytes: Long) {
        if (isClosed) return
        setTemplateCacheMaxBytesNative(maxBytes.coerceAtLeast(0L))
    }

    override fun clearPreparedTemplates() {
        if (isClosed) return
        clearPreparedTemplatesNative()
    }

    override fun setTileWaveMode(mode: TileWaveRuntimeMode) {
        if (isClosed || nativePtr == 0L) return
        setTileWaveModeNative(mode.nativeValue)
    }

    override fun getTileWaveMode(): TileWaveRuntimeMode {
        if (isClosed || nativePtr == 0L) return TileWaveRuntimeMode.BASELINE
        val raw = getTileWaveModeNative()
        return TileWaveRuntimeMode.entries.firstOrNull { it.nativeValue == raw } ?: TileWaveRuntimeMode.BASELINE
    }

    override fun clearTileWaveCache() {
        if (isClosed || nativePtr == 0L) return
        clearTileWaveCacheNative()
    }

    override fun cancelTileWave() {
        if (isClosed || nativePtr == 0L) return
        cancelTileWaveNative()
    }

    override fun resetTileWaveCancel() {
        if (isClosed || nativePtr == 0L) return
        resetTileWaveCancelNative()
    }

    override fun getTileWaveRetainedBytes(): Long {
        if (isClosed || nativePtr == 0L) return 0L
        return getTileWaveRetainedBytesNative()
    }

    override fun evaluateTileWaveBatch(
        queries: List<TileWaveQuerySpec>,
        events: List<TileWaveEventSpec>,
    ): TileWaveBatchResult? {
        if (isClosed || nativePtr == 0L || queries.isEmpty() || events.isEmpty()) return null

        val queryCount = queries.size
        val queryTypes = IntArray(queryCount)
        val targetKeys = Array(queryCount) { "" }
        val targetDigests = LongArray(queryCount)
        val targetRgbs = IntArray(queryCount)
        val rois = IntArray(queryCount * 4)
        val thresholds = IntArray(queryCount)
        val targetWidths = IntArray(queryCount)
        val targetHeights = IntArray(queryCount)
        val decisionOnlyFlags = BooleanArray(queryCount)
        val marginPxs = IntArray(queryCount)

        for (i in 0 until queryCount) {
            val q = queries[i]
            queryTypes[i] = q.type.nativeValue
            targetKeys[i] = q.targetKey
            targetDigests[i] = q.targetDigest
            targetRgbs[i] = if (q.type == TileWaveQueryType.COLOR) q.targetDigest.toInt() else 0
            rois[i * 4 + 0] = q.roiLeft
            rois[i * 4 + 1] = q.roiTop
            rois[i * 4 + 2] = q.roiWidth
            rois[i * 4 + 3] = q.roiHeight
            thresholds[i] = q.threshold
            targetWidths[i] = q.targetWidth
            targetHeights[i] = q.targetHeight
            decisionOnlyFlags[i] = (q.contract == TileWaveSlotContract.DECISION_ONLY)
            marginPxs[i] = q.marginPx
        }

        val eventCount = events.size
        val eventOps = IntArray(eventCount)
        val eventOffsets = IntArray(eventCount + 1)
        val eventRequireAll = BooleanArray(eventCount)
        var totalConds = 0
        for (i in 0 until eventCount) {
            eventOffsets[i] = totalConds
            totalConds += events[i].conditions.size
            eventOps[i] = if (events[i].isAnd) 0 else 1
            eventRequireAll[i] = events[i].requireAllConditions
        }
        eventOffsets[eventCount] = totalConds

        val condQueryIndices = IntArray(totalConds)
        val condNegatedFlags = BooleanArray(totalConds)
        var cursor = 0
        for (ev in events) {
            for (ref in ev.conditions) {
                condQueryIndices[cursor] = ref.queryIndex
                condNegatedFlags[cursor] = ref.negated
                cursor++
            }
        }

        val packed = evaluateTileWaveBatchNative(
            queryTypes = queryTypes,
            targetKeys = targetKeys,
            targetDigests = targetDigests,
            targetRgbs = targetRgbs,
            rois = rois,
            thresholds = thresholds,
            targetWidths = targetWidths,
            targetHeights = targetHeights,
            decisionOnlyFlags = decisionOnlyFlags,
            marginPxs = marginPxs,
            eventOps = eventOps,
            eventOffsets = eventOffsets,
            eventRequireAll = eventRequireAll,
            condQueryIndices = condQueryIndices,
            condNegatedFlags = condNegatedFlags,
        ) ?: return null

        val expectedSize = eventCount + queryCount * 10
        if (packed.size != expectedSize) return null

        val eventStates = List(eventCount) { i ->
            val raw = packed[i].toInt()
            TileWaveEventState.entries.firstOrNull { it.nativeValue == raw } ?: TileWaveEventState.UNDECIDED
        }
        val queryResults = List(queryCount) { i ->
            val base = eventCount + i * 10
            val valid = packed[base + 0] > 0.5
            val detected = packed[base + 1] > 0.5
            val hasParsedNumber = packed[base + 9] > 0.5
            TileWaveQueryResult(
                valid = valid,
                detected = detected,
                confidence = packed[base + 2],
                diff = packed[base + 3],
                centerX = packed[base + 4].toInt(),
                centerY = packed[base + 5].toInt(),
                width = packed[base + 6].toInt(),
                height = packed[base + 7].toInt(),
                parsedNumber = if (hasParsedNumber) packed[base + 8] else null,
            )
        }
        return TileWaveBatchResult(eventStates = eventStates, queryResults = queryResults)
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

    private external fun setTemplateCacheMaxBytesNative(maxBytes: Long)

    private external fun clearPreparedTemplatesNative()

    private external fun setTileWaveModeNative(mode: Int)

    private external fun getTileWaveModeNative(): Int

    private external fun clearTileWaveCacheNative()

    private external fun cancelTileWaveNative()

    private external fun resetTileWaveCancelNative()

    private external fun getTileWaveRetainedBytesNative(): Long

    private external fun evaluateTileWaveBatchNative(
        queryTypes: IntArray,
        targetKeys: Array<String>,
        targetDigests: LongArray,
        targetRgbs: IntArray,
        rois: IntArray,
        thresholds: IntArray,
        targetWidths: IntArray,
        targetHeights: IntArray,
        decisionOnlyFlags: BooleanArray,
        marginPxs: IntArray,
        eventOps: IntArray,
        eventOffsets: IntArray,
        eventRequireAll: BooleanArray,
        condQueryIndices: IntArray,
        condNegatedFlags: BooleanArray,
    ): DoubleArray?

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
}
