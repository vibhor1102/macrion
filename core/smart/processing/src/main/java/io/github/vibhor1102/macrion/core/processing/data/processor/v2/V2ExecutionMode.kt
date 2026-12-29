/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.data.processor.v2

import io.github.vibhor1102.macrion.core.detection.OcrRuntimeFlags
import io.github.vibhor1102.macrion.core.detection.OcrRuntimeStats
import java.util.Arrays

/**
 * Execution mode for the unified V2 runtime.
 *
 * Production default is always [BASELINE].
 * - [EXACT_V2]: CSG-v1 dense bytecode + CSE + grouped per-frame waves + exact native fast paths
 *   (flat-sqdiff integral, 1x Cauchy-Schwarz integral, pixel-verified OCR shared cache, exact fuzzy
 *   matcher). Zero approximate shortcuts.
 * - [FAST_V2]: [EXACT_V2] plus opt-in approximate/unproven accelerators (4-tier textured pyramid,
 *   flat ROI skip, direct-plane preprocess, fast DBNet postproc, DBNet-Atlas, dynamic-width SVTR,
 *   adaptive HUD glyph bank) with conservative fallback to exact.
 *   Never claims approximate paths are mathematically exact.
 *
 * Known experimental limitations (not yet wired for production adoption):
 * - Android playback (`DetectorEngine`) remains on `BASELINE` and does not yet construct `V2Interpreter`.
 * - `V2CompiledDescriptor` schema does not yet carry per-condition `detectionType`/source-area scaling,
 *   explicit AND click-target types, or per-target toggle operations.
 */
enum class V2ExecutionMode(val isApproximateAllowed: Boolean) {
    BASELINE(isApproximateAllowed = false),
    EXACT_V2(isApproximateAllowed = false),
    FAST_V2(isApproximateAllowed = true),
}

/**
 * Configuration for [V2Interpreter] and [NativeV2DetectionBackend].
 * Defaults preserve baseline production behavior with every experimental accelerator off.
 */
data class V2RuntimeConfig(
    val mode: V2ExecutionMode = V2ExecutionMode.BASELINE,
    val enableDirtyTileSkip: Boolean = true,
    val enableCrossFrameCse: Boolean = true,
    val maxSelfRepeatDepth: Int = 64,
    val tileSizePx: Int = 64,
    val instrumentationEnabled: Boolean = false,
) {
    /** Native `sharedTexturedMode` code for #131 (`0=Disabled, 1=ExactIntegral, 2=FastPyramid4Tier`). */
    val nativeTexturedMode: Int
        get() = when (mode) {
            V2ExecutionMode.BASELINE -> 0
            V2ExecutionMode.EXACT_V2 -> 1
            V2ExecutionMode.FAST_V2 -> 2
        }

    /** Native `OcrRuntimeFlags` bitmask for #132. Strictly separates exact vs approximate flags. */
    val nativeOcrFlags: Int
        get() = when (mode) {
            V2ExecutionMode.BASELINE -> OcrRuntimeFlags.NONE
            V2ExecutionMode.EXACT_V2 ->
                OcrRuntimeFlags.EXACT_SHARED_CACHE or
                    OcrRuntimeFlags.EXACT_FUZZY_MATCHER or
                    OcrRuntimeFlags.NCNN_TUNING
            V2ExecutionMode.FAST_V2 ->
                OcrRuntimeFlags.EXACT_SHARED_CACHE or
                    OcrRuntimeFlags.EXACT_FUZZY_MATCHER or
                    OcrRuntimeFlags.NCNN_TUNING or
                    OcrRuntimeFlags.FLAT_ROI_SKIP or
                    OcrRuntimeFlags.DIRECT_PLANE_PREPROCESS or
                    OcrRuntimeFlags.FAST_POSTPROC or
                    OcrRuntimeFlags.DBNET_ATLAS or
                    OcrRuntimeFlags.SVTR_DYNAMIC_WIDTH or
                    OcrRuntimeFlags.ADAPTIVE_HUD_GLYPH_BANK
        }
}

/**
 * Lightweight counters and Android-ready inference instrumentation snapshot.
 * Zero allocations on the hot path when recording into the preallocated ring buffer.
 */
class V2Telemetry(ringCapacity: Int = 256) {
    var framesTotal: Long = 0
    var triggerEvals: Long = 0
    var screenEventsEvaluated: Long = 0
    var screenEventsSkippedByDirty: Long = 0
    var screenEventsShortCircuited: Long = 0
    var actionsFired: Long = 0

    var querySlotsRequested: Long = 0
    var querySlotsExecuted: Long = 0
    var querySlotsCseReused: Long = 0
    var querySlotsDirtySkipped: Long = 0

