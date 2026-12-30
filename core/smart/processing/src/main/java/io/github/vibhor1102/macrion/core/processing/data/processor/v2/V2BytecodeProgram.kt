/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.data.processor.v2

import io.github.vibhor1102.macrion.core.domain.graph.CompiledRuntimePlan
import io.github.vibhor1102.macrion.core.domain.graph.ReactiveGraphDescriptor
import io.github.vibhor1102.macrion.core.domain.graph.V2CompiledDescriptor

/**
 * Dense, cache-local compiled bytecode program built directly from CSG-v1 [V2CompiledDescriptor].
 *
 * Zero database entity imports and zero `Event`/`Condition`/`Action`/`Identifier`/`Rect`
 * object-tree reconstruction on load or on the hot path.
 */
class V2BytecodeProgram(
    val scenarioId: Long,
    val scenarioVersion: Long,
    val screenWidth: Int,
    val screenHeight: Int,
    val tileSizePx: Int,
    val screenEventCount: Int,
    val triggerEventCount: Int,
    val counterCount: Int,
    val broadcastCount: Int,
    val queryCount: Int,
    // --- Canonical Query Table (SoA primitive arrays) ---
    val queryType: ByteArray,
    val queryLeft: IntArray,
    val queryTop: IntArray,
    val queryRight: IntArray,
    val queryBottom: IntArray,
    val queryThreshold: IntArray,
    val queryPayload: IntArray,
    val queryCostTier: ByteArray,
    val queryTileColLo: IntArray,
    val queryTileColHi: IntArray,
    val queryTileRowLo: IntArray,
    val queryTileRowHi: IntArray,
    val queryImagePath: Array<String?>,
    val queryImageScaledW: IntArray,
    val queryImageScaledH: IntArray,
    val queryText: Array<String?>,
    val queryAlphabet: Array<String?>,
    val queryNumberFormat: IntArray,
    // --- Dense Screen Event Table (priority-sorted) ---
    val screenEventDbId: LongArray,
    val screenEventOperator: ByteArray,
    val screenEventEnabledOnStart: BooleanArray,
    val screenEventKeepDetecting: BooleanArray,
    val screenEventCooldownMs: LongArray,
    val screenCondStart: IntArray,
    val screenActionStart: IntArray,
    // --- Dense Trigger Event Table ---
    val triggerEventDbId: LongArray,
    val triggerEventOperator: ByteArray,
    val triggerEventEnabledOnStart: BooleanArray,
    val triggerCondStart: IntArray,
    val triggerActionStart: IntArray,
    // --- Screen Condition Bytecode (cost-ordered for read-only short-circuiting) ---
    val condQuerySlot: IntArray,
    val condOrigIndex: IntArray,
    val condShouldBeDetected: BooleanArray,
    val condHasCounterOp: BooleanArray,
    val condCounterOp: ByteArray,
    val condCounterValType: ByteArray,
    val condCounterConstVal: DoubleArray,
    val condCounterOperandSlot: IntArray,
    // --- Trigger Condition Bytecode ---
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
    // --- Dense Action Bytecode ---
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
    // --- Precompiled Reactive Adjacency ---
    val reactive: ReactiveGraphDescriptor,
    val initialCounterValues: DoubleArray,
    val counterNames: Array<String>,
    // --- Compilation stats ---
    val totalRawConditions: Int,
    val deduplicatedQueries: Int,
    val domainObjectsAllocated: Int = 0,
) {
    val queryResultEpoch = LongArray(queryCount)
    val queryDetected = BooleanArray(queryCount)
    val queryConfidence = DoubleArray(queryCount)
    val queryCenterX = IntArray(queryCount)
    val queryCenterY = IntArray(queryCount)
    val queryNumber = DoubleArray(queryCount)
    val queryIsApprox = BooleanArray(queryCount)
    val queryInvalidated = BooleanArray(queryCount)

    fun invalidateAllQueries() {
        queryResultEpoch.fill(0L)
        queryInvalidated.fill(true)
    }

    fun invalidateQuery(slot: Int) {
        if (slot in 0 until queryCount) {
            queryResultEpoch[slot] = 0L
            queryInvalidated[slot] = true
        }
    }

    companion object {
        const val QTYPE_COLOR: Byte = V2CompiledDescriptor.QTYPE_COLOR
        const val QTYPE_IMAGE: Byte = V2CompiledDescriptor.QTYPE_IMAGE
        const val QTYPE_NUMBER: Byte = V2CompiledDescriptor.QTYPE_NUMBER
        const val QTYPE_TEXT: Byte = V2CompiledDescriptor.QTYPE_TEXT

        const val OP_AND: Byte = 1
        const val OP_OR: Byte = 2

        const val TCOND_COUNTER: Byte = V2CompiledDescriptor.TCOND_COUNTER
        const val TCOND_BROADCAST: Byte = V2CompiledDescriptor.TCOND_BROADCAST
        const val TCOND_TIMER: Byte = V2CompiledDescriptor.TCOND_TIMER

        const val NO_SLOT = V2CompiledDescriptor.NO_SLOT

        private data class QueryKey(
            val type: Byte,
            val left: Int,
            val top: Int,
            val right: Int,
            val bottom: Int,
            val threshold: Int,
            val i0: Int,
            val i1: Int,
            val i2: Int,
            val s0: Int,
            val s1: Int,
        )

        fun compileFromCsg(
            plan: CompiledRuntimePlan,
            screenWidth: Int,
            screenHeight: Int,
            tileSizePx: Int = 64,
            scaleX: Double = 1.0,
            scaleY: Double = 1.0,
            registerImageHandle: ((path: String, scaledW: Int, scaledH: Int) -> Int)? = null,
            registerTextHandle: ((text: String, alphabet: String) -> Int)? = null,
        ): V2BytecodeProgram = compileFromDescriptor(
            desc = V2CompiledDescriptor.fromRuntimePlan(plan),
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            tileSizePx = tileSizePx,
            scaleX = scaleX,
            scaleY = scaleY,
            registerImageHandle = registerImageHandle,
            registerTextHandle = registerTextHandle,
        )

        fun compileFromDescriptor(
            desc: V2CompiledDescriptor,
            screenWidth: Int,
            screenHeight: Int,
            tileSizePx: Int = 64,
            scaleX: Double = 1.0,
            scaleY: Double = 1.0,
            registerImageHandle: ((path: String, scaledW: Int, scaledH: Int) -> Int)? = null,
            registerTextHandle: ((text: String, alphabet: String) -> Int)? = null,
        ): V2BytecodeProgram {
            val gridW = ((screenWidth + tileSizePx - 1) / tileSizePx).coerceAtLeast(1)
            val gridH = ((screenHeight + tileSizePx - 1) / tileSizePx).coerceAtLeast(1)

            val qMap = HashMap<QueryKey, Int>(64)
            val qTypeList = ArrayList<Byte>()
            val qLeftList = ArrayList<Int>()
            val qTopList = ArrayList<Int>()
            val qRightList = ArrayList<Int>()
            val qBottomList = ArrayList<Int>()
            val qThreshList = ArrayList<Int>()
            val qPayloadList = ArrayList<Int>()
            val qTierList = ArrayList<Byte>()
            val qImgPathList = ArrayList<String?>()
            val qImgWList = ArrayList<Int>()
            val qImgHList = ArrayList<Int>()
            val qTextList = ArrayList<String?>()
            val qAlphaList = ArrayList<String?>()
            val qNumFmtList = ArrayList<Int>()

            fun internQuery(
                key: QueryKey,
                tier: Byte,
                imgPath: String? = null,
                imgW: Int = 0,
                imgH: Int = 0,
                text: String? = null,
                alpha: String? = null,
                numFmt: Int = 0,
                payload: Int = 0,
            ): Int = qMap.getOrPut(key) {
                val slot = qTypeList.size
                qTypeList.add(key.type)
                qLeftList.add(key.left)
                qTopList.add(key.top)
                qRightList.add(key.right)
                qBottomList.add(key.bottom)
                qThreshList.add(key.threshold)
                qPayloadList.add(payload)
                qTierList.add(tier)
                qImgPathList.add(imgPath)
                qImgWList.add(imgW)
                qImgHList.add(imgH)
                qTextList.add(text)
                qAlphaList.add(alpha)
                qNumFmtList.add(numFmt)
                slot
            }

            val totalRawConditions = desc.condType.size
            val cQuerySlot = IntArray(totalRawConditions)
            val cOrigIdx = IntArray(totalRawConditions)
            val cShould = BooleanArray(totalRawConditions)
            val cHasOp = BooleanArray(totalRawConditions)
            val cOp = ByteArray(totalRawConditions)
            val cVt = ByteArray(totalRawConditions)
            val cConst = DoubleArray(totalRawConditions)
            val cOperand = IntArray(totalRawConditions)

            for (s in 0 until desc.screenEventCount) {
                val cStart = desc.screenCondStart[s]
                val cEnd = desc.screenCondStart[s + 1]
                val count = cEnd - cStart
                val tmpSlot = IntArray(count)
                val tmpTier = IntArray(count)

                for (k in 0 until count) {
                    val ci = cStart + k
                    val l = (desc.condLeft[ci] * scaleX).toInt().coerceIn(0, screenWidth)
                    val t = (desc.condTop[ci] * scaleY).toInt().coerceIn(0, screenHeight)
                    val r = (desc.condRight[ci] * scaleX).toInt().coerceIn(l, screenWidth)
                    val b = (desc.condBottom[ci] * scaleY).toInt().coerceIn(t, screenHeight)
                    val thresh = desc.condThreshold[ci]

                    when (desc.condType[ci]) {
                        QTYPE_COLOR -> {
                            val color = desc.condColor[ci]
                            val key = QueryKey(QTYPE_COLOR, l, t, r, b, thresh, color, 0, 0, -1, -1)
                            tmpSlot[k] = internQuery(key, tier = 1, payload = color)
                            tmpTier[k] = 1
                        }
                        QTYPE_IMAGE -> {
                            val sw = (desc.condImgSrcW[ci] * scaleX).toInt().coerceAtLeast(1)
                            val sh = (desc.condImgSrcH[ci] * scaleY).toInt().coerceAtLeast(1)
                            val pathId = desc.condImgPathId[ci]
                            val path = desc.condImgPath[ci] ?: ""
                            val key = QueryKey(QTYPE_IMAGE, l, t, r, b, thresh, sw, sh, 0, pathId, -1)
                            val existing = qMap[key]
                            tmpSlot[k] = existing ?: internQuery(
                                key,
                                tier = 2,
                                imgPath = path,
                                imgW = sw,
                                imgH = sh,
                                payload = registerImageHandle?.invoke(path, sw, sh) ?: -1,
                            )
                            tmpTier[k] = 2
                        }
                        QTYPE_NUMBER -> {
                            val fmt = desc.condNumFormat[ci]
                            val key = QueryKey(QTYPE_NUMBER, l, t, r, b, thresh, fmt, 0, 0, -1, -1)
                            tmpSlot[k] = internQuery(key, tier = 3, numFmt = fmt, payload = fmt)
                            tmpTier[k] = 3
                        }
                        QTYPE_TEXT -> {
                            val textId = desc.condTextId[ci]
                            val alphaId = desc.condAlphabetId[ci]
                            val text = desc.condText[ci] ?: ""
                            val alpha = desc.condAlphabet[ci] ?: "LATIN"
                            val key = QueryKey(QTYPE_TEXT, l, t, r, b, thresh, 0, 0, 0, textId, alphaId)
                            val existing = qMap[key]
                            tmpSlot[k] = existing ?: internQuery(
                                key,
                                tier = 3,
                                text = text,
                                alpha = alpha,
                                payload = registerTextHandle?.invoke(text, alpha) ?: -1,
                            )
                            tmpTier[k] = 3
                        }
                        else -> {
                            tmpSlot[k] = NO_SLOT
                            tmpTier[k] = 0
                        }
                    }
                }

                // Stable insertion sort by cost tier (COLOR=1 < IMAGE=2 < OCR=3)
                val order = IntArray(count) { it }
                for (i in 1 until count) {
                    val cur = order[i]
                    val curTier = tmpTier[cur]
                    var j = i - 1
                    while (j >= 0 && tmpTier[order[j]] > curTier) {
                        order[j + 1] = order[j]
                        j--
                    }
                    order[j + 1] = cur
                }

                for (k in 0 until count) {
                    val orig = order[k]
                    val dst = cStart + k
                    val src = cStart + orig
                    cQuerySlot[dst] = tmpSlot[orig]
                    cOrigIdx[dst] = orig
                    cShould[dst] = desc.condShouldBeDetected[src]
                    cHasOp[dst] = desc.condHasCounterOp[src]
                    cOp[dst] = desc.condCounterOp[src]
                    cVt[dst] = desc.condCounterValType[src]
                    cConst[dst] = desc.condCounterConstVal[src]
                    cOperand[dst] = desc.condCounterOperandSlot[src]
                }
            }

            val queryCount = qTypeList.size
            val qTileColLo = IntArray(queryCount)
            val qTileColHi = IntArray(queryCount)
            val qTileRowLo = IntArray(queryCount)
            val qTileRowHi = IntArray(queryCount)
            for (q in 0 until queryCount) {
                qTileColLo[q] = (qLeftList[q] / tileSizePx).coerceIn(0, gridW - 1)
                qTileColHi[q] = ((qRightList[q] - 1).coerceAtLeast(qLeftList[q]) / tileSizePx).coerceIn(0, gridW - 1)
                qTileRowLo[q] = (qTopList[q] / tileSizePx).coerceIn(0, gridH - 1)
                qTileRowHi[q] = ((qBottomList[q] - 1).coerceAtLeast(qTopList[q]) / tileSizePx).coerceIn(0, gridH - 1)
            }

            return V2BytecodeProgram(
                scenarioId = desc.scenarioId,
                scenarioVersion = desc.scenarioVersion,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                tileSizePx = tileSizePx,
                screenEventCount = desc.screenEventCount,
                triggerEventCount = desc.triggerEventCount,
                counterCount = desc.counterCount,
                broadcastCount = desc.broadcastCount,
                queryCount = queryCount,
                queryType = qTypeList.toByteArray(),
                queryLeft = qLeftList.toIntArray(),
                queryTop = qTopList.toIntArray(),
                queryRight = qRightList.toIntArray(),
                queryBottom = qBottomList.toIntArray(),
                queryThreshold = qThreshList.toIntArray(),
                queryPayload = qPayloadList.toIntArray(),
                queryCostTier = qTierList.toByteArray(),
                queryTileColLo = qTileColLo,
                queryTileColHi = qTileColHi,
                queryTileRowLo = qTileRowLo,
                queryTileRowHi = qTileRowHi,
                queryImagePath = qImgPathList.toTypedArray(),
                queryImageScaledW = qImgWList.toIntArray(),
                queryImageScaledH = qImgHList.toIntArray(),
                queryText = qTextList.toTypedArray(),
                queryAlphabet = qAlphaList.toTypedArray(),
                queryNumberFormat = qNumFmtList.toIntArray(),
                screenEventDbId = desc.screenEventDbId,
                screenEventOperator = desc.screenEventOperator,
                screenEventEnabledOnStart = desc.screenEventEnabledOnStart,
                screenEventKeepDetecting = desc.screenEventKeepDetecting,
                screenEventCooldownMs = desc.screenEventCooldownMs,
                screenCondStart = desc.screenCondStart,
                screenActionStart = desc.screenActionStart,
                triggerEventDbId = desc.triggerEventDbId,
                triggerEventOperator = desc.triggerEventOperator,
                triggerEventEnabledOnStart = desc.triggerEventEnabledOnStart,
                triggerCondStart = desc.triggerCondStart,
                triggerActionStart = desc.triggerActionStart,
                condQuerySlot = cQuerySlot,
                condOrigIndex = cOrigIdx,
                condShouldBeDetected = cShould,
                condHasCounterOp = cHasOp,
                condCounterOp = cOp,
                condCounterValType = cVt,
                condCounterConstVal = cConst,
                condCounterOperandSlot = cOperand,
                trigCondType = desc.trigCondType,
                trigCondCounterSlot = desc.trigCondCounterSlot,
                trigCondOp = desc.trigCondOp,
                trigCondValType = desc.trigCondValType,
                trigCondConstVal = desc.trigCondConstVal,
                trigCondOperandSlot = desc.trigCondOperandSlot,
                trigCondBroadcastSlot = desc.trigCondBroadcastSlot,
                trigCondTimerCondId = desc.trigCondTimerCondId,
                trigCondTimerMs = desc.trigCondTimerMs,
                trigCondTimerRestart = desc.trigCondTimerRestart,
                actType = desc.actType,
                actCounterSlot = desc.actCounterSlot,
                actCounterOp = desc.actCounterOp,
                actCounterValType = desc.actCounterValType,
                actCounterConstVal = desc.actCounterConstVal,
                actCounterOperandSlot = desc.actCounterOperandSlot,
                actToggleStart = desc.actToggleStart,
                actToggleTargets = desc.actToggleTargets,
                actToggleAll = desc.actToggleAll,
                actToggleAllType = desc.actToggleAllType,
                actParam0 = desc.actParam0,
                actParam1 = desc.actParam1,
                actDbId = desc.actDbId,
                trigActType = desc.trigActType,
                trigActCounterSlot = desc.trigActCounterSlot,
                trigActCounterOp = desc.trigActCounterOp,
                trigActCounterValType = desc.trigActCounterValType,
                trigActCounterConstVal = desc.trigActCounterConstVal,
                trigActCounterOperandSlot = desc.trigActCounterOperandSlot,
                trigActToggleStart = desc.trigActToggleStart,
                trigActToggleTargets = desc.trigActToggleTargets,
                trigActToggleAll = desc.trigActToggleAll,
                trigActToggleAllType = desc.trigActToggleAllType,
                trigActParam0 = desc.trigActParam0,
                trigActParam1 = desc.trigActParam1,
                trigActDbId = desc.trigActDbId,
                reactive = desc.reactive,
                initialCounterValues = desc.counterStartingValues,
                counterNames = desc.counterNames,
                totalRawConditions = totalRawConditions,
                deduplicatedQueries = totalRawConditions - queryCount,
                domainObjectsAllocated = 0,
            )
        }
    }
}
