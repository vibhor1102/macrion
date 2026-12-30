package io.github.vibhor1102.macrion.core.processing.data.processor

import android.graphics.Point
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.TileWaveBatchPlanner
import io.github.vibhor1102.macrion.core.detection.TileWaveBatchResult
import io.github.vibhor1102.macrion.core.detection.TileWaveConditionRef
import io.github.vibhor1102.macrion.core.detection.TileWaveEventSpec
import io.github.vibhor1102.macrion.core.detection.TileWaveQuerySpec
import io.github.vibhor1102.macrion.core.detection.TileWaveQueryType
import io.github.vibhor1102.macrion.core.detection.TileWaveRuntimeMode
import io.github.vibhor1102.macrion.core.detection.TileWaveSlotContract
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult

/**
 * Opt-in MTWR batch compiler and result materializer for [ScenarioProcessor].
 *
 * Strictly preserves baseline semantics:
 * - Never activates in [TileWaveRuntimeMode.BASELINE] or approximate modes ([TileWaveRuntimeMode.APPROX_FAST_VISION]).
 * - Falls back cleanly whenever any event uses Number conditions, rate-limited conditions,
 *   invalid scaling, uncached image templates, or when debug/progress listeners are attached.
 * - Conservatively promotes any event whose actions may observe condition position, size,
 *   confidence, diff, or unknown action subtypes to [TileWaveSlotContract.FULL_METADATA].
 */
internal object TileWaveScenarioBatch {

    data class PlannedEventEntry(
        val event: ScreenEvent,
        val queryIndices: IntArray,
        val requireAllConditions: Boolean,
    )

    data class CompiledFramePlan(
        val mode: TileWaveRuntimeMode,
        val events: List<PlannedEventEntry>,
        val plannedBatch: TileWaveBatchPlanner.PlannedBatch,
    )

    fun isEligibleMode(mode: TileWaveRuntimeMode): Boolean =
        mode == TileWaveRuntimeMode.EXACT_FULL || mode == TileWaveRuntimeMode.DECISION_ONLY

    fun observesMetadata(actions: List<Action>): Boolean =
        actions.any(::actionObservesMetadata)

    private fun actionObservesMetadata(action: Action): Boolean = when (action) {
        is Click -> action.positionType == Click.PositionType.ON_DETECTED_CONDITION || action.positionCounters != null
        is ChangeCounter -> action.operationValue is CounterOperationValue.ConditionPosition
        is SplitAction -> action.subActions.any(::actionObservesMetadata)
        is Swipe -> action.fromCounters != null || action.toCounters != null
        is CaptureScreenshot,
        is ExternalAction,
        is Intent,
        is Notification,
        is Pause,
        is PlaySound,
        is SetText,
        is SystemAction,
        is ToggleEvent,
        -> false
        else -> true // Conservative fail-safe for unknown Action subtypes.
    }

    fun compileEligibleScreenEvents(
        mode: TileWaveRuntimeMode,
        eligibleEvents: List<ScreenEvent>,
        state: ProcessingState,
        imageDetector: ImageDetector,
        scalingManager: ScalingManager,
        currentTsNs: Long,
    ): CompiledFramePlan? {
        if (!isEligibleMode(mode) || eligibleEvents.isEmpty()) return null

        val queries = ArrayList<TileWaveQuerySpec>()
        val eventSpecs = ArrayList<TileWaveEventSpec>(eligibleEvents.size)
        val entries = ArrayList<PlannedEventEntry>(eligibleEvents.size)

        for (event in eligibleEvents) {
            if (event.conditions.isEmpty()) continue
            val needsMetadata = mode == TileWaveRuntimeMode.EXACT_FULL || observesMetadata(event.actions)
            val contract = if (needsMetadata) TileWaveSlotContract.FULL_METADATA else TileWaveSlotContract.DECISION_ONLY
            val eventQueryIndices = IntArray(event.conditions.size)
            val refs = ArrayList<TileWaveConditionRef>(event.conditions.size)

            for (i in event.conditions.indices) {
                val condition = event.conditions[i]
                if (!state.isConditionEligible(condition.id, condition.computeRate, currentTsNs)) {
                    // Fall back to baseline so rate-limited cached condition results behave identically.
                    return null
                }
                val spec = conditionToQuerySpec(condition, contract, imageDetector, scalingManager)
                    ?: return null
                val qIdx = queries.size
                queries.add(spec)
                eventQueryIndices[i] = qIdx
                refs.add(TileWaveConditionRef(queryIndex = qIdx, negated = !condition.shouldBeDetected))
            }

            eventSpecs.add(
                TileWaveEventSpec(
                    isAnd = (event.conditionOperator == AND),
                    conditions = refs,
                    requireAllConditions = needsMetadata,
                ),
            )
            entries.add(
                PlannedEventEntry(
                    event = event,
                    queryIndices = eventQueryIndices,
                    requireAllConditions = needsMetadata,
                ),
            )
        }

        if (entries.isEmpty() || queries.isEmpty()) return null

        val planned = TileWaveBatchPlanner.plan(queries, eventSpecs, mode)
        return CompiledFramePlan(mode = mode, events = entries, plannedBatch = planned)
    }

