package io.github.vibhor1102.macrion.core.display.recorder.experimental

import android.hardware.HardwareBuffer
import java.nio.ByteBuffer

/**
 * Safe lazy JNI bridge to the standalone `libmacrion_gpu_roi_capture.so` library.
 * Never loads unless explicitly invoked by the opt-in experiment or benchmark harness.
 */
internal object GpuRoiCaptureNative {

    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary("macrion_gpu_roi_capture")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun isLibraryLoaded(): Boolean = loaded

    fun createEngineAndProbe(): Long = if (loaded) createAndProbe() else 0L

    fun probeReport(handle: Long): GpuCapabilityReport {
        if (!loaded || handle == 0L) {
            return GpuCapabilityReport(
                supported = false,
                maxTextureSize = 0,
                usesExternalOes = false,
                summary = "native_library_unavailable",
            )
        }
        return GpuCapabilityReport(
            supported = isSupported(handle),
            maxTextureSize = getMaxTextureSize(handle),
            usesExternalOes = usesExternalOes(handle),
            summary = getReportSummary(handle),
        )
    }

    fun importBuffer(handle: Long, buffer: HardwareBuffer, acquireFenceFd: Int): Boolean =
        loaded && handle != 0L && importHardwareBuffer(handle, buffer, acquireFenceFd)

    fun extractPackedAtlas(
        handle: Long,
        isLuma: Boolean,
        atlasWidth: Int,
        atlasHeight: Int,
        rowStrideBytes: Int,
        rowAlignment: Int,
        flipY: Boolean,
        slots: List<PackedRoiSlot>,
        outBuffer: ByteBuffer,
    ): Boolean {
        if (!loaded || handle == 0L || !outBuffer.isDirect || slots.isEmpty()) return false
        val packed = IntArray(slots.size * FIELDS_PER_SLOT)
        for (i in slots.indices) {
            val s = slots[i]
            val base = i * FIELDS_PER_SLOT
            packed[base + 0] = s.id
            packed[base + 1] = s.srcX
            packed[base + 2] = s.srcY
            packed[base + 3] = s.dstX
            packed[base + 4] = s.dstY
            packed[base + 5] = s.width
            packed[base + 6] = s.height
        }
        return extractAtlas(
            handle = handle,
            isLuma = isLuma,
            atlasWidth = atlasWidth,
            atlasHeight = atlasHeight,
            rowStrideBytes = rowStrideBytes,
            rowAlignment = rowAlignment,
            flipY = if (flipY) 1 else 0,
            packedSlots = packed,
            outDirectBuffer = outBuffer,
        )
    }

    fun extractCandidateRgbaRoi(
        handle: Long,
        frameWidth: Int,
        frameHeight: Int,
        roiX: Int,
        roiY: Int,
        roiWidth: Int,
        roiHeight: Int,
        rowAlignment: Int,
        flipY: Boolean,
        outBuffer: ByteBuffer,
    ): Boolean = loaded && handle != 0L && outBuffer.isDirect && extractSingleRgbaRoi(
        handle = handle,
        frameWidth = frameWidth,
        frameHeight = frameHeight,
        roiX = roiX,
        roiY = roiY,
        roiWidth = roiWidth,
        roiHeight = roiHeight,
        rowAlignment = rowAlignment,
        flipY = if (flipY) 1 else 0,
        outDirectBuffer = outBuffer,
    )

    fun releaseActiveFrame(handle: Long) {
        if (loaded && handle != 0L) releaseFrame(handle)
    }

    fun destroyEngine(handle: Long) {
        if (loaded && handle != 0L) destroy(handle)
    }

    private const val FIELDS_PER_SLOT = 7

    @JvmStatic private external fun createAndProbe(): Long
    @JvmStatic private external fun isSupported(handle: Long): Boolean
    @JvmStatic private external fun getMaxTextureSize(handle: Long): Int
    @JvmStatic private external fun usesExternalOes(handle: Long): Boolean
    @JvmStatic private external fun getReportSummary(handle: Long): String
    @JvmStatic private external fun importHardwareBuffer(
        handle: Long,
        hardwareBuffer: HardwareBuffer,
        acquireFenceFd: Int,
    ): Boolean
    @JvmStatic private external fun extractAtlas(
        handle: Long,
        isLuma: Boolean,
        atlasWidth: Int,
        atlasHeight: Int,
        rowStrideBytes: Int,
        rowAlignment: Int,
        flipY: Int,
        packedSlots: IntArray,
        outDirectBuffer: ByteBuffer,
    ): Boolean
    @JvmStatic private external fun extractSingleRgbaRoi(
        handle: Long,
        frameWidth: Int,
        frameHeight: Int,
        roiX: Int,
        roiY: Int,
        roiWidth: Int,
        roiHeight: Int,
        rowAlignment: Int,
        flipY: Int,
        outDirectBuffer: ByteBuffer,
    ): Boolean
    @JvmStatic private external fun releaseFrame(handle: Long)
    @JvmStatic private external fun destroy(handle: Long)
}
