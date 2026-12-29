package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

/**
 * Condition evaluation tier ordered from lowest to highest typical mobile cost.
 * Directly compatible with #130/#135's compiled reactive cost-ordered waves.
 */
object ConditionTier {
    const val TRIGGER: Int = 0
    const val COLOR: Int = 1
    const val IMAGE: Int = 2
    const val OCR: Int = 3
}

/**
 * Primitive SoA + CSR compiled scenario graph descriptor.
 *
 * Compatible with #133/#135's compiled runtime plan layout so the sustained engine
 * can execute without reconstructing domain `Event` / `Condition` / `Action` objects.
 */
class CompiledFrameGraph(
    val eventCount: Int,
    val conditionCount: Int,
    /** 0 = AND, 1 = OR per event. */
    val eventOperators: IntArray,
    /** True for mandatory trigger/timer events that must NEVER be skipped or deferred. */
    val eventIsTrigger: BooleanArray,
    /** True if event is enabled on this frame (updated by reactive state). */
    val eventEnabled: BooleanArray,
    /** True to stop evaluating lower-priority screen events after this event matches. */
    val eventStopOnMatch: BooleanArray,
    /** Priority order (lower = evaluated earlier within same tier/mandatory class). */
    val eventPriority: IntArray,
    /** CSR offsets into condition arrays: length = eventCount + 1. */
    val eventCondOffsets: IntArray,
    /** Condition tier per condition slot (`ConditionTier.*`). */
    val condTiers: IntArray,
    /** Canonical query slot index for cross-event CSE deduplication (same slot = share result). */
    val condCanonicalSlot: IntArray,
    /** Negated flag per condition (`shouldBeDetected == false`). */
    val condNegated: BooleanArray,
    /** Number of unique canonical query slots across all conditions. */
    val canonicalSlotCount: Int,
) {
    init {
        require(eventOperators.size == eventCount)
        require(eventIsTrigger.size == eventCount)
        require(eventEnabled.size == eventCount)
        require(eventStopOnMatch.size == eventCount)
        require(eventPriority.size == eventCount)
        require(eventCondOffsets.size == eventCount + 1)
        require(condTiers.size == conditionCount)
        require(condCanonicalSlot.size == conditionCount)
        require(condNegated.size == conditionCount)
    }
}

/** Caller-supplied primitive evaluator (bridges to native batched detector, V2 interpreter, or test stub). */
interface FrameConditionEvaluator {
    /** Evaluate one canonical query slot; returns true if matched, false otherwise. */
    fun evaluateSlot(canonicalSlot: Int, tier: Int, frameGeneration: Long, openCvThreads: Int, ncnnThreads: Int): Boolean

    /** Optional hook invoked when an event matches; returns true to stop evaluating remaining screen events. */
    fun onEventMatched(eventIndex: Int, frameGeneration: Long): Boolean = false
}

/**
 * Deterministic latency-aware per-frame scheduler over primitive [CompiledFrameGraph] arrays.
 *
 * Guarantees:
 * - Zero per-frame heap allocation (reuses pre-allocated primitive state arrays and [SustainedScratchArena]).
 * - Exact CSE memoization per frame (each canonical query slot evaluated at most once per frame).
 * - Mandatory trigger events (`eventIsTrigger == true`) ALWAYS evaluate first, ignoring soft frame budget.
 * - In [SustainedExecutionMode.EXACT_SUSTAINED]: ZERO semantic skipping; evaluates every eligible condition
 *   in cost order (`TRIGGER -> COLOR -> IMAGE -> OCR`) with exact AND/OR short-circuiting.
 * - In [SustainedExecutionMode.ADAPTIVE_BUDGET_OPT_IN]: defers non-critical screen events only when
 *   elapsed frame time exceeds [effectiveBudgetNs], AND enforces a hard starvation-age bound
 *   (`maxDeferralFrames`) so no enabled event is ever starved.
 */
