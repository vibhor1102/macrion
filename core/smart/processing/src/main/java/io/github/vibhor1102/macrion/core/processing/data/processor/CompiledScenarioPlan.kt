/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.processing.data.processor

import android.graphics.Rect
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo

/**
 * Canonical visual query key for Common-Subexpression Elimination (CSE) across all events
 * and conditions in a scenario. Deliberately excludes `shouldBeDetected` and Number counter
 * comparisons so identical native detections execute at most once per frame epoch.
 */
internal sealed interface CanonicalQueryKey {
    data class Color(
        val color: Int,
        val areaLeft: Int,
        val areaTop: Int,
        val areaRight: Int,
        val areaBottom: Int,
        val threshold: Int,
    ) : CanonicalQueryKey

    data class Image(
        val path: String,
        val srcWidth: Int,
        val srcHeight: Int,
        val scaledWidth: Int,
        val scaledHeight: Int,
        val areaLeft: Int,
        val areaTop: Int,
        val areaRight: Int,
        val areaBottom: Int,
        val threshold: Int,
    ) : CanonicalQueryKey

    data class Text(
        val text: String,
        val alphabetName: String,
        val areaLeft: Int,
        val areaTop: Int,
        val areaRight: Int,
        val areaBottom: Int,
        val normalizedThreshold: Int,
    ) : CanonicalQueryKey

    data class Number(
        val areaLeft: Int,
        val areaTop: Int,
        val areaRight: Int,
        val areaBottom: Int,
        val threshold: Int,
        val numberFormatName: String,
    ) : CanonicalQueryKey
}

/** Precompiled per-condition metadata avoiding per-frame HashMap lookups and string allocations. */
internal class CompiledConditionNode(
    val originalIndex: Int,
    val conditionId: Identifier,
    val querySlot: Int,  // -1 for trigger or invalid scaling
    val costTier: Int,   // 0=trigger, 1=color, 2=image, 3=ocr
    val scalingInfo: ScreenConditionScalingInfo?,
    val templateCacheKey: String?,
)

/** Precompiled per-event evaluation plan with cost-ordered read-only schedule and prebuilt IDs. */
internal class CompiledEventPlan(
    val conditionIds: List<Identifier>,
    val nodes: Array<CompiledConditionNode>,
    val evalOrder: IntArray,
    val hasTimerSideEffect: Boolean,
)

/**
 * Compiled scenario dataflow plan providing:
 * 1. Flat slot-indexed Common-Subexpression Elimination (CSE) across identical visual queries.
 * 2. Pre-resolved ScalingManager info & Image template cacheKey strings.
 * 3. Prebuilt event condition ID lists (zero per-fire `.map { it.id }` allocations).
 * 4. Cost-ordered read-only short-circuit schedules (Color < Image < Text/Number OCR) for
 *    events without timer side effects, preserving original condition-list result order.
 */
