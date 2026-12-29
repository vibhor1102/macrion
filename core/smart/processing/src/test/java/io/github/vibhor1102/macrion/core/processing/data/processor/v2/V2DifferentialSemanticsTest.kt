/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.data.processor.v2

import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.OcrRuntimeFlags
import io.github.vibhor1102.macrion.core.domain.graph.ReactiveGraphDescriptor
import io.github.vibhor1102.macrion.core.domain.graph.V2CompiledDescriptor
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rigorous differential verification of [V2BytecodeProgram] and [V2Interpreter] across:
 * 1. Exact action/event trace parity: BASELINE vs EXACT_V2 vs FAST_V2
 * 2. Mixed COLOR / IMAGE / NUMBER / TEXT / COUNTER workloads
 * 3. Negated conditions, AND/OR short-circuiting, expensive OCR placed first
 * 4. Shared canonical query CSE across multiple events
 * 5. Priority order & original condition order tie breaking
 * 6. Adversarial geometry (1x1 edge pixel) & thresholds (0, 79, 80, 99)
 * 7. Lifecycle (keepDetecting, cooldown, toggle enable/disable, invalidation)
 * 8. Dirty-tile reuse vs 100% changing screens + exactness flag honesty + fallback
 */
class V2DifferentialSemanticsTest {

    private class ScriptedDirtyTiles(
        override val gridW: Int,
        override val gridH: Int,
        override var frameVersion: Long,
        override var allDirty: Boolean,
        private val tileVersions: LongArray,
    ) : V2DirtyTileView {
        override fun isTileBboxDirty(colLo: Int, colHi: Int, rowLo: Int, rowHi: Int, sinceVersion: Long): Boolean {
            if (allDirty) return true
            for (r in rowLo..rowHi) {
                for (c in colLo..colHi) {
                    if (tileVersions[r * gridW + c] > sinceVersion) return true
                }
            }
            return false
        }
    }

    private class OracleBackend(
        private val queryFn: (frame: Long, qType: Byte, l: Int, t: Int, r: Int, b: Int, thresh: Int, payload: Int, text: String?) -> Triple<Boolean, Int, Double>,
    ) : V2DetectionBackend {
        var currentFrame: Long = 1L
        var forceApproxFallback: Boolean = false

        override fun evaluateVisualBatch(
            program: V2BytecodeProgram,
            slots: IntArray,
            count: Int,
            mode: V2ExecutionMode,
            telemetry: V2Telemetry,
        ) {
            for (i in 0 until count) {
                val q = slots[i]
                val (det, cx, num) = queryFn(
                    currentFrame,
                    program.queryType[q],
                    program.queryLeft[q],
                    program.queryTop[q],
                    program.queryRight[q],
                    program.queryBottom[q],
                    program.queryThreshold[q],
                    program.queryPayload[q],
                    program.queryText[q],
                )
                program.queryDetected[q] = det
                program.queryCenterX[q] = cx
                program.queryCenterY[q] = program.queryTop[q] + 10
                program.queryConfidence[q] = if (det) 0.99 else 0.1
                program.queryNumber[q] = num
                if (mode.isApproximateAllowed && !forceApproxFallback && program.queryType[q] == V2BytecodeProgram.QTYPE_IMAGE) {
                    program.queryIsApprox[q] = true
                    telemetry.approximatePathExecutions++
                } else {
                    program.queryIsApprox[q] = false
                    telemetry.exactPathExecutions++
                    if (forceApproxFallback) telemetry.exactFallbackCount++
                }
            }
        }

        override fun evaluateOcrBatch(
            program: V2BytecodeProgram,
            slots: IntArray,
            count: Int,
            mode: V2ExecutionMode,
            telemetry: V2Telemetry,
        ) {
            evaluateVisualBatch(program, slots, count, mode, telemetry)
        }
    }

