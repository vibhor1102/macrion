package io.github.vibhor1102.macrion.core.display.recorder.experimental

import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin ROI atlas planner mirroring `gpu_roi_capture_plan.hpp` semantics.
 * Used both at runtime before invoking JNI and in JVM unit tests without an Android device.
 */
object GpuRoiCapturePlanner {

    fun alignUp(value: Long, alignment: Int): Long {
        if (alignment <= 1 || value <= 0L) return value
        val a = alignment.toLong()
        val rem = value % a
        if (rem == 0L) return value
        val pad = a - rem
        return if (value > Long.MAX_VALUE - pad) Long.MAX_VALUE else value + pad
    }

    private fun checkedMul(a: Long, b: Long): Long? {
        if (a < 0L || b < 0L) return null
        if (a == 0L || b == 0L) return 0L
        return if (a > Long.MAX_VALUE / b) null else a * b
    }

    /** Exact OpenCV BT.601 fixed-point RGBA -> Luma8 conversion (shift = 14). */
    fun rgbaToLumaExactOpenCv(r: Int, g: Int, b: Int): Int {
        val y = (4899 * r + 9617 * g + 1868 * b + 8192) ushr 14
        return y.coerceIn(0, 255)
    }

    fun plan(
        frameWidth: Int,
        frameHeight: Int,
        requests: List<RoiRequest>,
        needs: CaptureConsumerNeeds,
    ): AtlasPlan {
        val alignment = if (needs.config.rowAlignment in VALID_ALIGNMENTS) needs.config.rowAlignment else 4
        if (frameWidth <= 0 || frameHeight <= 0) {
            return baseline(frameWidth, frameHeight, 0L, FallbackReason.INVALID_FRAME_DIMENSIONS, alignment)
        }
        val framePixels = checkedMul(frameWidth.toLong(), frameHeight.toLong())
            ?: return baseline(frameWidth, frameHeight, 0L, FallbackReason.INTEGER_OVERFLOW, alignment)
        val baselineBytes = checkedMul(framePixels, 4L)
            ?: return baseline(frameWidth, frameHeight, 0L, FallbackReason.INTEGER_OVERFLOW, alignment)

        if (!needs.config.enabled) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.DISABLED_BY_DEFAULT, alignment)
        }
        if (needs.config.forceBaseline) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.FORCED_BASELINE, alignment)
        }
        if (needs.requiresScreenshot) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.SCREENSHOT_REQUIRES_FULL_FRAME, alignment)
        }
        if (needs.requiresFullFrameMetadata) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.METADATA_REQUIRES_FULL_FRAME, alignment)
        }
        if (needs.requiresOcr) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.OCR_REQUIRES_FULL_FRAME, alignment)
        }
        if (!needs.gpuCapable) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.GPU_CAPABILITY_UNAVAILABLE, alignment)
        }

        val rgbaReqs = mutableListOf<RoiRequest>()
        val lumaReqs = mutableListOf<RoiRequest>()
        var totalRequestedPixels = 0L

        for (raw in requests) {
            val clamped = clampRoi(raw, frameWidth, frameHeight) ?: continue
            totalRequestedPixels += clamped.width.toLong() * clamped.height.toLong()
            if (clamped.format == RoiPixelFormat.RGBA_8888) {
                rgbaReqs.add(clamped)
            } else {
                lumaReqs.add(clamped)
            }
        }

        if (rgbaReqs.isEmpty() && lumaReqs.isEmpty()) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.NO_VALID_ROIS, alignment)
        }
        if (totalRequestedPixels.toDouble() > framePixels.toDouble() * needs.config.maxCoverageFraction) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.COVERAGE_EXCEEDS_THRESHOLD, alignment)
        }

        val rgbaPack = shelfPack(rgbaReqs, RoiPixelFormat.RGBA_8888, needs.maxTextureSize, alignment)
            ?: return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.ATLAS_EXCEEDS_MAX_TEXTURE_SIZE, alignment)
        val lumaPack = shelfPack(lumaReqs, RoiPixelFormat.LUMA_8, needs.maxTextureSize, alignment)
            ?: return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.ATLAS_EXCEEDS_MAX_TEXTURE_SIZE, alignment)

        val readbackBytes = rgbaPack.totalBytes + lumaPack.totalBytes
        val escalationBytes = max(0L, needs.escalationCandidateBytes)
        val effectiveBytes = readbackBytes + escalationBytes
        if (effectiveBytes.toDouble() >= baselineBytes.toDouble() * needs.config.maxByteRatio) {
            return baseline(frameWidth, frameHeight, baselineBytes, FallbackReason.BYTE_SAVINGS_BELOW_THRESHOLD, alignment)
        }

        val mode = when {
            rgbaPack.slots.isNotEmpty() && lumaPack.slots.isNotEmpty() -> CaptureMode.GPU_ROI_ATLAS_MIXED
            rgbaPack.slots.isNotEmpty() -> CaptureMode.GPU_ROI_ATLAS_RGBA
            else -> CaptureMode.GPU_ROI_ATLAS_LUMA
        }
        return AtlasPlan(
            mode = mode,
            fallbackReason = FallbackReason.NONE,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            rgbaAtlasWidth = rgbaPack.width,
            rgbaAtlasHeight = rgbaPack.height,
            rgbaRowStrideBytes = rgbaPack.rowStrideBytes,
            lumaAtlasWidth = lumaPack.width,
            lumaAtlasHeight = lumaPack.height,
            lumaRowStrideBytes = lumaPack.rowStrideBytes,
            rowAlignment = alignment,
            rgbaSlots = rgbaPack.slots,
            lumaSlots = lumaPack.slots,
            bytes = ByteTransferModel(
                baselineFullFrameBytes = baselineBytes,
                gpuRgbaAtlasBytes = rgbaPack.totalBytes,
                gpuLumaAtlasBytes = lumaPack.totalBytes,
                gpuTotalReadbackBytes = readbackBytes,
                gpuEscalationCandidateBytes = escalationBytes,
                gpuEffectiveReadbackBytes = effectiveBytes,
                bytesSavedPerFrame = baselineBytes - effectiveBytes,
                reductionFactor = if (effectiveBytes > 0L) baselineBytes.toDouble() / effectiveBytes.toDouble() else 1.0,
                isMeasuredLatency = false,
            ),
        )
    }

    private fun clampRoi(req: RoiRequest, frameWidth: Int, frameHeight: Int): RoiRequest? {
        if (req.width <= 0 || req.height <= 0) return null
        val x0 = max(0L, req.x.toLong())
        val y0 = max(0L, req.y.toLong())
        val x1 = min(frameWidth.toLong(), req.x.toLong() + req.width.toLong())
        val y1 = min(frameHeight.toLong(), req.y.toLong() + req.height.toLong())
        if (x1 <= x0 || y1 <= y0) return null
        // Never silently drop alpha or color/HSV required by exact detectors.
        val effectiveFormat = if (req.requiresOriginalAlpha || req.requiresColorOrHsv) {
            RoiPixelFormat.RGBA_8888
        } else {
            req.format
        }
        return req.copy(
            x = x0.toInt(),
            y = y0.toInt(),
            width = (x1 - x0).toInt(),
            height = (y1 - y0).toInt(),
            format = effectiveFormat,
        )
    }

    private data class PackResult(
        val width: Int,
        val height: Int,
        val rowStrideBytes: Int,
        val totalBytes: Long,
        val slots: List<PackedRoiSlot>,
    )

    private fun shelfPack(
        rois: List<RoiRequest>,
        format: RoiPixelFormat,
        maxTextureSize: Int,
        rowAlignment: Int,
    ): PackResult? {
        if (rois.isEmpty()) return PackResult(0, 0, 0, 0L, emptyList())
        if (maxTextureSize <= 0) return null

        val sorted = rois.sortedWith(compareByDescending<RoiRequest> { it.height }.thenByDescending { it.width }.thenBy { it.id })
        var curX = 0L
        var curY = 0L
        var shelfHeight = 0L
        var maxUsedWidth = 0L
        val draft = mutableListOf<Triple<RoiRequest, Int, Int>>()

        for (r in sorted) {
            if (r.width > maxTextureSize || r.height > maxTextureSize) return null
            if (curX > 0L && curX + r.width > maxTextureSize) {
                curY += shelfHeight
                curX = 0L
                shelfHeight = 0L
            }
            if (curY + r.height > maxTextureSize) return null
            draft.add(Triple(r, curX.toInt(), curY.toInt()))
            curX += r.width
            maxUsedWidth = max(maxUsedWidth, curX)
            shelfHeight = max(shelfHeight, r.height.toLong())
        }

        val totalHeight = curY + shelfHeight
        if (maxUsedWidth <= 0L || totalHeight <= 0L ||
            maxUsedWidth > maxTextureSize || totalHeight > maxTextureSize
        ) return null

        val bpp = format.bytesPerPixel
        val rowStride = alignUp(maxUsedWidth * bpp.toLong(), rowAlignment).toInt()
        val totalBytes = rowStride.toLong() * totalHeight
        val slots = draft.map { (r, dstX, dstY) ->
            val offset = dstY.toLong() * rowStride.toLong() + dstX.toLong() * bpp.toLong()
            val span = (r.height - 1).toLong() * rowStride.toLong() + r.width.toLong() * bpp.toLong()
            PackedRoiSlot(
                id = r.id,
                srcX = r.x,
                srcY = r.y,
                dstX = dstX,
                dstY = dstY,
                width = r.width,
                height = r.height,
                format = format,
                pixelStrideBytes = bpp,
                rowStrideBytes = rowStride,
                byteOffset = offset,
                byteSize = span,
            )
        }
        return PackResult(maxUsedWidth.toInt(), totalHeight.toInt(), rowStride, totalBytes, slots)
    }

    private fun baseline(
        frameWidth: Int,
        frameHeight: Int,
        baselineBytes: Long,
        reason: FallbackReason,
        rowAlignment: Int,
    ): AtlasPlan = AtlasPlan(
        mode = CaptureMode.FULL_BASELINE_RGBA,
        fallbackReason = reason,
        frameWidth = frameWidth,
        frameHeight = frameHeight,
        rowAlignment = rowAlignment,
        bytes = ByteTransferModel(
            baselineFullFrameBytes = baselineBytes,
            gpuRgbaAtlasBytes = 0L,
            gpuLumaAtlasBytes = 0L,
            gpuTotalReadbackBytes = 0L,
            gpuEscalationCandidateBytes = 0L,
            gpuEffectiveReadbackBytes = baselineBytes,
            bytesSavedPerFrame = 0L,
            reductionFactor = 1.0,
            isMeasuredLatency = false,
        ),
    )

    private val VALID_ALIGNMENTS = setOf(1, 2, 4, 8)
}
