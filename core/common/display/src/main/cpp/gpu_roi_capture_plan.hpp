#ifndef MACRION_GPU_ROI_CAPTURE_PLAN_HPP
#define MACRION_GPU_ROI_CAPTURE_PLAN_HPP

#include <algorithm>
#include <cstdint>
#include <limits>
#include <string>
#include <vector>

namespace macrion::display::gpu_roi {

enum class RoiPixelFormat : uint8_t {
    Rgba8888 = 0,  // Lossless 4 bytes/pixel (R, G, B, A preserved)
    Luma8 = 1,     // Exact OpenCV BT.601 fixed-point 1 byte/pixel (Y only)
};

enum class CaptureMode : uint8_t {
    FullBaselineRgba = 0,   // Existing CPU-readable ImageReader full-frame RGBA path
    GpuRoiAtlasRgba = 1,    // GPU pre-pass extracting only RGBA8888 ROIs
    GpuRoiAtlasLuma = 2,    // GPU pre-pass extracting only Luma8 ROIs
    GpuRoiAtlasMixed = 3,   // GPU pre-pass extracting separate RGBA8888 and Luma8 ROI atlases
};

enum class FallbackReason : uint8_t {
    None = 0,
    DisabledByDefault = 1,
    ApiLevelUnsupported = 2,
    GpuCapabilityUnavailable = 3,
    ScreenshotRequiresFullFrame = 4,
    MetadataRequiresFullFrame = 5,
    OcrRequiresFullFrame = 6,
    ForcedBaseline = 7,
    NoValidRois = 8,
    CoverageExceedsThreshold = 9,
    AtlasExceedsMaxTextureSize = 10,
    ByteSavingsBelowThreshold = 11,
    IntegerOverflow = 12,
    InvalidFrameDimensions = 13,
};

struct RoiRequest {
    int32_t id = 0;
    int32_t x = 0;
    int32_t y = 0;
    int32_t width = 0;
    int32_t height = 0;
    RoiPixelFormat format = RoiPixelFormat::Luma8;
    bool requiresOriginalAlpha = false;
    bool requiresColorOrHsv = false;
};

struct PackedRoiSlot {
    int32_t id = 0;
    int32_t srcX = 0;
    int32_t srcY = 0;
    int32_t dstX = 0;
    int32_t dstY = 0;
    int32_t width = 0;
    int32_t height = 0;
    RoiPixelFormat format = RoiPixelFormat::Luma8;
    int32_t pixelStrideBytes = 1;
    int32_t rowStrideBytes = 0;
    int64_t byteOffset = 0;
    int64_t byteSize = 0;
};

struct CaptureConsumerNeeds {
    bool enabled = false;  // Default-off experiment flag
    bool gpuCapable = false;
    bool requiresScreenshot = false;
    bool requiresFullFrameMetadata = false;
    bool requiresOcr = false;
    bool forceBaseline = false;
    int32_t maxTextureSize = 4096;
    int32_t rowAlignment = 4;            // 1, 2, 4, or 8 bytes for glPixelStorei(GL_PACK_ALIGNMENT)
    double maxCoverageFraction = 0.50;   // Fall back if unique ROI pixels > 50% of frame
    double maxByteRatio = 0.65;          // Fall back if readback bytes >= 65% of full RGBA frame
    int64_t escalationCandidateBytes = 0;  // Optional Stage-2 tiny candidate RGBA readback
};

struct ByteTransferModel {
    int64_t baselineFullFrameBytes = 0;
    int64_t gpuRgbaAtlasBytes = 0;
    int64_t gpuLumaAtlasBytes = 0;
    int64_t gpuTotalReadbackBytes = 0;
    int64_t gpuEscalationCandidateBytes = 0;
    int64_t gpuEffectiveReadbackBytes = 0;
    int64_t bytesSavedPerFrame = 0;
    double reductionFactor = 1.0;
    // Explicitly false: analytical byte model only, NOT measured GPU/device latency.
    bool isMeasuredLatency = false;
};

struct AtlasPlan {
    CaptureMode mode = CaptureMode::FullBaselineRgba;
    FallbackReason fallbackReason = FallbackReason::DisabledByDefault;
    int32_t frameWidth = 0;
    int32_t frameHeight = 0;
    int32_t rgbaAtlasWidth = 0;
    int32_t rgbaAtlasHeight = 0;
    int32_t rgbaRowStrideBytes = 0;
    int32_t lumaAtlasWidth = 0;
    int32_t lumaAtlasHeight = 0;
    int32_t lumaRowStrideBytes = 0;
    int32_t rowAlignment = 4;
    std::vector<PackedRoiSlot> rgbaSlots;
    std::vector<PackedRoiSlot> lumaSlots;
    ByteTransferModel bytes;
};

struct Point2i {
    int32_t x = 0;
    int32_t y = 0;
};

inline int32_t bytesPerPixel(RoiPixelFormat format) {
    return format == RoiPixelFormat::Rgba8888 ? 4 : 1;
}

inline int64_t alignUp(int64_t value, int32_t alignment) {
    if (alignment <= 1 || value <= 0) return value;
    const int64_t a = static_cast<int64_t>(alignment);
    const int64_t rem = value % a;
    if (rem == 0) return value;
    const int64_t pad = a - rem;
    if (value > std::numeric_limits<int64_t>::max() - pad) {
        return std::numeric_limits<int64_t>::max();
    }
    return value + pad;
}

inline bool isValidAlignment(int32_t alignment) {
    return alignment == 1 || alignment == 2 || alignment == 4 || alignment == 8;
}

inline bool checkedMulInt64(int64_t a, int64_t b, int64_t* out) {
    if (a < 0 || b < 0) return false;
    if (a == 0 || b == 0) {
        *out = 0;
        return true;
    }
    if (a > std::numeric_limits<int64_t>::max() / b) return false;
    *out = a * b;
    return true;
}

// Exact match to OpenCV imgproc BT.601 COLOR_RGBA2GRAY fixed-point formula (shift = 14).
// 4899 + 9617 + 1868 == 16384 (2^14). When R==G==B==v, result is exactly v.
inline uint8_t rgbaToLumaExactOpenCv(uint8_t r, uint8_t g, uint8_t b) {
    const uint32_t y = (4899u * r + 9617u * g + 1868u * b + 8192u) >> 14;
    return static_cast<uint8_t>(y > 255u ? 255u : y);
}

inline Point2i mapAtlasPointToScreen(const PackedRoiSlot& slot, int32_t localX, int32_t localY) {
    return {slot.srcX + localX, slot.srcY + localY};
}

inline bool mapScreenPointToAtlas(
        const PackedRoiSlot& slot,
        int32_t screenX,
        int32_t screenY,
        Point2i* outAtlasPoint) {
    if (outAtlasPoint == nullptr) return false;
    if (screenX < slot.srcX || screenY < slot.srcY) return false;
    const int64_t localX = static_cast<int64_t>(screenX) - slot.srcX;
    const int64_t localY = static_cast<int64_t>(screenY) - slot.srcY;
    if (localX >= slot.width || localY >= slot.height) return false;
    outAtlasPoint->x = slot.dstX + static_cast<int32_t>(localX);
    outAtlasPoint->y = slot.dstY + static_cast<int32_t>(localY);
    return true;
}

inline bool clampRoiToFrame(
        const RoiRequest& req,
        int32_t frameWidth,
        int32_t frameHeight,
        RoiRequest* outClamped) {
    if (outClamped == nullptr || frameWidth <= 0 || frameHeight <= 0) return false;
    if (req.width <= 0 || req.height <= 0) return false;

    const int64_t x0 = std::max<int64_t>(0, req.x);
    const int64_t y0 = std::max<int64_t>(0, req.y);
    const int64_t x1 = std::min<int64_t>(frameWidth, static_cast<int64_t>(req.x) + req.width);
    const int64_t y1 = std::min<int64_t>(frameHeight, static_cast<int64_t>(req.y) + req.height);
    if (x1 <= x0 || y1 <= y0) return false;

    *outClamped = req;
    outClamped->x = static_cast<int32_t>(x0);
    outClamped->y = static_cast<int32_t>(y0);
    outClamped->width = static_cast<int32_t>(x1 - x0);
    outClamped->height = static_cast<int32_t>(y1 - y0);

    // Never silently drop alpha or color/HSV information required by exact detectors.
    if (outClamped->requiresOriginalAlpha || outClamped->requiresColorOrHsv) {
        outClamped->format = RoiPixelFormat::Rgba8888;
    }
    return true;
}

namespace detail {

inline bool shelfPack(
        std::vector<RoiRequest>& rois,
        RoiPixelFormat format,
        int32_t maxTextureSize,
        int32_t rowAlignment,
        std::vector<PackedRoiSlot>* outSlots,
        int32_t* outAtlasWidth,
        int32_t* outAtlasHeight,
        int32_t* outRowStrideBytes,
        int64_t* outTotalBytes,
        FallbackReason* outFailReason) {
    *outAtlasWidth = 0;
    *outAtlasHeight = 0;
    *outRowStrideBytes = 0;
    *outTotalBytes = 0;
    outSlots->clear();

    if (rois.empty()) return true;
    if (maxTextureSize <= 0) {
        *outFailReason = FallbackReason::AtlasExceedsMaxTextureSize;
        return false;
    }

    // Sort tallest first for tighter shelf packing, deterministic tie-breaking by id.
    std::sort(rois.begin(), rois.end(), [](const RoiRequest& a, const RoiRequest& b) {
        if (a.height != b.height) return a.height > b.height;
        if (a.width != b.width) return a.width > b.width;
        return a.id < b.id;
    });

    int64_t curX = 0;
    int64_t curY = 0;
    int64_t shelfHeight = 0;
    int64_t maxUsedWidth = 0;

    for (const auto& r : rois) {
        if (r.width > maxTextureSize || r.height > maxTextureSize) {
            *outFailReason = FallbackReason::AtlasExceedsMaxTextureSize;
            return false;
        }
        if (curX > 0 && curX + r.width > maxTextureSize) {
            curY += shelfHeight;
            curX = 0;
            shelfHeight = 0;
        }
        if (curY + r.height > maxTextureSize) {
            *outFailReason = FallbackReason::AtlasExceedsMaxTextureSize;
            return false;
        }

        PackedRoiSlot slot;
        slot.id = r.id;
        slot.srcX = r.x;
        slot.srcY = r.y;
        slot.dstX = static_cast<int32_t>(curX);
        slot.dstY = static_cast<int32_t>(curY);
        slot.width = r.width;
        slot.height = r.height;
        slot.format = format;
        slot.pixelStrideBytes = bytesPerPixel(format);
        outSlots->push_back(slot);

        curX += r.width;
        maxUsedWidth = std::max(maxUsedWidth, curX);
        shelfHeight = std::max(shelfHeight, static_cast<int64_t>(r.height));
    }

    const int64_t totalHeight = curY + shelfHeight;
    if (maxUsedWidth <= 0 || totalHeight <= 0 ||
            maxUsedWidth > maxTextureSize || totalHeight > maxTextureSize) {
        *outFailReason = FallbackReason::AtlasExceedsMaxTextureSize;
        return false;
    }

    const int32_t bpp = bytesPerPixel(format);
    int64_t unalignedStride = 0;
    if (!checkedMulInt64(maxUsedWidth, bpp, &unalignedStride)) {
        *outFailReason = FallbackReason::IntegerOverflow;
        return false;
    }
    const int64_t rowStride = alignUp(unalignedStride, rowAlignment);
    if (rowStride > std::numeric_limits<int32_t>::max()) {
        *outFailReason = FallbackReason::IntegerOverflow;
        return false;
    }
    int64_t totalBytes = 0;
    if (!checkedMulInt64(rowStride, totalHeight, &totalBytes)) {
        *outFailReason = FallbackReason::IntegerOverflow;
        return false;
    }

    for (auto& slot : *outSlots) {
        slot.rowStrideBytes = static_cast<int32_t>(rowStride);
        int64_t yOff = 0;
        int64_t xOff = 0;
        if (!checkedMulInt64(slot.dstY, rowStride, &yOff) ||
                !checkedMulInt64(slot.dstX, bpp, &xOff) ||
                yOff > std::numeric_limits<int64_t>::max() - xOff) {
            *outFailReason = FallbackReason::IntegerOverflow;
            return false;
        }
        slot.byteOffset = yOff + xOff;
        // Span from first pixel in slot to end of last row in slot.
        int64_t span = 0;
        int64_t lastRowBytes = 0;
        if (!checkedMulInt64(slot.width, bpp, &lastRowBytes) ||
                !checkedMulInt64(slot.height - 1, rowStride, &span) ||
                span > std::numeric_limits<int64_t>::max() - lastRowBytes) {
            *outFailReason = FallbackReason::IntegerOverflow;
            return false;
        }
        slot.byteSize = span + lastRowBytes;
    }

    *outAtlasWidth = static_cast<int32_t>(maxUsedWidth);
    *outAtlasHeight = static_cast<int32_t>(totalHeight);
    *outRowStrideBytes = static_cast<int32_t>(rowStride);
    *outTotalBytes = totalBytes;
    return true;
}

inline AtlasPlan makeBaselinePlan(
        int32_t frameWidth,
        int32_t frameHeight,
        int64_t baselineBytes,
        FallbackReason reason,
        int32_t rowAlignment) {
    AtlasPlan plan;
    plan.mode = CaptureMode::FullBaselineRgba;
    plan.fallbackReason = reason;
    plan.frameWidth = frameWidth;
    plan.frameHeight = frameHeight;
    plan.rowAlignment = rowAlignment;
    plan.bytes.baselineFullFrameBytes = baselineBytes;
    plan.bytes.gpuEffectiveReadbackBytes = baselineBytes;
    plan.bytes.bytesSavedPerFrame = 0;
    plan.bytes.reductionFactor = 1.0;
    plan.bytes.isMeasuredLatency = false;
    return plan;
}

}  // namespace detail

inline AtlasPlan planGpuRoiCapture(
        int32_t frameWidth,
        int32_t frameHeight,
        const std::vector<RoiRequest>& requests,
        const CaptureConsumerNeeds& needs) {
    const int32_t alignment = isValidAlignment(needs.rowAlignment) ? needs.rowAlignment : 4;
    if (frameWidth <= 0 || frameHeight <= 0) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, 0, FallbackReason::InvalidFrameDimensions, alignment);
    }

    int64_t framePixels = 0;
    int64_t baselineBytes = 0;
    if (!checkedMulInt64(frameWidth, frameHeight, &framePixels) ||
            !checkedMulInt64(framePixels, 4, &baselineBytes)) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, 0, FallbackReason::IntegerOverflow, alignment);
    }

    if (!needs.enabled) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::DisabledByDefault, alignment);
    }
    if (needs.forceBaseline) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::ForcedBaseline, alignment);
    }
    if (needs.requiresScreenshot) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::ScreenshotRequiresFullFrame, alignment);
    }
    if (needs.requiresFullFrameMetadata) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::MetadataRequiresFullFrame, alignment);
    }
    if (needs.requiresOcr) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::OcrRequiresFullFrame, alignment);
    }
    if (!needs.gpuCapable) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::GpuCapabilityUnavailable, alignment);
    }

    std::vector<RoiRequest> rgbaReqs;
    std::vector<RoiRequest> lumaReqs;
    int64_t totalRequestedPixels = 0;

    for (const auto& raw : requests) {
        RoiRequest clamped;
        if (!clampRoiToFrame(raw, frameWidth, frameHeight, &clamped)) continue;
        int64_t roiPixels = 0;
        if (!checkedMulInt64(clamped.width, clamped.height, &roiPixels) ||
                totalRequestedPixels > std::numeric_limits<int64_t>::max() - roiPixels) {
            return detail::makeBaselinePlan(
                    frameWidth, frameHeight, baselineBytes, FallbackReason::IntegerOverflow, alignment);
        }
        totalRequestedPixels += roiPixels;
        if (clamped.format == RoiPixelFormat::Rgba8888) {
            rgbaReqs.push_back(clamped);
        } else {
            lumaReqs.push_back(clamped);
        }
    }

    if (rgbaReqs.empty() && lumaReqs.empty()) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::NoValidRois, alignment);
    }

    if (static_cast<double>(totalRequestedPixels) >
            static_cast<double>(framePixels) * needs.maxCoverageFraction) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::CoverageExceedsThreshold, alignment);
    }

    AtlasPlan plan;
    plan.frameWidth = frameWidth;
    plan.frameHeight = frameHeight;
    plan.rowAlignment = alignment;

    int64_t rgbaBytes = 0;
    int64_t lumaBytes = 0;
    FallbackReason failReason = FallbackReason::None;

    if (!detail::shelfPack(
            rgbaReqs, RoiPixelFormat::Rgba8888, needs.maxTextureSize, alignment,
            &plan.rgbaSlots, &plan.rgbaAtlasWidth, &plan.rgbaAtlasHeight,
            &plan.rgbaRowStrideBytes, &rgbaBytes, &failReason)) {
        return detail::makeBaselinePlan(frameWidth, frameHeight, baselineBytes, failReason, alignment);
    }
    if (!detail::shelfPack(
            lumaReqs, RoiPixelFormat::Luma8, needs.maxTextureSize, alignment,
            &plan.lumaSlots, &plan.lumaAtlasWidth, &plan.lumaAtlasHeight,
            &plan.lumaRowStrideBytes, &lumaBytes, &failReason)) {
        return detail::makeBaselinePlan(frameWidth, frameHeight, baselineBytes, failReason, alignment);
    }

    if (rgbaBytes > std::numeric_limits<int64_t>::max() - lumaBytes) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::IntegerOverflow, alignment);
    }
    const int64_t readbackBytes = rgbaBytes + lumaBytes;
    const int64_t escalationBytes = std::max<int64_t>(0, needs.escalationCandidateBytes);
    if (readbackBytes > std::numeric_limits<int64_t>::max() - escalationBytes) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::IntegerOverflow, alignment);
    }
    const int64_t effectiveBytes = readbackBytes + escalationBytes;

    if (static_cast<double>(effectiveBytes) >=
            static_cast<double>(baselineBytes) * needs.maxByteRatio) {
        return detail::makeBaselinePlan(
                frameWidth, frameHeight, baselineBytes, FallbackReason::ByteSavingsBelowThreshold, alignment);
    }

    if (!plan.rgbaSlots.empty() && !plan.lumaSlots.empty()) {
        plan.mode = CaptureMode::GpuRoiAtlasMixed;
    } else if (!plan.rgbaSlots.empty()) {
        plan.mode = CaptureMode::GpuRoiAtlasRgba;
    } else {
        plan.mode = CaptureMode::GpuRoiAtlasLuma;
    }
    plan.fallbackReason = FallbackReason::None;
    plan.bytes.baselineFullFrameBytes = baselineBytes;
    plan.bytes.gpuRgbaAtlasBytes = rgbaBytes;
    plan.bytes.gpuLumaAtlasBytes = lumaBytes;
    plan.bytes.gpuTotalReadbackBytes = readbackBytes;
    plan.bytes.gpuEscalationCandidateBytes = escalationBytes;
    plan.bytes.gpuEffectiveReadbackBytes = effectiveBytes;
    plan.bytes.bytesSavedPerFrame = baselineBytes - effectiveBytes;
    plan.bytes.reductionFactor = effectiveBytes > 0
            ? static_cast<double>(baselineBytes) / static_cast<double>(effectiveBytes)
            : 1.0;
    plan.bytes.isMeasuredLatency = false;
    return plan;
}

