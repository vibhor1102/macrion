#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <limits>
#include <vector>

#include "../../main/cpp/gpu_roi_capture_plan.hpp"

using namespace macrion::display::gpu_roi;

namespace {

void testDefaultOffAndSafetyFallbacks() {
    const std::vector<RoiRequest> rois = {
            {1, 40, 80, 200, 100, RoiPixelFormat::Luma8, false, false},
    };

    // Default-off must always fall back to baseline full RGBA.
    CaptureConsumerNeeds needs;
    auto plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::DisabledByDefault);
    assert(!plan.bytes.isMeasuredLatency);

    // Enabled but GPU not capable -> fallback.
    needs.enabled = true;
    needs.gpuCapable = false;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::GpuCapabilityUnavailable);

    // Screenshot, OCR, metadata, forceBaseline -> immediate fallback.
    needs.gpuCapable = true;
    needs.requiresScreenshot = true;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::ScreenshotRequiresFullFrame);

    needs.requiresScreenshot = false;
    needs.requiresFullFrameMetadata = true;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::MetadataRequiresFullFrame);

    needs.requiresFullFrameMetadata = false;
    needs.requiresOcr = true;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::OcrRequiresFullFrame);

    needs.requiresOcr = false;
    needs.forceBaseline = true;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::ForcedBaseline);

    // Invalid frame dimensions -> fallback without overflow.
    needs.forceBaseline = false;
    plan = planGpuRoiCapture(0, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::InvalidFrameDimensions);

    // Empty / out-of-bounds ROIs -> fallback.
    plan = planGpuRoiCapture(1080, 2400, {{1, 5000, 5000, 100, 100, RoiPixelFormat::Luma8}}, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::NoValidRois);

    // High coverage -> fallback.
    plan = planGpuRoiCapture(1080, 2400, {{1, 0, 0, 900, 2000, RoiPixelFormat::Luma8}}, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::CoverageExceedsThreshold);

    // Exceeds maxTextureSize -> fallback.
    needs.maxTextureSize = 128;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::AtlasExceedsMaxTextureSize);

    // Byte ratio >= maxByteRatio (including escalation bytes) -> fallback.
    needs.maxTextureSize = 4096;
    needs.escalationCandidateBytes = 1080LL * 2400LL * 4LL;
    plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::ByteSavingsBelowThreshold);

    // Overflow guard on huge dimensions.
    needs.escalationCandidateBytes = 0;
    plan = planGpuRoiCapture(
            std::numeric_limits<int32_t>::max(),
            std::numeric_limits<int32_t>::max(),
            rois,
            needs);
    assert(plan.mode == CaptureMode::FullBaselineRgba);
    assert(plan.fallbackReason == FallbackReason::IntegerOverflow);
}

void testAlphaAndColorNeverDropped() {
    CaptureConsumerNeeds needs;
    needs.enabled = true;
    needs.gpuCapable = true;

    const std::vector<RoiRequest> rois = {
            {1, 10, 20, 100, 50, RoiPixelFormat::Luma8, true, false},   // alpha required -> upgraded to RGBA
            {2, 200, 20, 80, 40, RoiPixelFormat::Luma8, false, true},   // color/HSV required -> upgraded to RGBA
            {3, 400, 20, 120, 60, RoiPixelFormat::Luma8, false, false}, // pure luma allowed
    };
    const auto plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::GpuRoiAtlasMixed);
    assert(plan.rgbaSlots.size() == 2);
    assert(plan.lumaSlots.size() == 1);
    assert(plan.lumaSlots[0].id == 3);
}

void testPackingAlignmentAndCoordinateRoundTrip() {
    CaptureConsumerNeeds needs;
    needs.enabled = true;
    needs.gpuCapable = true;
    needs.rowAlignment = 4;

    const std::vector<RoiRequest> rois = {
            {10, -5, 10, 20, 15, RoiPixelFormat::Luma8, false, false},   // clamped to x=0, w=15
            {11, 1070, 2390, 50, 50, RoiPixelFormat::Luma8, false, false}, // clamped to (1070,2390,10,10)
            {12, 50, 100, 17, 13, RoiPixelFormat::Rgba8888, false, false},
    };
    const auto plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(plan.mode == CaptureMode::GpuRoiAtlasMixed);
    // Luma width = 15 + 10 = 25 -> aligned to 4 -> rowStride = 28
    assert(plan.lumaAtlasWidth == 25);
    assert(plan.lumaRowStrideBytes == 28);
    // RGBA width = 17 -> 17*4 = 68 (already 4-byte aligned)
    assert(plan.rgbaAtlasWidth == 17);
    assert(plan.rgbaRowStrideBytes == 68);

    for (const auto& slot : plan.lumaSlots) {
        for (int ly = 0; ly < slot.height; ++ly) {
            for (int lx = 0; lx < slot.width; ++lx) {
                const Point2i sp = mapAtlasPointToScreen(slot, lx, ly);
                Point2i back{};
                assert(mapScreenPointToAtlas(slot, sp.x, sp.y, &back));
                assert(back.x == slot.dstX + lx);
                assert(back.y == slot.dstY + ly);
            }
        }
        Point2i outside{};
        assert(!mapScreenPointToAtlas(slot, slot.srcX - 1, slot.srcY, &outside));
        assert(!mapScreenPointToAtlas(slot, slot.srcX + slot.width, slot.srcY, &outside));
    }

    // Odd alignment = 8 check
    needs.rowAlignment = 8;
    const auto p8 = planGpuRoiCapture(
            1080, 2400, {{1, 0, 0, 13, 7, RoiPixelFormat::Luma8}}, needs);
    assert(p8.lumaAtlasWidth == 13);
    assert(p8.lumaRowStrideBytes == 16);
    assert(p8.bytes.gpuLumaAtlasBytes == 16 * 7);
}

