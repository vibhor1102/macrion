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
private const val BATCH_COND_IMAGE = 1
private const val BATCH_COND_COLOR = 2
private const val BATCH_COND_NUMBER = 3
private const val BATCH_COND_TEXT = 4
private const val BATCH_FLAG_STOP_AFTER_EVAL = 1 shl 0
private const val BATCH_FLAG_DECISION_ONLY = 1 shl 1
private const val BATCH_STATUS_EVALUATED = 1
private const val BATCH_STATUS_SKIPPED_CLEAN_ROI = 3
private const val BATCH_DESCRIPTOR_STRIDE = 10
private const val BATCH_RESULT_STRIDE = 8

internal class ConditionsVerifier(
    private val state: ProcessingState,
    private val imageDetector: ImageDetector,
    private val scalingManager: ScalingManager,
    private val bitmapSupplier: suspend (String, Int, Int) -> Bitmap?,
    private val progressListener: SmartProcessingListener? = null,
    private val debugReportTimingListener: DebugReportTimingListener? = null,
    private val onBeforeScreenDetection: (() -> Unit)? = null,
    private val observationCache: VisualObservationCache? = null,
    private val contracts: DemandDrivenContracts? = null,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
) {

    /**
     * Staged screen-condition outcomes computed during a synchronous borrowed-frame pass.
     * Committed strictly AFTER the borrowed Image is closed and before any action executes,
     * preserving exact rollback semantics on fallback.
     */
    internal class StagedBatchUpdates {
        val screenCache: MutableMap<Identifier, ProcessedConditionResult.Screen> = mutableMapOf()
        val numberDetections: MutableMap<Identifier, DetectionResult> = mutableMapOf()
        val limiterUpdates: MutableList<Pair<Identifier, ProcessedConditionResult>> = mutableListOf()
        var limiterTimestampNs: Long = 0L
        var hadRateLimitedCondition: Boolean = false
    }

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
    private var currentEventConsumesPosition: Boolean = false
    private val exactThresholdOnly: Boolean = progressListener != null || debugReportTimingListener != null

    /** Registered batch template & text handles (valid for the current session). */
    private val templateHandles: MutableMap<String, Int> = mutableMapOf()
    private val textHandles: MutableMap<String, Int> = mutableMapOf()
    private var batchDescriptors: IntArray = IntArray(BATCH_DESCRIPTOR_STRIDE * 8)
    private var batchResults: DoubleArray = DoubleArray(BATCH_RESULT_STRIDE * 8)

    fun setFrameGeneration(frameGeneration: Long?) {
        if (frameGeneration == null || frameGeneration != cachedFrameGeneration) {
            clearScreenResults()
            cachedFrameGeneration = frameGeneration
        }
    }

    fun invalidateScreenResults(
        conditionIds: Collection<Identifier>,
        clearObservationCache: Boolean = true,
    ) {
        if (clearObservationCache && conditionIds.isNotEmpty()) {
            observationCache?.clear()
        }
        for (id in conditionIds) {
            cachedScreenResults.remove(id)
            cachedNumberDetections.remove(id)
        }
    }

    fun invalidateAllObservations() {
        observationCache?.clear()
    }

    fun clearScreenResults() {
        cachedFrameGeneration = null
        cachedScreenResults.clear()
        cachedNumberDetections.clear()
        observationCache?.clear()
    }

    fun clearBatchHandles() {
        templateHandles.clear()
        textHandles.clear()
        imageDetector.clearTemplateKeys()
        imageDetector.clearTextQueries()
    }

    fun commitStagedUpdates(staged: StagedBatchUpdates) {
        if (cachedFrameGeneration != null) {
            cachedScreenResults.putAll(staged.screenCache)
            cachedNumberDetections.putAll(staged.numberDetections)
        }
        for ((condId, result) in staged.limiterUpdates) {
            state.recordConditionRun(condId, staged.limiterTimestampNs, result)
        }
    }

    /**
     * Synchronously evaluate an event's screen conditions on an already-bound borrowed Image plane
     * using ONE batched JNI crossing with per-condition `DECISION_ONLY` flags.
     *
     * Returns `null` if any condition cannot be satisfied on the borrowed plane (e.g. cold
     * prepared-template cache miss), signaling the caller to convert the exact same open Image
     * into a Bitmap fallback.
     */
    fun verifyScreenConditionsBatchedSync(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        staged: StagedBatchUpdates,
    ): ConditionsResults? {
        verificationResults.reset()
        val nowNs = elapsedRealtimeNanos()
        staged.limiterTimestampNs = nowNs

        val neededCapacity = conditions.size
        if (batchDescriptors.size < neededCapacity * BATCH_DESCRIPTOR_STRIDE) {
            batchDescriptors = IntArray(neededCapacity * BATCH_DESCRIPTOR_STRIDE)
        }
        if (batchResults.size < neededCapacity * BATCH_RESULT_STRIDE) {
            batchResults = DoubleArray(neededCapacity * BATCH_RESULT_STRIDE)
        }

        val pendingConditions = ArrayList<ScreenCondition>(neededCapacity)
        var pendingCount = 0

        for (condition in conditions) {
            val screenCond = condition as? ScreenCondition ?: return null
            if (!state.isConditionEligible(screenCond.id, screenCond.computeRate, nowNs)) {
                staged.hadRateLimitedCondition = true
                val cached = state.getCachedConditionResult(screenCond.id)
                    ?: screenCond.toUnfulfilledConditionResult()
                verificationResults.addResult(screenCond.id, cached)
                if (operator == OR && cached.isFulfilled) {
                    verificationResults.setFulfilledState(true)
                    return verificationResults
                }
                if (operator == AND && !cached.isFulfilled) {
                    verificationResults.setFulfilledState(false)
                    return verificationResults
                }
                continue
            }

            // Check single frame-local observation cache first.
            val cachedScreen = staged.screenCache[screenCond.id] ?: cachedScreenResults[screenCond.id]
            if (cachedScreen != null) {
                verificationResults.addResult(screenCond.id, cachedScreen)
                if (operator == OR && cachedScreen.isFulfilled) {
                    verificationResults.setFulfilledState(true)
                    return verificationResults
                }
                if (operator == AND && !cachedScreen.isFulfilled) {
                    verificationResults.setFulfilledState(false)
                    return verificationResults
                }
                continue
            }

            val base = pendingCount * BATCH_DESCRIPTOR_STRIDE
            val decisionOnly = contracts?.isDecisionOnly(screenCond.id) == true
            val flags = (if (decisionOnly) BATCH_FLAG_DECISION_ONLY else 0)

            when (screenCond) {
                is ScreenCondition.Image -> {
                    val scaling = scalingManager.getScreenConditionScalingInfo(screenCond) as? ScreenConditionScalingInfo.Image
                        ?: return null
                    val width = scaling.imageArea.width()
                    val height = scaling.imageArea.height()
                    if (width <= 0 || height <= 0) return null
                    if (width > scaling.detectionArea.width() || height > scaling.detectionArea.height()) {
                        val unmatched = DetectionResult().toConditionResult(screenCond)
                        staged.screenCache[screenCond.id] = unmatched
                        staged.limiterUpdates.add(screenCond.id to unmatched)
                        verificationResults.addResult(screenCond.id, unmatched)
                        if (operator == OR && unmatched.isFulfilled) {
                            verificationResults.setFulfilledState(true)
                            return verificationResults
                        }
                        if (operator == AND && !unmatched.isFulfilled) {
                            verificationResults.setFulfilledState(false)
                            return verificationResults
                        }
                        continue
                    }
                    val cacheKey = "${screenCond.path}|${screenCond.area.width()}x${screenCond.area.height()}|${width}x${height}"
                    val handle = templateHandles.getOrPut(cacheKey) {
                        imageDetector.registerTemplateKey(cacheKey, width, height)
                    }
                    if (handle < 0) return null
                    batchDescriptors[base + 0] = BATCH_COND_IMAGE
                    batchDescriptors[base + 1] = handle
                    batchDescriptors[base + 2] = if (screenCond.shouldBeDetected) 1 else 0
                    batchDescriptors[base + 3] = scaling.detectionArea.left
                    batchDescriptors[base + 4] = scaling.detectionArea.top
                    batchDescriptors[base + 5] = scaling.detectionArea.width()
                    batchDescriptors[base + 6] = scaling.detectionArea.height()
                    batchDescriptors[base + 7] = screenCond.threshold
                    batchDescriptors[base + 8] = flags
                    batchDescriptors[base + 9] = 0
                }
                is ScreenCondition.Color -> {
                    val scaling = scalingManager.getScreenConditionScalingInfo(screenCond) as? ScreenConditionScalingInfo.Color
                        ?: return null
                    batchDescriptors[base + 0] = BATCH_COND_COLOR
                    batchDescriptors[base + 1] = screenCond.color
                    batchDescriptors[base + 2] = if (screenCond.shouldBeDetected) 1 else 0
                    batchDescriptors[base + 3] = scaling.detectionArea.left
                    batchDescriptors[base + 4] = scaling.detectionArea.top
                    batchDescriptors[base + 5] = scaling.detectionArea.width()
                    batchDescriptors[base + 6] = scaling.detectionArea.height()
                    batchDescriptors[base + 7] = screenCond.threshold
                    batchDescriptors[base + 8] = flags
                    batchDescriptors[base + 9] = 0
                }
                is ScreenCondition.Text -> {
                    val scaling = scalingManager.getScreenConditionScalingInfo(screenCond) as? ScreenConditionScalingInfo.Text
                        ?: return null
                    val modelId = screenCond.alphabet.name
                    val lookup = "$modelId\n${screenCond.text}"
                    val handle = textHandles.getOrPut(lookup) {
                        imageDetector.registerTextQuery(screenCond.text, modelId)
                    }
                    if (handle < 0) return null
                    batchDescriptors[base + 0] = BATCH_COND_TEXT
                    batchDescriptors[base + 1] = handle
                    batchDescriptors[base + 2] = if (screenCond.shouldBeDetected) 1 else 0
                    batchDescriptors[base + 3] = scaling.detectionArea.left
                    batchDescriptors[base + 4] = scaling.detectionArea.top
                    batchDescriptors[base + 5] = scaling.detectionArea.width()
                    batchDescriptors[base + 6] = scaling.detectionArea.height()
                    batchDescriptors[base + 7] = 100 - screenCond.threshold.coerceIn(0, 100)
                    batchDescriptors[base + 8] = flags
                    batchDescriptors[base + 9] = 0
                }
                is ScreenCondition.Number -> {
                    val scaling = scalingManager.getScreenConditionScalingInfo(screenCond) as? ScreenConditionScalingInfo.Number
                        ?: return null
                    batchDescriptors[base + 0] = BATCH_COND_NUMBER
                    batchDescriptors[base + 1] = screenCond.numberFormatType.toDetectionNumberFormatType().ordinal
                    batchDescriptors[base + 2] = if (screenCond.shouldBeDetected) 1 else 0
                    batchDescriptors[base + 3] = scaling.detectionArea.left
                    batchDescriptors[base + 4] = scaling.detectionArea.top
                    batchDescriptors[base + 5] = scaling.detectionArea.width()
                    batchDescriptors[base + 6] = scaling.detectionArea.height()
                    batchDescriptors[base + 7] = screenCond.threshold
                    // Number conditions need comparison in Kotlin against live counter value: stop after eval.
                    batchDescriptors[base + 8] = flags or BATCH_FLAG_STOP_AFTER_EVAL
                    batchDescriptors[base + 9] = 0
                }
            }
            pendingConditions.add(screenCond)
            pendingCount++
        }

        if (pendingCount > 0) {
            val inspected = imageDetector.evaluateConditionsBatch(operator, batchDescriptors, pendingCount, batchResults)
            if (inspected <= 0) return null
            for (k in 0 until inspected) {
                val rBase = k * BATCH_RESULT_STRIDE
                val status = batchResults[rBase].toInt()
                if (status != BATCH_STATUS_EVALUATED && status != BATCH_STATUS_SKIPPED_CLEAN_ROI) return null
                val cond = pendingConditions[k]
                val isDetected = batchResults[rBase + 1] != 0.0
                val confidence = batchResults[rBase + 2]
                val cx = batchResults[rBase + 3].toInt()
                val cy = batchResults[rBase + 4].toInt()
                val w = batchResults[rBase + 5].toInt()
                val h = batchResults[rBase + 6].toInt()
                val parsedNumber = batchResults[rBase + 7].takeUnless { it.isNaN() }
                val detection = DetectionResult(
                    isDetected = isDetected,
                    position = android.graphics.Point(cx, cy),
                    size = android.graphics.Point(w, h),
                    confidenceRate = confidence,
                    numberDetected = parsedNumber,
                )
                val processed = if (cond is ScreenCondition.Number) {
                    staged.numberDetections[cond.id] = detection
                    val num = detection.numberDetected
                    val operandValue = cond.counterValue.getComparisonValue()
                    if (!detection.isDetected || num == null || operandValue == null) {
                        detection.toUnmatchedOcrConditionResult(cond)
                    } else {
                        detection.toConditionResult(cond, cond.comparisonOperation.matches(num, operandValue))
                    }
                } else {
                    detection.toConditionResult(cond).also {
                        staged.screenCache[cond.id] = it
                    }
                }
                staged.limiterUpdates.add(cond.id to processed)
                verificationResults.addResult(cond.id, processed)
                if (operator == OR && processed.isFulfilled) {
                    verificationResults.setFulfilledState(true)
                    return verificationResults
                }
                if (operator == AND && !processed.isFulfilled) {
                    verificationResults.setFulfilledState(false)
                    return verificationResults
                }
            }
            // If native stopped early at a Number condition that did not short-circuit, fall back for remaining slots.
            if (inspected < pendingCount) return null
        }

        verificationResults.setFulfilledState(operator == AND)
        return verificationResults
    }

    suspend fun verifyConditions(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        eventConsumesPosition: Boolean = false,
    ): ConditionsResults {
        currentEventConsumesPosition = eventConsumesPosition
        verificationResults.reset()
        val verificationStartedAtMs = elapsedRealtimeMs()
        val currentTsNs = elapsedRealtimeNanos()

        var verificationResult: ProcessedConditionResult
        for (condition in conditions) {
            val conditionId = condition.id
            if (!state.isConditionEligible(conditionId, condition.computeRate, currentTsNs)) {
                verificationResult = state.getCachedConditionResult(conditionId)
                    ?: condition.toUnfulfilledConditionResult()
            } else {
                verificationResult = debugReportTimingListener?.let { timingListener ->
                    lastConditionReusedCache = false
                    val startTimestampNs = elapsedRealtimeNanos()
                    val result = verifyCondition(condition, verificationStartedAtMs)
                    if (!lastConditionReusedCache) {
                        timingListener.onConditionChecked(
                            conditionId = condition.getValidId(),
                            durationNs = elapsedRealtimeNanos() - startTimestampNs,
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

        val obsKey = observationCache?.let {
            val area = scaling.detectionArea
            VisualObservationKey.ColorKey(condition.color, area.left, area.top, area.right, area.bottom)
        }
        if (obsKey != null) {
            observationCache.getColor(
                key = obsKey,
                targetThreshold = condition.threshold,
                exactThresholdOnly = exactThresholdOnly,
            )?.let { derived ->
                lastConditionReusedCache = true
                val result = derived.toConditionResult(condition)
                if (cachedFrameGeneration != null) cachedScreenResults[condition.id] = result
                return result
            }
        }

        onBeforeScreenDetection?.invoke()
        val detection = imageDetector.detectColor(
            conditionColor = condition.color,
            detectionArea = scaling.detectionArea,
            threshold = condition.threshold,
        )
        if (obsKey != null) observationCache.putColor(obsKey, condition.threshold, detection)
        val result = detection.toConditionResult(condition)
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
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Number
            ?: return condition.toInvalidConditionResult()
        val obsKey = observationCache?.let {
            val area = scaling.detectionArea
            VisualObservationKey.NumberKey(
                left = area.left,
                top = area.top,
                right = area.right,
                bottom = area.bottom,
                threshold = condition.threshold,
                format = condition.numberFormatType,
            )
        }
        val detection = cachedNumberDetections[condition.id]?.also {
            lastConditionReusedCache = true
        } ?: (if (obsKey != null) observationCache?.getNumber(obsKey) else null)?.also {
            lastConditionReusedCache = true
            if (cachedFrameGeneration != null) cachedNumberDetections[condition.id] = it
        } ?: run {
            onBeforeScreenDetection?.invoke()
            imageDetector.detectNumber(
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
                numberFormatType = condition.numberFormatType.toDetectionNumberFormatType(),
            ).also { fresh ->
                if (obsKey != null) observationCache?.putNumber(obsKey, fresh)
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