    private fun buildRichDescriptor(): V2CompiledDescriptor {
        // 5 screen events (0..4), 1 trigger event (0), 5 counters: hits(0), cdHits(1), numHits(2), laterHits(3), flag(4)
        val reactive = ReactiveGraphDescriptor(
            triggerCount = 1,
            screenCount = 5,
            counterCount = 5,
            broadcastCount = 0,
            triggerSlotToEventIndex = intArrayOf(5),
            screenSlotToEventIndex = intArrayOf(0, 1, 2, 3, 4),
            triggerDbIdToSlot = mapOf(20L to 0),
            screenDbIdToSlot = mapOf(10L to 0, 11L to 1, 12L to 2, 13L to 3, 14L to 4),
            counterNameIdToSlot = emptyMap(),
            broadcastActionStringIdToSlot = emptyMap(),
            timerConditionDbIdToTriggerSlot = emptyMap(),
            counterToTriggerSlots = arrayOf(intArrayOf(0), IntArray(0), IntArray(0), IntArray(0), IntArray(0)),
            counterToNumberScreenSlots = Array(5) { IntArray(0) },
            broadcastToTriggerSlots = emptyArray(),
            triggerHasCounter = booleanArrayOf(true),
            triggerHasBroadcast = booleanArrayOf(false),
            triggerHasTimer = booleanArrayOf(false),
            triggerCanSelfRepeat = booleanArrayOf(false),
            screenHasCounterOperand = BooleanArray(5),
            hasAnyTimers = false,
            hasAnyBroadcasts = false,
            hasAnyCounters = true,
            reachableTriggerBits = longArrayOf(1L),
            reachableScreenBits = longArrayOf(0b11111L),
        )

        // Conditions in original event order:
        // ev0 (AND): [TEXT "READY" (0), COLOR 0x00FF00 @ 10..60 (1)]   -> expensive OCR first!
        // ev1 (AND): [COLOR 0x00FF00 @ 10..60 (2, shared!), !IMAGE busy.png (3)]
        // ev2 (OR):  [NUMBER >= 100 (4), COLOR 1x1 edge @ 1079,1919 (5)]
        // ev3 (AND): [IMAGE gate.png thresh=99 (6)]  keepDetecting=false -> enables ev4
        // ev4 (AND): [COLOR 0x00FF00 @ 10..60 (7, shared!)]  initially disabled
        val nCond = 8
        return V2CompiledDescriptor(
            scenarioId = 1L,
            scenarioVersion = 1L,
            screenEventCount = 5,
            triggerEventCount = 1,
            counterCount = 5,
            broadcastCount = 0,
            counterNames = arrayOf("hits", "cdHits", "numHits", "laterHits", "flag"),
            counterStartingValues = DoubleArray(5),
            reactive = reactive,
            screenEventDbId = longArrayOf(10L, 11L, 12L, 13L, 14L),
            screenEventOperator = byteArrayOf(1, 1, 2, 1, 1),
            screenEventEnabledOnStart = booleanArrayOf(true, true, true, true, false),
            screenEventKeepDetecting = booleanArrayOf(true, true, true, false, true),
            screenEventCooldownMs = longArrayOf(0L, 50L, 0L, 0L, 0L),
            screenCondStart = intArrayOf(0, 2, 4, 6, 7, 8),
            screenActionStart = intArrayOf(0, 2, 3, 4, 5, 6),
            condType = byteArrayOf(
                V2CompiledDescriptor.QTYPE_TEXT, V2CompiledDescriptor.QTYPE_COLOR,
                V2CompiledDescriptor.QTYPE_COLOR, V2CompiledDescriptor.QTYPE_IMAGE,
                V2CompiledDescriptor.QTYPE_NUMBER, V2CompiledDescriptor.QTYPE_COLOR,
                V2CompiledDescriptor.QTYPE_IMAGE,
                V2CompiledDescriptor.QTYPE_COLOR,
            ),
            condShouldBeDetected = booleanArrayOf(true, true, true, false, true, true, true, true),
            condThreshold = intArrayOf(20, 10, 10, 1, 79, 0, 99, 10),
            condLeft = intArrayOf(100, 10, 10, 200, 500, 1079, 0, 10),
            condTop = intArrayOf(100, 10, 10, 200, 50, 1919, 500, 10),
            condRight = intArrayOf(300, 60, 60, 400, 700, 1080, 300, 60),
            condBottom = intArrayOf(160, 60, 60, 400, 110, 1920, 800, 60),
            condColor = intArrayOf(0, 0x00FF00, 0x00FF00, 0, 0, 0x112233, 0, 0x00FF00),
            condImgSrcW = intArrayOf(0, 0, 0, 64, 0, 0, 32, 0),
            condImgSrcH = intArrayOf(0, 0, 0, 64, 0, 0, 32, 0),
            condImgPathId = intArrayOf(-1, -1, -1, 1, -1, -1, 2, -1),
            condImgPath = arrayOf(null, null, null, "busy.png", null, null, "gate.png", null),
            condTextId = intArrayOf(10, -1, -1, -1, -1, -1, -1, -1),
            condText = arrayOf("READY", null, null, null, null, null, null, null),
            condAlphabetId = intArrayOf(20, -1, -1, -1, -1, -1, -1, -1),
            condAlphabet = arrayOf("LATIN", null, null, null, null, null, null, null),
            condNumFormat = IntArray(nCond),
            condHasCounterOp = booleanArrayOf(false, false, false, false, true, false, false, false),
            condCounterOp = byteArrayOf(0, 0, 0, 0, V2CompiledDescriptor.CMP_GREATER_OR_EQUALS, 0, 0, 0),
            condCounterValType = ByteArray(nCond),
            condCounterConstVal = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 100.0, 0.0, 0.0, 0.0),
            condCounterOperandSlot = IntArray(nCond) { -1 },
            triggerEventDbId = longArrayOf(20L),
            triggerEventOperator = byteArrayOf(1),
            triggerEventEnabledOnStart = booleanArrayOf(true),
            triggerCondStart = intArrayOf(0, 1),
            triggerActionStart = intArrayOf(0, 1),
            trigCondType = byteArrayOf(V2CompiledDescriptor.TCOND_COUNTER),
            trigCondCounterSlot = intArrayOf(0), // hits
            trigCondOp = byteArrayOf(V2CompiledDescriptor.CMP_EQUALS),
            trigCondValType = byteArrayOf(V2CompiledDescriptor.VAL_NUMBER),
            trigCondConstVal = doubleArrayOf(5.0),
            trigCondOperandSlot = intArrayOf(-1),
            trigCondBroadcastSlot = intArrayOf(-1),
            trigCondTimerCondId = longArrayOf(0L),
            trigCondTimerMs = longArrayOf(0L),
            trigCondTimerRestart = booleanArrayOf(false),
            // Actions:
            // ev0: click(0), hits += 1 (1)
            // ev1: cdHits += 1 (2)
            // ev2: numHits += 1 (3)
            // ev3: toggle ENABLE ev4 (4)
            // ev4: laterHits += 1 (5)
            actType = byteArrayOf(
                V2CompiledDescriptor.ACT_CLICK,
                V2CompiledDescriptor.ACT_CHANGE_COUNTER,
                V2CompiledDescriptor.ACT_CHANGE_COUNTER,
                V2CompiledDescriptor.ACT_CHANGE_COUNTER,
                V2CompiledDescriptor.ACT_TOGGLE_EVENT,
                V2CompiledDescriptor.ACT_CHANGE_COUNTER,
            ),
            actCounterSlot = intArrayOf(-1, 0, 1, 2, -1, 3),
            actCounterOp = byteArrayOf(0, V2CompiledDescriptor.COP_ADD, V2CompiledDescriptor.COP_ADD, V2CompiledDescriptor.COP_ADD, 0, V2CompiledDescriptor.COP_ADD),
            actCounterValType = ByteArray(6),
            actCounterConstVal = doubleArrayOf(0.0, 1.0, 1.0, 1.0, 0.0, 1.0),
            actCounterOperandSlot = IntArray(6) { -1 },
            actToggleStart = intArrayOf(0, 0, 0, 0, 0, 1, 1),
            actToggleTargets = intArrayOf(4), // screen slot 4
            actToggleAll = BooleanArray(6),
            actToggleAllType = byteArrayOf(0, 0, 0, 0, V2CompiledDescriptor.TOGGLE_ENABLE, 0),
            actParam0 = LongArray(6),
            actParam1 = LongArray(6),
            actDbId = longArrayOf(500L, 501L, 502L, 503L, 504L, 505L),
            trigActType = byteArrayOf(V2CompiledDescriptor.ACT_CHANGE_COUNTER),
            trigActCounterSlot = intArrayOf(4), // flag
            trigActCounterOp = byteArrayOf(V2CompiledDescriptor.COP_SET),
            trigActCounterValType = byteArrayOf(V2CompiledDescriptor.VAL_NUMBER),
            trigActCounterConstVal = doubleArrayOf(42.0),
            trigActCounterOperandSlot = intArrayOf(-1),
            trigActToggleStart = intArrayOf(0, 0),
            trigActToggleTargets = IntArray(0),
            trigActToggleAll = booleanArrayOf(false),
            trigActToggleAllType = byteArrayOf(0),
            trigActParam0 = longArrayOf(0L),
            trigActParam1 = longArrayOf(0L),
            trigActDbId = longArrayOf(600L),
        )
    }

    @Test
    fun exactAndFastModesMatchBaselineTracesAndSemantics() {
        val desc = buildRichDescriptor()
        val programBase = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        val programExact = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        val programFast = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)

        // Verify CSE deduplicated the 3 identical color queries into 1 canonical slot!
        assertTrue("Expected CSE dedup >= 2, got ${programExact.deduplicatedQueries}", programExact.deduplicatedQueries >= 2)
        assertEquals(0, programExact.domainObjectsAllocated)

        val interpBase = V2Interpreter(programBase, V2RuntimeConfig(mode = V2ExecutionMode.BASELINE, enableDirtyTileSkip = false))
        val interpExact = V2Interpreter(programExact, V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2, enableDirtyTileSkip = true))
        val interpFast = V2Interpreter(programFast, V2RuntimeConfig(mode = V2ExecutionMode.FAST_V2, enableDirtyTileSkip = true))

        val oracleFn: (Long, Byte, Int, Int, Int, Int, Int, Int, String?) -> Triple<Boolean, Int, Double> = { f, type, l, _, _, _, _, _, _ ->
            when {
                type == V2BytecodeProgram.QTYPE_COLOR && l == 10 -> Triple(f % 2L == 0L, 35, 0.0)
                type == V2BytecodeProgram.QTYPE_COLOR && l == 1079 -> Triple(f % 5L == 0L, 1079, 0.0)
                type == V2BytecodeProgram.QTYPE_TEXT -> Triple(f % 3L != 0L, 200, 0.0)
                type == V2BytecodeProgram.QTYPE_IMAGE && l == 200 -> Triple(f % 7L == 0L, 300, 0.0)
                type == V2BytecodeProgram.QTYPE_IMAGE && l == 0 -> Triple(f == 12L || f == 24L, 150, 0.0)
                type == V2BytecodeProgram.QTYPE_NUMBER -> Triple(true, 600, if (f % 4L == 0L) 125.0 else 50.0)
                else -> Triple(false, 0, 0.0)
            }
        }

        val backendBase = OracleBackend(oracleFn)
        val backendExact = OracleBackend(oracleFn)
        val backendFast = OracleBackend(oracleFn)

        val traceBase = ArrayList<V2ActionTraceEntry>()
        val traceExact = ArrayList<V2ActionTraceEntry>()
        val traceFast = ArrayList<V2ActionTraceEntry>()

        for (f in 1L..40L) {
            val nowMs = f * 20L
            backendBase.currentFrame = f
            backendExact.currentFrame = f
            backendFast.currentFrame = f
            val allDirtyTiles = ScriptedDirtyTiles(17, 30, f, allDirty = true, LongArray(17 * 30) { f })
            interpBase.evaluateFrame(f, nowMs, null, backendBase, traceBase)
            interpExact.evaluateFrame(f, nowMs, allDirtyTiles, backendExact, traceExact)
            interpFast.evaluateFrame(f, nowMs, allDirtyTiles, backendFast, traceFast)
        }

        assertEquals("EXACT_V2 trace diverged from BASELINE", traceBase, traceExact)
        assertEquals("FAST_V2 trace diverged from BASELINE", traceBase, traceFast)
        assertEquals(0L, interpExact.telemetry.approximatePathExecutions)
        assertTrue(interpExact.telemetry.exactPathExecutions > 0L)
        assertTrue(interpFast.telemetry.approximatePathExecutions > 0L)
        assertEquals(42.0, interpExact.counterValues[4], 0.0)

        interpExact.notifyGeometryChanged()
        assertEquals(0L, programExact.queryResultEpoch[0])

        backendFast.forceApproxFallback = true
        val prevFallbacks = interpFast.telemetry.exactFallbackCount
        interpFast.evaluateFrame(41L, 820L, ScriptedDirtyTiles(17, 30, 41L, allDirty = true, LongArray(17 * 30) { 41L }), backendFast, null)
        assertTrue(interpFast.telemetry.exactFallbackCount > prevFallbacks)
    }

    @Test
    fun staticFramesSkipUnchangedQueriesViaDirtyTileGrid() {
        val desc = buildRichDescriptor()
        val program = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        val interp = V2Interpreter(program, V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2, enableDirtyTileSkip = true))
        val backend = OracleBackend { _, _, _, _, _, _, _, _, _ -> Triple(false, 0, 0.0) }

        val versions = LongArray(17 * 30) { 1L }
        interp.evaluateFrame(1L, 0L, ScriptedDirtyTiles(17, 30, 1L, allDirty = false, versions), backend)
        val execAfterFrame1 = interp.telemetry.querySlotsExecuted

        interp.evaluateFrame(2L, 16L, ScriptedDirtyTiles(17, 30, 2L, allDirty = false, versions), backend)
        assertEquals("Frame 2 static screen must execute 0 new queries", execAfterFrame1, interp.telemetry.querySlotsExecuted)
        assertTrue(interp.telemetry.querySlotsDirtySkipped > 0L)
    }

    @Test
    fun exactV2ExcludesUnprovenOcrFlags() {
        val exactFlags = V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2).nativeOcrFlags
        assertEquals(0, exactFlags and OcrRuntimeFlags.FLAT_ROI_SKIP)
        assertEquals(0, exactFlags and OcrRuntimeFlags.DIRECT_PLANE_PREPROCESS)
        assertEquals(0, exactFlags and OcrRuntimeFlags.FAST_POSTPROC)
        assertEquals(0, exactFlags and OcrRuntimeFlags.DBNET_ATLAS)
        assertEquals(0, exactFlags and OcrRuntimeFlags.SVTR_DYNAMIC_WIDTH)
        assertEquals(0, exactFlags and OcrRuntimeFlags.ADAPTIVE_HUD_GLYPH_BANK)
    }

    @Test
    fun nativeBackendTranslatesVisualTypesAndLeavesIncompleteSlotsInvalid() {
        val program = V2BytecodeProgram.compileFromDescriptor(buildRichDescriptor(), 1080, 1920)
        val capturedTypes = ArrayList<Int>()
        val detector = mockk<ImageDetector>(relaxed = true)
        every { detector.evaluateConditionsBatch(any(), any(), any(), any()) } answers {
            val d = arg<IntArray>(1)
            val c = arg<Int>(2)
            val out = arg<DoubleArray>(3)
            for (i in 0 until c) capturedTypes.add(d[i * NativeV2DetectionBackend.DESC_STRIDE])
            // Return only 1 evaluated slot for a 2-slot batch; slot 1 must stay invalidated.
            out[0] = NativeV2DetectionBackend.STATUS_EVALUATED.toDouble()
            out[1] = 1.0
            1
        }
        val backend = NativeV2DetectionBackend(detector)
        val qColor = (0 until program.queryCount).first { program.queryType[it] == V2BytecodeProgram.QTYPE_COLOR }
        val qImage = (0 until program.queryCount).first { program.queryType[it] == V2BytecodeProgram.QTYPE_IMAGE }
        val slots = intArrayOf(qColor, qImage)
        backend.evaluateVisualBatch(program, slots, 2, V2ExecutionMode.EXACT_V2, V2Telemetry())

        assertEquals(
            listOf(NativeV2DetectionBackend.NATIVE_TYPE_COLOR, NativeV2DetectionBackend.NATIVE_TYPE_IMAGE),
            capturedTypes,
        )
        assertFalse(program.queryInvalidated[qColor])
        assertTrue(program.queryInvalidated[qImage])
    }

    @Test
    fun orEventPreservesOriginalConditionOrderAndCoordinatesAcrossTiers() {
        val reactive = ReactiveGraphDescriptor(
            screenCount = 1,
            triggerCount = 0,
            counterCount = 0,
            broadcastCount = 0,
            screenSlotToEventIndex = intArrayOf(0),
            triggerSlotToEventIndex = IntArray(0),
            triggerDbIdToSlot = emptyMap(),
            screenDbIdToSlot = mapOf(10L to 0),
            counterNameIdToSlot = emptyMap(),
            broadcastActionStringIdToSlot = emptyMap(),
            counterToTriggerSlots = emptyArray(),
            broadcastToTriggerSlots = emptyArray(),
            counterToNumberScreenSlots = emptyArray(),
            timerConditionDbIdToTriggerSlot = emptyMap(),
            triggerHasCounter = BooleanArray(0),
            triggerHasBroadcast = BooleanArray(0),
            triggerHasTimer = BooleanArray(0),
            triggerCanSelfRepeat = BooleanArray(0),
            screenHasCounterOperand = booleanArrayOf(false),
            hasAnyTimers = false,
            hasAnyBroadcasts = false,
            hasAnyCounters = false,
            reachableTriggerBits = LongArray(0),
            reachableScreenBits = longArrayOf(1L),
        )
        val desc = V2CompiledDescriptor(
            scenarioId = 1L,
            scenarioVersion = 1L,
            screenEventCount = 1,
            triggerEventCount = 0,
            counterCount = 0,
            broadcastCount = 0,
            counterNames = emptyArray(),
            counterStartingValues = DoubleArray(0),
            reactive = reactive,
            screenEventDbId = longArrayOf(10L),
            screenEventOperator = byteArrayOf(V2BytecodeProgram.OP_OR),
            screenEventEnabledOnStart = booleanArrayOf(true),
            screenEventKeepDetecting = booleanArrayOf(false),
            screenEventCooldownMs = longArrayOf(0L),
            screenCondStart = intArrayOf(0, 2),
            screenActionStart = intArrayOf(0, 1),
            // Condition 0 is IMAGE (tier 2), Condition 1 is COLOR (tier 1).
            condType = byteArrayOf(V2CompiledDescriptor.QTYPE_IMAGE, V2CompiledDescriptor.QTYPE_COLOR),
            condShouldBeDetected = booleanArrayOf(true, true),
            condThreshold = intArrayOf(80, 10),
            condLeft = intArrayOf(100, 300),
            condTop = intArrayOf(100, 300),
            condRight = intArrayOf(200, 400),
            condBottom = intArrayOf(200, 400),
            condColor = intArrayOf(0, 0xFF0000),
            condImgSrcW = intArrayOf(100, 0),
            condImgSrcH = intArrayOf(100, 0),
            condImgPathId = intArrayOf(1, -1),
            condImgPath = arrayOf("img.png", null),
            condTextId = intArrayOf(-1, -1),
            condText = arrayOf(null, null),
            condAlphabetId = intArrayOf(-1, -1),
            condAlphabet = arrayOf(null, null),
            condNumFormat = intArrayOf(0, 0),
            condHasCounterOp = booleanArrayOf(false, false),
            condCounterOp = byteArrayOf(0, 0),
            condCounterValType = byteArrayOf(0, 0),
            condCounterConstVal = doubleArrayOf(0.0, 0.0),
            condCounterOperandSlot = intArrayOf(-1, -1),
            triggerEventDbId = LongArray(0),
            triggerEventOperator = ByteArray(0),
            triggerEventEnabledOnStart = BooleanArray(0),
            triggerCondStart = intArrayOf(0),
            triggerActionStart = intArrayOf(0),
            trigCondType = ByteArray(0),
            trigCondCounterSlot = IntArray(0),
            trigCondOp = ByteArray(0),
            trigCondValType = ByteArray(0),
            trigCondConstVal = DoubleArray(0),
            trigCondOperandSlot = IntArray(0),
            trigCondBroadcastSlot = IntArray(0),
            trigCondTimerCondId = LongArray(0),
            trigCondTimerMs = LongArray(0),
            trigCondTimerRestart = BooleanArray(0),
            actType = byteArrayOf(V2CompiledDescriptor.ACT_CLICK),
            actCounterSlot = intArrayOf(-1),
            actCounterOp = byteArrayOf(0),
            actCounterValType = byteArrayOf(0),
            actCounterConstVal = doubleArrayOf(0.0),
            actCounterOperandSlot = intArrayOf(-1),
            actToggleStart = intArrayOf(0, 0),
            actToggleTargets = IntArray(0),
            actToggleAll = booleanArrayOf(false),
            actToggleAllType = byteArrayOf(0),
            actParam0 = longArrayOf(0L),
            actParam1 = longArrayOf(0L),
            actDbId = longArrayOf(99L),
            trigActType = ByteArray(0),
            trigActCounterSlot = IntArray(0),
            trigActCounterOp = ByteArray(0),
            trigActCounterValType = ByteArray(0),
            trigActCounterConstVal = DoubleArray(0),
            trigActCounterOperandSlot = IntArray(0),
            trigActToggleStart = intArrayOf(0),
            trigActToggleTargets = IntArray(0),
            trigActToggleAll = BooleanArray(0),
            trigActToggleAllType = ByteArray(0),
            trigActParam0 = LongArray(0),
            trigActParam1 = LongArray(0),
            trigActDbId = LongArray(0),
        )
        val program = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        val interp = V2Interpreter(program, V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2))
        val backend = OracleBackend { _, _, l, _, r, _, _, _, _ -> Triple(true, (l + r) / 2, 1.0) }
        val trace = ArrayList<V2ActionTraceEntry>()
        interp.evaluateFrame(1L, 0L, null, backend, trace)

        assertEquals(1, trace.size)
        // Must pick Condition 0 (IMAGE centerX=150), NOT Condition 1 (COLOR centerX=350).
        assertEquals(0, trace[0].matchedOrigCondIndex)
        assertEquals(150, trace[0].centerX)
    }

    @Test
    fun timerTriggerRequiresSignalAndCounterTriggerSeedsAtStart() {
        val reactive = ReactiveGraphDescriptor(
            screenCount = 0,
            triggerCount = 2,
            counterCount = 1,
            broadcastCount = 0,
            screenSlotToEventIndex = IntArray(0),
            triggerSlotToEventIndex = intArrayOf(0, 1),
            triggerDbIdToSlot = mapOf(100L to 0, 101L to 1),
            screenDbIdToSlot = emptyMap(),
            counterNameIdToSlot = mapOf(1 to 0),
            broadcastActionStringIdToSlot = emptyMap(),
            counterToTriggerSlots = arrayOf(intArrayOf(1)),
            broadcastToTriggerSlots = emptyArray(),
            counterToNumberScreenSlots = arrayOf(IntArray(0)),
            timerConditionDbIdToTriggerSlot = mapOf(777L to 0),
            triggerHasCounter = booleanArrayOf(false, true),
            triggerHasBroadcast = booleanArrayOf(false, false),
            triggerHasTimer = booleanArrayOf(true, false),
            triggerCanSelfRepeat = booleanArrayOf(false, true),
            screenHasCounterOperand = BooleanArray(0),
            hasAnyTimers = true,
            hasAnyBroadcasts = false,
            hasAnyCounters = true,
            reachableTriggerBits = longArrayOf(0b11L),
            reachableScreenBits = LongArray(0),
        )
        val desc = V2CompiledDescriptor(
            scenarioId = 1L,
            scenarioVersion = 1L,
            screenEventCount = 0,
            triggerEventCount = 2,
            counterCount = 1,
            broadcastCount = 0,
            counterNames = arrayOf("c0"),
            counterStartingValues = doubleArrayOf(5.0),
            reactive = reactive,
            screenEventDbId = LongArray(0),
            screenEventOperator = ByteArray(0),
            screenEventEnabledOnStart = BooleanArray(0),
            screenEventKeepDetecting = BooleanArray(0),
            screenEventCooldownMs = LongArray(0),
            screenCondStart = intArrayOf(0),
            screenActionStart = intArrayOf(0),
            condType = ByteArray(0),
            condShouldBeDetected = BooleanArray(0),
            condThreshold = IntArray(0),
            condLeft = IntArray(0),
            condTop = IntArray(0),
            condRight = IntArray(0),
            condBottom = IntArray(0),
            condColor = IntArray(0),
            condImgSrcW = IntArray(0),
            condImgSrcH = IntArray(0),
            condImgPathId = IntArray(0),
            condImgPath = emptyArray(),
            condTextId = IntArray(0),
            condText = emptyArray(),
            condAlphabetId = IntArray(0),
            condAlphabet = emptyArray(),
            condNumFormat = IntArray(0),
            condHasCounterOp = BooleanArray(0),
            condCounterOp = ByteArray(0),
            condCounterValType = ByteArray(0),
            condCounterConstVal = DoubleArray(0),
            condCounterOperandSlot = IntArray(0),
            triggerEventDbId = longArrayOf(100L, 101L),
            triggerEventOperator = byteArrayOf(V2BytecodeProgram.OP_AND, V2BytecodeProgram.OP_AND),
            triggerEventEnabledOnStart = booleanArrayOf(true, true),
            triggerCondStart = intArrayOf(0, 1, 2),
            triggerActionStart = intArrayOf(0, 1, 2),
            // Trigger 0: timer condition 777L; Trigger 1: counter[0] == 5.0 (initially true!).
            trigCondType = byteArrayOf(V2CompiledDescriptor.TCOND_TIMER, V2CompiledDescriptor.TCOND_COUNTER),
            trigCondCounterSlot = intArrayOf(-1, 0),
            trigCondOp = byteArrayOf(0, V2CompiledDescriptor.CMP_EQUALS),
            trigCondValType = byteArrayOf(0, V2CompiledDescriptor.VAL_NUMBER),
            trigCondConstVal = doubleArrayOf(0.0, 5.0),
            trigCondOperandSlot = intArrayOf(-1, -1),
            trigCondBroadcastSlot = intArrayOf(-1, -1),
            trigCondTimerCondId = longArrayOf(777L, 0L),
            trigCondTimerMs = longArrayOf(1000L, 0L),
            trigCondTimerRestart = booleanArrayOf(false, false),
            actType = ByteArray(0),
            actCounterSlot = IntArray(0),
            actCounterOp = ByteArray(0),
            actCounterValType = ByteArray(0),
            actCounterConstVal = DoubleArray(0),
            actCounterOperandSlot = IntArray(0),
            actToggleStart = intArrayOf(0),
            actToggleTargets = IntArray(0),
            actToggleAll = BooleanArray(0),
            actToggleAllType = ByteArray(0),
            actParam0 = LongArray(0),
            actParam1 = LongArray(0),
            actDbId = LongArray(0),
            // Trigger 0 disables Trigger 0 (target -(0+2) = -2); Trigger 1 sets counter[0] = 6.0.
            trigActType = byteArrayOf(V2CompiledDescriptor.ACT_TOGGLE_EVENT, V2CompiledDescriptor.ACT_CHANGE_COUNTER),
            trigActCounterSlot = intArrayOf(-1, 0),
            trigActCounterOp = byteArrayOf(0, V2CompiledDescriptor.COP_SET),
            trigActCounterValType = byteArrayOf(0, V2CompiledDescriptor.VAL_NUMBER),
            trigActCounterConstVal = doubleArrayOf(0.0, 6.0),
            trigActCounterOperandSlot = intArrayOf(-1, -1),
            trigActToggleStart = intArrayOf(0, 1, 1),
            trigActToggleTargets = intArrayOf(-2),
            trigActToggleAll = booleanArrayOf(false, false),
            trigActToggleAllType = byteArrayOf(V2CompiledDescriptor.TOGGLE_DISABLE, 0),
            trigActParam0 = longArrayOf(0L, 0L),
            trigActParam1 = longArrayOf(0L, 0L),
            trigActDbId = longArrayOf(200L, 201L),
        )
        val program = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        val interp = V2Interpreter(program, V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2))
        val backend = OracleBackend { _, _, _, _, _, _, _, _, _ -> Triple(false, 0, 0.0) }
        val trace = ArrayList<V2ActionTraceEntry>()

        // Frame 1: counter-only trigger (101L) must fire; timer trigger (100L) must NOT fire yet.
        interp.evaluateFrame(1L, 0L, null, backend, trace)
        assertEquals(listOf(101L), trace.map { it.eventDbId })
        assertEquals(6.0, interp.counterValues[0], 0.0)

        // Signal timer 777L: trigger 100L fires once and disables slot 0 via encoded target -2.
        trace.clear()
        interp.signalTimerFired(777L)
        interp.evaluateFrame(2L, 1000L, null, backend, trace)
        assertEquals(listOf(100L), trace.map { it.eventDbId })
        // Disabled trigger 0 must ignore timer signals so re-enabling does not consume stale fires.
        trace.clear()
        interp.signalTimerFired(777L)
        interp.evaluateFrame(3L, 2000L, null, backend, trace)
        assertTrue(trace.isEmpty())
    }

    @Test
    fun midFrameEnabledEventWithDistinctAndDuplicateQueriesFiresAtEpochZeroAndExtremes() {
        val reactive = ReactiveGraphDescriptor(
            screenCount = 2,
            triggerCount = 0,
            counterCount = 0,
            broadcastCount = 0,
            screenSlotToEventIndex = intArrayOf(0, 1),
            triggerSlotToEventIndex = IntArray(0),
            triggerDbIdToSlot = emptyMap(),
            screenDbIdToSlot = mapOf(10L to 0, 11L to 1),
            counterNameIdToSlot = emptyMap(),
            broadcastActionStringIdToSlot = emptyMap(),
            counterToTriggerSlots = emptyArray(),
            broadcastToTriggerSlots = emptyArray(),
            counterToNumberScreenSlots = emptyArray(),
            timerConditionDbIdToTriggerSlot = emptyMap(),
            triggerHasCounter = BooleanArray(0),
            triggerHasBroadcast = BooleanArray(0),
            triggerHasTimer = BooleanArray(0),
            triggerCanSelfRepeat = BooleanArray(0),
            screenHasCounterOperand = booleanArrayOf(false, false),
            hasAnyTimers = false,
            hasAnyBroadcasts = false,
            hasAnyCounters = false,
            reachableTriggerBits = LongArray(0),
            reachableScreenBits = longArrayOf(0b11L),
        )
        // Event 0 (enabled, keepDetecting=true) toggles Event 1 ENABLE.
        // Event 1 (initially disabled) has TWO identical conditions sharing one distinct query slot.
        val desc = V2CompiledDescriptor(
            scenarioId = 1L,
            scenarioVersion = 1L,
            screenEventCount = 2,
            triggerEventCount = 0,
            counterCount = 0,
            broadcastCount = 0,
            counterNames = emptyArray(),
            counterStartingValues = DoubleArray(0),
            reactive = reactive,
            screenEventDbId = longArrayOf(10L, 11L),
            screenEventOperator = byteArrayOf(V2BytecodeProgram.OP_AND, V2BytecodeProgram.OP_AND),
            screenEventEnabledOnStart = booleanArrayOf(true, false),
            screenEventKeepDetecting = booleanArrayOf(true, false),
            screenEventCooldownMs = longArrayOf(0L, 0L),
            screenCondStart = intArrayOf(0, 1, 3),
            screenActionStart = intArrayOf(0, 1, 2),
            condType = byteArrayOf(
                V2CompiledDescriptor.QTYPE_COLOR,
                V2CompiledDescriptor.QTYPE_COLOR,
                V2CompiledDescriptor.QTYPE_COLOR,
            ),
            condShouldBeDetected = booleanArrayOf(true, true, true),
            condThreshold = intArrayOf(10, 10, 10),
            condLeft = intArrayOf(0, 100, 100),
            condTop = intArrayOf(0, 100, 100),
            condRight = intArrayOf(20, 120, 120),
            condBottom = intArrayOf(20, 120, 120),
            condColor = intArrayOf(0xFF0000, 0x00FF00, 0x00FF00),
            condImgSrcW = IntArray(3),
            condImgSrcH = IntArray(3),
            condImgPathId = intArrayOf(-1, -1, -1),
            condImgPath = arrayOf(null, null, null),
            condTextId = intArrayOf(-1, -1, -1),
            condText = arrayOf(null, null, null),
            condAlphabetId = intArrayOf(-1, -1, -1),
            condAlphabet = arrayOf(null, null, null),
            condNumFormat = IntArray(3),
            condHasCounterOp = BooleanArray(3),
            condCounterOp = ByteArray(3),
            condCounterValType = ByteArray(3),
            condCounterConstVal = DoubleArray(3),
            condCounterOperandSlot = intArrayOf(-1, -1, -1),
            triggerEventDbId = LongArray(0),
            triggerEventOperator = ByteArray(0),
            triggerEventEnabledOnStart = BooleanArray(0),
            triggerCondStart = intArrayOf(0),
            triggerActionStart = intArrayOf(0),
            trigCondType = ByteArray(0),
            trigCondCounterSlot = IntArray(0),
            trigCondOp = ByteArray(0),
            trigCondValType = ByteArray(0),
            trigCondConstVal = DoubleArray(0),
            trigCondOperandSlot = IntArray(0),
            trigCondBroadcastSlot = IntArray(0),
            trigCondTimerCondId = LongArray(0),
            trigCondTimerMs = LongArray(0),
            trigCondTimerRestart = BooleanArray(0),
            actType = byteArrayOf(V2CompiledDescriptor.ACT_TOGGLE_EVENT, V2CompiledDescriptor.ACT_CLICK),
            actCounterSlot = intArrayOf(-1, -1),
            actCounterOp = byteArrayOf(0, 0),
            actCounterValType = byteArrayOf(0, 0),
            actCounterConstVal = doubleArrayOf(0.0, 0.0),
            actCounterOperandSlot = intArrayOf(-1, -1),
            actToggleStart = intArrayOf(0, 1, 1),
            actToggleTargets = intArrayOf(1),
            actToggleAll = booleanArrayOf(false, false),
            actToggleAllType = byteArrayOf(V2CompiledDescriptor.TOGGLE_ENABLE, 0),
            actParam0 = longArrayOf(0L, 0L),
            actParam1 = longArrayOf(0L, 0L),
            actDbId = longArrayOf(300L, 301L),
            trigActType = ByteArray(0),
            trigActCounterSlot = IntArray(0),
            trigActCounterOp = ByteArray(0),
            trigActCounterValType = ByteArray(0),
            trigActCounterConstVal = DoubleArray(0),
            trigActCounterOperandSlot = IntArray(0),
            trigActToggleStart = intArrayOf(0),
            trigActToggleTargets = IntArray(0),
            trigActToggleAll = BooleanArray(0),
            trigActToggleAllType = ByteArray(0),
            trigActParam0 = LongArray(0),
            trigActParam1 = LongArray(0),
            trigActDbId = LongArray(0),
        )
        val program = V2BytecodeProgram.compileFromDescriptor(desc, 1080, 1920)
        for (epoch in longArrayOf(0L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val interp = V2Interpreter(program, V2RuntimeConfig(mode = V2ExecutionMode.EXACT_V2))
            val backend = OracleBackend { _, _, l, _, r, _, _, _, _ -> Triple(true, (l + r) / 2, 1.0) }
            val trace = ArrayList<V2ActionTraceEntry>()
            interp.evaluateFrame(epoch, 0L, null, backend, trace)
            assertEquals("Epoch $epoch must fire event 0 then newly-enabled event 1", listOf(10L, 11L), trace.map { it.eventDbId })
            assertEquals(110, trace[1].centerX)
        }
    }
}
