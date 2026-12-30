package io.github.vibhor1102.macrion.core.processing.data.processor

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import kotlin.math.abs

private const val MAX_CONST_SET_SIZE = 8
private const val DOUBLE_EQUALS_EPSILON = 1e-9
private const val COLOR_DIFF_BOUNDARY_EPSILON = 1e-6

internal enum class TriBool { TRUE, FALSE, UNKNOWN }

/**
 * Sound abstract domain for scenario counters used by sparse conditional
 * constant/interval propagation.
 */
internal sealed interface CounterDomain {
    data object Bottom : CounterDomain
    data object Top : CounterDomain
    data class ConstSet(val values: Set<Double>) : CounterDomain
    data class Interval(val min: Double, val max: Double) : CounterDomain

    fun join(other: CounterDomain): CounterDomain = when {
        this === Bottom -> other
        other === Bottom -> this
        this === Top || other === Top -> Top
        this is ConstSet && other is ConstSet -> {
            val union = LinkedHashSet<Double>(this.values.size + other.values.size)
            union.addAll(this.values)
            union.addAll(other.values)
            if (union.size <= MAX_CONST_SET_SIZE) ConstSet(union)
            else Interval(union.minOrNull() ?: Double.NEGATIVE_INFINITY, union.maxOrNull() ?: Double.POSITIVE_INFINITY)
        }
        else -> {
            val a = this.toIntervalOrNull() ?: return Top
            val b = other.toIntervalOrNull() ?: return Top
            Interval(minOf(a.min, b.min), maxOf(a.max, b.max))
        }
    }

    /** Widening operator ensuring rapid fixed-point convergence on cyclic ADD/MINUS loops. */
    fun widen(next: CounterDomain): CounterDomain {
        if (this === Bottom) return next
        if (next === Bottom) return this
        if (this === Top || next === Top) return Top
        val joined = join(next)
        if (joined == this) return this
        if (this is ConstSet && joined is ConstSet) return joined
        val oldI = this.toIntervalOrNull() ?: return Top
        val newI = joined.toIntervalOrNull() ?: return Top
        val min = if (newI.min < oldI.min) Double.NEGATIVE_INFINITY else oldI.min
        val max = if (newI.max > oldI.max) Double.POSITIVE_INFINITY else oldI.max
        return if (min == Double.NEGATIVE_INFINITY && max == Double.POSITIVE_INFINITY) Top else Interval(min, max)
    }

    fun applyOperation(operation: ChangeCounter.OperationType, operand: CounterDomain): CounterDomain {
        if (this === Bottom || operand === Bottom) return Bottom
        if (operation == ChangeCounter.OperationType.SET) return operand
        if (this === Top || operand === Top) return Top

        if (this is ConstSet && operand is ConstSet && this.values.size * operand.values.size <= MAX_CONST_SET_SIZE) {
            val result = LinkedHashSet<Double>()
            for (lhs in this.values) {
                for (rhs in operand.values) {
                    val value = when (operation) {
                        ChangeCounter.OperationType.ADD -> lhs + rhs
                        ChangeCounter.OperationType.MINUS -> lhs - rhs
                        ChangeCounter.OperationType.SET -> rhs
                    }
                    if (value.isFinite()) result.add(value)
                }
            }
            return if (result.isEmpty()) this else ConstSet(result)
        }

        val a = this.toIntervalOrNull() ?: return Top
        val b = operand.toIntervalOrNull() ?: return Top
        val (rawMin, rawMax) = when (operation) {
            ChangeCounter.OperationType.ADD -> (a.min + b.min) to (a.max + b.max)
            ChangeCounter.OperationType.MINUS -> (a.min - b.max) to (a.max - b.min)
            ChangeCounter.OperationType.SET -> b.min to b.max
        }
        if (rawMin.isNaN() || rawMax.isNaN()) return Top
        return if (rawMin == Double.NEGATIVE_INFINITY && rawMax == Double.POSITIVE_INFINITY) Top
        else Interval(rawMin, rawMax)
    }

