package io.github.vibhor1102.macrion.core.display.recorder.experimental

import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/**
 * Result of a single GPU ROI/Luma capture frame extraction.
 * Caller may optionally call [GpuRoiCaptureProducer.readCandidateRgbaRoi] while [frameActive]
 * is true, and must call [GpuRoiCaptureProducer.releaseActiveFrame] when done so the underlying
 * [Image] and [HardwareBuffer] return to the capture producer pool.
 */
data class GpuRoiFrameResult(
    val plan: AtlasPlan,
    val generation: Long,
    val rgbaAtlasBuffer: ByteBuffer?,
    val lumaAtlasBuffer: ByteBuffer?,
    val byteTransferModel: ByteTransferModel,
)

/**
 * Experimental API 29+ capture producer using `HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE`
 * (NO `USAGE_CPU_READ_*` flags on the producer surface) plus a GLES 3.0 ROI/Luma pre-pass.
 *
 * Safety & fallback contract:
 * - Default-off via [GpuRoiCaptureConfig.enabled] = false.
 * - Immediately reports unsupported / falls back to baseline CPU `ImageReaderProxy` when:
 *   API < 29, EGL/GLES3/AHB extension missing, shader compilation fails, or driver errors occur.
 * - Never wired into live `DisplayRecorder` or UI flows in this experiment.
 */