void testExactOpenCvLumaFormula() {
    // Exact identity on grayscale inputs R == G == B.
    for (int v = 0; v <= 255; ++v) {
        assert(rgbaToLumaExactOpenCv(
                static_cast<uint8_t>(v), static_cast<uint8_t>(v), static_cast<uint8_t>(v)) == v);
    }
    // Check across a dense grid against floating-point BT.601 within <= 1 LSB rounding.
    for (int r = 0; r <= 255; r += 17) {
        for (int g = 0; g <= 255; g += 17) {
            for (int b = 0; b <= 255; b += 17) {
                const uint8_t y = rgbaToLumaExactOpenCv(
                        static_cast<uint8_t>(r), static_cast<uint8_t>(g), static_cast<uint8_t>(b));
                const double ref = 0.299 * r + 0.587 * g + 0.114 * b;
                assert(std::abs(static_cast<double>(y) - ref) <= 0.6);
            }
        }
    }
}

void printByteModelRow(
        const char* name,
        const std::vector<RoiRequest>& rois,
        int64_t escalationBytes) {
    CaptureConsumerNeeds needs;
    needs.enabled = true;
    needs.gpuCapable = true;
    needs.escalationCandidateBytes = escalationBytes;
    const auto plan = planGpuRoiCapture(1080, 2400, rois, needs);
    assert(!plan.bytes.isMeasuredLatency);
    std::printf("  %-34s baseline=%8.2f KiB  readback=%7.2f KiB  effective=%7.2f KiB  reduction=%.1fx\n",
            name,
            plan.bytes.baselineFullFrameBytes / 1024.0,
            plan.bytes.gpuTotalReadbackBytes / 1024.0,
            plan.bytes.gpuEffectiveReadbackBytes / 1024.0,
            plan.bytes.reductionFactor);
}

}  // namespace

int main() {
    testDefaultOffAndSafetyFallbacks();
    testAlphaAndColorNeverDropped();
    testPackingAlignmentAndCoordinateRoundTrip();
    testExactOpenCvLumaFormula();

    std::puts("gpu_roi_capture_plan_tests: ALL ASSERTIONS PASSED");
    std::puts("Analytical byte-transfer model at 1080x2400 RGBA (NOT measured GPU latency):");
    printByteModelRow(
            "3 HUD ROIs (luma only)",
            {
                    {1, 40, 80, 220, 96, RoiPixelFormat::Luma8},
                    {2, 820, 80, 220, 96, RoiPixelFormat::Luma8},
                    {3, 360, 2120, 360, 120, RoiPixelFormat::Luma8},
            },
            0);
    printByteModelRow(
            "3 HUD ROIs (luma + 64x64 HSV)",
            {
                    {1, 40, 80, 220, 96, RoiPixelFormat::Luma8},
                    {2, 820, 80, 220, 96, RoiPixelFormat::Luma8},
                    {3, 360, 2120, 360, 120, RoiPixelFormat::Luma8},
            },
            64 * 64 * 4);
    printByteModelRow(
            "3 HUD ROIs (mixed 2 luma + 1 RGBA)",
            {
                    {1, 40, 80, 220, 96, RoiPixelFormat::Luma8},
                    {2, 820, 80, 220, 96, RoiPixelFormat::Rgba8888, false, true},
                    {3, 360, 2120, 360, 120, RoiPixelFormat::Luma8},
            },
            0);
    printByteModelRow(
            "Single 400x300 ROI (RGBA)",
            {{1, 300, 900, 400, 300, RoiPixelFormat::Rgba8888, true, true}},
            0);
    printByteModelRow(
            "Single 400x300 ROI (Luma)",
            {{1, 300, 900, 400, 300, RoiPixelFormat::Luma8}},
            0);
    return 0;
}