internal class CompiledScenarioPlan(
    val queryCount: Int,
    private val eventPlans: Map<Identifier, CompiledEventPlan>,
    private val conditionQuerySlot: Map<Identifier, Int>,
) {
    /** Flat per-slot raw DetectionResult cache (indexed by querySlot). */
    val slotResults: Array<DetectionResult?> = arrayOfNulls(queryCount)
    /** Monotonic epoch at which each slot was computed. */
    val slotEpochs: LongArray = LongArray(queryCount)

    fun eventPlan(eventId: Identifier): CompiledEventPlan? = eventPlans[eventId]

    fun clearAll() {
        slotResults.fill(null)
        slotEpochs.fill(0L)
    }

    fun invalidateConditionIds(conditionIds: Collection<Identifier>) {
        for (id in conditionIds) {
            val slot = conditionQuerySlot[id] ?: continue
            slotResults[slot] = null
            slotEpochs[slot] = 0L
        }
    }

    fun getCached(slot: Int, currentEpoch: Long): DetectionResult? {
        if (slot < 0 || slot >= queryCount) return null
        if (slotEpochs[slot] != currentEpoch) return null
        return slotResults[slot]
    }

    fun putCached(slot: Int, currentEpoch: Long, result: DetectionResult) {
        if (slot < 0 || slot >= queryCount) return
        slotResults[slot] = result
        slotEpochs[slot] = currentEpoch
    }

    companion object {
        fun compile(
            events: List<Event>,
            scalingManager: ScalingManager,
            supportsPreparedCache: Boolean,
        ): CompiledScenarioPlan {
            val keyToSlot = HashMap<CanonicalQueryKey, Int>()
            val condToSlot = HashMap<Identifier, Int>()
            val eventPlans = HashMap<Identifier, CompiledEventPlan>(events.size)

            fun intern(key: CanonicalQueryKey): Int =
                keyToSlot.getOrPut(key) { keyToSlot.size }

            for (event in events) {
                val conditions = event.conditions
                val condIds = ArrayList<Identifier>(conditions.size)
                val nodes = Array<CompiledConditionNode>(conditions.size) { index ->
                    val condition = conditions[index]
                    condIds.add(condition.id)
                    compileCondition(index, condition, scalingManager, supportsPreparedCache, ::intern).also { node ->
                        if (node.querySlot >= 0) {
                            condToSlot[condition.id] = node.querySlot
                        }
                    }
                }
                val hasTimer = conditions.any { it is TriggerCondition.OnTimerReached }
                val evalOrder = IntArray(conditions.size) { it }
                if (!hasTimer && conditions.size > 1) {
                    // Cost-order read-only evaluation: triggers (0) < Color (1) < Image (2) < OCR (3).
                    // Stable tie-breaking keeps original condition order within each cost tier.
                    val sorted = evalOrder.sortedWith(
                        compareBy<Int> { nodes[it].costTier }.thenBy { it }
                    )
                    for (i in sorted.indices) evalOrder[i] = sorted[i]
                }
                eventPlans[event.id] = CompiledEventPlan(
                    conditionIds = condIds,
                    nodes = nodes,
                    evalOrder = evalOrder,
                    hasTimerSideEffect = hasTimer,
                )
            }

            return CompiledScenarioPlan(
                queryCount = keyToSlot.size,
                eventPlans = eventPlans,
                conditionQuerySlot = condToSlot,
            )
        }

        private fun compileCondition(
            index: Int,
            condition: Condition,
            scalingManager: ScalingManager,
            supportsPreparedCache: Boolean,
            intern: (CanonicalQueryKey) -> Int,
        ): CompiledConditionNode {
            if (condition !is ScreenCondition) {
                return CompiledConditionNode(
                    originalIndex = index,
                    conditionId = condition.id,
                    querySlot = -1,
                    costTier = 0,
                    scalingInfo = null,
                    templateCacheKey = null,
                )
            }

            val scaling = scalingManager.getScreenConditionScalingInfo(condition)
            return when (condition) {
                is ScreenCondition.Color -> {
                    val area = (scaling as? ScreenConditionScalingInfo.Color)?.detectionArea
                    val slot = area?.let { intern(it.toColorKey(condition.color, condition.threshold)) } ?: -1
                    CompiledConditionNode(index, condition.id, slot, costTier = 1, scalingInfo = scaling, templateCacheKey = null)
                }
                is ScreenCondition.Image -> {
                    val imageScaling = scaling as? ScreenConditionScalingInfo.Image
                    val width = imageScaling?.imageArea?.width() ?: 0
                    val height = imageScaling?.imageArea?.height() ?: 0
                    val valid = imageScaling != null && width > 0 && height > 0 &&
                        width <= imageScaling.detectionArea.width() &&
                        height <= imageScaling.detectionArea.height()
                    val slot = if (valid) {
                        intern(
                            CanonicalQueryKey.Image(
                                path = condition.path,
                                srcWidth = condition.area.width(),
                                srcHeight = condition.area.height(),
                                scaledWidth = width,
                                scaledHeight = height,
                                areaLeft = imageScaling!!.detectionArea.left,
                                areaTop = imageScaling.detectionArea.top,
                                areaRight = imageScaling.detectionArea.right,
                                areaBottom = imageScaling.detectionArea.bottom,
                                threshold = condition.threshold,
                            )
                        )
                    } else -1
                    val cacheKey = if (valid && supportsPreparedCache) {
                        "${condition.path}|${condition.area.width()}x${condition.area.height()}|${width}x${height}"
                    } else null
                    CompiledConditionNode(index, condition.id, slot, costTier = 2, scalingInfo = scaling, templateCacheKey = cacheKey)
                }
                is ScreenCondition.Text -> {
                    val area = (scaling as? ScreenConditionScalingInfo.Text)?.detectionArea
                    val normThreshold = 100 - condition.threshold.coerceIn(0, 100)
                    val slot = area?.let {
                        intern(
                            CanonicalQueryKey.Text(
                                text = condition.text,
                                alphabetName = condition.alphabet.name,
                                areaLeft = it.left,
                                areaTop = it.top,
                                areaRight = it.right,
                                areaBottom = it.bottom,
                                normalizedThreshold = normThreshold,
                            )
                        )
                    } ?: -1
                    CompiledConditionNode(index, condition.id, slot, costTier = 3, scalingInfo = scaling, templateCacheKey = null)
                }
                is ScreenCondition.Number -> {
                    val area = (scaling as? ScreenConditionScalingInfo.Number)?.detectionArea
                    val slot = area?.let {
                        intern(
                            CanonicalQueryKey.Number(
                                areaLeft = it.left,
                                areaTop = it.top,
                                areaRight = it.right,
                                areaBottom = it.bottom,
                                threshold = condition.threshold,
                                numberFormatName = condition.numberFormatType.name,
                            )
                        )
                    } ?: -1
                    CompiledConditionNode(index, condition.id, slot, costTier = 3, scalingInfo = scaling, templateCacheKey = null)
                }
            }
        }

        private fun Rect.toColorKey(color: Int, threshold: Int): CanonicalQueryKey.Color =
            CanonicalQueryKey.Color(
                color = color,
                areaLeft = left,
                areaTop = top,
                areaRight = right,
                areaBottom = bottom,
                threshold = threshold,
            )
    }
}