    fun evalComparison(op: ComparisonOperation, operand: CounterDomain): TriBool {
        if (this === Bottom || operand === Bottom) return TriBool.FALSE
        if (this === Top || operand === Top) return TriBool.UNKNOWN

        if (this is ConstSet && operand is ConstSet) {
            var sawTrue = false
            var sawFalse = false
            for (lhs in this.values) {
                for (rhs in operand.values) {
                    if (lhs.isNaN() || rhs.isNaN()) return TriBool.UNKNOWN
                    val res = evalScalarComparison(op, lhs, rhs)
                    if (res) sawTrue = true else sawFalse = true
                    if (sawTrue && sawFalse) return TriBool.UNKNOWN
                }
            }
            return if (sawTrue) TriBool.TRUE else TriBool.FALSE
        }

        val a = this.toIntervalOrNull() ?: return TriBool.UNKNOWN
        val b = operand.toIntervalOrNull() ?: return TriBool.UNKNOWN
        return when (op) {
            ComparisonOperation.GREATER -> when {
                a.min > b.max -> TriBool.TRUE
                a.max <= b.min -> TriBool.FALSE
                else -> TriBool.UNKNOWN
            }
            ComparisonOperation.GREATER_OR_EQUALS -> when {
                a.min >= b.max -> TriBool.TRUE
                a.max < b.min -> TriBool.FALSE
                else -> TriBool.UNKNOWN
            }
            ComparisonOperation.LOWER -> when {
                a.max < b.min -> TriBool.TRUE
                a.min >= b.max -> TriBool.FALSE
                else -> TriBool.UNKNOWN
            }
            ComparisonOperation.LOWER_OR_EQUALS -> when {
                a.max <= b.min -> TriBool.TRUE
                a.min > b.max -> TriBool.FALSE
                else -> TriBool.UNKNOWN
            }
            ComparisonOperation.EQUALS -> {
                val belowGap = a.max < b.min && (b.min - a.max) >= DOUBLE_EQUALS_EPSILON
                val aboveGap = a.min > b.max && (a.min - b.max) >= DOUBLE_EQUALS_EPSILON
                when {
                    belowGap || aboveGap -> TriBool.FALSE
                    a.min.isFinite() && a.max.isFinite() && b.min.isFinite() && b.max.isFinite() &&
                        abs(a.min - b.max) < DOUBLE_EQUALS_EPSILON &&
                        abs(a.max - b.min) < DOUBLE_EQUALS_EPSILON -> TriBool.TRUE
                    else -> TriBool.UNKNOWN
                }
            }
        }
    }

    private fun toIntervalOrNull(): Interval? = when (this) {
        is Interval -> this
        is ConstSet -> {
            if (values.isEmpty()) return null
            var min = Double.POSITIVE_INFINITY
            var max = Double.NEGATIVE_INFINITY
            for (v in values) {
                if (v.isNaN()) return null
                if (v < min) min = v
                if (v > max) max = v
            }
            Interval(min, max)
        }
        Bottom, Top -> null
    }
}

private fun evalScalarComparison(op: ComparisonOperation, lhs: Double, rhs: Double): Boolean = when (op) {
    ComparisonOperation.GREATER -> lhs > rhs
    ComparisonOperation.GREATER_OR_EQUALS -> lhs >= rhs
    ComparisonOperation.EQUALS -> abs(lhs - rhs) < DOUBLE_EQUALS_EPSILON
    ComparisonOperation.LOWER_OR_EQUALS -> lhs <= rhs
    ComparisonOperation.LOWER -> lhs < rhs
}

internal sealed interface VisualObservationKey {
    data class ColorKey(
        val color: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) : VisualObservationKey

    data class ImageKey(
        val path: String,
        val condWidth: Int,
        val condHeight: Int,
        val scaledWidth: Int,
        val scaledHeight: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) : VisualObservationKey

    data class TextKey(
        val text: String,
        val recognitionModelId: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val threshold: Int,
    ) : VisualObservationKey

    data class NumberKey(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val threshold: Int,
        val format: NumberFormatType,
    ) : VisualObservationKey
}

internal class CachedVisualObservation(
    val rawResult: DetectionResult,
    val evaluatedThreshold: Int,
)

