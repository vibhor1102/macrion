/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.data.processor

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType as DetectionNumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType as DomainNumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.ConditionOperator
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedOcrCandidate
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import kotlin.math.abs

private const val DOUBLE_EQUALS_EPSILON = 1e-9
private const val BATCH_DESC_STRIDE = 8
private const val BATCH_RESULT_STRIDE = 8
private const val BATCH_TYPE_IMAGE = 0
private const val BATCH_TYPE_COLOR = 1
private const val BATCH_TYPE_NUMBER = 2
private const val BATCH_TYPE_TEXT = 3
private const val BATCH_FLAG_SHOULD_BE_DETECTED = 1 shl 0
private const val BATCH_FLAG_STOP_AFTER_EVAL = 1 shl 1
private const val BATCH_STATUS_EVALUATED = 1
private const val BATCH_STATUS_CACHE_MISS = 2

internal class ConditionsVerifier(
    private val state: ProcessingState,
    private val imageDetector: ImageDetector,
    private val scalingManager: ScalingManager,
    private val bitmapSupplier: suspend (String, Int, Int) -> Bitmap?,
    private val progressListener: SmartProcessingListener? = null,
    private val debugReportTimingListener: DebugReportTimingListener? = null,
    private val onBeforeScreenDetection: (() -> Unit)? = null,
) {

    /** List of results for the last call to verifyConditions. */
    private val verificationResults: ConditionsResults = ConditionsResults()

    /** Monotonic generation of the frame whose screen detection results are currently cached. */
    private var cachedFrameGeneration: Long? = null
    /** Cached screen recognition results for [cachedFrameGeneration] (Color, Image, Text). */
    private val cachedScreenResults: MutableMap<Identifier, ProcessedConditionResult.Screen> = mutableMapOf()
    /** Cached raw OCR results for [cachedFrameGeneration] so counter comparisons stay fresh. */
    private val cachedNumberDetections: MutableMap<Identifier, DetectionResult> = mutableMapOf()
    /** Set when the current condition reused a cached recognition result instead of invoking native detection. */
    private var lastConditionReusedCache: Boolean = false

    /** Cached integer handles for batched native evaluation (zero per-frame string allocations). */
    private val templateHandles: MutableMap<String, Int> = mutableMapOf()
    private val textQueryHandles: MutableMap<Pair<String, String>, Int> = mutableMapOf()
    private var batchDescriptors: IntArray = IntArray(BATCH_DESC_STRIDE * 8)
    private var batchResults: DoubleArray = DoubleArray(BATCH_RESULT_STRIDE * 8)

    fun clearBatchHandles() {
        templateHandles.clear()
        textQueryHandles.clear()
        imageDetector.clearTemplateKeys()
        imageDetector.clearTextQueries()
    }

    fun setFrameGeneration(frameGeneration: Long?) {
        if (frameGeneration == null || frameGeneration != cachedFrameGeneration) {
            clearScreenResults()
            cachedFrameGeneration = frameGeneration
        }
    }

    fun invalidateScreenResults(conditionIds: Collection<Identifier>) {
        for (id in conditionIds) {
            cachedScreenResults.remove(id)
            cachedNumberDetections.remove(id)
        }
    }

    fun clearScreenResults() {
        cachedFrameGeneration = null
        cachedScreenResults.clear()
        cachedNumberDetections.clear()
    }

    /**
     * Staged condition-run and same-frame recognition cache updates accumulated during a
     * synchronous borrowed-Image evaluation pass. Committed atomically ONLY when the pass
     * succeeds without falling back to the bitmap path, preventing cross-frame splicing.
     */
    internal class StagedBatchUpdates {
        val conditionRuns = mutableListOf<Triple<Identifier, Long, ProcessedConditionResult.Screen>>()
        val screenCache = mutableMapOf<Identifier, ProcessedConditionResult.Screen>()
        val numberCache = mutableMapOf<Identifier, DetectionResult>()
        var hadRateLimitedCondition: Boolean = false
    }

    internal fun commitStagedUpdates(staged: StagedBatchUpdates) {
        for ((condId, timestampNs, result) in staged.conditionRuns) {
            state.recordConditionRun(condId, timestampNs, result)
        }
        if (cachedFrameGeneration != null) {
            cachedScreenResults.putAll(staged.screenCache)
            cachedNumberDetections.putAll(staged.numberCache)
        }
    }

    /**
     * Synchronous, zero-suspension batch evaluation of a single screen event's conditions against
     * an already-bound zero-copy direct screen buffer.
     *
     * Preserves:
     * - exact condition order and AND/OR short-circuit semantics,
     * - condition rate-limiter eligibility and cached results,
     * - dynamic counter comparisons on NUMBER conditions (via FLAG_STOP_AFTER_EVAL),
     * - zero state/cache mutation if `null` (CACHE_MISS) is returned (all updates go into [staged]).
     *
     * Returns `null` if any eligible IMAGE template is cold (CACHE_MISS) so the caller can
     * convert the exact same open Image into a Bitmap and fall back without splicing frames.
     */
    fun verifyScreenConditionsBatchedSync(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        staged: StagedBatchUpdates = StagedBatchUpdates(),
    ): ConditionsResults? {
        verificationResults.reset()
        val currentTsNs = SystemClock.elapsedRealtimeNanos()
        val count = conditions.size
        if (count == 0) {
            verificationResults.setFulfilledState(operator == AND)
            return verificationResults
        }

        // Fast-check handles & ensure descriptor/result buffers fit.
        if (batchDescriptors.size < count * BATCH_DESC_STRIDE) {
            batchDescriptors = IntArray(count * BATCH_DESC_STRIDE)
        }
        if (batchResults.size < count * BATCH_RESULT_STRIDE) {
            batchResults = DoubleArray(count * BATCH_RESULT_STRIDE)
        }

        // Evaluate sequentially in exact order, batching consecutive uncached non-NUMBER conditions
        // into a single native JNI call.
        var idx = 0
        while (idx < count) {
            val cond = conditions[idx]
            if (cond !is ScreenCondition) return null

            if (!state.isConditionEligible(cond.id, cond.computeRate, currentTsNs)) {
                staged.hadRateLimitedCondition = true
                val cached = state.getCachedConditionResult(cond.id) ?: cond.toUnfulfilledConditionResult()
                verificationResults.addResult(cond.id, cached)
                if (operator == OR && cached.isFulfilled) {
                    verificationResults.setFulfilledState(true)
                    return verificationResults
                }
                if (operator == AND && !cached.isFulfilled) {
                    verificationResults.setFulfilledState(false)
                    return verificationResults
                }
                idx++
                continue
            }

            // Reuse same-frame staged or cached recognition result without touching native code.
            val cachedScreen = if (cond is ScreenCondition.Number) {
                (staged.numberCache[cond.id] ?: cachedNumberDetections[cond.id])?.let { det ->
                    val number = det.numberDetected
                    if (!det.isDetected || number == null) {
                        det.toUnmatchedOcrConditionResult(cond)
                    } else {
                        val operand = cond.counterValue.getComparisonValue()
                        if (operand == null) det.toUnmatchedOcrConditionResult(cond)
                        else det.toConditionResult(cond, cond.comparisonOperation.matches(number, operand))
                    }
                }
            } else {
                staged.screenCache[cond.id] ?: cachedScreenResults[cond.id]
            }
            if (cachedScreen != null) {
                verificationResults.addResult(cond.id, cachedScreen)
                if (operator == OR && cachedScreen.isFulfilled) {
                    verificationResults.setFulfilledState(true)
                    return verificationResults
                }
                if (operator == AND && !cachedScreen.isFulfilled) {
                    verificationResults.setFulfilledState(false)
                    return verificationResults
                }
                idx++
                continue
            }

            // Pack a contiguous run of eligible uncached ScreenConditions into one JNI batch call.
            val runStart = idx
            var runLen = 0
            while (idx < count) {
                val c = conditions[idx]
                if (c !is ScreenCondition) break
                if (!state.isConditionEligible(c.id, c.computeRate, currentTsNs)) break
                val alreadyCached = if (c is ScreenCondition.Number) {
                    staged.numberCache.containsKey(c.id) || cachedNumberDetections.containsKey(c.id)
                } else {
                    staged.screenCache.containsKey(c.id) || cachedScreenResults.containsKey(c.id)
                }
                if (alreadyCached) break

                val dBase = runLen * BATCH_DESC_STRIDE
                val packed = packBatchDescriptor(c, batchDescriptors, dBase) ?: return null
                if (!packed) return null
                runLen++
                idx++
                // NUMBER needs Kotlin-side dynamic counter comparison immediately after evaluation.
                if (c is ScreenCondition.Number) break
            }

            if (runLen == 0) return null

            val evaluated = imageDetector.evaluateConditionsBatch(
                op = if (operator == OR) 1 else 0,
                descriptors = batchDescriptors,
                count = runLen,
                outResults = batchResults,
            )
            if (evaluated <= 0) return null

            for (k in 0 until evaluated) {
                val c = conditions[runStart + k] as ScreenCondition
                val rBase = k * BATCH_RESULT_STRIDE
                val status = batchResults[rBase].toInt()
                if (status == BATCH_STATUS_CACHE_MISS) {
                    return null
                }
                if (status != BATCH_STATUS_EVALUATED) {
                    return null
                }
                val isDetected = batchResults[rBase + 1] != 0.0
                val cx = batchResults[rBase + 2].toInt()
                val cy = batchResults[rBase + 3].toInt()
                val w = batchResults[rBase + 4].toInt()
                val h = batchResults[rBase + 5].toInt()
                val conf = batchResults[rBase + 6]
                val numDetected = if (c is ScreenCondition.Number && batchResults[rBase + 7] != -Double.MAX_VALUE) {
                    batchResults[rBase + 7]
                } else null

                val detection = DetectionResult(
                    isDetected = isDetected,
                    position = Point(cx, cy),
                    size = Point(w, h),
                    confidenceRate = conf,
                    numberDetected = numDetected,
                )

                val result = if (c is ScreenCondition.Number) {
                    staged.numberCache[c.id] = detection
                    if (!detection.isDetected || numDetected == null) {
                        detection.toUnmatchedOcrConditionResult(c)
                    } else {
                        val operand = c.counterValue.getComparisonValue()
                        if (operand == null) detection.toUnmatchedOcrConditionResult(c)
                        else detection.toConditionResult(c, c.comparisonOperation.matches(numDetected, operand))
                    }
                } else {
                    val res = detection.toConditionResult(c)
                    staged.screenCache[c.id] = res
                    res
                }

                if (c.computeRate != null) {
                    staged.hadRateLimitedCondition = true
                }
                staged.conditionRuns.add(Triple(c.id, currentTsNs, result))
                verificationResults.addResult(c.id, result)

                if (operator == OR && result.isFulfilled) {
                    verificationResults.setFulfilledState(true)
                    return verificationResults
                }
                if (operator == AND && !result.isFulfilled) {
                    verificationResults.setFulfilledState(false)
                    return verificationResults
                }
            }
        }

        verificationResults.setFulfilledState(operator == AND)
        return verificationResults
    }

    private fun packBatchDescriptor(condition: ScreenCondition, dst: IntArray, base: Int): Boolean? {
        val flags = (if (condition.shouldBeDetected) BATCH_FLAG_SHOULD_BE_DETECTED else 0) or
            (if (condition is ScreenCondition.Number) BATCH_FLAG_STOP_AFTER_EVAL else 0)
        return when (condition) {
            is ScreenCondition.Color -> {
                val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Color
                    ?: return null
                dst[base] = BATCH_TYPE_COLOR
                dst[base + 1] = scaling.detectionArea.left
                dst[base + 2] = scaling.detectionArea.top
                dst[base + 3] = scaling.detectionArea.width()
                dst[base + 4] = scaling.detectionArea.height()
                dst[base + 5] = condition.threshold
                dst[base + 6] = condition.color
                dst[base + 7] = flags
                true
            }
            is ScreenCondition.Image -> {
                val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Image
                    ?: return null
                val w = scaling.imageArea.width()
                val h = scaling.imageArea.height()
                if (w <= 0 || h <= 0) return null
                val cacheKey = "${condition.path}|${condition.area.width()}x${condition.area.height()}|${w}x${h}"
                val handle = templateHandles.getOrPut(cacheKey) {
                    imageDetector.registerTemplateKey(cacheKey, w, h)
                }
                if (handle < 0) return null
                dst[base] = BATCH_TYPE_IMAGE
                dst[base + 1] = scaling.detectionArea.left
                dst[base + 2] = scaling.detectionArea.top
                dst[base + 3] = scaling.detectionArea.width()
                dst[base + 4] = scaling.detectionArea.height()
                dst[base + 5] = condition.threshold
                dst[base + 6] = handle
                dst[base + 7] = flags
                true
            }
            is ScreenCondition.Number -> {
                val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Number
                    ?: return null
                dst[base] = BATCH_TYPE_NUMBER
                dst[base + 1] = scaling.detectionArea.left
                dst[base + 2] = scaling.detectionArea.top
                dst[base + 3] = scaling.detectionArea.width()
                dst[base + 4] = scaling.detectionArea.height()
                dst[base + 5] = condition.threshold
                dst[base + 6] = condition.numberFormatType.toDetectionNumberFormatType().ordinal
                dst[base + 7] = flags
                true
            }
            is ScreenCondition.Text -> {
                val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Text
                    ?: return null
                val pair = condition.text to condition.alphabet.name
                val handle = textQueryHandles.getOrPut(pair) {
                    imageDetector.registerTextQuery(pair.first, pair.second)
                }
                if (handle < 0) return null
                dst[base] = BATCH_TYPE_TEXT
                dst[base + 1] = scaling.detectionArea.left
                dst[base + 2] = scaling.detectionArea.top
                dst[base + 3] = scaling.detectionArea.width()
                dst[base + 4] = scaling.detectionArea.height()
                dst[base + 5] = 100 - condition.threshold.coerceIn(0, 100)
                dst[base + 6] = handle
                dst[base + 7] = flags
                true
            }
        }
    }

    suspend fun verifyConditions(@ConditionOperator operator: Int, conditions: List<Condition>): ConditionsResults {
        verificationResults.reset()
        val verificationStartedAtMs = SystemClock.elapsedRealtime()
        val currentTsNs = SystemClock.elapsedRealtimeNanos()

        var verificationResult: ProcessedConditionResult
        for (condition in conditions) {
            val conditionId = condition.id
            if (!state.isConditionEligible(conditionId, condition.computeRate, currentTsNs)) {
                verificationResult = state.getCachedConditionResult(conditionId)
                    ?: condition.toUnfulfilledConditionResult()
            } else {
                verificationResult = debugReportTimingListener?.let { timingListener ->
                    lastConditionReusedCache = false
                    val startTimestampNs = SystemClock.elapsedRealtimeNanos()
                    val result = verifyCondition(condition, verificationStartedAtMs)
                    if (!lastConditionReusedCache) {
                        timingListener.onConditionChecked(
                            conditionId = condition.getValidId(),
                            durationNs = SystemClock.elapsedRealtimeNanos() - startTimestampNs,
                            fulfilled = result.isFulfilled,
                        )
                    }
                    result
                } ?: verifyCondition(condition, verificationStartedAtMs)

                state.recordConditionRun(conditionId, currentTsNs, verificationResult)
            }
            verificationResults.addResult(conditionId, verificationResult)

            if (operator == OR && verificationResult.isFulfilled) {
                verificationResults.setFulfilledState(true)
                return verificationResults
            }
            if (operator == AND && !verificationResult.isFulfilled) {
                verificationResults.setFulfilledState(false)
                return verificationResults
            }

            currentCoroutineContext().ensureActive()
        }

        verificationResults.setFulfilledState(operator == AND)
        return verificationResults
    }

    private suspend fun verifyCondition(condition: Condition, verificationStartedAtMs: Long): ProcessedConditionResult =
        when (condition) {
            is ScreenCondition -> verifyScreenCondition(condition)
            is TriggerCondition -> condition.toConditionResult(verifyTriggerCondition(condition, verificationStartedAtMs))
        }

    private suspend fun verifyScreenCondition(condition: ScreenCondition): ProcessedConditionResult.Screen {
        progressListener?.onScreenConditionProcessingStarted()
        val result = when (condition) {
            is ScreenCondition.Color -> verifyColorCondition(condition)
            is ScreenCondition.Image -> verifyImageCondition(condition)
            is ScreenCondition.Text -> verifyTextCondition(condition)
            is ScreenCondition.Number -> verifyNumberCondition(condition)
        }
        progressListener?.onScreenConditionProcessingCompleted(result)
        return result
    }

    private fun verifyTriggerCondition(condition: TriggerCondition, verificationStartedAtMs: Long): Boolean =
        when (condition) {
            is TriggerCondition.OnBroadcastReceived -> verifyOnBroadcastReceived(condition)
            is TriggerCondition.OnCounterCountReached -> verifyOnCounterReached(condition)
            is TriggerCondition.OnTimerReached -> verifyOnTimerReached(condition, verificationStartedAtMs)
        }

    private fun verifyOnBroadcastReceived(condition: TriggerCondition.OnBroadcastReceived): Boolean =
        state.isBroadcastReceived(condition)

    private fun verifyOnCounterReached(condition: TriggerCondition.OnCounterCountReached): Boolean {
        val counterValue = state.getCounterValue(condition.counterName) ?: return false
        val operandValue = condition.counterValue.getComparisonValue() ?: return false
        return condition.comparisonOperation.matches(counterValue, operandValue)
    }

    private fun verifyOnTimerReached(
        condition: TriggerCondition.OnTimerReached,
        verificationStartedAtMs: Long,
    ): Boolean {
        val timerEndMs = state.getTimerEndMs(condition.id) ?: return false
        if (verificationStartedAtMs <= timerEndMs) return false

        if (condition.restartWhenReached) state.setTimerStartToNow(condition)
        else state.setTimerToDisabled(condition.id)
        return true
    }

    private fun verifyColorCondition(condition: ScreenCondition.Color): ProcessedConditionResult.Screen {
        cachedScreenResults[condition.id]?.let {
            lastConditionReusedCache = true
            return it
        }
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Color
            ?: return condition.toInvalidConditionResult()

        onBeforeScreenDetection?.invoke()
        val result = imageDetector.detectColor(
            conditionColor = condition.color,
            detectionArea = scaling.detectionArea,
            threshold = condition.threshold,
        ).toConditionResult(condition)
        if (cachedFrameGeneration != null) cachedScreenResults[condition.id] = result
        return result
    }

    private suspend fun verifyImageCondition(condition: ScreenCondition.Image): ProcessedConditionResult.Screen {
        cachedScreenResults[condition.id]?.let {
            lastConditionReusedCache = true
            return it
        }
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Image
            ?: return condition.toInvalidConditionResult()
        val width = scaling.imageArea.width()
        val height = scaling.imageArea.height()
        if (width <= 0 || height <= 0) return condition.toInvalidConditionResult()
        if (width > scaling.detectionArea.width() || height > scaling.detectionArea.height()) {
            // A display change can temporarily clip a search area. Keep the normal no-match semantics.
            return DetectionResult().toConditionResult(condition)
        }

        val cacheKey = if (imageDetector.supportsPreparedTemplateCache()) {
            "${condition.path}|${condition.area.width()}x${condition.area.height()}|${width}x${height}"
        } else null

        if (cacheKey != null) {
            onBeforeScreenDetection?.invoke()
            imageDetector.detectPreparedImage(
                cacheKey = cacheKey,
                conditionWidth = width,
                conditionHeight = height,
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
            )?.let { preparedMatch ->
                val result = preparedMatch.toConditionResult(condition)
                if (cachedFrameGeneration != null) cachedScreenResults[condition.id] = result
                return result
            }
        }

        val bitmap = bitmapSupplier(condition.path, width, height) ?: return condition.toInvalidConditionResult()

        onBeforeScreenDetection?.invoke()
        val detection = if (cacheKey != null) {
            imageDetector.prepareAndDetectImage(
                cacheKey = cacheKey,
                conditionBitmap = bitmap,
                conditionWidth = width,
                conditionHeight = height,
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
            )
        } else {
            imageDetector.detectImage(
                conditionBitmap = bitmap,
                conditionWidth = width,
                conditionHeight = height,
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
            )
        }
        val result = detection.toConditionResult(condition)
        if (cachedFrameGeneration != null) cachedScreenResults[condition.id] = result
        return result
    }

    private fun verifyNumberCondition(condition: ScreenCondition.Number): ProcessedConditionResult.Screen {
        val detection = cachedNumberDetections[condition.id]?.also {
            lastConditionReusedCache = true
        } ?: run {
            val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Number
                ?: return condition.toInvalidConditionResult()
            onBeforeScreenDetection?.invoke()
            imageDetector.detectNumber(
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
                numberFormatType = condition.numberFormatType.toDetectionNumberFormatType(),
            ).also { fresh ->
                if (cachedFrameGeneration != null) cachedNumberDetections[condition.id] = fresh
            }
        }

        val number = detection.numberDetected
        if (!detection.isDetected || number == null) return detection.toUnmatchedOcrConditionResult(condition)

        val operandValue = condition.counterValue.getComparisonValue() ?: return detection.toUnmatchedOcrConditionResult(condition)
        return detection.toConditionResult(condition, condition.comparisonOperation.matches(number, operandValue))
    }

    private fun verifyTextCondition(condition: ScreenCondition.Text): ProcessedConditionResult.Screen {
        cachedScreenResults[condition.id]?.let {
            lastConditionReusedCache = true
            return it
        }
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Text
            ?: return condition.toInvalidConditionResult()

        onBeforeScreenDetection?.invoke()
        val result = imageDetector.detectText(
            conditionText = condition.text,
            recognitionModelId = condition.alphabet.name,
            detectionArea = scaling.detectionArea,
            threshold = 100 - condition.threshold.coerceIn(0, 100),
        ).toConditionResult(condition)
        if (cachedFrameGeneration != null) cachedScreenResults[condition.id] = result
        return result
    }

    private fun CounterOperationValue.getComparisonValue(): Double? =
        when (this) {
            is CounterOperationValue.Counter -> state.getCounterValue(value)
            is CounterOperationValue.ConditionPosition -> null
            is CounterOperationValue.Number -> value
        }

    private fun DetectionResult.toConditionResult(
        condition: ScreenCondition,
        fulfilled: Boolean = isDetected == condition.shouldBeDetected,
    ): ProcessedConditionResult.Screen =
        ProcessedConditionResult.Screen(
            isFulfilled = fulfilled,
            haveBeenDetected = isDetected,
            condition = condition,
            confidenceRate = confidenceRate,
            position = scalingManager.scaleUpDetectionResult(position),
            size = scalingManager.scaleUpDetectionResult(size),
            recognizedText = recognizedText,
            detectedNumber = numberDetected,
            ocrCandidates = toProcessedCandidates(),
        )

    private fun DetectionResult.toUnmatchedOcrConditionResult(condition: ScreenCondition): ProcessedConditionResult.Screen =
        ProcessedConditionResult.Screen(
            isFulfilled = false,
            haveBeenDetected = false,
            condition = condition,
            confidenceRate = confidenceRate,
            position = null,
            size = null,
            recognizedText = recognizedText,
            detectedNumber = numberDetected,
            ocrCandidates = toProcessedCandidates(),
        )

    private fun DetectionResult.toProcessedCandidates(): List<ProcessedOcrCandidate> =
        ocrCandidates.map { candidate ->
            ProcessedOcrCandidate(
                bounds = scalingManager.scaleUpDetectionArea(candidate.bounds),
                text = candidate.text,
                recognitionConfidence = candidate.recognitionConfidence,
                matchScore = candidate.matchScore,
            )
        }

    private fun ScreenCondition.toInvalidConditionResult(): ProcessedConditionResult.Screen =
        ProcessedConditionResult.Screen(
            isFulfilled = false,
            haveBeenDetected = false,
            condition = this,
            confidenceRate = 0.0,
            position = null,
            size = null,
        )

    private fun TriggerCondition.toConditionResult(positive: Boolean): ProcessedConditionResult.Trigger =
        ProcessedConditionResult.Trigger(
            isFulfilled = positive,
            condition = this,
        )

    private fun Condition.toUnfulfilledConditionResult(): ProcessedConditionResult =
        when (this) {
            is ScreenCondition -> toInvalidConditionResult()
            is TriggerCondition -> toConditionResult(false)
        }
}

private fun ComparisonOperation.matches(value: Double, operand: Double): Boolean =
    when (this) {
        ComparisonOperation.GREATER -> value > operand
        ComparisonOperation.GREATER_OR_EQUALS -> value >= operand
        ComparisonOperation.EQUALS -> abs(value - operand) < DOUBLE_EQUALS_EPSILON
        ComparisonOperation.LOWER_OR_EQUALS -> value <= operand
        ComparisonOperation.LOWER -> value < operand
    }

private fun DomainNumberFormatType.toDetectionNumberFormatType(): DetectionNumberFormatType =
    when (this) {
        DomainNumberFormatType.AUTO -> DetectionNumberFormatType.AUTO
        DomainNumberFormatType.DOT_DECIMAL -> DetectionNumberFormatType.DOT_DECIMAL
        DomainNumberFormatType.COMMA_DECIMAL -> DetectionNumberFormatType.COMMA_DECIMAL
    }
