/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.data.processor.v2

import io.github.vibhor1102.macrion.core.domain.graph.ReactiveGraphDescriptor
import io.github.vibhor1102.macrion.core.domain.graph.V2CompiledDescriptor
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Matched host full-path benchmarks comparing naive per-condition evaluation vs V2 compiled
 * dense bytecode interpreter with CSE + cost-ordered grouped tier waves (`COLOR -> IMAGE -> OCR`).
 *
 * All profiles run on **100% changing screens** (worst case, zero dirty-tile reuse).
 */
class V2FullPathBenchmarkTest {

    private fun buildSyntheticDescriptor(eventCount: Int): V2CompiledDescriptor {
        val condCount = eventCount * 4
        val actCount = eventCount * 2

        val sCondStart = IntArray(eventCount + 1) { it * 4 }
        val sActStart = IntArray(eventCount + 1) { it * 2 }

        val cType = ByteArray(condCount)
        val cThresh = IntArray(condCount)
        val cLeft = IntArray(condCount)
        val cTop = IntArray(condCount)
        val cRight = IntArray(condCount)
        val cBottom = IntArray(condCount)
        val cColor = IntArray(condCount)
        val cImgW = IntArray(condCount)
        val cImgH = IntArray(condCount)
        val cImgPathId = IntArray(condCount) { -1 }
        val cImgPath = arrayOfNulls<String>(condCount)
        val cTextId = IntArray(condCount) { -1 }
        val cText = arrayOfNulls<String>(condCount)
        val cAlphaId = IntArray(condCount) { -1 }
        val cAlpha = arrayOfNulls<String>(condCount)

        for (i in 0 until eventCount) {
            val g = i % 6
            val b = i * 4
            // 0: OCR placed FIRST (worst case for naive evaluator!)
            cType[b + 0] = if (i % 2 == 0) V2CompiledDescriptor.QTYPE_TEXT else V2CompiledDescriptor.QTYPE_NUMBER
            cThresh[b + 0] = 20
            cLeft[b + 0] = 100 + g * 90; cTop[b + 0] = 80; cRight[b + 0] = 260 + g * 90; cBottom[b + 0] = 140
            cTextId[b + 0] = g; cText[b + 0] = "LBL_$g"; cAlphaId[b + 0] = 0; cAlpha[b + 0] = "LATIN"
            // 1: IMAGE A
            cType[b + 1] = V2CompiledDescriptor.QTYPE_IMAGE
            cThresh[b + 1] = 10; cImgW[b + 1] = 64; cImgH[b + 1] = 64
            cLeft[b + 1] = 40 + g * 100; cTop[b + 1] = 200; cRight[b + 1] = 280 + g * 100; cBottom[b + 1] = 460
            cImgPathId[b + 1] = i % 12; cImgPath[b + 1] = "tpl_${i % 12}.png"
            // 2: COLOR
            cType[b + 2] = V2CompiledDescriptor.QTYPE_COLOR
            cThresh[b + 2] = 8; cColor[b + 2] = 0x102030 + g
            cLeft[b + 2] = 10 + g * 40; cTop[b + 2] = 10; cRight[b + 2] = 50 + g * 40; cBottom[b + 2] = 50
            // 3: IMAGE B
            cType[b + 3] = V2CompiledDescriptor.QTYPE_IMAGE
            cThresh[b + 3] = 5; cImgW[b + 3] = 48; cImgH[b + 3] = 48
            cLeft[b + 3] = 200; cTop[b + 3] = 600 + g * 120; cRight[b + 3] = 600; cBottom[b + 3] = 840 + g * 120
            cImgPathId[b + 3] = 100 + (i % 8); cImgPath[b + 3] = "icon_${i % 8}.png"
        }

        val reactive = ReactiveGraphDescriptor(
            triggerCount = 0,
            screenCount = eventCount,
            counterCount = 4,
            broadcastCount = 0,
            triggerSlotToEventIndex = IntArray(0),
            screenSlotToEventIndex = IntArray(eventCount) { it },
            triggerDbIdToSlot = emptyMap(),
            screenDbIdToSlot = emptyMap(),
            counterNameIdToSlot = emptyMap(),
            broadcastActionStringIdToSlot = emptyMap(),
            timerConditionDbIdToTriggerSlot = emptyMap(),
            counterToTriggerSlots = Array(4) { IntArray(0) },
            counterToNumberScreenSlots = Array(4) { IntArray(0) },
            broadcastToTriggerSlots = emptyArray(),
            triggerHasCounter = BooleanArray(0),
            triggerHasBroadcast = BooleanArray(0),
            triggerHasTimer = BooleanArray(0),
            triggerCanSelfRepeat = BooleanArray(0),
            screenHasCounterOperand = BooleanArray(eventCount),
            hasAnyTimers = false,
            hasAnyBroadcasts = false,
            hasAnyCounters = true,
            reachableTriggerBits = LongArray(0),
            reachableScreenBits = LongArray((eventCount + 63) ushr 6) { -1L },
        )

        return V2CompiledDescriptor(
            scenarioId = 1L, scenarioVersion = 1L,
            screenEventCount = eventCount, triggerEventCount = 0, counterCount = 4, broadcastCount = 0,
            counterNames = arrayOf("c0", "c1", "c2", "c3"), counterStartingValues = DoubleArray(4),
            reactive = reactive,
            screenEventDbId = LongArray(eventCount) { (it + 1).toLong() },
            screenEventOperator = ByteArray(eventCount) { 1 },
            screenEventEnabledOnStart = BooleanArray(eventCount) { true },
            screenEventKeepDetecting = BooleanArray(eventCount) { true },
            screenEventCooldownMs = LongArray(eventCount),
            screenCondStart = sCondStart, screenActionStart = sActStart,
            condType = cType, condShouldBeDetected = BooleanArray(condCount) { true },
            condThreshold = cThresh, condLeft = cLeft, condTop = cTop, condRight = cRight, condBottom = cBottom,
            condColor = cColor, condImgSrcW = cImgW, condImgSrcH = cImgH, condImgPathId = cImgPathId, condImgPath = cImgPath,
            condTextId = cTextId, condText = cText, condAlphabetId = cAlphaId, condAlphabet = cAlpha,
            condNumFormat = IntArray(condCount), condHasCounterOp = BooleanArray(condCount),
            condCounterOp = ByteArray(condCount), condCounterValType = ByteArray(condCount),
            condCounterConstVal = DoubleArray(condCount), condCounterOperandSlot = IntArray(condCount) { -1 },
            triggerEventDbId = LongArray(0), triggerEventOperator = ByteArray(0),
            triggerEventEnabledOnStart = BooleanArray(0), triggerCondStart = intArrayOf(0), triggerActionStart = intArrayOf(0),
            trigCondType = ByteArray(0), trigCondCounterSlot = IntArray(0), trigCondOp = ByteArray(0),
            trigCondValType = ByteArray(0), trigCondConstVal = DoubleArray(0), trigCondOperandSlot = IntArray(0),
            trigCondBroadcastSlot = IntArray(0), trigCondTimerCondId = LongArray(0), trigCondTimerMs = LongArray(0),
            trigCondTimerRestart = BooleanArray(0),
            actType = ByteArray(actCount) { if (it % 2 == 0) V2CompiledDescriptor.ACT_CLICK else V2CompiledDescriptor.ACT_CHANGE_COUNTER },
            actCounterSlot = IntArray(actCount) { if (it % 2 == 1) (it / 2) % 4 else -1 },
            actCounterOp = ByteArray(actCount) { V2CompiledDescriptor.COP_ADD },
            actCounterValType = ByteArray(actCount), actCounterConstVal = DoubleArray(actCount) { 1.0 },
            actCounterOperandSlot = IntArray(actCount) { -1 }, actToggleStart = IntArray(actCount + 1),
            actToggleTargets = IntArray(0), actToggleAll = BooleanArray(actCount),
            actToggleAllType = ByteArray(actCount), actParam0 = LongArray(actCount), actParam1 = LongArray(actCount),
            actDbId = LongArray(actCount) { it.toLong() + 1L },
            trigActType = ByteArray(0), trigActCounterSlot = IntArray(0), trigActCounterOp = ByteArray(0),
            trigActCounterValType = ByteArray(0), trigActCounterConstVal = DoubleArray(0),
            trigActCounterOperandSlot = IntArray(0), trigActToggleStart = intArrayOf(0),
            trigActToggleTargets = IntArray(0), trigActToggleAll = BooleanArray(0),
            trigActToggleAllType = ByteArray(0), trigActParam0 = LongArray(0), trigActParam1 = LongArray(0),
            trigActDbId = LongArray(0),
        )
    }

