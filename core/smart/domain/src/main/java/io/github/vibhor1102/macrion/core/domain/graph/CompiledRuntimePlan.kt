/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.EventType

/**
 * Precompiled reactive trigger/dependency descriptor matching the exact dense slot and inverted
 * adjacency model used by #120/#130 (`ReactiveSchedulerState` / reactive `CompiledScenarioGraph`).
 *
 * Built directly from CSG-v1 SoA + CSR primitive arrays with zero `Event`, `Condition`, `Action`,
 * `Identifier`, `Rect`, or `Point` object-tree reconstruction.
 *
 * This interface lives in `core:smart:domain` so #120/#130 can ingest it without modifying those PRs.
 */
data class ReactiveGraphDescriptor(
    val triggerCount: Int,
    val screenCount: Int,
    val counterCount: Int,
    val broadcastCount: Int,
    /** Maps trigger slot -> dense event index in [CompiledScenarioSnapshot.events]. */
    val triggerSlotToEventIndex: IntArray,
    /** Maps screen slot (priority-sorted) -> dense event index in [CompiledScenarioSnapshot.events]. */
    val screenSlotToEventIndex: IntArray,
    val triggerDbIdToSlot: Map<Long, Int>,
    val screenDbIdToSlot: Map<Long, Int>,
    val counterNameIdToSlot: Map<Int, Int>,
    val broadcastActionStringIdToSlot: Map<Int, Int>,
    val timerConditionDbIdToTriggerSlot: Map<Long, Int>,
    val counterToTriggerSlots: Array<IntArray>,
    val counterToNumberScreenSlots: Array<IntArray>,
    val broadcastToTriggerSlots: Array<IntArray>,
    val triggerHasCounter: BooleanArray,
    val triggerHasBroadcast: BooleanArray,
    val triggerHasTimer: BooleanArray,
    val triggerCanSelfRepeat: BooleanArray,
    val screenHasCounterOperand: BooleanArray,
    val hasAnyTimers: Boolean,
    val hasAnyBroadcasts: Boolean,
    val hasAnyCounters: Boolean,
    val reachableTriggerBits: LongArray,
    val reachableScreenBits: LongArray,
)

/**
 * Direct runtime execution view backed by an immutable [CompiledScenarioSnapshot].
 *
 * Consumes dense SoA columns and CSR offsets directly for event evaluation, scheduling,
 * and reactive wakeups without materializing Klick'r's object graph.
 */
