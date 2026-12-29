/*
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
package io.github.vibhor1102.macrion.core.processing.data.processor.reactive

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ConditionLimitersState
import io.github.vibhor1102.macrion.core.processing.data.processor.state.CooldownsState
import io.github.vibhor1102.macrion.core.processing.data.processor.state.TimersState

/**
 * Outcome of one scenario processing pass, informing the caller whether immediate repetition is
 * required or when the engine may safely wake up next.
 */
internal data class ProcessOutcome(
    val mustRepeatImmediately: Boolean,
    val nextWakeupNs: Long,
    val evaluatedTriggers: Int = 0,
    val evaluatedScreenEvents: Int = 0,
    val skippedTriggers: Int = 0,
    val skippedScreenEvents: Int = 0,
) {
    companion object {
        val IMMEDIATE = ProcessOutcome(mustRepeatImmediately = true, nextWakeupNs = 0L)
        val INDEFINITE_IDLE = ProcessOutcome(mustRepeatImmediately = false, nextWakeupNs = Long.MAX_VALUE)
    }
}

/**
 * Mutable bitset and dirty-tracking state paired with [CompiledScenarioGraph].
 *
 * Tracks enabled events, triggers dirtied by counter/broadcast/timer/enable transitions,
 * screen events whose cached recognition results remain valid for the current frame generation,
 * and level-triggered events that must re-run on the next tick.
 */