    private class CountingBackend(private val failColorGroups: Set<Int>) : V2DetectionBackend {
        var totalQueries = 0L
        var totalBatches = 0L
        var totalOcrQueries = 0L

        override fun evaluateVisualBatch(
            program: V2BytecodeProgram,
            slots: IntArray,
            count: Int,
            mode: V2ExecutionMode,
            telemetry: V2Telemetry,
        ) {
            totalBatches++
            totalQueries += count
            for (i in 0 until count) {
                val q = slots[i]
                val det = when (program.queryType[q]) {
                    V2BytecodeProgram.QTYPE_COLOR -> (program.queryPayload[q] - 0x102030) !in failColorGroups
                    else -> false
                }
                program.queryDetected[q] = det
                program.queryCenterX[q] = program.queryLeft[q] + 10
                program.queryCenterY[q] = program.queryTop[q] + 10
            }
        }

        override fun evaluateOcrBatch(
            program: V2BytecodeProgram,
            slots: IntArray,
            count: Int,
            mode: V2ExecutionMode,
            telemetry: V2Telemetry,
        ) {
            totalBatches++
            totalQueries += count
            totalOcrQueries += count
            for (i in 0 until count) {
                val q = slots[i]
                program.queryDetected[q] = false
            }
        }
    }

    private fun runProfile(name: String, eventCount: Int, frames: Int, failColors: Set<Int>) {
        val desc = buildSyntheticDescriptor(eventCount)
        val tCompile0 = System.nanoTime()
        val progV2 = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        val compileMs = (System.nanoTime() - tCompile0) / 1_000_000.0

        val v2Interp = V2Interpreter(
            progV2,
            V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2, enableDirtyTileSkip = true, enableGroupedTierWaves = true, enableCrossFrameCse = true, instrumentationEnabled = true),
        )
        val v2Backend = CountingBackend(failColors)