    var batchCallsColor: Long = 0
    var batchCallsImage: Long = 0
    var batchCallsOcr: Long = 0
    var singleFallbackCalls: Long = 0

    var exactPathExecutions: Long = 0
    var approximatePathExecutions: Long = 0
    var exactFallbackCount: Long = 0

    var lastOcrStats: OcrRuntimeStats = OcrRuntimeStats()
    var lastTexturedPathCode: Int = 0

    private val capacity = ringCapacity.coerceAtLeast(16)
    private var ringCursor = 0
    private var ringCount = 0

    val captureNsRing = LongArray(capacity)
    val bindNsRing = LongArray(capacity)
    val tileGridNsRing = LongArray(capacity)
    val triggerNsRing = LongArray(capacity)
    val colorWaveNsRing = LongArray(capacity)
    val imageWaveNsRing = LongArray(capacity)
    val ocrWaveNsRing = LongArray(capacity)
    val actionNsRing = LongArray(capacity)
    val totalNsRing = LongArray(capacity)

    fun recordFrameTiming(
        captureNs: Long,
        bindNs: Long,
        tileGridNs: Long,
        triggerNs: Long,
        colorWaveNs: Long,
        imageWaveNs: Long,
        ocrWaveNs: Long,
        actionNs: Long,
        totalNs: Long,
    ) {
        val i = ringCursor
        captureNsRing[i] = captureNs
        bindNsRing[i] = bindNs
        tileGridNsRing[i] = tileGridNs
        triggerNsRing[i] = triggerNs
        colorWaveNsRing[i] = colorWaveNs
        imageWaveNsRing[i] = imageWaveNs
        ocrWaveNsRing[i] = ocrWaveNs
        actionNsRing[i] = actionNs
        totalNsRing[i] = totalNs
        ringCursor = (i + 1) % capacity
        if (ringCount < capacity) ringCount++
    }

    fun reset() {
        framesTotal = 0
        triggerEvals = 0
        screenEventsEvaluated = 0
        screenEventsShortCircuited = 0
        screenEventsSkippedByDirty = 0
        actionsFired = 0
        querySlotsRequested = 0
        querySlotsExecuted = 0
        querySlotsCseReused = 0
        querySlotsDirtySkipped = 0
        batchCallsColor = 0
        batchCallsImage = 0
        batchCallsOcr = 0
        singleFallbackCalls = 0
        exactPathExecutions = 0
        approximatePathExecutions = 0
        exactFallbackCount = 0
        lastOcrStats = OcrRuntimeStats()
        lastTexturedPathCode = 0
        ringCursor = 0
        ringCount = 0
    }

    fun percentileNs(ring: LongArray, percentile: Double): Long {
        if (ringCount == 0) return 0L
        val copy = ring.copyOf(ringCount)
        Arrays.sort(copy)
        val idx = ((copy.size - 1) * percentile.coerceIn(0.0, 1.0)).toInt()
        return copy[idx]
    }

    fun summaryReport(): V2TimingSummary = V2TimingSummary(
        frames = framesTotal,
        totalP50Ms = percentileNs(totalNsRing, 0.50) / 1_000_000.0,
        totalP95Ms = percentileNs(totalNsRing, 0.95) / 1_000_000.0,
        totalP99Ms = percentileNs(totalNsRing, 0.99) / 1_000_000.0,
        ocrWaveP50Ms = percentileNs(ocrWaveNsRing, 0.50) / 1_000_000.0,
        imageWaveP50Ms = percentileNs(imageWaveNsRing, 0.50) / 1_000_000.0,
        colorWaveP50Ms = percentileNs(colorWaveNsRing, 0.50) / 1_000_000.0,
        exactExecutions = exactPathExecutions,
        approximateExecutions = approximatePathExecutions,
        exactFallbacks = exactFallbackCount,
        totalNativeBatches = batchCallsColor + batchCallsImage + batchCallsOcr,
        singleFallbacks = singleFallbackCalls,
    )
}

data class V2TimingSummary(
    val frames: Long,
    val totalP50Ms: Double,
    val totalP95Ms: Double,
    val totalP99Ms: Double,
    val ocrWaveP50Ms: Double,
    val imageWaveP50Ms: Double,
    val colorWaveP50Ms: Double,
    val exactExecutions: Long,
    val approximateExecutions: Long,
    val exactFallbacks: Long,
    val totalNativeBatches: Long,
    val singleFallbacks: Long,
) {
    fun toCsvRow(): String =
        "$frames,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,$exactExecutions,$approximateExecutions,$exactFallbacks,$totalNativeBatches,$singleFallbacks"
            .format(totalP50Ms, totalP95Ms, totalP99Ms, ocrWaveP50Ms, imageWaveP50Ms, colorWaveP50Ms)
}