/**
 * Sound per-frame observation lattice exploiting exact Color diff threshold independence,
 * one-way Image threshold monotonicity, Text polarity duality, and raw Number OCR reuse.
 */
internal class VisualObservationCache {
    private val colorObservations = HashMap<VisualObservationKey.ColorKey, CachedVisualObservation>()
    private val imageObservations = HashMap<VisualObservationKey.ImageKey, CachedVisualObservation>()
    private val textObservations = HashMap<VisualObservationKey.TextKey, DetectionResult>()
    private val numberObservations = HashMap<VisualObservationKey.NumberKey, DetectionResult>()

    fun clear() {
        colorObservations.clear()
        imageObservations.clear()
        textObservations.clear()
        numberObservations.clear()
    }

    /**
     * Returns an exact derived [DetectionResult] for [targetThreshold], or null if a fresh
     * native color detection is required (e.g., cache miss, listener precision, or ULP boundary).
     */
    fun getColor(
        key: VisualObservationKey.ColorKey,
        targetThreshold: Int,
        exactThresholdOnly: Boolean = false,
    ): DetectionResult? {
        val cached = colorObservations[key] ?: return null
        val raw = cached.rawResult
        if (targetThreshold == cached.evaluatedThreshold) return raw
        if (exactThresholdOnly) return null
        if (targetThreshold >= cached.evaluatedThreshold && raw.isDetected) return raw
        if (targetThreshold <= cached.evaluatedThreshold && !raw.isDetected) return raw

        val size = raw.size
        if (size.x <= 0 || size.y <= 0) return null
        val pos = raw.position

        val diffPercent = (1.0 - raw.confidenceRate) * 100.0
        return when {
            diffPercent < targetThreshold - COLOR_DIFF_BOUNDARY_EPSILON -> DetectionResult(
                isDetected = true,
                position = pos,
                size = size,
                confidenceRate = raw.confidenceRate,
            )
            diffPercent > targetThreshold + COLOR_DIFF_BOUNDARY_EPSILON -> DetectionResult(
                isDetected = false,
                position = pos,
                size = size,
                confidenceRate = raw.confidenceRate,
            )
            else -> null
        }
    }

    fun putColor(
        key: VisualObservationKey.ColorKey,
        threshold: Int,
        result: DetectionResult,
    ) {
        val existing = colorObservations[key]
        if (existing == null || (result.size.x > 0 && result.size.y > 0)) {
            colorObservations[key] = CachedVisualObservation(result, threshold)
        }
    }

    /**
     * Exact one-way threshold monotonicity for template matching:
     * - Same threshold: exact reuse (hit or miss).
     * - Stricter miss (`target <= evaluated && !detected`): guaranteed miss.
     * - Looser hit (`target >= evaluated && detected`): guaranteed `isDetected == true`,
     *   safe to reuse whenever the caller does not consume exact matched coordinates or metadata.
     */
    fun getImage(
        key: VisualObservationKey.ImageKey,
        targetThreshold: Int,
        requiresExactPosition: Boolean,
        exactThresholdOnly: Boolean = false,
    ): DetectionResult? {
        val cached = imageObservations[key] ?: return null
        val raw = cached.rawResult
        return when {
            targetThreshold == cached.evaluatedThreshold -> raw
            exactThresholdOnly -> null
            targetThreshold <= cached.evaluatedThreshold && !raw.isDetected -> raw
            targetThreshold >= cached.evaluatedThreshold && raw.isDetected && !requiresExactPosition -> raw
            else -> null
        }
    }

    fun putImage(
        key: VisualObservationKey.ImageKey,
        threshold: Int,
        result: DetectionResult,
    ) {
        val existing = imageObservations[key]
        val shouldReplace = existing == null ||
            (result.isDetected && !existing.rawResult.isDetected && threshold <= existing.evaluatedThreshold) ||
            (!result.isDetected && !existing.rawResult.isDetected && threshold > existing.evaluatedThreshold) ||
            (result.isDetected && existing.rawResult.isDetected && threshold < existing.evaluatedThreshold)
        if (shouldReplace) {
            imageObservations[key] = CachedVisualObservation(result, threshold)
        }
    }

    fun getText(key: VisualObservationKey.TextKey): DetectionResult? = textObservations[key]

