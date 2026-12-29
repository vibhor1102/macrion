/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.data.processor.v2

import io.github.vibhor1102.macrion.core.domain.graph.V2CompiledDescriptor
import java.util.Arrays

/**
 * Snapshot of 64x64 dirty tile versions for O(tiles) cross-frame dependency skipping.
 * When `isRegionDirty` returns false for a query's precomputed tile bounding box,
 * the query's previous exact result is mathematically guaranteed unchanged.
 */
interface V2DirtyTileView {
    val gridW: Int
    val gridH: Int
    val frameVersion: Long
    val allDirty: Boolean
    fun isTileBboxDirty(colLo: Int, colHi: Int, rowLo: Int, rowHi: Int, sinceVersion: Long): Boolean
}

/**
 * Clean backend abstraction allowing [V2Interpreter] to run identically on:
 * - Android native JNI ([NativeV2DetectionBackend]: #130 batched JNI + #131 textured + #132 OCR batch)
 * - Host benchmark / differential oracle backends
 */
interface V2DetectionBackend {
    /** Evaluate a grouped batch of canonical COLOR or IMAGE query slots. */
    fun evaluateVisualBatch(
        program: V2BytecodeProgram,
        slots: IntArray,
        count: Int,
        mode: V2ExecutionMode,
        telemetry: V2Telemetry,
    )

    /** Evaluate a grouped multi-ROI batch of canonical TEXT/NUMBER OCR query slots. */
    fun evaluateOcrBatch(
        program: V2BytecodeProgram,
        slots: IntArray,
        count: Int,
        mode: V2ExecutionMode,
        telemetry: V2Telemetry,
    )
}

/** Recorded event/action fire for differential trace verification and action dispatch. */
data class V2ActionTraceEntry(
    val frameEpoch: Long,
    val isTrigger: Boolean,
    val eventSlot: Int,
    val eventDbId: Long,
    val actionDbId: Long,
    val actionType: Byte,
    val matchedOrigCondIndex: Int,
    val centerX: Int,
    val centerY: Int,
    val counterSlot: Int,
    val counterAfter: Double,
)

/**
 * Zero-allocation dense bytecode interpreter uniting:
 * - CSG-v1 direct runtime descriptors (#133)
 * - Reactive bitset trigger waves (#120/#130)
 * - Grouped per-frame tier waves (`COLOR -> IMAGE -> OCR`) with cross-event CSE (#130/#131/#132)
 * - Precompiled 64x64 dirty-tile dependency skipping
 * - Exact action/condition ordering and transparent exact/fast mode coexistence
 */
