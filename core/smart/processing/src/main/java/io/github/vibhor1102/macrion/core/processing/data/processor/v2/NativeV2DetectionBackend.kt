/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.data.processor.v2

import android.graphics.Rect
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.detection.OcrBatchQuery
import io.github.vibhor1102.macrion.core.detection.OcrRuntimeStats

/**
 * Real Android JNI backend connecting [V2Interpreter] directly to:
 * - #130 `evaluateConditionsBatch` (BATCH_OP_EVAL_ALL=2 for grouped CSE waves)
 * - #131 `setSharedTexturedMode` (0=Disabled, 1=ExactIntegral, 2=FastPyramid4Tier)
 * - #132 `setOcrRuntimeFlags` + `detectTextBatch` (multi-ROI DBNet-Atlas / SVTR-Pack / HUD glyph bank)
 *
 * Preallocates primitive descriptor and output buffers so hot-path wave execution allocates zero
 * descriptor arrays.
 */
class NativeV2DetectionBackend(
    private val detector: ImageDetector,
    maxBatchSize: Int = 256,
) : V2DetectionBackend {

    private var descriptorBuf = IntArray(maxBatchSize * DESC_STRIDE)
    private var resultBuf = DoubleArray(maxBatchSize * RESULT_STRIDE)
    private var activeConfig: V2RuntimeConfig? = null

    fun applyConfig(config: V2RuntimeConfig) {
        if (activeConfig == config) return
        activeConfig = config
        detector.setSharedTexturedMode(config.nativeTexturedMode)
        detector.setOcrRuntimeFlags(config.nativeOcrFlags)
        detector.resetOcrRuntimeStats()
    }

    override fun evaluateVisualBatch(
        program: V2BytecodeProgram,
        slots: IntArray,
        count: Int,
        mode: V2ExecutionMode,
        telemetry: V2Telemetry,
    ) {
        if (count <= 0) return
        ensureCapacity(count)

        for (i in 0 until count) {
            val q = slots[i]
            val b = i * DESC_STRIDE
            // Bytecode uses COLOR=0, IMAGE=1; native BatchConditionType uses IMAGE=0, COLOR=1.
            val nativeType = when (program.queryType[q]) {
                V2BytecodeProgram.QTYPE_IMAGE -> NATIVE_TYPE_IMAGE
                V2BytecodeProgram.QTYPE_COLOR -> NATIVE_TYPE_COLOR
                else -> error("Unsupported visual query type: ${program.queryType[q]}")
            }
            descriptorBuf[b + 0] = nativeType
            descriptorBuf[b + 1] = program.queryLeft[q]
            descriptorBuf[b + 2] = program.queryTop[q]
            descriptorBuf[b + 3] = (program.queryRight[q] - program.queryLeft[q]).coerceAtLeast(0)
            descriptorBuf[b + 4] = (program.queryBottom[q] - program.queryTop[q]).coerceAtLeast(0)
            descriptorBuf[b + 5] = program.queryThreshold[q]
            descriptorBuf[b + 6] = program.queryPayload[q]
            descriptorBuf[b + 7] = FLAG_SHOULD_BE_DETECTED
            // Mark invalid until native confirms STATUS_EVALUATED so partial batches never stamp stale slots.
            program.queryInvalidated[q] = true
        }

        val evaluated = detector.evaluateConditionsBatch(BATCH_OP_EVAL_ALL, descriptorBuf, count, resultBuf)
        telemetry.lastTexturedPathCode = detector.getLastSharedTexturedPathUsed()

        val completed = evaluated.coerceIn(0, count)
        for (i in 0 until completed) {
            val q = slots[i]
            val r = i * RESULT_STRIDE
            val status = resultBuf[r + 0].toInt()
            if (status != STATUS_EVALUATED) {
                telemetry.exactFallbackCount++
                program.queryDetected[q] = false
                program.queryInvalidated[q] = true
                continue
            }
            program.queryDetected[q] = resultBuf[r + 1] != 0.0
            program.queryCenterX[q] = resultBuf[r + 2].toInt()
            program.queryCenterY[q] = resultBuf[r + 3].toInt()
            program.queryConfidence[q] = resultBuf[r + 6]
            program.queryNumber[q] = resultBuf[r + 7]
            program.queryInvalidated[q] = false
            val isApprox = mode.isApproximateAllowed && program.queryType[q] == V2BytecodeProgram.QTYPE_IMAGE
            program.queryIsApprox[q] = isApprox
            if (isApprox) telemetry.approximatePathExecutions++ else telemetry.exactPathExecutions++
        }
    }

    override fun evaluateOcrBatch(
        program: V2BytecodeProgram,
        slots: IntArray,
        count: Int,
        mode: V2ExecutionMode,
        telemetry: V2Telemetry,
    ) {
        if (count <= 0) return
        val queries = ArrayList<OcrBatchQuery>(count)
        for (i in 0 until count) {
            val q = slots[i]
            val isNum = program.queryType[q] == V2BytecodeProgram.QTYPE_NUMBER
            val fmt = NUMBER_FORMATS.getOrElse(program.queryNumberFormat[q]) { NumberFormatType.AUTO }
            queries.add(
                OcrBatchQuery(
                    isNumber = isNum,
                    text = program.queryText[q] ?: "",
                    recognitionModelId = program.queryAlphabet[q] ?: "LATIN",
                    detectionArea = Rect(
                        program.queryLeft[q],
                        program.queryTop[q],
                        program.queryRight[q],
                        program.queryBottom[q],
                    ),
                    threshold = program.queryThreshold[q],
                    numberFormatType = fmt,
                )
            )
            // Mark invalid until native returns a result for this slot so partial/empty OCR batches
            // never stamp stale results or match negated conditions.
            program.queryInvalidated[q] = true
        }

        val results = detector.detectTextBatch(queries)
        val ocrStats = OcrRuntimeStats.fromLongArray(detector.getOcrRuntimeStats())
        telemetry.lastOcrStats = ocrStats

        val n = minOf(count, results.size)
        for (i in 0 until n) {
            val q = slots[i]
            val res = results[i]
            program.queryDetected[q] = res.isDetected
            program.queryCenterX[q] = res.position.x
            program.queryCenterY[q] = res.position.y
            program.queryConfidence[q] = res.confidenceRate
            program.queryNumber[q] = res.numberDetected ?: Double.NEGATIVE_INFINITY
            program.queryInvalidated[q] = false
            val isApprox = mode.isApproximateAllowed
            program.queryIsApprox[q] = isApprox
            if (isApprox) telemetry.approximatePathExecutions++ else telemetry.exactPathExecutions++
        }
    }

    private fun ensureCapacity(count: Int) {
        val neededDesc = count * DESC_STRIDE
        if (descriptorBuf.size < neededDesc) {
            descriptorBuf = IntArray(neededDesc * 2)
        }
        val neededRes = count * RESULT_STRIDE
        if (resultBuf.size < neededRes) {
            resultBuf = DoubleArray(neededRes * 2)
        }
    }

    companion object {
        const val DESC_STRIDE = 8
        const val RESULT_STRIDE = 8
        const val BATCH_OP_EVAL_ALL = 2
        const val FLAG_SHOULD_BE_DETECTED = 1 shl 0
        const val STATUS_EVALUATED = 1
        const val NATIVE_TYPE_IMAGE = 0
        const val NATIVE_TYPE_COLOR = 1
        private val NUMBER_FORMATS = NumberFormatType.entries.toTypedArray()
    }
}