        val baseRawEvals = eventCount.toLong() * 4L * frames.toLong()
        val baseOcrEvals = eventCount.toLong() * frames.toLong()

        val tV2_0 = System.nanoTime()
        for (f in 1L..frames.toLong()) {
            v2Interp.evaluateFrame(f, f * 16L, null, v2Backend, null)
        }
        val v2WallMs = (System.nanoTime() - tV2_0) / 1_000_000.0
        val summary = v2Interp.telemetry.summaryReport()

        println(
            "[V2 Bench: $name | $eventCount ev | ${eventCount * 4} cond | $frames frames | 100% changing] " +
                "compile=${"%.2f".format(compileMs)}ms, " +
                "rawEvals=$baseRawEvals -> v2Queries=${v2Backend.totalQueries} (${"%.1f".format(baseRawEvals.toDouble() / v2Backend.totalQueries.coerceAtLeast(1))}x fewer), " +
                "OCR=$baseOcrEvals -> ${v2Backend.totalOcrQueries}, " +
                "calls=$baseRawEvals -> ${v2Backend.totalBatches} batches (${"%.1f".format(baseRawEvals.toDouble() / v2Backend.totalBatches.coerceAtLeast(1))}x fewer), " +
                "wall=${"%.2f".format(v2WallMs)}ms (p50=${"%.3f".format(summary.totalP50Ms)}ms p95=${"%.3f".format(summary.totalP95Ms)}ms), " +
                "CSE_dedup=${progV2.deduplicatedQueries}, domainObjAlloc=${progV2.domainObjectsAllocated}"
        )

        assertTrue(v2Backend.totalQueries < baseRawEvals)
        assertTrue(v2Backend.totalBatches < baseRawEvals)
    }

    @Test
    fun runFullPathBenchmarks() {
        runProfile("Small", eventCount = 10, frames = 40, failColors = setOf(0, 1, 2, 3, 4, 5))
        runProfile("Large-120", eventCount = 120, frames = 40, failColors = setOf(0, 1, 2, 3, 4, 5))
        runProfile("Pathological-250", eventCount = 250, frames = 40, failColors = setOf(0, 1, 2, 3, 4, 5))
        runProfile("Large-120-PartialHit", eventCount = 120, frames = 40, failColors = setOf(0, 2, 4))
    }
}
