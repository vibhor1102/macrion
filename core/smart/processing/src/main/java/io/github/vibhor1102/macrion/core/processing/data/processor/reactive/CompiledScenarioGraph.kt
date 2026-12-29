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
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent

/**
 * Immutable compiled dependency graph for a scenario's events, triggers, counters, timers, and broadcasts.
 *
 * Assigns dense integer slot indices and precomputes inverted CSR-like adjacency arrays so runtime
 * invalidation and trigger selection operate on primitive bitsets and arrays instead of scanning all events.
 */
internal class CompiledScenarioGraph(
    val triggerEvents: List<TriggerEvent>,
    val screenEvents: List<ScreenEvent>,
    counters: List<Counter>,
) {
    val triggerCount: Int = triggerEvents.size
    val screenCount: Int = screenEvents.size

    val triggerIdToSlot: Map<Identifier, Int> = buildMap(triggerCount) {
        triggerEvents.forEachIndexed { index, event -> put(event.id, index) }
    }
    val screenIdToSlot: Map<Identifier, Int> = buildMap(screenCount) {
        screenEvents.forEachIndexed { index, event -> put(event.id, index) }
    }

    val counterNameToSlot: Map<String, Int> = buildMap(counters.size) {
        counters.forEachIndexed { index, counter -> put(counter.counterName, index) }
    }

    private val broadcastActionToSlotMutable = mutableMapOf<String, Int>()
    val broadcastActionToSlot: Map<String, Int> get() = broadcastActionToSlotMutable

    val timerConditionIdToTriggerSlot: Map<Identifier, Int>
    val counterToTriggerSlots: Array<IntArray>
    val counterToNumberScreenSlots: Array<IntArray>
    val broadcastToTriggerSlots: Array<IntArray>
    val conditionIdToScreenSlots: Map<Identifier, IntArray>

    val triggerHasCounter: BooleanArray = BooleanArray(triggerCount)
    val triggerHasBroadcast: BooleanArray = BooleanArray(triggerCount)
    val triggerHasTimer: BooleanArray = BooleanArray(triggerCount)
    val triggerConditionIds: Array<List<Identifier>> = Array(triggerCount) { i ->
        triggerEvents[i].conditions.map { it.id }
    }
    val screenConditionIds: Array<List<Identifier>> = Array(screenCount) { i ->
        screenEvents[i].conditions.map { it.id }
    }

    /** True if the trigger can stay satisfied on the very next tick without a new broadcast or timer expiry. */
    val triggerCanSelfRepeat: BooleanArray = BooleanArray(triggerCount)

    /** True if the screen event contains at least one ScreenCondition.Number comparing against a counter. */
    val screenHasCounterOperand: BooleanArray = BooleanArray(screenCount)

    val hasAnyTimers: Boolean
    val hasAnyBroadcasts: Boolean
    val hasAnyCounters: Boolean

    val reachableTriggerBits: LongArray = createBitset(triggerCount)
    val reachableScreenBits: LongArray = createBitset(screenCount)

    init {
        val timerMap = mutableMapOf<Identifier, Int>()
        val counterTriggers = Array(counters.size) { mutableSetOf<Int>() }
        val counterNumberScreens = Array(counters.size) { mutableSetOf<Int>() }
        val broadcastTriggers = mutableListOf<MutableSet<Int>>()
        val conditionScreens = mutableMapOf<Identifier, MutableSet<Int>>()

        for (slot in 0 until triggerCount) {
            val event = triggerEvents[slot]
            var hasCounter = false
            var hasBroadcast = false
            var hasTimer = false

            for (condition in event.conditions) {
                when (condition) {
                    is TriggerCondition.OnCounterCountReached -> {
                        hasCounter = true
                        counterNameToSlot[condition.counterName]?.let { counterTriggers[it].add(slot) }
                        val operand = condition.counterValue
                        if (operand is CounterOperationValue.Counter) {
                            counterNameToSlot[operand.value]?.let { counterTriggers[it].add(slot) }
                        }
                    }
                    is TriggerCondition.OnBroadcastReceived -> {
                        hasBroadcast = true
                        val actionSlot = broadcastActionToSlotMutable.getOrPut(condition.intentAction) {
                            broadcastTriggers.add(mutableSetOf())
                            broadcastTriggers.lastIndex
                        }
                        broadcastTriggers[actionSlot].add(slot)
                    }
                    is TriggerCondition.OnTimerReached -> {
                        hasTimer = true
                        timerMap[condition.id] = slot
                    }
                }
            }

            triggerHasCounter[slot] = hasCounter
            triggerHasBroadcast[slot] = hasBroadcast
            triggerHasTimer[slot] = hasTimer

            triggerCanSelfRepeat[slot] = when (event.conditionOperator) {
                AND -> !hasBroadcast && !hasTimer
                OR -> hasCounter
                else -> hasCounter
            }
        }

        for (slot in 0 until screenCount) {
            val event = screenEvents[slot]
            for (condition in event.conditions) {
                conditionScreens.getOrPut(condition.id) { mutableSetOf() }.add(slot)
                if (condition is ScreenCondition.Number) {
                    val operand = condition.counterValue
                    if (operand is CounterOperationValue.Counter) {
                        screenHasCounterOperand[slot] = true
                        counterNameToSlot[operand.value]?.let { counterNumberScreens[it].add(slot) }
                    }
                }
            }
        }

        timerConditionIdToTriggerSlot = timerMap
        counterToTriggerSlots = Array(counters.size) { counterTriggers[it].toIntArray() }
        counterToNumberScreenSlots = Array(counters.size) { counterNumberScreens[it].toIntArray() }
        broadcastToTriggerSlots = Array(broadcastTriggers.size) { broadcastTriggers[it].toIntArray() }
        conditionIdToScreenSlots = conditionScreens.mapValues { it.value.toIntArray() }

        hasAnyTimers = timerMap.isNotEmpty()
        hasAnyBroadcasts = broadcastTriggers.isNotEmpty()
        hasAnyCounters = counters.isNotEmpty()

        computeReachability()
    }

    private fun computeReachability() {
        val queue = ArrayDeque<Event>()
        var hasGlobalEnable = false
        var hasGlobalToggle = false

        fun enqueueTrigger(slot: Int) {
            if (!getBit(reachableTriggerBits, slot)) {
                setBit(reachableTriggerBits, slot)
                queue.addLast(triggerEvents[slot])
            }
        }

        fun enqueueScreen(slot: Int) {
            if (!getBit(reachableScreenBits, slot)) {
                setBit(reachableScreenBits, slot)
                queue.addLast(screenEvents[slot])
            }
        }

        for (slot in 0 until triggerCount) {
            if (triggerEvents[slot].enabledOnStart) enqueueTrigger(slot)
        }
        for (slot in 0 until screenCount) {
            if (screenEvents[slot].enabledOnStart) enqueueScreen(slot)
        }

        while (queue.isNotEmpty()) {
            val event = queue.removeFirst()
            for (action in event.actions) {
                if (action !is ToggleEvent) continue
                if (action.toggleAll) {
                    when (action.toggleAllType) {
                        ToggleEvent.ToggleType.ENABLE -> hasGlobalEnable = true
                        ToggleEvent.ToggleType.TOGGLE -> hasGlobalToggle = true
                        else -> Unit
                    }
                    if (hasGlobalEnable || hasGlobalToggle) {
                        for (t in 0 until triggerCount) enqueueTrigger(t)
                        for (s in 0 until screenCount) enqueueScreen(s)
                    }
                    continue
                }
                for (toggle in action.eventToggles) {
                    if (toggle.toggleType == ToggleEvent.ToggleType.DISABLE) continue
                    val targetId = toggle.targetEventId ?: continue
                    triggerIdToSlot[targetId]?.let(::enqueueTrigger)
                    screenIdToSlot[targetId]?.let(::enqueueScreen)
                }
            }
        }
    }
}

internal fun createBitset(size: Int): LongArray =
    LongArray((size + 63) ushr 6)

internal fun setBit(bits: LongArray, index: Int) {
    bits[index ushr 6] = bits[index ushr 6] or (1L shl (index and 63))
}

internal fun clearBit(bits: LongArray, index: Int) {
    bits[index ushr 6] = bits[index ushr 6] and (1L shl (index and 63)).inv()
}

internal fun getBit(bits: LongArray, index: Int): Boolean =
    (bits[index ushr 6] and (1L shl (index and 63))) != 0L

internal fun clearAllBits(bits: LongArray) {
    bits.fill(0L)
}

internal fun isAnyBitSet(bits: LongArray): Boolean {
    for (word in bits) {
        if (word != 0L) return true
    }
    return false
}

internal inline fun forEachSetBit(bits: LongArray, maxSize: Int, action: (Int) -> Unit) {
    for (wordIndex in bits.indices) {
        var word = bits[wordIndex]
        val base = wordIndex shl 6
        while (word != 0L) {
            val bit = java.lang.Long.numberOfTrailingZeros(word)
            val index = base + bit
            if (index >= maxSize) return
            action(index)
            word = word and (word - 1L)
        }
    }
}
