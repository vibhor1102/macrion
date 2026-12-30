package io.github.vibhor1102.macrion.core.display.recorder.experimental

/**
 * Default-off configuration and data models for the experimental API 29+
 * GPU ROI / Luma capture producer.
 *
 * This experiment is intentionally NOT wired into live DisplayRecorder or UI flows.
 */
data class GpuRoiCaptureConfig(
    /** Default-off experiment flag. Keep false unless explicitly running the experiment/benchmark. */
    val enabled: Boolean = false,
    /** When true, always route to the baseline CPU-readable ImageReader path. */
    val forceBaseline: Boolean = false,
    /** GL_PACK_ALIGNMENT value (1, 2, 4, or 8 bytes). */
    val rowAlignment: Int = 4,
    /** Fall back to full baseline RGBA when summed requested ROI areas exceed this fraction. */
    val maxCoverageFraction: Double = 0.50,
    /** Fall back to full baseline RGBA when effective packed readback reaches this ratio. */
    val maxByteRatio: Double = 0.65,
    /** Whether source texture row 0 is at bottom (GL origin) and requires Y inversion. */
    val flipY: Boolean = false,
)

enum class RoiPixelFormat(val bytesPerPixel: Int) {
    /** Lossless 4 bytes/pixel RGBA8888 (alpha and color fully preserved). */
    RGBA_8888(4),

    /** Exact OpenCV BT.601 fixed-point 1 byte/pixel luminance (Y only). */
    LUMA_8(1),
}

enum class CaptureMode {
    FULL_BASELINE_RGBA,
    GPU_ROI_ATLAS_RGBA,
    GPU_ROI_ATLAS_LUMA,
    GPU_ROI_ATLAS_MIXED,
}

enum class FallbackReason {
    NONE,
    DISABLED_BY_DEFAULT,
    API_LEVEL_UNSUPPORTED,
    GPU_CAPABILITY_UNAVAILABLE,
    SCREENSHOT_REQUIRES_FULL_FRAME,
    METADATA_REQUIRES_FULL_FRAME,
    OCR_REQUIRES_FULL_FRAME,
    FORCED_BASELINE,
    NO_VALID_ROIS,
    COVERAGE_EXCEEDS_THRESHOLD,
    ATLAS_EXCEEDS_MAX_TEXTURE_SIZE,
    BYTE_SAVINGS_BELOW_THRESHOLD,
    INVALID_FRAME_DIMENSIONS,
    INTEGER_OVERFLOW,
    DRIVER_ERROR,
}

data class RoiRequest(
    val id: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val format: RoiPixelFormat = RoiPixelFormat.LUMA_8,
    val requiresOriginalAlpha: Boolean = false,
    val requiresColorOrHsv: Boolean = false,
)

data class PackedRoiSlot(
    val id: Int,
    val srcX: Int,
    val srcY: Int,
    val dstX: Int,
    val dstY: Int,
    val width: Int,
    val height: Int,
    val format: RoiPixelFormat,
    val pixelStrideBytes: Int,
    val rowStrideBytes: Int,
    val byteOffset: Long,
    val byteSize: Long,
) {
    fun mapLocalToScreen(localX: Int, localY: Int): Pair<Int, Int> =
        (srcX + localX) to (srcY + localY)

    fun mapScreenToAtlas(screenX: Int, screenY: Int): Pair<Int, Int>? {
        val localX = screenX.toLong() - srcX.toLong()
        val localY = screenY.toLong() - srcY.toLong()
        if (localX < 0L || localY < 0L || localX >= width || localY >= height) return null
        return (dstX + localX.toInt()) to (dstY + localY.toInt())
    }
}

data class CaptureConsumerNeeds(
    val config: GpuRoiCaptureConfig = GpuRoiCaptureConfig(),
    val gpuCapable: Boolean = false,
    val maxTextureSize: Int = 4096,
    val requiresScreenshot: Boolean = false,
    val requiresFullFrameMetadata: Boolean = false,
    val requiresOcr: Boolean = false,
    val escalationCandidateBytes: Long = 0L,
)

/**
 * Analytical byte-transfer model only.
 * [isMeasuredLatency] is always false to keep bandwidth estimates strictly separated
 * from real mobile-GPU wall-clock measurements.
 */
data class ByteTransferModel(
    val baselineFullFrameBytes: Long,
    val gpuRgbaAtlasBytes: Long,
    val gpuLumaAtlasBytes: Long,
    val gpuTotalReadbackBytes: Long,
    val gpuEscalationCandidateBytes: Long,
    val gpuEffectiveReadbackBytes: Long,
    val bytesSavedPerFrame: Long,
    val reductionFactor: Double,
    val isMeasuredLatency: Boolean = false,
)

data class AtlasPlan(
    val mode: CaptureMode,
    val fallbackReason: FallbackReason,
    val frameWidth: Int,
    val frameHeight: Int,
    val rgbaAtlasWidth: Int = 0,
    val rgbaAtlasHeight: Int = 0,
    val rgbaRowStrideBytes: Int = 0,
    val lumaAtlasWidth: Int = 0,
    val lumaAtlasHeight: Int = 0,
    val lumaRowStrideBytes: Int = 0,
    val rowAlignment: Int = 4,
    val rgbaSlots: List<PackedRoiSlot> = emptyList(),
    val lumaSlots: List<PackedRoiSlot> = emptyList(),
    val bytes: ByteTransferModel,
) {
    val usesGpuRoiPath: Boolean get() = mode != CaptureMode.FULL_BASELINE_RGBA
}

data class GpuCapabilityReport(
    val supported: Boolean,
    val maxTextureSize: Int,
    val usesExternalOes: Boolean,
    val summary: String,
)