internal class ReactiveSchedulerState(
    val graph: CompiledScenarioGraph,
) {
    val enabledTriggerBits: LongArray = createBitset(graph.triggerCount)
    val enabledScreenBits: LongArray = createBitset(graph.screenCount)

    /** Trigger slots whose inputs changed or that were just enabled since last evaluation. */
    val dirtyTriggerBits: LongArray = createBitset(graph.triggerCount)

    /** Trigger slots that fired on the previous tick and can stay true without a new external event. */
    val triggerMustRepeatBits: LongArray = createBitset(graph.triggerCount)

    /** Screen event slots with a Number condition whose counter operand mutated. */
    val dirtyNumberScreenBits: LongArray = createBitset(graph.screenCount)

    /** Screen event slots whose conditions were completely evaluated as unfulfilled on [cachedFrameGeneration]. */
    val screenCacheUnfulfilledBits: LongArray = createBitset(graph.screenCount)

    /** True if the previous pass fired a screen event with cooldownMs == 0 or aborted mid-loop. */
    private var lastPassScreenMustRepeat: Boolean = false

    private var cachedFrameGeneration: Long? = null

    init {
        resetFromInitialState()
    }

    fun resetFromInitialState() {
        clearAllBits(enabledTriggerBits)
        clearAllBits(enabledScreenBits)
        clearAllBits(dirtyTriggerBits)
        clearAllBits(triggerMustRepeatBits)
        clearAllBits(dirtyNumberScreenBits)
        clearAllBits(screenCacheUnfulfilledBits)
        cachedFrameGeneration = null
        lastPassScreenMustRepeat = false

        for (slot in 0 until graph.triggerCount) {
            if (graph.triggerEvents[slot].enabledOnStart) {
                setBit(enabledTriggerBits, slot)
                setBit(dirtyTriggerBits, slot)
            }
        }
        for (slot in 0 until graph.screenCount) {
            if (graph.screenEvents[slot].enabledOnStart) {
                setBit(enabledScreenBits, slot)
            }
        }
    }

    fun onFrameGeneration(frameGeneration: Long?) {
        if (frameGeneration == null || frameGeneration != cachedFrameGeneration) {
            clearAllBits(screenCacheUnfulfilledBits)
            cachedFrameGeneration = frameGeneration
        }
    }

    fun onGeometryChanged() {
        clearAllBits(screenCacheUnfulfilledBits)
        cachedFrameGeneration = null
    }

    fun onEventEnabled(event: Event) {
        graph.triggerIdToSlot[event.id]?.let { slot ->
            setBit(enabledTriggerBits, slot)
            setBit(dirtyTriggerBits, slot)
        }
        graph.screenIdToSlot[event.id]?.let { slot ->
            setBit(enabledScreenBits, slot)
            clearBit(screenCacheUnfulfilledBits, slot)
        }
    }

    fun onEventDisabled(event: Event) {
        graph.triggerIdToSlot[event.id]?.let { slot ->
            clearBit(enabledTriggerBits, slot)
            clearBit(dirtyTriggerBits, slot)
            clearBit(triggerMustRepeatBits, slot)
        }
        graph.screenIdToSlot[event.id]?.let { slot ->
            clearBit(enabledScreenBits, slot)
            clearBit(dirtyNumberScreenBits, slot)
            clearBit(screenCacheUnfulfilledBits, slot)
        }
    }

    fun onCounterChanged(counterName: String) {
        val counterSlot = graph.counterNameToSlot[counterName] ?: return
        for (triggerSlot in graph.counterToTriggerSlots[counterSlot]) {
            if (getBit(enabledTriggerBits, triggerSlot)) {
                setBit(dirtyTriggerBits, triggerSlot)
            }
        }
        for (screenSlot in graph.counterToNumberScreenSlots[counterSlot]) {
            if (getBit(enabledScreenBits, screenSlot)) {
                setBit(dirtyNumberScreenBits, screenSlot)
                clearBit(screenCacheUnfulfilledBits, screenSlot)
            }
        }
    }

    fun onBroadcastSnapshot(actions: Set<String>) {
        if (actions.isEmpty() || !graph.hasAnyBroadcasts) return
        for (action in actions) {
            val broadcastSlot = graph.broadcastActionToSlot[action] ?: continue
            for (triggerSlot in graph.broadcastToTriggerSlots[broadcastSlot]) {
                if (getBit(enabledTriggerBits, triggerSlot)) {
                    setBit(dirtyTriggerBits, triggerSlot)
                }
            }
        }
    }

    fun markExpiredTimersDirty(timersState: TimersState, nowMs: Long) {
        if (!graph.hasAnyTimers) return
        timersState.forEachActiveTimer { conditionId, endMs ->
            // OnTimerReached uses strict inequality: verificationStartedAtMs <= timerEndMs returns false.
            if (nowMs > endMs) {
                val triggerSlot = graph.timerConditionIdToTriggerSlot[conditionId] ?: return@forEachActiveTimer
                if (getBit(enabledTriggerBits, triggerSlot)) {
                    setBit(dirtyTriggerBits, triggerSlot)
                }
            }
        }
    }

    fun markScreenConditionIdsInvalidated(conditionIds: Collection<Identifier>) {
        if (conditionIds.isEmpty()) return
        for (slot in 0 until graph.screenCount) {
            if (!getBit(screenCacheUnfulfilledBits, slot)) continue
            val eventConditionIds = graph.screenConditionIds[slot]
            for (id in conditionIds) {
                if (id in eventConditionIds) {
                    clearBit(screenCacheUnfulfilledBits, slot)
                    break
                }
            }
        }
    }

    fun recordTriggerEvaluated(slot: Int, fulfilled: Boolean) {
        clearBit(dirtyTriggerBits, slot)
        if (fulfilled && getBit(enabledTriggerBits, slot) && graph.triggerCanSelfRepeat[slot]) {
            setBit(triggerMustRepeatBits, slot)
        } else {
            clearBit(triggerMustRepeatBits, slot)
        }
    }

    fun beginScreenPass() {
        lastPassScreenMustRepeat = false
    }

    fun recordScreenEvaluatedUnfulfilled(slot: Int, cachedGenerationActive: Boolean, hadIneligibleCondition: Boolean) {
        clearBit(dirtyNumberScreenBits, slot)
        if (cachedGenerationActive && !hadIneligibleCondition) {
            setBit(screenCacheUnfulfilledBits, slot)
        } else {
            clearBit(screenCacheUnfulfilledBits, slot)
        }
    }

    fun recordScreenFired(slot: Int, executed: Boolean, cooldownMs: Long) {
        clearBit(dirtyNumberScreenBits, slot)
        clearBit(screenCacheUnfulfilledBits, slot)
        if (!executed || cooldownMs <= 0L) {
            lastPassScreenMustRepeat = true
        }
    }

    fun recordScreenAborted() {
        lastPassScreenMustRepeat = true
    }

    fun computeNextWakeup(
        frameGeneration: Long?,
        nowMs: Long,
        nowNs: Long,
        timersState: TimersState,
        cooldownsState: CooldownsState,
        limitersState: ConditionLimitersState,
        nextUnblockTimeMs: Long?,
    ): ProcessOutcome {
        if (frameGeneration == null) return ProcessOutcome.IMMEDIATE
        if (lastPassScreenMustRepeat) return ProcessOutcome.IMMEDIATE
        if (isAnyBitSet(triggerMustRepeatBits)) return ProcessOutcome.IMMEDIATE
        if (isAnyBitSet(dirtyTriggerBits)) return ProcessOutcome.IMMEDIATE
        if (isAnyBitSet(dirtyNumberScreenBits)) return ProcessOutcome.IMMEDIATE

        var earliestWakeupNs = Long.MAX_VALUE

        fun includeDeadlineMs(deadlineMs: Long) {
            val deltaMs = deadlineMs - nowMs
            val candidateNs = if (deltaMs <= 0L) {
                nowNs
            } else {
                val deltaNs = if (deltaMs > Long.MAX_VALUE / NANOS_PER_MS) Long.MAX_VALUE else deltaMs * NANOS_PER_MS
                if (Long.MAX_VALUE - deltaNs < nowNs) Long.MAX_VALUE else nowNs + deltaNs
            }
            if (candidateNs < earliestWakeupNs) earliestWakeupNs = candidateNs
        }

        fun includeDeadlineNs(deadlineNs: Long) {
            if (deadlineNs < earliestWakeupNs) earliestWakeupNs = deadlineNs
        }

        // 1. Enabled trigger timers: strictly greater (eligible at endMs + 1).
        if (graph.hasAnyTimers) {
            timersState.forEachActiveTimer { conditionId, endMs ->
                val triggerSlot = graph.timerConditionIdToTriggerSlot[conditionId] ?: return@forEachActiveTimer
                if (!getBit(enabledTriggerBits, triggerSlot)) return@forEachActiveTimer
                val wakeMs = if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else endMs + 1L
                includeDeadlineMs(wakeMs)
            }
        }

        // 2. Enabled screen event cooldowns & condition limiters.
        forEachSetBit(enabledScreenBits, graph.screenCount) { slot ->
            val event = graph.screenEvents[slot]
            val cooldownEndMs = cooldownsState.getActiveCooldownEndMs(event)
            if (cooldownEndMs != null) {
                includeDeadlineMs(cooldownEndMs)
                return@forEachSetBit
            }
            for (condition in event.conditions) {
                val nextEligibleNs = limitersState.getNextEligibleNs(condition.id, condition.computeRate, nowNs)
                if (nextEligibleNs != null) includeDeadlineNs(nextEligibleNs)
            }
        }

        // 3. Enabled trigger condition limiters (if any).
        forEachSetBit(enabledTriggerBits, graph.triggerCount) { slot ->
            val event = graph.triggerEvents[slot]
            for (condition in event.conditions) {
                val nextEligibleNs = limitersState.getNextEligibleNs(condition.id, condition.computeRate, nowNs)
                if (nextEligibleNs != null) includeDeadlineNs(nextEligibleNs)
            }
        }

        // 4. Pixel Android 15 InputDispatcher unblock gesture deadline.
        if (nextUnblockTimeMs != null) {
            includeDeadlineMs(nextUnblockTimeMs)
        }

        return ProcessOutcome(
            mustRepeatImmediately = earliestWakeupNs <= nowNs,
            nextWakeupNs = earliestWakeupNs,
        )
    }

    /** True if the trigger slot should be evaluated on the current reactive tick. */
    fun shouldEvaluateTrigger(slot: Int): Boolean =
        getBit(enabledTriggerBits, slot) &&
            (getBit(dirtyTriggerBits, slot) || getBit(triggerMustRepeatBits, slot))

    /** True if the screen slot can be skipped because all its conditions are cached unfulfilled for this frame. */
    fun canSkipCachedScreenEvent(slot: Int, frameGeneration: Long?): Boolean =
        frameGeneration != null &&
            frameGeneration == cachedFrameGeneration &&
            getBit(screenCacheUnfulfilledBits, slot) &&
            !getBit(dirtyNumberScreenBits, slot)
}

private const val NANOS_PER_MS = 1_000_000L