    private fun conditionToQuerySpec(
        condition: ScreenCondition,
        contract: TileWaveSlotContract,
        imageDetector: ImageDetector,
        scalingManager: ScalingManager,
    ): TileWaveQuerySpec? = when (condition) {
        is ScreenCondition.Color -> {
            val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Color
                ?: return null
            val rgb = condition.color and 0x00FFFFFF
            TileWaveQuerySpec(
                type = TileWaveQueryType.COLOR,
                targetKey = "",
                targetDigest = rgb.toLong(),
                roiLeft = scaling.detectionArea.left,
                roiTop = scaling.detectionArea.top,
                roiWidth = scaling.detectionArea.width(),
                roiHeight = scaling.detectionArea.height(),
                threshold = condition.threshold,
                marginPx = 0,
                contract = contract,
            )
        }

        is ScreenCondition.Image -> {
            if (!imageDetector.supportsPreparedTemplateCache()) return null
            val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Image
                ?: return null
            val width = scaling.imageArea.width()
            val height = scaling.imageArea.height()
            if (width <= 0 || height <= 0) return null
            if (width > scaling.detectionArea.width() || height > scaling.detectionArea.height()) return null
            val cacheKey = "${condition.path}|${condition.area.width()}x${condition.area.height()}|${width}x${height}"
            TileWaveQuerySpec(
                type = TileWaveQueryType.IMAGE,
                targetKey = cacheKey,
                targetDigest = cacheKey.hashCode().toLong(),
                roiLeft = scaling.detectionArea.left,
                roiTop = scaling.detectionArea.top,
                roiWidth = scaling.detectionArea.width(),
                roiHeight = scaling.detectionArea.height(),
                threshold = condition.threshold,
                targetWidth = width,
                targetHeight = height,
                marginPx = 0,
                contract = contract,
            )
        }

        is ScreenCondition.Text -> {
            val scaling = scalingManager.getScreenConditionScalingInfo(condition) as? ScreenConditionScalingInfo.Text
                ?: return null
            val packedKey = "${condition.alphabet.name}\n${condition.text}"
            TileWaveQuerySpec(
                type = TileWaveQueryType.TEXT,
                targetKey = packedKey,
                targetDigest = packedKey.hashCode().toLong(),
                roiLeft = scaling.detectionArea.left,
                roiTop = scaling.detectionArea.top,
                roiWidth = scaling.detectionArea.width(),
                roiHeight = scaling.detectionArea.height(),
                threshold = 100 - condition.threshold.coerceIn(0, 100),
                marginPx = 2,
                contract = contract,
            )
        }

        is ScreenCondition.Number -> null // Dynamic counter comparison stays on baseline path.
    }

    /**
     * Reconstruct exact [ConditionsResults] for one event using the batch output,
     * preserving AND/OR short-circuit order, negation, and scaled coordinates.
     * Returns `null` if any required slot result is invalid (triggers clean fallback).
     */
    fun buildEventConditionsResults(
        entry: PlannedEventEntry,
        plan: CompiledFramePlan,
        batchResult: TileWaveBatchResult,
        scalingManager: ScalingManager,
        state: ProcessingState,
        currentTsNs: Long,
    ): ConditionsResults? {
        val event = entry.event
        val results = ConditionsResults()
        val isAnd = (event.conditionOperator == AND)
        // Commit recordConditionRun only after the event finishes without fallback so a mid-event
        // invalid slot never pollutes rate-limit state for earlier conditions.
        val pendingRuns = ArrayList<ProcessedConditionResult.Screen>(event.conditions.size)

        fun commitRuns() {
            for (processed in pendingRuns) {
                state.recordConditionRun(processed.condition.id, currentTsNs, processed)
            }
        }

        for (i in event.conditions.indices) {
            val condition = event.conditions[i]
            val originalIdx = entry.queryIndices[i]
            val canonicalIdx = plan.plannedBatch.originalToCanonical[originalIdx]
            if (canonicalIdx < 0 || canonicalIdx >= batchResult.queryResults.size) return null

            val raw = batchResult.queryResults[canonicalIdx]
            if (!raw.valid) return null

            val fulfilled = (raw.detected == condition.shouldBeDetected)
            val processed = ProcessedConditionResult.Screen(
                isFulfilled = fulfilled,
                haveBeenDetected = raw.detected,
                condition = condition,
                confidenceRate = raw.confidence,
                position = scalingManager.scaleUpDetectionResult(Point(raw.centerX, raw.centerY)),
                size = scalingManager.scaleUpDetectionResult(Point(raw.width, raw.height)),
            )
            pendingRuns.add(processed)
            results.addResult(condition.id, processed)

            if (!isAnd && fulfilled) {
                commitRuns()
                results.setFulfilledState(true)
                return results
            }
            if (isAnd && !fulfilled) {
                commitRuns()
                results.setFulfilledState(false)
                return results
            }
        }

        commitRuns()
        results.setFulfilledState(isAnd)
        return results
    }
}