inline const char* fallbackReasonName(FallbackReason reason) {
    switch (reason) {
        case FallbackReason::None: return "NONE";
        case FallbackReason::DisabledByDefault: return "DISABLED_BY_DEFAULT";
        case FallbackReason::ApiLevelUnsupported: return "API_LEVEL_UNSUPPORTED";
        case FallbackReason::GpuCapabilityUnavailable: return "GPU_CAPABILITY_UNAVAILABLE";
        case FallbackReason::ScreenshotRequiresFullFrame: return "SCREENSHOT_REQUIRES_FULL_FRAME";
        case FallbackReason::MetadataRequiresFullFrame: return "METADATA_REQUIRES_FULL_FRAME";
        case FallbackReason::OcrRequiresFullFrame: return "OCR_REQUIRES_FULL_FRAME";
        case FallbackReason::ForcedBaseline: return "FORCED_BASELINE";
        case FallbackReason::NoValidRois: return "NO_VALID_ROIS";
        case FallbackReason::CoverageExceedsThreshold: return "COVERAGE_EXCEEDS_THRESHOLD";
        case FallbackReason::AtlasExceedsMaxTextureSize: return "ATLAS_EXCEEDS_MAX_TEXTURE_SIZE";
        case FallbackReason::ByteSavingsBelowThreshold: return "BYTE_SAVINGS_BELOW_THRESHOLD";
        case FallbackReason::IntegerOverflow: return "INTEGER_OVERFLOW";
        case FallbackReason::InvalidFrameDimensions: return "INVALID_FRAME_DIMENSIONS";
    }
    return "UNKNOWN";
}

}  // namespace macrion::display::gpu_roi

#endif  // MACRION_GPU_ROI_CAPTURE_PLAN_HPP