class DeterministicFrameScheduler(
    private val graph: CompiledFrameGraph,
    private val arena: SustainedScratchArena,
    private val clockNs: () -> Long = System::nanoTime,
) {
    private val slotCached = BooleanArray(graph.canonicalSlotCount)
    private val slotResult = BooleanArray(graph.canonicalSlotCount)
    private val slotEwmaNs = LongArray(graph.canonicalSlotCount)
    private val eventStarvationAge = IntArray(graph.eventCount)
    private val eventOrder = IntArray(graph.eventCount) { it }
    private val conditionOrder = IntArray(graph.conditionCount) { it }

    var lastFrameEvalCount: Int = 0
        private set
    var lastFrameDeferredEvents: Int = 0
        private set
    var lastFrameForcedStarvationEvents: Int = 0
        private set
    var lastFrameBudgetOverrun: Boolean = false
        private set
    var lastFrameMatchedEvents: Int = 0
        private set

    var totalEvaluations: Long = 0L
        private set
    var totalCseHits: Long = 0L
        private set
    var totalDeferredEvents: Long = 0L
        private set
    var totalForcedStarvationEvents: Long = 0L
        private set
    var totalBudgetOverruns: Long = 0L
        private set

    init {
        // Pre-sort event order: triggers first, then by ascending priority, then original index.
        insertionSortEvents()
        // Pre-sort each event's condition slice by ascending tier cost, preserving original order on ties.
        for (e in 0 until graph.eventCount) {
            val start = graph.eventCondOffsets[e]
            val end = graph.eventCondOffsets[e + 1]
            for (i in start + 1 until end) {
                val key = conditionOrder[i]
                val keyTier = graph.condTiers[key]
                var j = i - 1
                while (j >= start && graph.condTiers[conditionOrder[j]] > keyTier) {
                    conditionOrder[j + 1] = conditionOrder[j]
                    j--
                }
                conditionOrder[j + 1] = key
            }
        }
    }

    /**
     * Evaluate one frame using zero-allocation primitive loops.
     *
     * @return bitset-independent count of matched events on this frame.
     */
    fun evaluateFrame(
        frameGeneration: Long,
        mode: SustainedExecutionMode,
        effectiveBudgetNs: Long,
        maxDeferralFrames: Int,
        openCvThreads: Int,
        ncnnThreads: Int,
        evaluator: FrameConditionEvaluator,
        isCancelled: (() -> Boolean)? = null,
    ): Int {
        val frameStartNs = clockNs()
        arena.reset()

        // Reset per-frame CSE memoization flags without allocating.
        for (s in 0 until graph.canonicalSlotCount) {
            slotCached[s] = false
        }

        // Reserve a small event-match result slice from the arena (demonstrates arena reuse).
        val matchOffset = arena.allocIntOffset(graph.eventCount)
        val matchBuf = if (matchOffset >= 0) arena.intBuffer() else null

        var evals = 0
        var deferred = 0
        var forced = 0
        var matched = 0
        var stoppedScreen = false

        val allowDeferral = mode == SustainedExecutionMode.ADAPTIVE_BUDGET_OPT_IN

        for (orderIdx in 0 until graph.eventCount) {
            if (isCancelled?.invoke() == true) break

            val eventIdx = eventOrder[orderIdx]
            if (!graph.eventEnabled[eventIdx]) continue

            val isTrigger = graph.eventIsTrigger[eventIdx]
            if (!isTrigger && stoppedScreen) continue

            val start = graph.eventCondOffsets[eventIdx]
            val end = graph.eventCondOffsets[eventIdx + 1]
            if (start >= end) continue

            // Adaptive budget deferral applies ONLY to opt-in mode and non-trigger screen events.
            if (allowDeferral && !isTrigger) {
                val age = eventStarvationAge[eventIdx]
                val elapsedNs = clockNs() - frameStartNs
                val estimatedCost = estimateEventCostNs(eventIdx)
                val overBudget = elapsedNs >= effectiveBudgetNs || (elapsedNs + estimatedCost > effectiveBudgetNs && elapsedNs > 0L)
                if (overBudget && age < maxDeferralFrames) {
                    eventStarvationAge[eventIdx] = age + 1
                    deferred++
                    continue
                }
                if (overBudget && age >= maxDeferralFrames) {
                    forced++
                }
            }

            // Event is being evaluated this frame: reset its starvation age.
            eventStarvationAge[eventIdx] = 0

            val isOr = graph.eventOperators[eventIdx] == 1
            var eventFulfilled = !isOr

            for (pos in start until end) {
                val condIdx = conditionOrder[pos]
                val slot = graph.condCanonicalSlot[condIdx]
                val tier = graph.condTiers[condIdx]

                val rawMatch: Boolean
                if (slotCached[slot]) {
                    rawMatch = slotResult[slot]
                    totalCseHits++
                } else {
                    val t0 = clockNs()
                    rawMatch = evaluator.evaluateSlot(
                        canonicalSlot = slot,
                        tier = tier,
                        frameGeneration = frameGeneration,
                        openCvThreads = openCvThreads,
                        ncnnThreads = ncnnThreads,
                    )
                    val costNs = (clockNs() - t0).coerceAtLeast(0L)
                    updateEwma(slot, costNs)
                    slotResult[slot] = rawMatch
                    slotCached[slot] = true
                    evals++
                }

                val effectiveMatch = if (graph.condNegated[condIdx]) !rawMatch else rawMatch
                if (isOr) {
                    if (effectiveMatch) {
                        eventFulfilled = true
                        break
                    }
                } else {
                    if (!effectiveMatch) {
                        eventFulfilled = false
                        break
                    }
                }
            }

            if (matchBuf != null) {
                matchBuf[matchOffset + eventIdx] = if (eventFulfilled) 1 else 0
            }

            if (eventFulfilled) {
                matched++
                val stop = evaluator.onEventMatched(eventIdx, frameGeneration)
                if (!isTrigger && (stop || graph.eventStopOnMatch[eventIdx])) {
                    stoppedScreen = true
                }
            }
        }

        val totalFrameNs = clockNs() - frameStartNs
        val overrun = totalFrameNs > effectiveBudgetNs

        lastFrameEvalCount = evals
        lastFrameDeferredEvents = deferred
        lastFrameForcedStarvationEvents = forced
        lastFrameBudgetOverrun = overrun
        lastFrameMatchedEvents = matched

        totalEvaluations += evals
        totalDeferredEvents += deferred
        totalForcedStarvationEvents += forced
        if (overrun) totalBudgetOverruns++

        return matched
    }

    fun maxObservedStarvationAge(): Int {
        var maxAge = 0
        for (age in eventStarvationAge) {
            if (age > maxAge) maxAge = age
        }
        return maxAge
    }

    private fun updateEwma(slot: Int, sampleNs: Long) {
        val prev = slotEwmaNs[slot]
        slotEwmaNs[slot] = if (prev == 0L) sampleNs else (prev * 3L + sampleNs) / 4L
    }

    private fun estimateEventCostNs(eventIdx: Int): Long {
        val start = graph.eventCondOffsets[eventIdx]
        val end = graph.eventCondOffsets[eventIdx + 1]
        if (start >= end) return 0L
        // Estimate using first uncached condition (optimistic short-circuit bound).
        val firstCond = conditionOrder[start]
        val slot = graph.condCanonicalSlot[firstCond]
        return if (slotCached[slot]) 0L else slotEwmaNs[slot]
    }

    private fun insertionSortEvents() {
        for (i in 1 until graph.eventCount) {
            val key = eventOrder[i]
            var j = i - 1
            while (j >= 0 && compareEvents(eventOrder[j], key) > 0) {
                eventOrder[j + 1] = eventOrder[j]
                j--
            }
            eventOrder[j + 1] = key
        }
    }

    private fun compareEvents(a: Int, b: Int): Int {
        val ta = if (graph.eventIsTrigger[a]) 0 else 1
        val tb = if (graph.eventIsTrigger[b]) 0 else 1
        if (ta != tb) return ta - tb
        val pa = graph.eventPriority[a]
        val pb = graph.eventPriority[b]
        if (pa != pb) return pa - pb
        return a - b
    }
}