class GpuRoiCaptureProducer(
    private val config: GpuRoiCaptureConfig = GpuRoiCaptureConfig(),
) {

    private var nativeHandle: Long = 0L
    private var ownerThreadId: Long = -1L
    private var capabilityReport: GpuCapabilityReport = GpuCapabilityReport(
        supported = false,
        maxTextureSize = 0,
        usesExternalOes = false,
        summary = "not_probed",
    )
    private var stickyFallbackReason: FallbackReason? = null

    private var imageReader: ImageReader? = null
    private var activeImage: Image? = null
    private var activeHardwareBuffer: HardwareBuffer? = null
    private var frameWidth: Int = 0
    private var frameHeight: Int = 0
    private var frameGeneration: Long = 0L

    private var rgbaReadbackBuffer: ByteBuffer? = null
    private var lumaReadbackBuffer: ByteBuffer? = null

    val surface: Surface?
        get() = imageReader?.surface

    val isUsingFallback: Boolean
        get() = stickyFallbackReason != null || !capabilityReport.supported

    val lastFallbackReason: FallbackReason
        get() = stickyFallbackReason
            ?: if (!config.enabled) FallbackReason.DISABLED_BY_DEFAULT
            else if (!capabilityReport.supported) FallbackReason.GPU_CAPABILITY_UNAVAILABLE
            else FallbackReason.NONE

    fun probeCapabilities(): GpuCapabilityReport {
        if (!config.enabled) {
            stickyFallbackReason = FallbackReason.DISABLED_BY_DEFAULT
            capabilityReport = GpuCapabilityReport(
                supported = false,
                maxTextureSize = 0,
                usesExternalOes = false,
                summary = "disabled_by_default",
            )
            return capabilityReport
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            stickyFallbackReason = FallbackReason.API_LEVEL_UNSUPPORTED
            capabilityReport = GpuCapabilityReport(
                supported = false,
                maxTextureSize = 0,
                usesExternalOes = false,
                summary = "api_level_${Build.VERSION.SDK_INT}_below_29",
            )
            return capabilityReport
        }
        if (nativeHandle == 0L) {
            ownerThreadId = Thread.currentThread().id
            nativeHandle = GpuRoiCaptureNative.createEngineAndProbe()
        } else {
            checkOwnerThread("probeCapabilities")
        }
        capabilityReport = GpuRoiCaptureNative.probeReport(nativeHandle)
        if (!capabilityReport.supported) {
            stickyFallbackReason = FallbackReason.GPU_CAPABILITY_UNAVAILABLE
            Log.w(TAG, "GPU ROI capture probe failed; falling back to baseline: ${capabilityReport.summary}")
        } else {
            stickyFallbackReason = null
            Log.i(TAG, "GPU ROI capture probe succeeded: ${capabilityReport.summary}")
        }
        return capabilityReport
    }

    /**
     * Creates or replaces the API 29+ GPU-sampled [ImageReader] without CPU-read usage flags.
     * Safe to call on rotation/resize; always releases any in-flight imported frame first.
     */
    fun resize(size: Point): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || isUsingFallback) return false
        if (size.x <= 0 || size.y <= 0) return false

        releaseActiveFrame()
        val previous = imageReader
        return try {
            val replacement = createGpuSampledImageReader(size.x, size.y)
            imageReader = replacement
            frameWidth = size.x
            frameHeight = size.y
            frameGeneration++
            previous?.close()
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "Failed to create USAGE_GPU_SAMPLED_IMAGE ImageReader; falling back", error)
            stickyFallbackReason = FallbackReason.DRIVER_ERROR
            previous?.close()
            imageReader = null
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createGpuSampledImageReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(
            width,
            height,
            PixelFormat.RGBA_8888,
            MAX_IMAGES,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
        )

    /**
     * Acquires the latest producer frame (dropping stale queued frames for backpressure),
     * imports its [HardwareBuffer] zero-copy into GLES, and extracts only the requested
     * ROI/Luma atlas defined by [requests].
     *
     * Returns null if the caller should use the baseline CPU [ImageReaderProxy] path.
     */
    fun acquireAndExtractLatest(
        requests: List<RoiRequest>,
        requiresScreenshot: Boolean = false,
        requiresFullFrameMetadata: Boolean = false,
        requiresOcr: Boolean = false,
    ): GpuRoiFrameResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || isUsingFallback) return null
        checkOwnerThread("acquireAndExtractLatest")
        val reader = imageReader ?: return null

        val plan = GpuRoiCapturePlanner.plan(
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            requests = requests,
            needs = CaptureConsumerNeeds(
                config = config,
                gpuCapable = capabilityReport.supported,
                maxTextureSize = capabilityReport.maxTextureSize,
                requiresScreenshot = requiresScreenshot,
                requiresFullFrameMetadata = requiresFullFrameMetadata,
                requiresOcr = requiresOcr,
            ),
        )
        if (!plan.usesGpuRoiPath) return null

        releaseActiveFrame()
        val image = try {
            reader.acquireLatestImage()
        } catch (error: RuntimeException) {
            Log.e(TAG, "acquireLatestImage failed on GPU ROI reader; falling back", error)
            stickyFallbackReason = FallbackReason.DRIVER_ERROR
            return null
        } ?: return null

        var hardwareBuffer: HardwareBuffer? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Public-SDK SyncFence wait before GPU sampling (avoids hidden getFd reflection).
                val fence = image.fence
                try {
                    if (fence.isValid && !fence.await(Duration.ofMillis(FENCE_TIMEOUT_MS))) {
                        Log.w(TAG, "Timed out waiting for Image SyncFence")
                        image.close()
                        return null
                    }
                } finally {
                    fence.close()
                }
            }

            hardwareBuffer = image.hardwareBuffer ?: run {
                Log.w(TAG, "Image.getHardwareBuffer() returned null; falling back")
                stickyFallbackReason = FallbackReason.DRIVER_ERROR
                image.close()
                return null
            }

            val imported = GpuRoiCaptureNative.importBuffer(nativeHandle, hardwareBuffer, -1)
            if (!imported) {
                Log.w(TAG, "AHardwareBuffer EGLImage import failed; falling back")
                stickyFallbackReason = FallbackReason.DRIVER_ERROR
                hardwareBuffer.close()
                image.close()
                return null
            }

            var rgbaBuf: ByteBuffer? = null
            if (plan.rgbaSlots.isNotEmpty()) {
                val needed = plan.rgbaRowStrideBytes.toLong() * plan.rgbaAtlasHeight.toLong()
                rgbaBuf = ensureDirectBuffer(rgbaReadbackBuffer, needed).also {
                    rgbaReadbackBuffer = it
                }
                val ok = GpuRoiCaptureNative.extractPackedAtlas(
                    handle = nativeHandle,
                    isLuma = false,
                    atlasWidth = plan.rgbaAtlasWidth,
                    atlasHeight = plan.rgbaAtlasHeight,
                    rowStrideBytes = plan.rgbaRowStrideBytes,
                    rowAlignment = plan.rowAlignment,
                    flipY = config.flipY,
                    slots = plan.rgbaSlots,
                    outBuffer = rgbaBuf,
                )
                if (!ok) {
                    throw IllegalStateException("RGBA ROI atlas extraction failed")
                }
                rgbaBuf.position(0)
                rgbaBuf.limit(needed.toInt())
            }

            var lumaBuf: ByteBuffer? = null
            if (plan.lumaSlots.isNotEmpty()) {
                val needed = plan.lumaRowStrideBytes.toLong() * plan.lumaAtlasHeight.toLong()
                lumaBuf = ensureDirectBuffer(lumaReadbackBuffer, needed).also {
                    lumaReadbackBuffer = it
                }
                val ok = GpuRoiCaptureNative.extractPackedAtlas(
                    handle = nativeHandle,
                    isLuma = true,
                    atlasWidth = plan.lumaAtlasWidth,
                    atlasHeight = plan.lumaAtlasHeight,
                    rowStrideBytes = plan.lumaRowStrideBytes,
                    rowAlignment = plan.rowAlignment,
                    flipY = config.flipY,
                    slots = plan.lumaSlots,
                    outBuffer = lumaBuf,
                )
                if (!ok) {
                    throw IllegalStateException("Luma ROI atlas extraction failed")
                }
                lumaBuf.position(0)
                lumaBuf.limit(needed.toInt())
            }

            activeImage = image
            activeHardwareBuffer = hardwareBuffer
            frameGeneration++
            return GpuRoiFrameResult(
                plan = plan,
                generation = frameGeneration,
                rgbaAtlasBuffer = rgbaBuf,
                lumaAtlasBuffer = lumaBuf,
                byteTransferModel = plan.bytes,
            )
        } catch (error: RuntimeException) {
            Log.e(TAG, "GPU ROI extraction failed; falling back", error)
            GpuRoiCaptureNative.releaseActiveFrame(nativeHandle)
            hardwareBuffer?.close()
            image.close()
            stickyFallbackReason = FallbackReason.DRIVER_ERROR
            return null
        }
    }

    /**
     * Stage-2 on-demand exact RGBA8888 extraction of a single matched candidate ROI from the
     * currently imported frame (e.g. for HSV verification after a Stage-1 luma hit).
     */
    fun readCandidateRgbaRoi(
        roiX: Int,
        roiY: Int,
        roiWidth: Int,
        roiHeight: Int,
        outBuffer: ByteBuffer,
    ): Boolean {
        if (nativeHandle == 0L || activeHardwareBuffer == null) return false
        checkOwnerThread("readCandidateRgbaRoi")
        return GpuRoiCaptureNative.extractCandidateRgbaRoi(
            handle = nativeHandle,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            roiX = roiX,
            roiY = roiY,
            roiWidth = roiWidth,
            roiHeight = roiHeight,
            rowAlignment = config.rowAlignment,
            flipY = config.flipY,
            outBuffer = outBuffer,
        )
    }

    /**
     * Releases the active EGLImage/AHardwareBuffer GPU binding (after waiting for GPU work
     * to finish inside native code) and returns the [Image] to the producer queue.
     */
    fun releaseActiveFrame() {
        if (nativeHandle != 0L) {
            checkOwnerThread("releaseActiveFrame")
            GpuRoiCaptureNative.releaseActiveFrame(nativeHandle)
        }
        try {
            activeHardwareBuffer?.close()
        } finally {
            activeHardwareBuffer = null
            try {
                activeImage?.close()
            } finally {
                activeImage = null
            }
        }
    }

    fun close() {
        releaseActiveFrame()
        val reader = imageReader
        imageReader = null
        frameWidth = 0
        frameHeight = 0
        frameGeneration++
        rgbaReadbackBuffer = null
        lumaReadbackBuffer = null
        reader?.close()
        if (nativeHandle != 0L) {
            checkOwnerThread("close")
            GpuRoiCaptureNative.destroyEngine(nativeHandle)
            nativeHandle = 0L
            ownerThreadId = -1L
        }
    }

    private fun checkOwnerThread(op: String) {
        val current = Thread.currentThread().id
        check(ownerThreadId == -1L || ownerThreadId == current) {
            "GpuRoiCaptureProducer.$op must be called on EGL owner thread $ownerThreadId (called from $current)"
        }
    }

    private fun ensureDirectBuffer(existing: ByteBuffer?, neededBytes: Long): ByteBuffer {
        require(neededBytes in 1L..Int.MAX_VALUE.toLong()) {
            "Invalid readback buffer size: $neededBytes"
        }
        if (existing != null && existing.capacity() >= neededBytes) {
            existing.clear()
            return existing
        }
        return ByteBuffer.allocateDirect(neededBytes.toInt()).order(ByteOrder.nativeOrder())
    }

    private companion object {
        const val TAG = "GpuRoiCaptureProducer"
        const val MAX_IMAGES = 2
        const val FENCE_TIMEOUT_MS = 250L
    }
}
