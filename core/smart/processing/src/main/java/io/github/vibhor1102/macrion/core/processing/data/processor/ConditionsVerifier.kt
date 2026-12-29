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
import io.github.vibhor1102.macrion.core.display.recorder.FrameTileGrid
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
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
) {

    /** Controls experimental per-condition cross-frame caching backed by [FrameTileGrid]. */
    var experimentalTileGridEnabled: Boolean = true

    /** Controls experimental compiled CSE + cost-ordered evaluation (false = exact baseline). */
    var experimentalCompiledDataflowEnabled: Boolean = true

    /** Optional compiled dataflow plan attached by [ScenarioProcessor]. */
    private var compiledPlan: CompiledScenarioPlan? = null
    /** Monotonic local frame epoch so identical queries deduplicate even when frameGeneration == null. */
    private var localEpoch: Long = 0L

    private data class CachedScreenEntry(
        val result: ProcessedConditionResult.Screen,
        val cachedAtGen: Long,
        val gridEpoch: Long,
        val detectionArea: Rect,
        val threshold: Int,
        val shouldBeDetected: Boolean,
        val typeKey: String,
    )

    private data class CachedNumberEntry(
        val detection: DetectionResult,
        val cachedAtGen: Long,
        val gridEpoch: Long,
        val detectionArea: Rect,
        val threshold: Int,
    )

    /** List of results for the last call to verifyConditions. */
    private val verificationResults: ConditionsResults = ConditionsResults()

    /** Monotonic generation of the frame currently being evaluated. */
    private var cachedFrameGeneration: Long? = null
    /** Immutable dirty-tile snapshot for [cachedFrameGeneration], when available and enabled. */
    private var currentTileGrid: FrameTileGrid? = null
    /** Cached screen recognition results (Color, Image, Text). */
    private val cachedScreenResults: MutableMap<Identifier, CachedScreenEntry> = mutableMapOf()
    /** Cached raw OCR results so counter comparisons always re-evaluate freshly. */
    private val cachedNumberDetections: MutableMap<Identifier, CachedNumberEntry> = mutableMapOf()
    /** Set when the current condition reused a cached recognition result instead of invoking native detection. */
    private var lastConditionReusedCache: Boolean = false
    /** True if the most recent verification call skipped at least one rate-limited condition. */
    var lastVerificationHadIneligibleCondition: Boolean = false
        private set

    /** Cached integer handles for batched native evaluation (zero per-frame string allocations). */
    private val templateHandles: MutableMap<String, Int> = mutableMapOf()
    private val textQueryHandles: MutableMap<Pair<String, String>, Int> = mutableMapOf()
    private var batchDescriptors: IntArray = IntArray(BATCH_DESC_STRIDE * 16)
    private var batchResults: DoubleArray = DoubleArray(BATCH_RESULT_STRIDE * 16)

    fun clearBatchHandles() {
        templateHandles.clear()
        textQueryHandles.clear()
        imageDetector.clearTemplateKeys()
        imageDetector.clearTextQueries()
    }

    fun attachCompiledPlan(plan: CompiledScenarioPlan?) {
        compiledPlan = plan
        plan?.clearAll()
    }

    fun setFrameGeneration(frameGeneration: Long?, tileGrid: FrameTileGrid? = null) {
        if (frameGeneration == null) {
            clearScreenResults()
            localEpoch++
            return
        }

        if (experimentalTileGridEnabled && tileGrid != null) {
            val previousGrid = currentTileGrid
            val previousGen = cachedFrameGeneration
            if (previousGrid == null ||
                previousGrid.epoch != tileGrid.epoch ||
                (previousGen != null && frameGeneration < previousGen)
            ) {
                cachedScreenResults.clear()
                cachedNumberDetections.clear()
                compiledPlan?.clearAll()
            }
            cachedFrameGeneration = frameGeneration
            currentTileGrid = tileGrid
            return
        }

        if (currentTileGrid != null || frameGeneration != cachedFrameGeneration) {
            clearScreenResults()
            cachedFrameGeneration = frameGeneration
            localEpoch++
        }
        currentTileGrid = null
    }

    fun invalidateScreenResults(conditionIds: Collection<Identifier>) {
        for (id in conditionIds) {
            cachedScreenResults.remove(id)
            cachedNumberDetections.remove(id)
        }
        compiledPlan?.invalidateConditionIds(conditionIds)
    }

    fun clearScreenResults() {
        cachedFrameGeneration = null
        currentTileGrid = null
        cachedScreenResults.clear()
        cachedNumberDetections.clear()
        compiledPlan?.clearAll()
    }

    private fun isCacheEntryValid(
        cachedAtGen: Long,
        gridEpoch: Long,
        cachedArea: Rect,
        cachedThreshold: Int,
        detectionArea: Rect,
        threshold: Int,
    ): Boolean {
        val currentGen = cachedFrameGeneration ?: return false
        if (cachedThreshold != threshold || cachedArea != detectionArea) return false
        val grid = if (experimentalTileGridEnabled) currentTileGrid else null
        if (grid == null) {
            return cachedAtGen == currentGen
        }
        return grid.isRoiCleanSince(detectionArea, cachedAtGen, gridEpoch)
    }

    private fun currentGridEpoch(): Long =
        if (experimentalTileGridEnabled) currentTileGrid?.epoch ?: 0L else 0L

    /**
     * Synchronous, zero-suspension trigger evaluation for reactive trigger checks inside a
     * zero-copy borrowed-frame scope (triggers never read the screen buffer or suspend).
     */
    fun verifyTriggerConditionsSync(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        verificationStartedAtMs: Long = elapsedRealtimeMs(),
    ): ConditionsResults? {
        verificationResults.reset()
        val currentTsNs = elapsedRealtimeNanos()
        var fulfilledState = (operator == AND)

        for (condition in conditions) {
            if (condition !is TriggerCondition) return null
            val conditionId = condition.id
            val result: ProcessedConditionResult =
                if (!state.isConditionEligible(conditionId, condition.computeRate, currentTsNs)) {
                    state.getCachedConditionResult(conditionId) ?: condition.toUnfulfilledConditionResult()
                } else {
                    val computed = condition.toConditionResult(verifyTriggerCondition(condition, verificationStartedAtMs))
                    state.recordConditionRun(conditionId, currentTsNs, computed)
                    computed
                }

            verificationResults.addResult(conditionId, result)
            if (operator == OR && result.isFulfilled) {
                fulfilledState = true
                break
            }
            if (operator == AND && !result.isFulfilled) {
                fulfilledState = false
                break
            }
        }
        verificationResults.setFulfilledState(fulfilledState)
        return verificationResults
    }

    /**
     * Unified synchronous, zero-suspension batch evaluation of a screen event's conditions against
     * an already-bound zero-copy direct screen buffer.
     *
     * Combines all three breakthroughs:
     * 1. Canonical CSE slot lookup & population via [CompiledScenarioPlan] (deduplicates identical
     *    visual queries across events, including positive/negated pairs, with zero JNI).
     * 2. Cost-ordered short-circuit evaluation (`COLOR < IMAGE < NUMBER < TEXT`) when [eventPlan]
     *    is present and has no timer side effects, while preserving exact original condition order
     *    in the returned [ConditionsResults].
     * 3. Batched native evaluation via [ImageDetector.evaluateConditionsBatch] with integer handles
     *    and zero per-condition JNI crossings.
     *
     * Returns `null` if any eligible IMAGE template is cold (CACHE_MISS) so the caller can close
     * the borrowed Image cleanly and fall back to the bitmap path to prepare it.
     */
    fun verifyScreenConditionsBatchedSync(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        eventPlan: CompiledEventPlan? = null,
    ): ConditionsResults? {
        verificationResults.reset()
        lastVerificationHadIneligibleCondition = false
        val currentTsNs = elapsedRealtimeNanos()
        val count = conditions.size
        if (count == 0) {
            verificationResults.setFulfilledState(operator == AND)
            return verificationResults
        }

        val activePlan = if (experimentalCompiledDataflowEnabled) compiledPlan else null
        val useCompiled = activePlan != null && eventPlan != null && eventPlan.nodes.size == count
        val epoch = cachedFrameGeneration ?: localEpoch

        if (batchDescriptors.size < count * BATCH_DESC_STRIDE) {
            batchDescriptors = IntArray(count * BATCH_DESC_STRIDE)
        }
        if (batchResults.size < count * BATCH_RESULT_STRIDE) {
            batchResults = DoubleArray(count * BATCH_RESULT_STRIDE)
        }

        val orderedResults = arrayOfNulls<ProcessedConditionResult>(count)
        var shortCircuited = false
        var fulfilledState = (operator == AND)

        val stepCount = count
        var step = 0
        while (step < stepCount) {
            val origIdx = if (useCompiled) eventPlan!!.evalOrder[step] else step
            val cond = conditions[origIdx]
            if (cond !is ScreenCondition) return null
            val node = if (useCompiled) eventPlan!!.nodes[origIdx] else null

            // 1. Rate-limiter eligibility check
            if (!state.isConditionEligible(cond.id, cond.computeRate, currentTsNs)) {
                lastVerificationHadIneligibleCondition = true
                val cached = state.getCachedConditionResult(cond.id) ?: cond.toUnfulfilledConditionResult()
                orderedResults[origIdx] = cached
                if (operator == OR && cached.isFulfilled) {
                    fulfilledState = true
                    shortCircuited = true
                    break
                }
                if (operator == AND && !cached.isFulfilled) {
                    fulfilledState = false
                    shortCircuited = true
                    break
                }
                step++
                continue
            }

            // 2. Canonical CSE slot hit (instant O(1) across all events, even negated vs positive!)
            if (useCompiled && node != null && node.querySlot >= 0 &&
                activePlan!!.slotEpochs[node.querySlot] == epoch
            ) {
                val slotDet = activePlan.slotResults[node.querySlot]
                if (slotDet != null) {
                    val result = slotDet.toConditionResultFromSlot(cond)
                    state.recordConditionRun(cond.id, currentTsNs, result)
                    orderedResults[origIdx] = result
                    if (operator == OR && result.isFulfilled) {
                        fulfilledState = true
                        shortCircuited = true
                        break
                    }
                    if (operator == AND && !result.isFulfilled) {
                        fulfilledState = false
                        shortCircuited = true
                        break
                    }
                    step++
                    continue
                }
            }

            // 3. Per-condition tile-grid / same-frame cache hit
            val cachedScreen = lookupCachedScreenResult(cond)
            if (cachedScreen != null) {
                orderedResults[origIdx] = cachedScreen
                if (operator == OR && cachedScreen.isFulfilled) {
                    fulfilledState = true
                    shortCircuited = true
                    break
                }
                if (operator == AND && !cachedScreen.isFulfilled) {
                    fulfilledState = false
                    shortCircuited = true
                    break
                }
                step++
                continue
            }

            // 4. Pack a contiguous run of eligible uncached ScreenConditions into ONE JNI batch call
            val runStartStep = step
            var runLen = 0
            while (step < stepCount) {
                val cIdx = if (useCompiled) eventPlan!!.evalOrder[step] else step
                val c = conditions[cIdx]
                if (c !is ScreenCondition) break
                val cNode = if (useCompiled) eventPlan!!.nodes[cIdx] else null
                if (!state.isConditionEligible(c.id, c.computeRate, currentTsNs)) break
                if (useCompiled && cNode != null && cNode.querySlot >= 0 &&
                    activePlan!!.slotEpochs[cNode.querySlot] == epoch &&
                    activePlan.slotResults[cNode.querySlot] != null
                ) break
                if (lookupCachedScreenResult(c) != null) break

                val dBase = runLen * BATCH_DESC_STRIDE
                val packed = packBatchDescriptor(c, cNode, batchDescriptors, dBase) ?: return null
                if (!packed) return null
                runLen++
                step++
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
                val cIdx = if (useCompiled) eventPlan!!.evalOrder[runStartStep + k] else (runStartStep + k)
                val c = conditions[cIdx] as ScreenCondition
                val cNode = if (useCompiled) eventPlan!!.nodes[cIdx] else null
                val rBase = k * BATCH_RESULT_STRIDE
                val status = batchResults[rBase].toInt()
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

                // Populate canonical CSE slot for subsequent events on this frame!
                if (useCompiled && cNode != null && cNode.querySlot >= 0) {
                    activePlan!!.slotResults[cNode.querySlot] = detection
                    activePlan.slotEpochs[cNode.querySlot] = epoch
                }

                val result = detection.toConditionResultFromSlot(c)
                cachedFrameGeneration?.let { gen ->
                    val gridEpoch = currentGridEpoch()
                    val scalingArea = cNode?.scalingInfo?.let {
                        when (it) {
                            is ScreenConditionScalingInfo.Color -> it.detectionArea
                            is ScreenConditionScalingInfo.Image -> it.detectionArea
                            is ScreenConditionScalingInfo.Number -> it.detectionArea
                            is ScreenConditionScalingInfo.Text -> it.detectionArea
                        }
                    } ?: (scalingManager.getScreenConditionScalingInfo(c)?.let {
                        when (it) {
                            is ScreenConditionScalingInfo.Color -> it.detectionArea
                            is ScreenConditionScalingInfo.Image -> it.detectionArea
                            is ScreenConditionScalingInfo.Number -> it.detectionArea
                            is ScreenConditionScalingInfo.Text -> it.detectionArea
                        }
                    })
                    if (scalingArea != null) {
                        if (c is ScreenCondition.Number) {
                            cachedNumberDetections[c.id] = CachedNumberEntry(
                                detection = detection,
                                cachedAtGen = gen,
                                gridEpoch = gridEpoch,
                                detectionArea = Rect(scalingArea),
                                threshold = c.threshold,
                            )
                        } else {
                            cachedScreenResults[c.id] = CachedScreenEntry(
                                result = result,
                                cachedAtGen = gen,
                                gridEpoch = gridEpoch,
                                detectionArea = Rect(scalingArea),
                                threshold = c.threshold,
                                shouldBeDetected = c.shouldBeDetected,
                                typeKey = c.javaClass.simpleName,
                            )
                        }
                    }
                }

                state.recordConditionRun(c.id, currentTsNs, result)
                orderedResults[cIdx] = result

                if (operator == OR && result.isFulfilled) {
                    fulfilledState = true
                    shortCircuited = true
                    break
                }
                if (operator == AND && !result.isFulfilled) {
                    fulfilledState = false
                    shortCircuited = true
                    break
                }
            }
            if (shortCircuited) break
        }

        // Emit results in EXACT original condition list order so getFirstScreenConditionDetectedResult() matches baseline.
        for (i in 0 until count) {
            orderedResults[i]?.let { verificationResults.addResult(conditions[i].id, it) }
        }
        verificationResults.setFulfilledState(fulfilledState)
        return verificationResults
    }

    private fun DetectionResult.toConditionResultFromSlot(c: ScreenCondition): ProcessedConditionResult.Screen =
        if (c is ScreenCondition.Number) {
            val number = numberDetected
            if (!isDetected || number == null) {
                toUnmatchedOcrConditionResult(c)
            } else {
                val operand = c.counterValue.getComparisonValue()
                if (operand == null) toUnmatchedOcrConditionResult(c)
                else toConditionResult(c, c.comparisonOperation.matches(number, operand))
            }
        } else {
            toConditionResult(c)
        }

    private fun lookupCachedScreenResult(cond: ScreenCondition): ProcessedConditionResult.Screen? {
        val currentGen = cachedFrameGeneration ?: return null
        return if (cond is ScreenCondition.Number) {
            cachedNumberDetections[cond.id]?.takeIf { entry ->
                if (experimentalTileGridEnabled && currentTileGrid != null) {
                    currentTileGrid!!.isRoiCleanSince(entry.detectionArea, entry.cachedAtGen, entry.gridEpoch) &&
                        entry.threshold == cond.threshold
                } else {
                    entry.cachedAtGen == currentGen && entry.threshold == cond.threshold
                }
            }?.detection?.toConditionResultFromSlot(cond)
        } else {
            cachedScreenResults[cond.id]?.takeIf { entry ->
                if (experimentalTileGridEnabled && currentTileGrid != null) {
                    currentTileGrid!!.isRoiCleanSince(entry.detectionArea, entry.cachedAtGen, entry.gridEpoch) &&
                        entry.threshold == cond.threshold &&
                        entry.shouldBeDetected == cond.shouldBeDetected
                } else {
                    entry.cachedAtGen == currentGen &&
                        entry.threshold == cond.threshold &&
                        entry.shouldBeDetected == cond.shouldBeDetected
                }
            }?.result
        }
    }

    private fun packBatchDescriptor(
        condition: ScreenCondition,
        node: CompiledConditionNode?,
        dst: IntArray,
        base: Int,
    ): Boolean? {
        val flags = (if (condition.shouldBeDetected) BATCH_FLAG_SHOULD_BE_DETECTED else 0) or
            (if (condition is ScreenCondition.Number) BATCH_FLAG_STOP_AFTER_EVAL else 0)
        return when (condition) {
            is ScreenCondition.Color -> {
                val scaling = (node?.scalingInfo ?: scalingManager.getScreenConditionScalingInfo(condition))
                    as? ScreenConditionScalingInfo.Color ?: return null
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
                val scaling = (node?.scalingInfo ?: scalingManager.getScreenConditionScalingInfo(condition))
                    as? ScreenConditionScalingInfo.Image ?: return null
                val w = scaling.imageArea.width()
                val h = scaling.imageArea.height()
                if (w <= 0 || h <= 0) return null
                val cacheKey = node?.templateCacheKey
                    ?: "${condition.path}|${condition.area.width()}x${condition.area.height()}|${w}x${h}"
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
                val scaling = (node?.scalingInfo ?: scalingManager.getScreenConditionScalingInfo(condition))
                    as? ScreenConditionScalingInfo.Number ?: return null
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
                val scaling = (node?.scalingInfo ?: scalingManager.getScreenConditionScalingInfo(condition))
                    as? ScreenConditionScalingInfo.Text ?: return null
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

    suspend fun verifyConditions(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        eventPlan: CompiledEventPlan? = null,
    ): ConditionsResults {
        val activePlan = if (experimentalCompiledDataflowEnabled) compiledPlan else null
        if (activePlan != null && eventPlan != null) {
            return verifyConditionsCompiled(operator, conditions, activePlan, eventPlan)
        }
        verificationResults.reset()
        lastVerificationHadIneligibleCondition = false
        val verificationStartedAtMs = elapsedRealtimeMs()
        val currentTsNs = elapsedRealtimeNanos()

        var verificationResult: ProcessedConditionResult
        for (condition in conditions) {
            val conditionId = condition.id
            if (!state.isConditionEligible(conditionId, condition.computeRate, currentTsNs)) {
                lastVerificationHadIneligibleCondition = true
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

    /**
     * Evaluates an event using its precompiled CSE query slots and cost-ordered schedule
     * (Triggers < Color < Image < OCR), while flushing results into [verificationResults]
     * strictly in original condition-list order so `getFirstScreenConditionDetectedResult()`
     * matches the baseline verbatim.
     */
    private suspend fun verifyConditionsCompiled(
        @ConditionOperator operator: Int,
        conditions: List<Condition>,
        plan: CompiledScenarioPlan,
        eventPlan: CompiledEventPlan,
    ): ConditionsResults {
        verificationResults.reset()
        lastVerificationHadIneligibleCondition = false
        val verificationStartedAtMs = elapsedRealtimeMs()
        val currentTsNs = elapsedRealtimeNanos()
        val orderedResults = arrayOfNulls<ProcessedConditionResult>(conditions.size)
        val epoch = cachedFrameGeneration ?: localEpoch

        var shortCircuited = false
        var fulfilledState = (operator == AND)

        for (step in eventPlan.evalOrder.indices) {
            val idx = eventPlan.evalOrder[step]
            val condition = conditions[idx]
            val node = eventPlan.nodes[idx]
            val conditionId = node.conditionId

            val result: ProcessedConditionResult =
                if (!state.isConditionEligible(conditionId, condition.computeRate, currentTsNs)) {
                    lastVerificationHadIneligibleCondition = true
                    state.getCachedConditionResult(conditionId) ?: condition.toUnfulfilledConditionResult()
                } else {
                    val computed = debugReportTimingListener?.let { timingListener ->
                        lastConditionReusedCache = false
                        val startTimestampNs = elapsedRealtimeNanos()
                        val r = verifyConditionCompiled(condition, node, plan, epoch, verificationStartedAtMs)
                        if (!lastConditionReusedCache) {
                            timingListener.onConditionChecked(
                                conditionId = condition.getValidId(),
                                durationNs = elapsedRealtimeNanos() - startTimestampNs,
                                fulfilled = r.isFulfilled,
                            )
                        }
                        r
                    } ?: verifyConditionCompiled(condition, node, plan, epoch, verificationStartedAtMs)

                    state.recordConditionRun(conditionId, currentTsNs, computed)
                    computed
                }

            orderedResults[idx] = result

            if (operator == OR && result.isFulfilled) {
                fulfilledState = true
                shortCircuited = true
                break
            }
            if (operator == AND && !result.isFulfilled) {
                fulfilledState = false
                shortCircuited = true
                break
            }

            currentCoroutineContext().ensureActive()
        }

        for (i in orderedResults.indices) {
            val r = orderedResults[i] ?: continue
            verificationResults.addResult(conditions[i].id, r)
        }
        verificationResults.setFulfilledState(if (shortCircuited) fulfilledState else (operator == AND))
        return verificationResults
    }

    private suspend fun verifyConditionCompiled(
        condition: Condition,
        node: CompiledConditionNode,
        plan: CompiledScenarioPlan,
        epoch: Long,
        verificationStartedAtMs: Long,
    ): ProcessedConditionResult = when (condition) {
        is TriggerCondition -> condition.toConditionResult(verifyTriggerCondition(condition, verificationStartedAtMs))
        is ScreenCondition -> {
            progressListener?.onScreenConditionProcessingStarted()
            val screenResult = when (condition) {
                is ScreenCondition.Color -> {
                    val scaling = node.scalingInfo as? ScreenConditionScalingInfo.Color
                        ?: return condition.toInvalidConditionResult().also { progressListener?.onScreenConditionProcessingCompleted(it) }
                    val raw = plan.getCached(node.querySlot, epoch)?.also { lastConditionReusedCache = true }
                        ?: run {
                            onBeforeScreenDetection?.invoke()
                            imageDetector.detectColor(
                                conditionColor = condition.color,
                                detectionArea = scaling.detectionArea,
                                threshold = condition.threshold,
                            ).also { plan.putCached(node.querySlot, epoch, it) }
                        }
                    raw.toConditionResult(condition)
                }
                is ScreenCondition.Image -> {
                    val scaling = node.scalingInfo as? ScreenConditionScalingInfo.Image
                        ?: return condition.toInvalidConditionResult().also { progressListener?.onScreenConditionProcessingCompleted(it) }
                    val width = scaling.imageArea.width()
                    val height = scaling.imageArea.height()
                    if (width <= 0 || height <= 0) {
                        return condition.toInvalidConditionResult().also { progressListener?.onScreenConditionProcessingCompleted(it) }
                    }
                    if (width > scaling.detectionArea.width() || height > scaling.detectionArea.height()) {
                        return DetectionResult().toConditionResult(condition).also { progressListener?.onScreenConditionProcessingCompleted(it) }
                    }
                    val raw = plan.getCached(node.querySlot, epoch)?.also { lastConditionReusedCache = true }
                        ?: run {
                            val cacheKey = node.templateCacheKey
                            val preparedHit = if (cacheKey != null) {
                                onBeforeScreenDetection?.invoke()
                                imageDetector.detectPreparedImage(
                                    cacheKey = cacheKey,
                                    conditionWidth = width,
                                    conditionHeight = height,
                                    detectionArea = scaling.detectionArea,
                                    threshold = condition.threshold,
                                )
                            } else null
                            (preparedHit ?: run {
                                val bitmap = bitmapSupplier(condition.path, width, height)
                                    ?: return condition.toInvalidConditionResult().also { progressListener?.onScreenConditionProcessingCompleted(it) }
                                onBeforeScreenDetection?.invoke()
                                if (cacheKey != null) {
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
                            }).also { plan.putCached(node.querySlot, epoch, it) }
                        }
                    raw.toConditionResult(condition)
                }
                is ScreenCondition.Text -> {
                    val scaling = node.scalingInfo as? ScreenConditionScalingInfo.Text
                        ?: return condition.toInvalidConditionResult().also { progressListener?.onScreenConditionProcessingCompleted(it) }
                    val raw = plan.getCached(node.querySlot, epoch)?.also { lastConditionReusedCache = true }
                        ?: run {
                            onBeforeScreenDetection?.invoke()
                            imageDetector.detectText(
                                conditionText = condition.text,
                                recognitionModelId = condition.alphabet.name,
                                detectionArea = scaling.detectionArea,
                                threshold = 100 - condition.threshold.coerceIn(0, 100),
                            ).also { plan.putCached(node.querySlot, epoch, it) }
                        }
                    raw.toConditionResult(condition)
                }
                is ScreenCondition.Number -> {
                    val scaling = node.scalingInfo as? ScreenConditionScalingInfo.Number
                        ?: return condition.toInvalidConditionResult().also { progressListener?.onScreenConditionProcessingCompleted(it) }
                    val raw = plan.getCached(node.querySlot, epoch)?.also { lastConditionReusedCache = true }
                        ?: run {
                            onBeforeScreenDetection?.invoke()
                            imageDetector.detectNumber(
                                detectionArea = scaling.detectionArea,
                                threshold = condition.threshold,
                                numberFormatType = condition.numberFormatType.toDetectionNumberFormatType(),
                            ).also { plan.putCached(node.querySlot, epoch, it) }
                        }
                    val number = raw.numberDetected
                    if (!raw.isDetected || number == null) {
                        raw.toUnmatchedOcrConditionResult(condition)
                    } else {
                        val operandValue = condition.counterValue.getComparisonValue()
                        if (operandValue == null) raw.toUnmatchedOcrConditionResult(condition)
                        else raw.toConditionResult(condition, condition.comparisonOperation.matches(number, operandValue))
                    }
                }
            }
            progressListener?.onScreenConditionProcessingCompleted(screenResult)
            screenResult
        }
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
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Color
            ?: return condition.toInvalidConditionResult()
        val typeKey = "color:${condition.color}"
        cachedScreenResults[condition.id]?.let { entry ->
            if (entry.typeKey == typeKey &&
                entry.shouldBeDetected == condition.shouldBeDetected &&
                isCacheEntryValid(
                    cachedAtGen = entry.cachedAtGen,
                    gridEpoch = entry.gridEpoch,
                    cachedArea = entry.detectionArea,
                    cachedThreshold = entry.threshold,
                    detectionArea = scaling.detectionArea,
                    threshold = condition.threshold,
                )
            ) {
                lastConditionReusedCache = true
                return entry.result
            }
        }

        onBeforeScreenDetection?.invoke()
        val result = imageDetector.detectColor(
            conditionColor = condition.color,
            detectionArea = scaling.detectionArea,
            threshold = condition.threshold,
        ).toConditionResult(condition)
        cachedFrameGeneration?.let { gen ->
            cachedScreenResults[condition.id] = CachedScreenEntry(
                result = result,
                cachedAtGen = gen,
                gridEpoch = currentGridEpoch(),
                detectionArea = Rect(scaling.detectionArea),
                threshold = condition.threshold,
                shouldBeDetected = condition.shouldBeDetected,
                typeKey = typeKey,
            )
        }
        return result
    }

    private suspend fun verifyImageCondition(condition: ScreenCondition.Image): ProcessedConditionResult.Screen {
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Image
            ?: return condition.toInvalidConditionResult()
        val width = scaling.imageArea.width()
        val height = scaling.imageArea.height()
        if (width <= 0 || height <= 0) return condition.toInvalidConditionResult()
        if (width > scaling.detectionArea.width() || height > scaling.detectionArea.height()) {
            // A display change can temporarily clip a search area. Keep the normal no-match semantics.
            return DetectionResult().toConditionResult(condition)
        }

        val typeKey = "image:${condition.path}|${width}x${height}"
        cachedScreenResults[condition.id]?.let { entry ->
            if (entry.typeKey == typeKey &&
                entry.shouldBeDetected == condition.shouldBeDetected &&
                isCacheEntryValid(
                    cachedAtGen = entry.cachedAtGen,
                    gridEpoch = entry.gridEpoch,
                    cachedArea = entry.detectionArea,
                    cachedThreshold = entry.threshold,
                    detectionArea = scaling.detectionArea,
                    threshold = condition.threshold,
                )
            ) {
                lastConditionReusedCache = true
                return entry.result
            }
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
                cachedFrameGeneration?.let { gen ->
                    cachedScreenResults[condition.id] = CachedScreenEntry(
                        result = result,
                        cachedAtGen = gen,
                        gridEpoch = currentGridEpoch(),
                        detectionArea = Rect(scaling.detectionArea),
                        threshold = condition.threshold,
                        shouldBeDetected = condition.shouldBeDetected,
                        typeKey = typeKey,
                    )
                }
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
        cachedFrameGeneration?.let { gen ->
            cachedScreenResults[condition.id] = CachedScreenEntry(
                result = result,
                cachedAtGen = gen,
                gridEpoch = currentGridEpoch(),
                detectionArea = Rect(scaling.detectionArea),
                threshold = condition.threshold,
                shouldBeDetected = condition.shouldBeDetected,
                typeKey = typeKey,
            )
        }
        return result
    }

    private fun verifyNumberCondition(condition: ScreenCondition.Number): ProcessedConditionResult.Screen {
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Number
            ?: return condition.toInvalidConditionResult()
        val cachedEntry = cachedNumberDetections[condition.id]?.takeIf { entry ->
            isCacheEntryValid(
                cachedAtGen = entry.cachedAtGen,
                gridEpoch = entry.gridEpoch,
                cachedArea = entry.detectionArea,
                cachedThreshold = entry.threshold,
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
            )
        }
        val detection = cachedEntry?.detection?.also {
            lastConditionReusedCache = true
        } ?: run {
            onBeforeScreenDetection?.invoke()
            imageDetector.detectNumber(
                detectionArea = scaling.detectionArea,
                threshold = condition.threshold,
                numberFormatType = condition.numberFormatType.toDetectionNumberFormatType(),
            ).also { fresh ->
                cachedFrameGeneration?.let { gen ->
                    cachedNumberDetections[condition.id] = CachedNumberEntry(
                        detection = fresh,
                        cachedAtGen = gen,
                        gridEpoch = currentGridEpoch(),
                        detectionArea = Rect(scaling.detectionArea),
                        threshold = condition.threshold,
                    )
                }
            }
        }

        val number = detection.numberDetected
        if (!detection.isDetected || number == null) return detection.toUnmatchedOcrConditionResult(condition)

        val operandValue = condition.counterValue.getComparisonValue() ?: return detection.toUnmatchedOcrConditionResult(condition)
        return detection.toConditionResult(condition, condition.comparisonOperation.matches(number, operandValue))
    }

    private fun verifyTextCondition(condition: ScreenCondition.Text): ProcessedConditionResult.Screen {
        val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Text
            ?: return condition.toInvalidConditionResult()
        val typeKey = "text:${condition.alphabet.name}:${condition.text}"
        cachedScreenResults[condition.id]?.let { entry ->
            if (entry.typeKey == typeKey &&
                entry.shouldBeDetected == condition.shouldBeDetected &&
                isCacheEntryValid(
                    cachedAtGen = entry.cachedAtGen,
                    gridEpoch = entry.gridEpoch,
                    cachedArea = entry.detectionArea,
                    cachedThreshold = entry.threshold,
                    detectionArea = scaling.detectionArea,
                    threshold = condition.threshold,
                )
            ) {
                lastConditionReusedCache = true
                return entry.result
            }
        }

        onBeforeScreenDetection?.invoke()
        val result = imageDetector.detectText(
            conditionText = condition.text,
            recognitionModelId = condition.alphabet.name,
            detectionArea = scaling.detectionArea,
            threshold = 100 - condition.threshold.coerceIn(0, 100),
        ).toConditionResult(condition)
        cachedFrameGeneration?.let { gen ->
            cachedScreenResults[condition.id] = CachedScreenEntry(
                result = result,
                cachedAtGen = gen,
                gridEpoch = currentGridEpoch(),
                detectionArea = Rect(scaling.detectionArea),
                threshold = condition.threshold,
                shouldBeDetected = condition.shouldBeDetected,
                typeKey = typeKey,
            )
        }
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