    fun putText(key: VisualObservationKey.TextKey, result: DetectionResult) {
        textObservations[key] = result
    }

    fun getNumber(key: VisualObservationKey.NumberKey): DetectionResult? = numberObservations[key]

    fun putNumber(key: VisualObservationKey.NumberKey, result: DetectionResult) {
        numberObservations[key] = result
    }
}

/**
 * Compiled static analysis and runtime plan produced once per scenario start.
 */
internal class PhaseReachabilityPlan(
    val unreachableEventIds: Set<Identifier>,
    val eventMutatesScreen: Map<Identifier, Boolean>,
    val eventConsumesPosition: Set<Identifier>,
    val pureCounterTriggerEventIds: Set<Identifier>,
    val triggerReadCounterNames: Map<Identifier, Array<String>>,
    val counterNameToSlot: Map<String, Int>,
)

internal object PhaseReachabilityCompiler {

    fun compile(
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent>,
        counters: List<Counter>,
    ): PhaseReachabilityPlan {
        val allEvents: List<Event> = buildList(screenEvents.size + triggerEvents.size) {
            addAll(triggerEvents)
            addAll(screenEvents)
        }
        val knownCounters = HashSet<String>(counters.size)
        val counterNameToSlot = LinkedHashMap<String, Int>(counters.size)
        counters.forEachIndexed { index, counter ->
            knownCounters.add(counter.counterName)
            counterNameToSlot[counter.counterName] = index
        }

        // Joint sparse conditional constant/interval propagation + reachability fixed point.
        val reachableIds = HashSet<Identifier>()
        val counterDomains = HashMap<String, CounterDomain>(counters.size)
        for (counter in counters) {
            val init = if (counter.defaultValue.isFinite()) {
                CounterDomain.ConstSet(setOf(counter.defaultValue))
            } else {
                CounterDomain.Top
            }
            counterDomains[counter.counterName] = init
        }

        for (event in allEvents) {
            if (event.enabledOnStart) reachableIds.add(event.id)
        }

        val allEventIds = allEvents.map { it.id }
        var changed = true
        var iterations = 0
        val maxIterations = (allEvents.size + counters.size + 4) * 8

        while (changed && iterations < maxIterations) {
            changed = false
            iterations++

            for (event in allEvents) {
                if (event.id !in reachableIds) continue
                if (!eventMayEverMatch(event, knownCounters, counterDomains)) continue

                for (action in event.actions) {
                    when (action) {
                        is ToggleEvent -> {
                            if (action.toggleAll) {
                                if (action.toggleAllType == ToggleEvent.ToggleType.ENABLE ||
                                    action.toggleAllType == ToggleEvent.ToggleType.TOGGLE
                                ) {
                                    if (reachableIds.addAll(allEventIds)) changed = true
                                }
                            } else {
                                for (toggle in action.eventToggles) {
                                    val targetId = toggle.targetEventId ?: continue
                                    if (toggle.toggleType == ToggleEvent.ToggleType.ENABLE ||
                                        toggle.toggleType == ToggleEvent.ToggleType.TOGGLE
                                    ) {
                                        if (reachableIds.add(targetId)) changed = true
                                    }
                                }
                            }
                        }
                        is ChangeCounter -> {
                            if (action.counterName !in knownCounters) continue
                            val oldDomain = counterDomains[action.counterName] ?: CounterDomain.Top
                            val operandDomain = when (val opValue = action.operationValue) {
                                is CounterOperationValue.Number -> if (opValue.value.isFinite()) {
                                    CounterDomain.ConstSet(setOf(opValue.value))
                                } else CounterDomain.Top
                                is CounterOperationValue.Counter -> {
                                    if (opValue.value !in knownCounters) continue
                                    counterDomains[opValue.value] ?: CounterDomain.Top
                                }
                                is CounterOperationValue.ConditionPosition -> CounterDomain.Top
                            }
                            val effect = oldDomain.applyOperation(action.operation, operandDomain)
                            val updated = oldDomain.widen(effect)
                            if (updated != oldDomain) {
                                counterDomains[action.counterName] = updated
                                changed = true
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }

        if (changed) {
            // Fixed point did not converge within bound: conservatively treat all events as reachable.
            reachableIds.addAll(allEventIds)
        }

        val unreachableEventIds = HashSet<Identifier>()
        for (event in allEvents) {
            if (event.id !in reachableIds) unreachableEventIds.add(event.id)
        }

        val eventMutatesScreen = HashMap<Identifier, Boolean>(allEvents.size)
        val eventConsumesPosition = HashSet<Identifier>()
        for (event in allEvents) {
            eventMutatesScreen[event.id] = event.actions.any(::actionMayMutateScreen)
            if (event.actions.any(::actionConsumesDetectedPosition)) {
                eventConsumesPosition.add(event.id)
            }
        }

        val pureCounterTriggerEventIds = HashSet<Identifier>()
        val triggerReadCounterNames = HashMap<Identifier, Array<String>>()
        for (trigger in triggerEvents) {
            if (trigger.id in unreachableEventIds || trigger.conditions.isEmpty()) continue
            var isPureCounter = true
            val readCounters = LinkedHashSet<String>()
            for (condition in trigger.conditions) {
                if (condition !is TriggerCondition.OnCounterCountReached || condition.computeRate > 0) {
                    isPureCounter = false
                    break
                }
                readCounters.add(condition.counterName)
                val opVal = condition.counterValue
                if (opVal is CounterOperationValue.Counter) readCounters.add(opVal.value)
            }
            if (isPureCounter) {
                pureCounterTriggerEventIds.add(trigger.id)
                triggerReadCounterNames[trigger.id] = readCounters.toTypedArray()
            }
        }

        return PhaseReachabilityPlan(
            unreachableEventIds = unreachableEventIds,
            eventMutatesScreen = eventMutatesScreen,
            eventConsumesPosition = eventConsumesPosition,
            pureCounterTriggerEventIds = pureCounterTriggerEventIds,
            triggerReadCounterNames = triggerReadCounterNames,
            counterNameToSlot = counterNameToSlot,
        )
    }

    private fun eventMayEverMatch(
        event: Event,
        knownCounters: Set<String>,
        counterDomains: Map<String, CounterDomain>,
    ): Boolean {
        if (event.conditions.isEmpty()) return false
        return when (event.conditionOperator) {
            AND -> event.conditions.all { evalConditionStatic(it, knownCounters, counterDomains) != TriBool.FALSE }
            OR -> event.conditions.any { evalConditionStatic(it, knownCounters, counterDomains) != TriBool.FALSE }
            else -> true
        }
    }

    private fun evalConditionStatic(
        condition: Condition,
        knownCounters: Set<String>,
        counterDomains: Map<String, CounterDomain>,
    ): TriBool {
        if (condition !is TriggerCondition.OnCounterCountReached) return TriBool.UNKNOWN
        if (condition.counterName !in knownCounters) return TriBool.FALSE
        val lhs = counterDomains[condition.counterName] ?: return TriBool.UNKNOWN
        val rhs = when (val opValue = condition.counterValue) {
            is CounterOperationValue.Number -> if (opValue.value.isFinite()) {
                CounterDomain.ConstSet(setOf(opValue.value))
            } else return TriBool.UNKNOWN
            is CounterOperationValue.Counter -> {
                if (opValue.value !in knownCounters) return TriBool.FALSE
                counterDomains[opValue.value] ?: return TriBool.UNKNOWN
            }
            is CounterOperationValue.ConditionPosition -> return TriBool.FALSE
        }
        return lhs.evalComparison(condition.comparisonOperation, rhs)
    }

    // Only pure in-memory state updates are guaranteed not to affect screen or external state.
    private fun actionMayMutateScreen(action: Action): Boolean =
        action !is ChangeCounter && action !is ToggleEvent

    private fun actionConsumesDetectedPosition(action: Action): Boolean = when (action) {
        is Click -> action.positionType == Click.PositionType.ON_DETECTED_CONDITION
        is SplitAction -> action.subActions.any { it is Click && it.positionType == Click.PositionType.ON_DETECTED_CONDITION }
        is ChangeCounter -> action.operationValue is CounterOperationValue.ConditionPosition
        else -> false
    }
}
