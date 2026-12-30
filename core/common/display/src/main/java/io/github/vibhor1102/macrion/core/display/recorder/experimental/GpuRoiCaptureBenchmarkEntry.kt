package io.github.vibhor1102.macrion.core.display.recorder.experimental

import android.os.SystemClock

/**
 * Ready-to-run on-device benchmark / instrumentation entry point.
 *
 * Strictly separates:
 * - [byteTransferModel]: analytical byte counts only (computed without GPU timing).
 * - [measuredProbeDurationMs] / [measuredExtractMedianMs]: real wall-clock timings collected
 *   ONLY when executed on an actual Android device or emulator (`null` when not measured).
 */
data class GpuRoiBenchmarkReport(
    val capabilityReport: GpuCapabilityReport,
    val scenarioName: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val planMode: CaptureMode,
    val fallbackReason: FallbackReason,
    val byteTransferModel: ByteTransferModel,
    val measuredProbeDurationMs: Double?,
    val measuredExtractMedianMs: Double?,
    val measuredIterations: Int,
)

object GpuRoiCaptureBenchmarkEntry {

    /** Canonical 1080x2400 automation workloads for apples-to-apples comparisons. */
    fun standardHudLumaRois(): List<RoiRequest> = listOf(
        RoiRequest(id = 1, x = 40, y = 80, width = 220, height = 96, format = RoiPixelFormat.LUMA_8),
        RoiRequest(id = 2, x = 820, y = 80, width = 220, height = 96, format = RoiPixelFormat.LUMA_8),
        RoiRequest(id = 3, x = 360, y = 2120, width = 360, height = 120, format = RoiPixelFormat.LUMA_8),
    )

    fun standardMixedRois(): List<RoiRequest> = listOf(
        RoiRequest(id = 1, x = 40, y = 80, width = 220, height = 96, format = RoiPixelFormat.LUMA_8),
        RoiRequest(
            id = 2,
            x = 820,
            y = 80,
            width = 220,
            height = 96,
            format = RoiPixelFormat.RGBA_8888,
            requiresColorOrHsv = true,
        ),
        RoiRequest(id = 3, x = 360, y = 2120, width = 360, height = 120, format = RoiPixelFormat.LUMA_8),
    )

    /**
     * Runs the startup capability probe and emits an analytical byte-transfer model report.
     * Frame extraction latency is only populated if the caller supplies a real active producer
     * frame loop (so no fabricated numbers are ever produced).
     */
    fun runProbeAndModel(
        frameWidth: Int = 1080,
        frameHeight: Int = 2400,
        scenarioName: String = "1080x2400_hud_luma_3rois",
        requests: List<RoiRequest> = standardHudLumaRois(),
    ): GpuRoiBenchmarkReport {
        val config = GpuRoiCaptureConfig(enabled = true)
        val producer = GpuRoiCaptureProducer(config)
        val t0 = SystemClock.elapsedRealtimeNanos()
        val capability = try {
            producer.probeCapabilities()
        } finally {
            producer.close()
        }
        val probeMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0

        val plan = GpuRoiCapturePlanner.plan(
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            requests = requests,
            needs = CaptureConsumerNeeds(
                config = config,
                gpuCapable = capability.supported,
                maxTextureSize = if (capability.maxTextureSize > 0) capability.maxTextureSize else 4096,
            ),
        )
        return GpuRoiBenchmarkReport(
            capabilityReport = capability,
            scenarioName = scenarioName,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            planMode = plan.mode,
            fallbackReason = plan.fallbackReason,
            byteTransferModel = plan.bytes,
            measuredProbeDurationMs = probeMs,
            measuredExtractMedianMs = null,
            measuredIterations = 0,
        )
    }
}