class V2Interpreter(
    val program: V2BytecodeProgram,
    var config: V2RuntimeConfig = V2RuntimeConfig(),
    val telemetry: V2Telemetry = V2Telemetry(),
) {
    // --- Runtime dense state (zero per-frame allocations) ---
    val counterValues = program.initialCounterValues.copyOf()
    private val screenWords = (program.screenEventCount + 63) ushr 6
    private val trigWords = (program.triggerEventCount + 63) ushr 6

    val enabledScreenBits = LongArray(screenWords)
    val enabledTriggerBits = LongArray(trigWords)
    val dirtyTriggerBits = LongArray(trigWords)
    private val firedTimerIds = HashSet<Long>()
    val lastScreenFireMs = LongArray(program.screenEventCount) { Long.MIN_VALUE / 4 }
    val pendingBroadcastBits = LongArray((program.broadcastCount + 63) ushr 6)

    // Per-frame screen event resolution scratch: 0=undecided, 1=matched, -1=failed, -2=skipped
    private val eventState = ByteArray(program.screenEventCount)
    private val eventFirstMatchOrigIdx = IntArray(program.screenEventCount)
    private val eventFirstMatchX = IntArray(program.screenEventCount)
    private val eventFirstMatchY = IntArray(program.screenEventCount)

    // Preallocated wave gather buffers (unique canonical query slots per tier)
    private val queryStamp = IntArray(program.queryCount)
    // Per-frame booleans cleared at the start of evaluateFrame() so every Long epoch (including 0L
    // and Long.MIN_VALUE) is valid with zero sentinel collision.
    private val queryFreshThisFrame = BooleanArray(program.queryCount)
    private val queryFailedThisFrame = BooleanArray(program.queryCount)
    private var stampGen = 1
    private val colorBatch = IntArray(program.queryCount)
    private val imageBatch = IntArray(program.queryCount)
    private val ocrBatch = IntArray(program.queryCount)

    // Active query cache epoch tracking
    private var lastFrameEpoch = 0L

    private val actClickOrd = V2CompiledDescriptor.ACT_CLICK
    private val actSwipeOrd = V2CompiledDescriptor.ACT_SWIPE
    private val actToggleOrd = V2CompiledDescriptor.ACT_TOGGLE_EVENT
    private val actCounterOrd = V2CompiledDescriptor.ACT_CHANGE_COUNTER

    init {
        resetState()
    }

    fun resetState() {
        System.arraycopy(program.initialCounterValues, 0, counterValues, 0, counterValues.size)
        Arrays.fill(enabledScreenBits, 0L)
        Arrays.fill(enabledTriggerBits, 0L)
        Arrays.fill(dirtyTriggerBits, 0L)
        Arrays.fill(pendingBroadcastBits, 0L)
        firedTimerIds.clear()
        Arrays.fill(lastScreenFireMs, Long.MIN_VALUE / 4)
        for (s in 0 until program.screenEventCount) {
            if (program.screenEventEnabledOnStart[s]) setBit(enabledScreenBits, s)
        }
        for (t in 0 until program.triggerEventCount) {
            if (program.triggerEventEnabledOnStart[t]) {
                setBit(enabledTriggerBits, t)
                // Seed enabled triggers so initially-true counter-only triggers evaluate on frame 1.
                setBit(dirtyTriggerBits, t)
            }
        }
        program.invalidateAllQueries()
        Arrays.fill(queryFreshThisFrame, false)
        Arrays.fill(queryFailedThisFrame, false)
        lastFrameEpoch = 0L
        telemetry.reset()
    }

    fun notifyGeometryChanged() {
        program.invalidateAllQueries()
    }

    fun signalCounterChanged(counterSlot: Int) {
        if (counterSlot !in 0 until program.counterCount) return
        val triggers = program.reactive.counterToTriggerSlots[counterSlot]
        for (i in triggers.indices) {
            val t = triggers[i]
            if (getBit(enabledTriggerBits, t)) setBit(dirtyTriggerBits, t)
        }
        // Invalidate number screen events reading this counter
        val numScreens = program.reactive.counterToNumberScreenSlots[counterSlot]
        for (i in numScreens.indices) {
            val s = numScreens[i]
            for (ci in program.screenCondStart[s] until program.screenCondStart[s + 1]) {
                val q = program.condQuerySlot[ci]
                if (q >= 0) program.invalidateQuery(q)
            }
        }
    }

    fun signalBroadcast(broadcastSlot: Int) {
        if (broadcastSlot !in 0 until program.broadcastCount) return
        setBit(pendingBroadcastBits, broadcastSlot)
        val triggers = program.reactive.broadcastToTriggerSlots[broadcastSlot]
        for (i in triggers.indices) {
            val t = triggers[i]
            if (getBit(enabledTriggerBits, t)) setBit(dirtyTriggerBits, t)
        }
    }

    fun signalTimerFired(timerConditionDbId: Long) {
        val t = program.reactive.timerConditionDbIdToTriggerSlot[timerConditionDbId] ?: return
        if (!getBit(enabledTriggerBits, t)) return
        firedTimerIds.add(timerConditionDbId)
        setBit(dirtyTriggerBits, t)
    }

    /**
     * Evaluate one complete frame:
     * 1. Reactive dirty trigger wave (Tier 0)
     * 2. Grouped screen waves: COLOR (Tier 1) -> IMAGE (Tier 2) -> OCR (Tier 3)
     * 3. Exact priority-order event firing & original-condition-order result selection
     */
    fun evaluateFrame(
        frameEpoch: Long,
        nowMs: Long,
        dirtyTiles: V2DirtyTileView?,
        backend: V2DetectionBackend,
        traceOut: MutableList<V2ActionTraceEntry>? = null,
    ): Int {
        val recordTiming = config.instrumentationEnabled
        val tFrameStart = if (recordTiming) System.nanoTime() else 0L
        telemetry.framesTotal++
        Arrays.fill(queryFreshThisFrame, false)
        Arrays.fill(queryFailedThisFrame, false)

        // 1. Reactive trigger wave (bounded self-repeat)
        val tTrigStart = if (recordTiming) System.nanoTime() else 0L
        var firedCount = runDirtyTriggers(frameEpoch, traceOut)
        val tTrigEnd = if (recordTiming) System.nanoTime() else 0L

        // 2. Identify active, non-cooldown screen events
        Arrays.fill(eventState, 0.toByte())
        Arrays.fill(eventFirstMatchOrigIdx, Int.MAX_VALUE)
        var undecidedCount = 0
        for (s in 0 until program.screenEventCount) {
            if (!getBit(enabledScreenBits, s)) {
                eventState[s] = -2
                continue
            }
            val cd = program.screenEventCooldownMs[s]
            if (cd > 0 && nowMs - lastScreenFireMs[s] < cd) {
                eventState[s] = -2
                continue
            }
            undecidedCount++
        }

        if (undecidedCount == 0) {
            lastFrameEpoch = frameEpoch
            if (recordTiming) {
                telemetry.recordFrameTiming(0, 0, 0, tTrigEnd - tTrigStart, 0, 0, 0, 0, tTrigEnd - tFrameStart)
            }
            return firedCount
        }

        // 3. Execute grouped waves COLOR -> IMAGE -> OCR
        val tColorStart = if (recordTiming) System.nanoTime() else 0L
        runTierWave(1, frameEpoch, dirtyTiles, backend, colorBatch)
        val tColorEnd = if (recordTiming) System.nanoTime() else 0L

        val tImageStart = if (recordTiming) System.nanoTime() else 0L
        runTierWave(2, frameEpoch, dirtyTiles, backend, imageBatch)
        val tImageEnd = if (recordTiming) System.nanoTime() else 0L

        val tOcrStart = if (recordTiming) System.nanoTime() else 0L
        runTierWave(3, frameEpoch, dirtyTiles, backend, ocrBatch)
        val tOcrEnd = if (recordTiming) System.nanoTime() else 0L

        // 4. Fire matched screen events strictly in priority order, rechecking live eligibility &
        // counter predicates at each event's turn so earlier actions take effect immediately.
        val tActStart = if (recordTiming) System.nanoTime() else 0L
        for (s in 0 until program.screenEventCount) {
            if (!getBit(enabledScreenBits, s)) continue
            val cd = program.screenEventCooldownMs[s]
            if (cd > 0 && nowMs - lastScreenFireMs[s] < cd) continue
            // If an earlier keepDetecting event enabled this event mid-frame, evaluate any
            // queries that were skipped during the initial waves (without retrying failed slots).
            evaluateMissingEventQueriesOnDemand(s, frameEpoch, dirtyTiles, backend)
            eventState[s] = 0
            resolveEventWithCurrentSlots(s, maxTierAvailable = 3)
            if (eventState[s].toInt() != 1) continue
            telemetry.screenEventsEvaluated++
            lastScreenFireMs[s] = nowMs
            firedCount += fireScreenActions(s, frameEpoch, traceOut)
            // Keep detecting semantics: if false, stop scanning lower-priority screen events on this frame
            if (!program.screenEventKeepDetecting[s]) break
        }
        val tActEnd = if (recordTiming) System.nanoTime() else 0L

        // If any screen action dirtied a trigger (counter/toggle), flush triggers immediately
        if (hasAnyBit(dirtyTriggerBits)) {
            firedCount += runDirtyTriggers(frameEpoch, traceOut)
        }

        lastFrameEpoch = frameEpoch
        if (recordTiming) {
            telemetry.recordFrameTiming(
                captureNs = 0,
                bindNs = 0,
                tileGridNs = 0,
                triggerNs = tTrigEnd - tTrigStart,
                colorWaveNs = tColorEnd - tColorStart,
                imageWaveNs = tImageEnd - tImageStart,
                ocrWaveNs = tOcrEnd - tOcrStart,
                actionNs = tActEnd - tActStart,
                totalNs = tActEnd - tFrameStart,
            )
        }
        return firedCount
    }

    private fun runTierWave(
        tier: Int,
        frameEpoch: Long,
        dirtyTiles: V2DirtyTileView?,
        backend: V2DetectionBackend,
        batchBuf: IntArray,
    ) {
        val stamp = nextStamp()
        var batchCount = 0

        // Gather unique dirty canonical query slots required by STILL-UNDECIDED events
        for (s in 0 until program.screenEventCount) {
            if (eventState[s].toInt() != 0) continue
            val cStart = program.screenCondStart[s]
            val cEnd = program.screenCondStart[s + 1]
            for (ci in cStart until cEnd) {
                val q = program.condQuerySlot[ci]
                if (q < 0) continue
                if (program.queryCostTier[q].toInt() != tier) continue
                if (queryStamp[q] == stamp) {
                    telemetry.querySlotsCseReused++
                    continue
                }
                queryStamp[q] = stamp
                telemetry.querySlotsRequested++

                // Exact cross-frame dirty-tile skip check
                val prevEpoch = program.queryResultEpoch[q]
                if (config.enableDirtyTileSkip &&
                    !program.queryInvalidated[q] &&
                    prevEpoch > 0L &&
                    dirtyTiles != null &&
                    !dirtyTiles.allDirty &&
                    !dirtyTiles.isTileBboxDirty(
                        program.queryTileColLo[q],
                        program.queryTileColHi[q],
                        program.queryTileRowLo[q],
                        program.queryTileRowHi[q],
                        prevEpoch,
                    )
                ) {
                    queryFreshThisFrame[q] = true
                    telemetry.querySlotsDirtySkipped++
                    continue
                }

                // Already computed in this same frame epoch (CSE)
                if (config.enableCrossFrameCse && !program.queryInvalidated[q] && prevEpoch == frameEpoch) {
                    queryFreshThisFrame[q] = true
                    telemetry.querySlotsCseReused++
                    continue
                }

                batchBuf[batchCount++] = q
            }
        }

        if (batchCount > 0) {
            dispatchTierBatch(tier, frameEpoch, backend, batchBuf, batchCount)
        }

        // Resolve any screen events whose outcome is now completely determined
        for (s in 0 until program.screenEventCount) {
            if (eventState[s].toInt() != 0) continue
            resolveEventWithCurrentSlots(s, maxTierAvailable = tier)
        }
    }

    private fun dispatchTierBatch(
        tier: Int,
        frameEpoch: Long,
        backend: V2DetectionBackend,
        batchBuf: IntArray,
        batchCount: Int,
    ) {
        // Clear invalidated before dispatch so mock/oracle backends default to completed;
        // NativeV2DetectionBackend re-marks slots invalidated unless native confirms completion.
        for (i in 0 until batchCount) {
            program.queryInvalidated[batchBuf[i]] = false
        }
        when (tier) {
            1 -> {
                telemetry.batchCallsColor++
                backend.evaluateVisualBatch(program, batchBuf, batchCount, config.mode, telemetry)
            }
            2 -> {
                telemetry.batchCallsImage++
                backend.evaluateVisualBatch(program, batchBuf, batchCount, config.mode, telemetry)
            }
            3 -> {
                telemetry.batchCallsOcr++
                backend.evaluateOcrBatch(program, batchBuf, batchCount, config.mode, telemetry)
            }
        }
        for (i in 0 until batchCount) {
            val q = batchBuf[i]
            if (!program.queryInvalidated[q]) {
                program.queryResultEpoch[q] = frameEpoch
                queryFreshThisFrame[q] = true
                queryFailedThisFrame[q] = false
            } else {
                queryFreshThisFrame[q] = false
                queryFailedThisFrame[q] = true
            }
            telemetry.querySlotsExecuted++
        }
    }

    private fun evaluateMissingEventQueriesOnDemand(
        s: Int,
        frameEpoch: Long,
        dirtyTiles: V2DirtyTileView?,
        backend: V2DetectionBackend,
    ) {
        val cStart = program.screenCondStart[s]
        val cEnd = program.screenCondStart[s + 1]
        for (tier in 1..3) {
            val stamp = nextStamp()
            var batchCount = 0
            val batchBuf = when (tier) {
                1 -> colorBatch
                2 -> imageBatch
                else -> ocrBatch
            }
            for (ci in cStart until cEnd) {
                val q = program.condQuerySlot[ci]
                if (q < 0 || program.queryCostTier[q].toInt() != tier) continue
                if (queryStamp[q] == stamp) continue
                queryStamp[q] = stamp
                if (!program.queryInvalidated[q] && queryFreshThisFrame[q]) continue
                if (queryFailedThisFrame[q]) continue
                val prevEpoch = program.queryResultEpoch[q]
                if (config.enableDirtyTileSkip &&
                    !program.queryInvalidated[q] &&
                    prevEpoch > 0L &&
                    dirtyTiles != null &&
                    !dirtyTiles.allDirty &&
                    !dirtyTiles.isTileBboxDirty(
                        program.queryTileColLo[q],
                        program.queryTileColHi[q],
                        program.queryTileRowLo[q],
                        program.queryTileRowHi[q],
                        prevEpoch,
                    )
                ) {
                    queryFreshThisFrame[q] = true
                    telemetry.querySlotsDirtySkipped++
                    continue
                }
                batchBuf[batchCount++] = q
            }
            if (batchCount > 0) {
                dispatchTierBatch(tier, frameEpoch, backend, batchBuf, batchCount)
            }
        }
    }

    private fun resolveEventWithCurrentSlots(s: Int, maxTierAvailable: Int) {
        val op = program.screenEventOperator[s]
        val isAnd = op == V2BytecodeProgram.OP_AND
        val cStart = program.screenCondStart[s]
        val cEnd = program.screenCondStart[s + 1]
        if (cStart >= cEnd) {
            eventState[s] = -1
            return
        }

        var hasUndecided = false
        var minUndecidedOrigIdx = Int.MAX_VALUE
        var matchedAny = false
        var bestOrigIdx = Int.MAX_VALUE
        var bestX = 0
        var bestY = 0

        for (ci in cStart until cEnd) {
            val q = program.condQuerySlot[ci]
            if (q < 0) continue
            val qTier = program.queryCostTier[q].toInt()
            if (qTier > maxTierAvailable || program.queryInvalidated[q] || !queryFreshThisFrame[q]) {
                hasUndecided = true
                val orig = program.condOrigIndex[ci]
                if (orig < minUndecidedOrigIdx) minUndecidedOrigIdx = orig
                continue
            }

            var fulfilled = (program.queryDetected[q] == program.condShouldBeDetected[ci])
            if (fulfilled && program.condHasCounterOp[ci]) {
                val rhs = if (program.condCounterValType[ci] == V2CompiledDescriptor.VAL_COUNTER) {
                    val slot = program.condCounterOperandSlot[ci]
                    if (slot in counterValues.indices) counterValues[slot] else 0.0
                } else {
                    program.condCounterConstVal[ci]
                }
                fulfilled = compareDouble(program.queryNumber[q], program.condCounterOp[ci], rhs)
            }

            if (isAnd) {
                if (!fulfilled) {
                    eventState[s] = -1
                    telemetry.screenEventsShortCircuited++
                    return
                }
                val orig = program.condOrigIndex[ci]
                if (orig < bestOrigIdx) {
                    bestOrigIdx = orig
                    bestX = program.queryCenterX[q]
                    bestY = program.queryCenterY[q]
                }
            } else {
                // OR operator
                if (fulfilled) {
                    matchedAny = true
                    val orig = program.condOrigIndex[ci]
                    if (orig < bestOrigIdx) {
                        bestOrigIdx = orig
                        bestX = program.queryCenterX[q]
                        bestY = program.queryCenterY[q]
                    }
                }
            }
        }

        if (isAnd) {
            if (!hasUndecided) {
                eventState[s] = 1
                eventFirstMatchOrigIdx[s] = bestOrigIdx
                eventFirstMatchX[s] = bestX
                eventFirstMatchY[s] = bestY
            }
        } else {
            if (matchedAny) {
                // Preserve original-order short-circuit semantics: only finalize once no earlier
                // original-order condition at a higher tier remains undecided.
                if (minUndecidedOrigIdx > bestOrigIdx) {
                    eventState[s] = 1
                    eventFirstMatchOrigIdx[s] = bestOrigIdx
                    eventFirstMatchX[s] = bestX
                    eventFirstMatchY[s] = bestY
                    if (hasUndecided) telemetry.screenEventsShortCircuited++
                }
            } else if (!hasUndecided) {
                eventState[s] = -1
            }
        }
    }

    private fun runDirtyTriggers(frameEpoch: Long, traceOut: MutableList<V2ActionTraceEntry>?): Int {
        var fired = 0
        var depth = 0
        while (depth < config.maxSelfRepeatDepth && hasAnyBit(dirtyTriggerBits)) {
            var firedThisPass = false
            for (w in 0 until trigWords) {
                var bits = dirtyTriggerBits[w]
                if (bits == 0L) continue
                dirtyTriggerBits[w] = 0L
                while (bits != 0L) {
                    val b = java.lang.Long.numberOfTrailingZeros(bits)
                    bits = bits and (bits - 1L)
                    val t = (w shl 6) + b
                    if (t >= program.triggerEventCount || !getBit(enabledTriggerBits, t)) continue
                    telemetry.triggerEvals++
                    if (evaluateTriggerSlot(t)) {
                        fired += fireTriggerActions(t, frameEpoch, traceOut)
                        firedThisPass = true
                    }
                }
            }
            if (!firedThisPass) break
            depth++
        }
        Arrays.fill(pendingBroadcastBits, 0L)
        return fired
    }

    private fun evaluateTriggerSlot(t: Int): Boolean {
        val isAnd = program.triggerEventOperator[t] == V2BytecodeProgram.OP_AND
        val cStart = program.triggerCondStart[t]
        val cEnd = program.triggerCondStart[t + 1]
        if (cStart >= cEnd) return false

        for (ci in cStart until cEnd) {
            val ok = when (program.trigCondType[ci]) {
                V2BytecodeProgram.TCOND_COUNTER -> {
                    val slot = program.trigCondCounterSlot[ci]
                    val lhs = if (slot in counterValues.indices) counterValues[slot] else 0.0
                    val rhs = if (program.trigCondValType[ci] == V2CompiledDescriptor.VAL_COUNTER) {
                        val os = program.trigCondOperandSlot[ci]
                        if (os in counterValues.indices) counterValues[os] else 0.0
                    } else {
                        program.trigCondConstVal[ci]
                    }
                    compareDouble(lhs, program.trigCondOp[ci], rhs)
                }
                V2BytecodeProgram.TCOND_BROADCAST -> {
                    val bs = program.trigCondBroadcastSlot[ci]
                    bs >= 0 && getBit(pendingBroadcastBits, bs)
                }
                V2BytecodeProgram.TCOND_TIMER -> {
                    val timerId = program.trigCondTimerCondId[ci]
                    firedTimerIds.remove(timerId)
                }
                else -> false
            }
            if (isAnd && !ok) return false
            if (!isAnd && ok) return true
        }
        return isAnd
    }

    private fun fireScreenActions(s: Int, frameEpoch: Long, traceOut: MutableList<V2ActionTraceEntry>?): Int {
        var fired = 0
        val aStart = program.screenActionStart[s]
        val aEnd = program.screenActionStart[s + 1]
        for (ai in aStart until aEnd) {
            val type = program.actType[ai]
            val cSlot = program.actCounterSlot[ai]
            var afterVal = 0.0
            when (type) {
                actCounterOrd -> {
                    afterVal = applyCounterAction(
                        cSlot,
                        program.actCounterOp[ai],
                        program.actCounterValType[ai],
                        program.actCounterConstVal[ai],
                        program.actCounterOperandSlot[ai],
                    )
                }
                actToggleOrd -> {
                    applyToggleAction(
                        program.actToggleAll[ai],
                        program.actToggleAllType[ai],
                        program.actToggleStart[ai],
                        program.actToggleStart[ai + 1],
                        program.actToggleTargets,
                    )
                }
            }
            fired++
            telemetry.actionsFired++
            traceOut?.add(
                V2ActionTraceEntry(
                    frameEpoch = frameEpoch,
                    isTrigger = false,
                    eventSlot = s,
                    eventDbId = program.screenEventDbId[s],
                    actionDbId = program.actDbId[ai],
                    actionType = type,
                    matchedOrigCondIndex = eventFirstMatchOrigIdx[s],
                    centerX = if ((type == actClickOrd || type == actSwipeOrd) && program.actParam0[ai] == 0L && program.actParam1[ai] == 0L) {
                        eventFirstMatchX[s]
                    } else {
                        program.actParam0[ai].toInt()
                    },
                    centerY = if ((type == actClickOrd || type == actSwipeOrd) && program.actParam0[ai] == 0L && program.actParam1[ai] == 0L) {
                        eventFirstMatchY[s]
                    } else {
                        program.actParam1[ai].toInt()
                    },
                    counterSlot = cSlot,
                    counterAfter = afterVal,
                )
            )
        }
        return fired
    }

    private fun fireTriggerActions(t: Int, frameEpoch: Long, traceOut: MutableList<V2ActionTraceEntry>?): Int {
        var fired = 0
        val aStart = program.triggerActionStart[t]
        val aEnd = program.triggerActionStart[t + 1]
        for (ai in aStart until aEnd) {
            val type = program.trigActType[ai]
            val cSlot = program.trigActCounterSlot[ai]
            var afterVal = 0.0
            when (type) {
                actCounterOrd -> {
                    afterVal = applyCounterAction(
                        cSlot,
                        program.trigActCounterOp[ai],
                        program.trigActCounterValType[ai],
                        program.trigActCounterConstVal[ai],
                        program.trigActCounterOperandSlot[ai],
                    )
                }
                actToggleOrd -> {
                    applyToggleAction(
                        program.trigActToggleAll[ai],
                        program.trigActToggleAllType[ai],
                        program.trigActToggleStart[ai],
                        program.trigActToggleStart[ai + 1],
                        program.trigActToggleTargets,
                    )
                }
            }
            fired++
            telemetry.actionsFired++
            traceOut?.add(
                V2ActionTraceEntry(
                    frameEpoch = frameEpoch,
                    isTrigger = true,
                    eventSlot = t,
                    eventDbId = program.triggerEventDbId[t],
                    actionDbId = program.trigActDbId[ai],
                    actionType = type,
                    matchedOrigCondIndex = 0,
                    centerX = program.trigActParam0[ai].toInt(),
                    centerY = program.trigActParam1[ai].toInt(),
                    counterSlot = cSlot,
                    counterAfter = afterVal,
                )
            )
        }
        return fired
    }

    private fun applyCounterAction(slot: Int, opOrd: Byte, valTypeOrd: Byte, constVal: Double, operandSlot: Int): Double {
        if (slot !in counterValues.indices) return 0.0
        val rhs = if (valTypeOrd == V2CompiledDescriptor.VAL_COUNTER && operandSlot in counterValues.indices) {
            counterValues[operandSlot]
        } else {
            constVal
        }
        val cur = counterValues[slot]
        val next = when (opOrd) {
            V2CompiledDescriptor.COP_ADD -> cur + rhs
            V2CompiledDescriptor.COP_MINUS -> cur - rhs
            V2CompiledDescriptor.COP_SET -> rhs
            else -> cur
        }
        counterValues[slot] = next
        if (next != cur) signalCounterChanged(slot)
        return next
    }

    private fun applyToggleAction(toggleAll: Boolean, toggleTypeOrd: Byte, start: Int, end: Int, targets: IntArray) {
        if (toggleAll) {
            for (s in 0 until program.screenEventCount) toggleSlot(s, toggleTypeOrd)
            for (t in 0 until program.triggerEventCount) toggleSlot(-(t + 2), toggleTypeOrd)
            return
        }
        for (i in start until end) toggleSlot(targets[i], toggleTypeOrd)
    }

    private fun toggleSlot(packed: Int, toggleTypeOrd: Byte) {
        if (packed == V2CompiledDescriptor.NO_SLOT) return
        if (packed >= 0) {
            val cur = getBit(enabledScreenBits, packed)
            val next = when (toggleTypeOrd) {
                V2CompiledDescriptor.TOGGLE_ENABLE -> true
                V2CompiledDescriptor.TOGGLE_DISABLE -> false
                else -> !cur
            }
            if (next) setBit(enabledScreenBits, packed) else clearBit(enabledScreenBits, packed)
        } else {
            val t = -packed - 2
            if (t !in 0 until program.triggerEventCount) return
            val cur = getBit(enabledTriggerBits, t)
            val next = when (toggleTypeOrd) {
                V2CompiledDescriptor.TOGGLE_ENABLE -> true
                V2CompiledDescriptor.TOGGLE_DISABLE -> false
                else -> !cur
            }
            if (next) {
                setBit(enabledTriggerBits, t)
            } else {
                clearBit(enabledTriggerBits, t)
                // Clear any pending timer signals belonging to this disabled trigger.
                for (ci in program.triggerCondStart[t] until program.triggerCondStart[t + 1]) {
                    if (program.trigCondType[ci] == V2BytecodeProgram.TCOND_TIMER) {
                        firedTimerIds.remove(program.trigCondTimerCondId[ci])
                    }
                }
            }
        }
    }

    private fun nextStamp(): Int {
        stampGen++
        if (stampGen == 0) {
            Arrays.fill(queryStamp, 0)
            stampGen = 1
        }
        return stampGen
    }

    companion object {
        private fun getBit(words: LongArray, idx: Int): Boolean =
            (words[idx ushr 6] and (1L shl (idx and 63))) != 0L

        private fun setBit(words: LongArray, idx: Int) {
            words[idx ushr 6] = words[idx ushr 6] or (1L shl (idx and 63))
        }

        private fun clearBit(words: LongArray, idx: Int) {
            words[idx ushr 6] = words[idx ushr 6] and (1L shl (idx and 63)).inv()
        }

        private fun hasAnyBit(words: LongArray): Boolean {
            for (w in words) if (w != 0L) return true
            return false
        }

        fun compareDouble(lhs: Double, opOrd: Byte, rhs: Double): Boolean = when (opOrd) {
            V2CompiledDescriptor.CMP_EQUALS -> lhs == rhs
            V2CompiledDescriptor.CMP_LOWER -> lhs < rhs
            V2CompiledDescriptor.CMP_LOWER_OR_EQUALS -> lhs <= rhs
            V2CompiledDescriptor.CMP_GREATER -> lhs > rhs
            V2CompiledDescriptor.CMP_GREATER_OR_EQUALS -> lhs >= rhs
            else -> false
        }
    }
}
