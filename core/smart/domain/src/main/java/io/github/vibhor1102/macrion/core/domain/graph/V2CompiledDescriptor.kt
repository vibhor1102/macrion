/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CounterComparisonOperation
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.NumberFormatType

/**
 * Pure primitive V2 compiled scenario descriptor exported directly from CSG-v1 [CompiledRuntimePlan].
 *
 * Lives in `:core:smart:domain` so downstream execution engines (`:core:smart:processing`) never
 * depend on `:core:common:database` entities and never reconstruct `Event`/`Condition`/`Action`
 * object trees on load or on the hot path.
 */
class V2CompiledDescriptor(
    val scenarioId: Long,
    val scenarioVersion: Long,
    val screenEventCount: Int,
    val triggerEventCount: Int,
    val counterCount: Int,
    val broadcastCount: Int,
    val counterNames: Array<String>,
    val counterStartingValues: DoubleArray,
    val reactive: ReactiveGraphDescriptor,
    // --- Screen event SoA ---
    val screenEventDbId: LongArray,
    val screenEventOperator: ByteArray,
    val screenEventEnabledOnStart: BooleanArray,
    val screenEventKeepDetecting: BooleanArray,
    val screenEventCooldownMs: LongArray,
    val screenCondStart: IntArray,
    val screenActionStart: IntArray,
    // --- Screen condition SoA (in original event order) ---
    val condType: ByteArray,
    val condShouldBeDetected: BooleanArray,
    val condThreshold: IntArray,
    val condLeft: IntArray,
    val condTop: IntArray,
    val condRight: IntArray,
    val condBottom: IntArray,
    val condColor: IntArray,
    val condImgSrcW: IntArray,
    val condImgSrcH: IntArray,
    val condImgPathId: IntArray,
    val condImgPath: Array<String?>,
    val condTextId: IntArray,
    val condText: Array<String?>,
    val condAlphabetId: IntArray,
    val condAlphabet: Array<String?>,
    val condNumFormat: IntArray,
    val condHasCounterOp: BooleanArray,
    val condCounterOp: ByteArray,
    val condCounterValType: ByteArray,
    val condCounterConstVal: DoubleArray,
    val condCounterOperandSlot: IntArray,
    // --- Trigger event SoA ---
    val triggerEventDbId: LongArray,
    val triggerEventOperator: ByteArray,
    val triggerEventEnabledOnStart: BooleanArray,
    val triggerCondStart: IntArray,
    val triggerActionStart: IntArray,
    // --- Trigger condition SoA ---
    val trigCondType: ByteArray,
    val trigCondCounterSlot: IntArray,
    val trigCondOp: ByteArray,
    val trigCondValType: ByteArray,
    val trigCondConstVal: DoubleArray,
    val trigCondOperandSlot: IntArray,
    val trigCondBroadcastSlot: IntArray,
    val trigCondTimerCondId: LongArray,
    val trigCondTimerMs: LongArray,
    val trigCondTimerRestart: BooleanArray,
    // --- Screen & trigger actions SoA ---
    val actType: ByteArray,
    val actCounterSlot: IntArray,
    val actCounterOp: ByteArray,
    val actCounterValType: ByteArray,
    val actCounterConstVal: DoubleArray,
    val actCounterOperandSlot: IntArray,
    val actToggleStart: IntArray,
    val actToggleTargets: IntArray,
    val actToggleAll: BooleanArray,
    val actToggleAllType: ByteArray,
    val actParam0: LongArray,
    val actParam1: LongArray,
    val actDbId: LongArray,
    val trigActType: ByteArray,
    val trigActCounterSlot: IntArray,
    val trigActCounterOp: ByteArray,
    val trigActCounterValType: ByteArray,
    val trigActCounterConstVal: DoubleArray,
    val trigActCounterOperandSlot: IntArray,
    val trigActToggleStart: IntArray,
    val trigActToggleTargets: IntArray,
    val trigActToggleAll: BooleanArray,
    val trigActToggleAllType: ByteArray,
    val trigActParam0: LongArray,
    val trigActParam1: LongArray,
    val trigActDbId: LongArray,
) {
    companion object {
        const val NO_SLOT = -1

        const val QTYPE_COLOR: Byte = 0
        const val QTYPE_IMAGE: Byte = 1
        const val QTYPE_NUMBER: Byte = 2
        const val QTYPE_TEXT: Byte = 3

        const val TCOND_COUNTER: Byte = 0
        const val TCOND_BROADCAST: Byte = 1
        const val TCOND_TIMER: Byte = 2

        const val ACT_CLICK: Byte = 0
        const val ACT_SWIPE: Byte = 1
        const val ACT_PAUSE: Byte = 2
        const val ACT_TOGGLE_EVENT: Byte = 3
        const val ACT_CHANGE_COUNTER: Byte = 4
        const val ACT_OTHER: Byte = 127

        const val CMP_EQUALS: Byte = 0
        const val CMP_LOWER: Byte = 1
        const val CMP_LOWER_OR_EQUALS: Byte = 2
        const val CMP_GREATER: Byte = 3
        const val CMP_GREATER_OR_EQUALS: Byte = 4

        const val VAL_NUMBER: Byte = 0
        const val VAL_COUNTER: Byte = 1

        const val COP_ADD: Byte = 0
        const val COP_MINUS: Byte = 1
        const val COP_SET: Byte = 2

        const val TOGGLE_ENABLE: Byte = 0
        const val TOGGLE_DISABLE: Byte = 1
        const val TOGGLE_INVERT: Byte = 2

        private fun mapCounterOp(op: ChangeCounterOperationType?): Byte = when (op) {
            ChangeCounterOperationType.ADD -> COP_ADD
            ChangeCounterOperationType.MINUS -> COP_MINUS
            ChangeCounterOperationType.SET -> COP_SET
            null -> COP_SET
        }

        private fun mapToggleType(t: EventToggleType?): Byte = when (t) {
            EventToggleType.ENABLE -> TOGGLE_ENABLE
            EventToggleType.DISABLE -> TOGGLE_DISABLE
            EventToggleType.TOGGLE -> TOGGLE_INVERT
            null -> TOGGLE_INVERT
        }

        private fun mapCompOp(op: CounterComparisonOperation?): Byte = when (op) {
            CounterComparisonOperation.EQUALS -> CMP_EQUALS
            CounterComparisonOperation.LOWER -> CMP_LOWER
            CounterComparisonOperation.LOWER_OR_EQUALS -> CMP_LOWER_OR_EQUALS
            CounterComparisonOperation.GREATER -> CMP_GREATER
            CounterComparisonOperation.GREATER_OR_EQUALS -> CMP_GREATER_OR_EQUALS
            null -> CMP_EQUALS
        }

        private fun mapValType(vt: CounterOperationValueType?): Byte =
            if (vt == CounterOperationValueType.COUNTER) VAL_COUNTER else VAL_NUMBER

        fun fromRuntimePlan(plan: CompiledRuntimePlan): V2CompiledDescriptor {
            val snap = plan.snapshot
            val events = snap.events
            val conditions = snap.conditions
            val actions = snap.actions
            val counters = snap.counters
            val strings = snap.strings
            val reactive = plan.reactive

            val screenCount = reactive.screenCount
            val triggerCount = reactive.triggerCount
            val counterCount = counters.size
            val counterNameIdToSlot = reactive.counterNameIdToSlot

            val eventIdxToToggleTarget = IntArray(events.size) { NO_SLOT }
            for (s in 0 until screenCount) eventIdxToToggleTarget[reactive.screenSlotToEventIndex[s]] = s
            // Encode trigger slot t as -(t + 2) so slot 0 (-2) never collides with NO_SLOT (-1).
            for (t in 0 until triggerCount) eventIdxToToggleTarget[reactive.triggerSlotToEventIndex[t]] = -(t + 2)

            val condImgOrd = ConditionType.ON_IMAGE_DETECTED.ordinal.toByte()
            val condColorOrd = ConditionType.ON_COLOR_DETECTED.ordinal.toByte()
            val condNumOrd = ConditionType.ON_NUMBER_DETECTED.ordinal.toByte()
            val condTextOrd = ConditionType.ON_TEXT_DETECTED.ordinal.toByte()
            val condCounterOrd = ConditionType.ON_COUNTER_REACHED.ordinal.toByte()
            val condBroadcastOrd = ConditionType.ON_BROADCAST_RECEIVED.ordinal.toByte()
            val condTimerOrd = ConditionType.ON_TIMER_REACHED.ordinal.toByte()

            val actClickOrd = ActionType.CLICK.ordinal.toByte()
            val actSwipeOrd = ActionType.SWIPE.ordinal.toByte()
            val actPauseOrd = ActionType.PAUSE.ordinal.toByte()
            val actToggleOrd = ActionType.TOGGLE_EVENT.ordinal.toByte()
            val actCounterOrd = ActionType.CHANGE_COUNTER.ordinal.toByte()

            fun appendAction(
                aIdx: Int,
                outType: ArrayList<Byte>,
                outCounterSlot: ArrayList<Int>,
                outCounterOp: ArrayList<Byte>,
                outCounterVt: ArrayList<Byte>,
                outCounterConst: ArrayList<Double>,
                outCounterOperand: ArrayList<Int>,
                outToggleStart: ArrayList<Int>,
                outToggleTargets: ArrayList<Int>,
                outToggleAll: ArrayList<Boolean>,
                outToggleAllType: ArrayList<Byte>,
                outP0: ArrayList<Long>,
                outP1: ArrayList<Long>,
                outDbId: ArrayList<Long>,
            ) {
                val typeOrd = actions.typeOrdinals[aIdx]
                val mappedType = when (typeOrd) {
                    actClickOrd -> ACT_CLICK
                    actSwipeOrd -> ACT_SWIPE
                    actPauseOrd -> ACT_PAUSE
                    actToggleOrd -> ACT_TOGGLE_EVENT
                    actCounterOrd -> ACT_CHANGE_COUNTER
                    else -> ACT_OTHER
                }
                outType.add(mappedType)
                outDbId.add(actions.dbIds[aIdx])
                outToggleStart.add(outToggleTargets.size)
                var cSlot = NO_SLOT
                var cOp: Byte = COP_SET
                var cVt: Byte = VAL_NUMBER
                var cVal = 0.0
                var cOperand = NO_SLOT
                var tAll = false
                var tAllType: Byte = TOGGLE_INVERT
                var p0 = 0L
                var p1 = 0L

                val pr = actions.payloadReader(aIdx)
                when (typeOrd) {
                    actClickOrd -> {
                        pr.readNullableEnum(CLICK_POSITION_TYPES)
                        p0 = (pr.readNullableInt() ?: 0).toLong()
                        p1 = (pr.readNullableInt() ?: 0).toLong()
                    }
                    actSwipeOrd -> {
                        p0 = (pr.readNullableInt() ?: 0).toLong()
                        p1 = (pr.readNullableInt() ?: 0).toLong()
                    }
                    actPauseOrd -> p0 = pr.readNullableLong() ?: 0L
                    actToggleOrd -> {
                        tAll = pr.readNullableBoolean() == true
                        tAllType = mapToggleType(pr.readNullableEnum(EVENT_TOGGLE_TYPES))
                        val ts = actions.toggleStart[aIdx]
                        val te = actions.toggleStart[aIdx + 1]
                        for (ti in ts until te) {
                            val packed = eventIdxToToggleTarget[snap.eventToggles.targetEventIndices[ti]]
                            if (packed != NO_SLOT) outToggleTargets.add(packed)
                        }
                    }
                    actCounterOrd -> {
                        val nameId = pr.readSignedVarInt()
                        cSlot = counterNameIdToSlot[nameId] ?: NO_SLOT
                        cOp = mapCounterOp(pr.readNullableEnum(CHANGE_COUNTER_OPS))
                        cVt = mapValType(pr.readNullableEnum(COUNTER_OP_VALUE_TYPES))
                        cVal = pr.readNullableDouble() ?: 0.0
                        val operandId = pr.readSignedVarInt()
                        cOperand = if (operandId != NO_STRING) counterNameIdToSlot[operandId] ?: NO_SLOT else NO_SLOT
                    }
                }
                outCounterSlot.add(cSlot)
                outCounterOp.add(cOp)
                outCounterVt.add(cVt)
                outCounterConst.add(cVal)
                outCounterOperand.add(cOperand)
                outToggleAll.add(tAll)
                outToggleAllType.add(tAllType)
                outP0.add(p0)
                outP1.add(p1)
            }

            val sDbId = LongArray(screenCount)
            val sOp = ByteArray(screenCount)
            val sEnabled = BooleanArray(screenCount)
            val sKeep = BooleanArray(screenCount)
            val sCooldown = LongArray(screenCount)
            val sCondStart = IntArray(screenCount + 1)
            val sActStart = IntArray(screenCount + 1)

            val cType = ArrayList<Byte>()
            val cShould = ArrayList<Boolean>()
            val cThresh = ArrayList<Int>()
            val cLeft = ArrayList<Int>()
            val cTop = ArrayList<Int>()
            val cRight = ArrayList<Int>()
            val cBottom = ArrayList<Int>()
            val cColor = ArrayList<Int>()
            val cImgSrcW = ArrayList<Int>()
            val cImgSrcH = ArrayList<Int>()
            val cImgPathId = ArrayList<Int>()
            val cImgPath = ArrayList<String?>()
            val cTextId = ArrayList<Int>()
            val cText = ArrayList<String?>()
            val cAlphaId = ArrayList<Int>()
            val cAlpha = ArrayList<String?>()
            val cNumFmt = ArrayList<Int>()
            val cHasOp = ArrayList<Boolean>()
            val cOp = ArrayList<Byte>()
            val cVt = ArrayList<Byte>()
            val cConst = ArrayList<Double>()
            val cOperand = ArrayList<Int>()

            val aType = ArrayList<Byte>()
            val aCounterSlot = ArrayList<Int>()
            val aCounterOp = ArrayList<Byte>()
            val aCounterVt = ArrayList<Byte>()
            val aCounterConst = ArrayList<Double>()
            val aCounterOperand = ArrayList<Int>()
            val aToggleStart = ArrayList<Int>()
            val aToggleTargets = ArrayList<Int>()
            val aToggleAll = ArrayList<Boolean>()
            val aToggleAllType = ArrayList<Byte>()
            val aP0 = ArrayList<Long>()
            val aP1 = ArrayList<Long>()
            val aDbId = ArrayList<Long>()

            for (s in 0 until screenCount) {
                val e = reactive.screenSlotToEventIndex[s]
                sDbId[s] = events.dbIds[e]
                sOp[s] = events.operators[e].toByte()
                sEnabled[s] = events.enabledOnStart(e)
                sKeep[s] = events.keepDetecting(e) == true
                sCooldown[s] = events.detectionCooldownMs(e) ?: 0L
                sCondStart[s] = cType.size

                for (ci in events.conditionStart[e] until events.conditionStart[e + 1]) {
                    val pr = conditions.payloadReader(ci)
                    cShould.add(conditions.shouldBeDetected(ci) == true)
                    var thresh = 0
                    var l = 0; var t = 0; var r = 0; var b = 0
                    var color = 0
                    var sw = 0; var sh = 0
                    var pathId = NO_STRING; var path: String? = null
                    var textId = NO_STRING; var text: String? = null
                    var alphaId = NO_STRING; var alpha: String? = null
                    var numFmt = 0
                    var hasOp = false; var op: Byte = CMP_EQUALS; var vt: Byte = VAL_NUMBER
                    var cval = 0.0; var operand = NO_SLOT
                    val qt = when (conditions.typeOrdinals[ci]) {
                        condColorOrd -> {
                            thresh = pr.readNullableInt() ?: 0
                            color = pr.readNullableInt() ?: 0
                            l = pr.readNullableInt() ?: 0
                            t = pr.readNullableInt() ?: 0
                            r = pr.readNullableInt() ?: 0
                            b = pr.readNullableInt() ?: 0
                            QTYPE_COLOR
                        }
                        condImgOrd -> {
                            val sl = pr.readNullableInt() ?: 0
                            val st = pr.readNullableInt() ?: 0
                            val sr = pr.readNullableInt() ?: 0
                            val sb = pr.readNullableInt() ?: 0
                            sw = (sr - sl).coerceAtLeast(1)
                            sh = (sb - st).coerceAtLeast(1)
                            thresh = pr.readNullableInt() ?: 0
                            pr.readNullableInt()
                            l = pr.readNullableInt() ?: 0
                            t = pr.readNullableInt() ?: 0
                            r = pr.readNullableInt() ?: 0
                            b = pr.readNullableInt() ?: 0
                            pathId = conditions.imagePathIds[ci]
                            path = if (pathId != NO_STRING) strings.get(pathId) else ""
                            QTYPE_IMAGE
                        }
                        condNumOrd -> {
                            thresh = pr.readNullableInt() ?: 80
                            l = pr.readNullableInt() ?: 0
                            t = pr.readNullableInt() ?: 0
                            r = pr.readNullableInt() ?: 0
                            b = pr.readNullableInt() ?: 0
                            val cmp = pr.readNullableEnum(COUNTER_COMPARISON_OPS)
                            val valT = pr.readNullableEnum(COUNTER_OP_VALUE_TYPES)
                            val dv = pr.readNullableDouble() ?: 0.0
                            val opId = pr.readSignedVarInt()
                            numFmt = pr.readNullableEnum(NUMBER_FORMAT_TYPES)?.ordinal ?: NumberFormatType.AUTO.ordinal
                            if (cmp != null) {
                                hasOp = true
                                op = mapCompOp(cmp)
                                vt = mapValType(valT)
                                cval = dv
                                operand = if (opId != NO_STRING) counterNameIdToSlot[opId] ?: NO_SLOT else NO_SLOT
                            }
                            QTYPE_NUMBER
                        }
                        condTextOrd -> {
                            thresh = 100 - (pr.readNullableInt() ?: 80).coerceIn(0, 100)
                            l = pr.readNullableInt() ?: 0
                            t = pr.readNullableInt() ?: 0
                            r = pr.readNullableInt() ?: 0
                            b = pr.readNullableInt() ?: 0
                            textId = pr.readSignedVarInt()
                            alphaId = pr.readSignedVarInt()
                            text = if (textId != NO_STRING) strings.get(textId) else ""
                            alpha = if (alphaId != NO_STRING) strings.get(alphaId) else "LATIN"
                            QTYPE_TEXT
                        }
                        else -> (-1).toByte()
                    }
                    cType.add(qt)
                    cThresh.add(thresh)
                    cLeft.add(l); cTop.add(t); cRight.add(r); cBottom.add(b)
                    cColor.add(color)
                    cImgSrcW.add(sw); cImgSrcH.add(sh)
                    cImgPathId.add(pathId); cImgPath.add(path)
                    cTextId.add(textId); cText.add(text)
                    cAlphaId.add(alphaId); cAlpha.add(alpha)
                    cNumFmt.add(numFmt)
                    cHasOp.add(hasOp); cOp.add(op); cVt.add(vt); cConst.add(cval); cOperand.add(operand)
                }

                sActStart[s] = aType.size
                for (ai in events.actionStart[e] until events.actionStart[e + 1]) {
                    appendAction(ai, aType, aCounterSlot, aCounterOp, aCounterVt, aCounterConst, aCounterOperand, aToggleStart, aToggleTargets, aToggleAll, aToggleAllType, aP0, aP1, aDbId)
                }
            }
            sCondStart[screenCount] = cType.size
            sActStart[screenCount] = aType.size
            aToggleStart.add(aToggleTargets.size)

            val tDbId = LongArray(triggerCount)
            val tOp = ByteArray(triggerCount)
            val tEnabled = BooleanArray(triggerCount)
            val tCondStart = IntArray(triggerCount + 1)
            val tActStart = IntArray(triggerCount + 1)

            val tcType = ArrayList<Byte>()
            val tcCounterSlot = ArrayList<Int>()
            val tcOp = ArrayList<Byte>()
            val tcVt = ArrayList<Byte>()
            val tcConst = ArrayList<Double>()
            val tcOperand = ArrayList<Int>()
            val tcBroadcast = ArrayList<Int>()
            val tcTimerId = ArrayList<Long>()
            val tcTimerMs = ArrayList<Long>()
            val tcTimerRestart = ArrayList<Boolean>()

            val taType = ArrayList<Byte>()
            val taCounterSlot = ArrayList<Int>()
            val taCounterOp = ArrayList<Byte>()
            val taCounterVt = ArrayList<Byte>()
            val taCounterConst = ArrayList<Double>()
            val taCounterOperand = ArrayList<Int>()
            val taToggleStart = ArrayList<Int>()
            val taToggleTargets = ArrayList<Int>()
            val taToggleAll = ArrayList<Boolean>()
            val taToggleAllType = ArrayList<Byte>()
            val taP0 = ArrayList<Long>()
            val taP1 = ArrayList<Long>()
            val taDbId = ArrayList<Long>()

            for (t in 0 until triggerCount) {
                val e = reactive.triggerSlotToEventIndex[t]
                tDbId[t] = events.dbIds[e]
                tOp[t] = events.operators[e].toByte()
                tEnabled[t] = events.enabledOnStart(e)
                tCondStart[t] = tcType.size

                for (ci in events.conditionStart[e] until events.conditionStart[e + 1]) {
                    val pr = conditions.payloadReader(ci)
                    when (conditions.typeOrdinals[ci]) {
                        condCounterOrd -> {
                            val nameId = pr.readSignedVarInt()
                            val cmp = pr.readNullableEnum(COUNTER_COMPARISON_OPS)
                            val vt = pr.readNullableEnum(COUNTER_OP_VALUE_TYPES)
                            val dv = pr.readNullableDouble() ?: 0.0
                            val opId = pr.readSignedVarInt()
                            tcType.add(TCOND_COUNTER)
                            tcCounterSlot.add(counterNameIdToSlot[nameId] ?: NO_SLOT)
                            tcOp.add(mapCompOp(cmp))
                            tcVt.add(mapValType(vt))
                            tcConst.add(dv)
                            tcOperand.add(if (opId != NO_STRING) counterNameIdToSlot[opId] ?: NO_SLOT else NO_SLOT)
                            tcBroadcast.add(NO_SLOT); tcTimerId.add(0L); tcTimerMs.add(0L); tcTimerRestart.add(false)
                        }
                        condBroadcastOrd -> {
                            val bStrId = pr.readSignedVarInt()
                            tcType.add(TCOND_BROADCAST)
                            tcCounterSlot.add(NO_SLOT); tcOp.add(0); tcVt.add(0); tcConst.add(0.0); tcOperand.add(NO_SLOT)
                            tcBroadcast.add(reactive.broadcastActionStringIdToSlot[bStrId] ?: NO_SLOT)
                            tcTimerId.add(0L); tcTimerMs.add(0L); tcTimerRestart.add(false)
                        }
                        condTimerOrd -> {
                            val ms = pr.readNullableLong() ?: 0L
                            val restart = pr.readNullableBoolean() == true
                            tcType.add(TCOND_TIMER)
                            tcCounterSlot.add(NO_SLOT); tcOp.add(0); tcVt.add(0); tcConst.add(0.0); tcOperand.add(NO_SLOT)
                            tcBroadcast.add(NO_SLOT); tcTimerId.add(conditions.dbIds[ci]); tcTimerMs.add(ms); tcTimerRestart.add(restart)
                        }
                    }
                }

                tActStart[t] = taType.size
                for (ai in events.actionStart[e] until events.actionStart[e + 1]) {
                    appendAction(ai, taType, taCounterSlot, taCounterOp, taCounterVt, taCounterConst, taCounterOperand, taToggleStart, taToggleTargets, taToggleAll, taToggleAllType, taP0, taP1, taDbId)
                }
            }
            tCondStart[triggerCount] = tcType.size
            tActStart[triggerCount] = taType.size
            taToggleStart.add(taToggleTargets.size)

            return V2CompiledDescriptor(
                scenarioId = plan.scenarioId,
                scenarioVersion = plan.version,
                screenEventCount = screenCount,
                triggerEventCount = triggerCount,
                counterCount = counterCount,
                broadcastCount = reactive.broadcastCount,
                counterNames = Array(counterCount) { strings.get(counters.nameIds[it]) },
                counterStartingValues = counters.startingValues.copyOf(),
                reactive = reactive,
                screenEventDbId = sDbId,
                screenEventOperator = sOp,
                screenEventEnabledOnStart = sEnabled,
                screenEventKeepDetecting = sKeep,
                screenEventCooldownMs = sCooldown,
                screenCondStart = sCondStart,
                screenActionStart = sActStart,
                condType = cType.toByteArray(),
                condShouldBeDetected = cShould.toBooleanArray(),
                condThreshold = cThresh.toIntArray(),
                condLeft = cLeft.toIntArray(),
                condTop = cTop.toIntArray(),
                condRight = cRight.toIntArray(),
                condBottom = cBottom.toIntArray(),
                condColor = cColor.toIntArray(),
                condImgSrcW = cImgSrcW.toIntArray(),
                condImgSrcH = cImgSrcH.toIntArray(),
                condImgPathId = cImgPathId.toIntArray(),
                condImgPath = cImgPath.toTypedArray(),
                condTextId = cTextId.toIntArray(),
                condText = cText.toTypedArray(),
                condAlphabetId = cAlphaId.toIntArray(),
                condAlphabet = cAlpha.toTypedArray(),
                condNumFormat = cNumFmt.toIntArray(),
                condHasCounterOp = cHasOp.toBooleanArray(),
                condCounterOp = cOp.toByteArray(),
                condCounterValType = cVt.toByteArray(),
                condCounterConstVal = cConst.toDoubleArray(),
                condCounterOperandSlot = cOperand.toIntArray(),
                triggerEventDbId = tDbId,
                triggerEventOperator = tOp,
                triggerEventEnabledOnStart = tEnabled,
                triggerCondStart = tCondStart,
                triggerActionStart = tActStart,
                trigCondType = tcType.toByteArray(),
                trigCondCounterSlot = tcCounterSlot.toIntArray(),
                trigCondOp = tcOp.toByteArray(),
                trigCondValType = tcVt.toByteArray(),
                trigCondConstVal = tcConst.toDoubleArray(),
                trigCondOperandSlot = tcOperand.toIntArray(),
                trigCondBroadcastSlot = tcBroadcast.toIntArray(),
                trigCondTimerCondId = tcTimerId.toLongArray(),
                trigCondTimerMs = tcTimerMs.toLongArray(),
                trigCondTimerRestart = tcTimerRestart.toBooleanArray(),
                actType = aType.toByteArray(),
                actCounterSlot = aCounterSlot.toIntArray(),
                actCounterOp = aCounterOp.toByteArray(),
                actCounterValType = aCounterVt.toByteArray(),
                actCounterConstVal = aCounterConst.toDoubleArray(),
                actCounterOperandSlot = aCounterOperand.toIntArray(),
                actToggleStart = aToggleStart.toIntArray(),
                actToggleTargets = aToggleTargets.toIntArray(),
                actToggleAll = aToggleAll.toBooleanArray(),
                actToggleAllType = aToggleAllType.toByteArray(),
                actParam0 = aP0.toLongArray(),
                actParam1 = aP1.toLongArray(),
                actDbId = aDbId.toLongArray(),
                trigActType = taType.toByteArray(),
                trigActCounterSlot = taCounterSlot.toIntArray(),
                trigActCounterOp = taCounterOp.toByteArray(),
                trigActCounterValType = taCounterVt.toByteArray(),
                trigActCounterConstVal = taCounterConst.toDoubleArray(),
                trigActCounterOperandSlot = taCounterOperand.toIntArray(),
                trigActToggleStart = taToggleStart.toIntArray(),
                trigActToggleTargets = taToggleTargets.toIntArray(),
                trigActToggleAll = taToggleAll.toBooleanArray(),
                trigActToggleAllType = taToggleAllType.toByteArray(),
                trigActParam0 = taP0.toLongArray(),
                trigActParam1 = taP1.toLongArray(),
                trigActDbId = taDbId.toLongArray(),
            )
        }
    }
}