class CompiledRuntimePlan private constructor(
    val snapshot: CompiledScenarioSnapshot,
    val reactive: ReactiveGraphDescriptor,
    private val conditionEvaluationOrder: IntArray,
    private val actionExecutionOrder: IntArray,
) {
    val scenarioId: Long get() = snapshot.scenarioId
    val version: Long get() = snapshot.version
    val detectionQuality: Int get() = snapshot.detectionQuality
    val computeRate: Double get() = snapshot.computeRate
    val randomize: Boolean get() = snapshot.randomize
    val keepScreenOn: Boolean get() = snapshot.keepScreenOn
    val uniqueImageAssetCount: Int get() = snapshot.runtimeIndex.uniqueImagePathIds.size

    fun uniqueImageAssetPath(assetIndex: Int): String =
        snapshot.strings.get(snapshot.runtimeIndex.uniqueImagePathIds[assetIndex])

    // Direct primitive accessors for screen slots (zero allocation)
    fun screenEventDbId(slot: Int): Long = snapshot.events.dbIds[reactive.screenSlotToEventIndex[slot]]
    fun screenEventOperator(slot: Int): Int = snapshot.events.operators[reactive.screenSlotToEventIndex[slot]]
    fun screenEventEnabledOnStart(slot: Int): Boolean =
        snapshot.events.enabledOnStart(reactive.screenSlotToEventIndex[slot])
    fun screenEventKeepDetecting(slot: Int): Boolean =
        snapshot.events.keepDetecting(reactive.screenSlotToEventIndex[slot]) == true
    fun screenEventCooldownMs(slot: Int): Long =
        snapshot.events.detectionCooldownMs(reactive.screenSlotToEventIndex[slot]) ?: 0L
    fun screenConditionRange(slot: Int): IntRange {
        val e = reactive.screenSlotToEventIndex[slot]
        return snapshot.events.conditionStart[e] until snapshot.events.conditionStart[e + 1]
    }
    fun screenActionRange(slot: Int): IntRange {
        val e = reactive.screenSlotToEventIndex[slot]
        return snapshot.events.actionStart[e] until snapshot.events.actionStart[e + 1]
    }

    // Direct primitive accessors for trigger slots (zero allocation)
    fun triggerEventDbId(slot: Int): Long = snapshot.events.dbIds[reactive.triggerSlotToEventIndex[slot]]
    fun triggerEventOperator(slot: Int): Int = snapshot.events.operators[reactive.triggerSlotToEventIndex[slot]]
    fun triggerEventEnabledOnStart(slot: Int): Boolean =
        snapshot.events.enabledOnStart(reactive.triggerSlotToEventIndex[slot])
    fun triggerConditionRange(slot: Int): IntRange {
        val e = reactive.triggerSlotToEventIndex[slot]
        return snapshot.events.conditionStart[e] until snapshot.events.conditionStart[e + 1]
    }
    fun triggerActionRange(slot: Int): IntRange {
        val e = reactive.triggerSlotToEventIndex[slot]
        return snapshot.events.actionStart[e] until snapshot.events.actionStart[e + 1]
    }

    /** The child ranges address priority-ordered slots, independently of Room relation order. */
    fun conditionEntityAt(conditionSlot: Int) =
        ClickDatabaseBridge.materializeCondition(snapshot, conditionEvaluationOrder[conditionSlot])

    /** Lazy fallback: materialize only a single action when a legacy executor requires the entity. */
    fun actionEntityAt(actionSlot: Int) = ClickDatabaseBridge.materializeAction(snapshot, actionExecutionOrder[actionSlot])

    /** Dense event indices targeted by an action at the given priority-ordered slot. */
    fun toggleTargetEventIndices(actionSlot: Int): IntArray {
        val actionIndex = actionExecutionOrder[actionSlot]
        val start = snapshot.actions.toggleStart[actionIndex]
        val end = snapshot.actions.toggleStart[actionIndex + 1]
        if (end <= start) return IntArray(0)
        val out = IntArray(end - start)
        for (i in start until end) out[i - start] = snapshot.eventToggles.targetEventIndices[i]
        return out
    }

    fun isTriggerReachable(slot: Int): Boolean = getBit(reactive.reachableTriggerBits, slot)
    fun isScreenReachable(slot: Int): Boolean = getBit(reactive.reachableScreenBits, slot)

    companion object {
        private const val OPERATOR_AND = 1

        /**
         * Compile a [CompiledRuntimePlan] straight from [snapshot]'s primitive SoA + CSR arrays.
         * Never calls `materializeCompleteScenario` or allocates domain models.
         */
        fun fromSnapshot(snapshot: CompiledScenarioSnapshot): CompiledRuntimePlan {
            val idx = snapshot.runtimeIndex
            val events = snapshot.events
            val conditions = snapshot.conditions
            val actions = snapshot.actions
            val toggles = snapshot.eventToggles
            val counters = snapshot.counters
            val strings = snapshot.strings

            val triggerSlots = idx.triggerEventOrder
            val screenSlots = idx.screenEventOrder
            val triggerCount = triggerSlots.size
            val screenCount = screenSlots.size

            val triggerDbIdToSlot = HashMap<Long, Int>(triggerCount * 2)
            val eventIdxToTriggerSlot = IntArray(events.size) { NO_INDEX }
            for (slot in 0 until triggerCount) {
                val e = triggerSlots[slot]
                triggerDbIdToSlot[events.dbIds[e]] = slot
                eventIdxToTriggerSlot[e] = slot
            }

            val screenDbIdToSlot = HashMap<Long, Int>(screenCount * 2)
            val eventIdxToScreenSlot = IntArray(events.size) { NO_INDEX }
            for (slot in 0 until screenCount) {
                val e = screenSlots[slot]
                screenDbIdToSlot[events.dbIds[e]] = slot
                eventIdxToScreenSlot[e] = slot
            }

            val counterNameIdToSlot = HashMap<Int, Int>(counters.size * 2)
            for (c in 0 until counters.size) {
                counterNameIdToSlot[counters.nameIds[c]] = c
            }

            val broadcastStringIdToSlot = HashMap<Int, Int>()
            val broadcastTriggers = ArrayList<MutableSet<Int>>()
            val counterTriggers = Array(counters.size) { LinkedHashSet<Int>() }
            val counterNumberScreens = Array(counters.size) { LinkedHashSet<Int>() }
            val timerCondToTriggerSlot = HashMap<Long, Int>()

            val triggerHasCounter = BooleanArray(triggerCount)
            val triggerHasBroadcast = BooleanArray(triggerCount)
            val triggerHasTimer = BooleanArray(triggerCount)
            val triggerCanSelfRepeat = BooleanArray(triggerCount)
            val screenHasCounterOperand = BooleanArray(screenCount)

            val condCounterOrdinal = ConditionType.ON_COUNTER_REACHED.ordinal.toByte()
            val condBroadcastOrdinal = ConditionType.ON_BROADCAST_RECEIVED.ordinal.toByte()
            val condTimerOrdinal = ConditionType.ON_TIMER_REACHED.ordinal.toByte()
            val condNumberOrdinal = ConditionType.ON_NUMBER_DETECTED.ordinal.toByte()
            val actToggleOrdinal = ActionType.TOGGLE_EVENT.ordinal.toByte()

            // Pass 1: inspect trigger condition payloads directly in binary form (zero entity allocs)
            for (slot in 0 until triggerCount) {
                val e = triggerSlots[slot]
                val cStart = events.conditionStart[e]
                val cEnd = events.conditionStart[e + 1]
                var hasCounter = false
                var hasBroadcast = false
                var hasTimer = false
                for (c in cStart until cEnd) {
                    when (conditions.typeOrdinals[c]) {
                        condCounterOrdinal -> {
                            hasCounter = true
                            val pr = conditions.payloadReader(c)
                            val counterNameId = pr.readSignedVarInt()
                            pr.readNullableEnum(COUNTER_COMPARISON_OPS)
                            val valType = pr.readNullableEnum(COUNTER_OP_VALUE_TYPES)
                            pr.readNullableDouble()
                            val operandNameId = pr.readSignedVarInt()
                            counterNameIdToSlot[counterNameId]?.let { counterTriggers[it].add(slot) }
                            if (valType == CounterOperationValueType.COUNTER && operandNameId != NO_STRING) {
                                counterNameIdToSlot[operandNameId]?.let { counterTriggers[it].add(slot) }
                            }
                        }
                        condBroadcastOrdinal -> {
                            hasBroadcast = true
                            val pr = conditions.payloadReader(c)
                            val actionStrId = pr.readSignedVarInt()
                            if (actionStrId != NO_STRING) {
                                val bSlot = broadcastStringIdToSlot.getOrPut(actionStrId) {
                                    broadcastTriggers.add(LinkedHashSet())
                                    broadcastTriggers.lastIndex
                                }
                                broadcastTriggers[bSlot].add(slot)
                            }
                        }
                        condTimerOrdinal -> {
                            hasTimer = true
                            timerCondToTriggerSlot[conditions.dbIds[c]] = slot
                        }
                    }
                }
                triggerHasCounter[slot] = hasCounter
                triggerHasBroadcast[slot] = hasBroadcast
                triggerHasTimer[slot] = hasTimer
                val isAnd = events.operators[e] == OPERATOR_AND
                triggerCanSelfRepeat[slot] = hasCounter && (isAnd || (!hasBroadcast && !hasTimer))
                if (!isAnd && hasCounter) triggerCanSelfRepeat[slot] = true
            }

            // Pass 2: inspect screen number conditions referencing counters directly from payload
            for (slot in 0 until screenCount) {
                val e = screenSlots[slot]
                val cStart = events.conditionStart[e]
                val cEnd = events.conditionStart[e + 1]
                for (c in cStart until cEnd) {
                    if (conditions.typeOrdinals[c] == condNumberOrdinal) {
                        val pr = conditions.payloadReader(c)
                        pr.readNullableInt() // threshold
                        pr.readNullableInt() // left
                        pr.readNullableInt() // top
                        pr.readNullableInt() // right
                        pr.readNullableInt() // bottom
                        pr.readNullableEnum(COUNTER_COMPARISON_OPS)
                        val valType = pr.readNullableEnum(COUNTER_OP_VALUE_TYPES)
                        pr.readNullableDouble()
                        val operandNameId = pr.readSignedVarInt()
                        if (valType == CounterOperationValueType.COUNTER && operandNameId != NO_STRING) {
                            screenHasCounterOperand[slot] = true
                            counterNameIdToSlot[operandNameId]?.let { counterNumberScreens[it].add(slot) }
                        }
                    }
                }
            }

            // Pass 3: BFS reachability from enabledOnStart events over dense toggle edges
            val reachableTriggerBits = createBitset(triggerCount)
            val reachableScreenBits = createBitset(screenCount)
            val queue = IntArray(events.size + 4)
            var qHead = 0
            var qTail = 0
            for (e in 0 until events.size) {
                if (!events.enabledOnStart(e)) continue
                if (events.typeOrdinals[e] == EventType.TRIGGER_EVENT.ordinal.toByte()) {
                    val slot = eventIdxToTriggerSlot[e]
                    if (slot != NO_INDEX && !getBit(reachableTriggerBits, slot)) {
                        setBit(reachableTriggerBits, slot)
                        queue[qTail++] = e
                    }
                } else {
                    val slot = eventIdxToScreenSlot[e]
                    if (slot != NO_INDEX && !getBit(reachableScreenBits, slot)) {
                        setBit(reachableScreenBits, slot)
                        queue[qTail++] = e
                    }
                }
            }
            while (qHead < qTail) {
                val e = queue[qHead++]
                for (a in events.actionStart[e] until events.actionStart[e + 1]) {
                    if (actions.typeOrdinals[a] != actToggleOrdinal) continue
                    val pr = actions.payloadReader(a)
                    val toggleAll = pr.readNullableBoolean() == true
                    if (toggleAll) {
                        val allType = pr.readNullableEnum(EVENT_TOGGLE_TYPES)
                        if (allType == null || allType == EventToggleType.DISABLE) continue
                        for (ts in 0 until triggerCount) {
                            if (!getBit(reachableTriggerBits, ts)) {
                                setBit(reachableTriggerBits, ts)
                                queue[qTail++] = triggerSlots[ts]
                            }
                        }
                        for (ss in 0 until screenCount) {
                            if (!getBit(reachableScreenBits, ss)) {
                                setBit(reachableScreenBits, ss)
                                queue[qTail++] = screenSlots[ss]
                            }
                        }
                    } else {
                        for (t in actions.toggleStart[a] until actions.toggleStart[a + 1]) {
                            if (toggles.type(t) == EventToggleType.DISABLE) continue
                            val targetEvIdx = toggles.targetEventIndices[t]
                            if (targetEvIdx !in 0 until events.size) continue
                            val ts = eventIdxToTriggerSlot[targetEvIdx]
                            if (ts != NO_INDEX && !getBit(reachableTriggerBits, ts)) {
                                setBit(reachableTriggerBits, ts)
                                queue[qTail++] = targetEvIdx
                            }
                            val ss = eventIdxToScreenSlot[targetEvIdx]
                            if (ss != NO_INDEX && !getBit(reachableScreenBits, ss)) {
                                setBit(reachableScreenBits, ss)
                                queue[qTail++] = targetEvIdx
                            }
                        }
                    }
                }
            }

            val descriptor = ReactiveGraphDescriptor(
                triggerCount = triggerCount,
                screenCount = screenCount,
                counterCount = counters.size,
                broadcastCount = broadcastTriggers.size,
                triggerSlotToEventIndex = triggerSlots,
                screenSlotToEventIndex = screenSlots,
                triggerDbIdToSlot = triggerDbIdToSlot,
                screenDbIdToSlot = screenDbIdToSlot,
                counterNameIdToSlot = counterNameIdToSlot,
                broadcastActionStringIdToSlot = broadcastStringIdToSlot,
                timerConditionDbIdToTriggerSlot = timerCondToTriggerSlot,
                counterToTriggerSlots = Array(counters.size) { counterTriggers[it].toIntArray() },
                counterToNumberScreenSlots = Array(counters.size) { counterNumberScreens[it].toIntArray() },
                broadcastToTriggerSlots = Array(broadcastTriggers.size) { broadcastTriggers[it].toIntArray() },
                triggerHasCounter = triggerHasCounter,
                triggerHasBroadcast = triggerHasBroadcast,
                triggerHasTimer = triggerHasTimer,
                triggerCanSelfRepeat = triggerCanSelfRepeat,
                screenHasCounterOperand = screenHasCounterOperand,
                hasAnyTimers = timerCondToTriggerSlot.isNotEmpty(),
                hasAnyBroadcasts = broadcastTriggers.isNotEmpty(),
                hasAnyCounters = counters.size > 0,
                reachableTriggerBits = reachableTriggerBits,
                reachableScreenBits = reachableScreenBits,
            )
            return CompiledRuntimePlan(
                snapshot, descriptor,
                priorityOrder(events.conditionStart, conditions.priorities),
                priorityOrder(events.actionStart, actions.priorities),
            )
        }

        private fun priorityOrder(offsets: IntArray, priorities: IntArray): IntArray {
            val indices = IntArray(priorities.size) { it }
            for (event in 0 until offsets.lastIndex) {
                val start = offsets[event]
                val end = offsets[event + 1]
                if ((start + 1 until end).any { priorities[it - 1] > priorities[it] }) {
                    val ordered = (start until end).sortedBy { priorities[it] }
                    ordered.forEachIndexed { index, child -> indices[start + index] = child }
                }
            }
            return indices
        }

        private fun createBitset(size: Int): LongArray = LongArray((size + 63) ushr 6)
        private fun getBit(bits: LongArray, index: Int): Boolean =
            ((bits[index ushr 6] ushr (index and 63)) and 1L) != 0L
        private fun setBit(bits: LongArray, index: Int) {
            bits[index ushr 6] = bits[index ushr 6] or (1L shl (index and 63))
        }
    }
}
