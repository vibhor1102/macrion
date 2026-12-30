/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_DBNET_ATLAS_HPP
#define MACRION_OCR_DBNET_ATLAS_HPP

#include <algorithm>
#include <cstdint>
#include <vector>

#include "detection/paddle_db_input.hpp"
#include "ocr_direct_plane.hpp"
#include "ocr_fast_postproc.hpp"

namespace smartautoclicker {

/**
 * OPT-IN APPROXIMATE: Dynamic Multi-ROI DBNet Atlas Shelf Packer.
 *
 * Motivation:
 *   Baseline TextMatcher runs det.ncnn (1.16 MB MobileNetV3 + RSEFPN) once per ROI.
 *   For a 10-ROI HUD frame, that is 10 separate detector forward passes.
 *   This packer places multiple dirty ROIs into a single stride-32 canvas (up to 960x960)
 *   separated by generous background-matched gutters (>= 16px), enabling 1 DBNet forward pass
 *   for an entire frame's dirty ROIs.
 *
 * Honesty / Safety:
 *   det.ncnn contains Squeeze-and-Excite (gap_59..gap_66) global average pooling layers,
 *   so packing ROIs together is NOT mathematically identical to isolated single-ROI inference.
 *   Therefore this path is STRICTLY OPT-IN and includes conservative fallback flags:
 *   any ROI whose detected box touches/approaches a gutter or has an ambiguous peak score
 *   in [0.30, 0.55] is flagged for isolated standalone DBNet fallback.
 */

struct AtlasRoiRequest {
    int roiIndex = -1;
    int width = 0;
    int height = 0;
    float padR = -1.0f; // normalized [-1, 1] edge-matched background color
    float padG = -1.0f;
    float padB = -1.0f;
};

struct AtlasPlacement {
    int roiIndex = -1;
    int atlasX = 0;   // inner content X inside atlas canvas
    int atlasY = 0;   // inner content Y inside atlas canvas
    int scaledW = 0;  // inner content width inside atlas canvas
    int scaledH = 0;  // inner content height inside atlas canvas
    int origW = 0;
    int origH = 0;
    float scaleX = 1.0f; // origW / scaledW
    float scaleY = 1.0f; // origH / scaledH
    int gutterPx = 16;
};

struct AtlasBatch {
    int canvasWidth = 0;
    int canvasHeight = 0;
    std::vector<AtlasPlacement> placements;
};

struct AtlasRoiBoxes {
    int roiIndex = -1;
    bool needsIsolatedFallback = false;
    std::vector<FastDbBox> boxes; // mapped back to original ROI coordinates
};

inline int roundUpStride32(int v) noexcept {
    return (v + PADDLE_DB_INPUT_STRIDE - 1) / PADDLE_DB_INPUT_STRIDE * PADDLE_DB_INPUT_STRIDE;
}

/**
 * Shelf-pack dirty ROIs into the fewest possible stride-32 atlas canvases (max 960x960).
 * Large ROIs (> maxPackableSide) are placed alone in their own batch to preserve detail.
 */
inline std::vector<AtlasBatch> ocrPlanDbNetAtlases(
        const std::vector<AtlasRoiRequest>& requests,
        int gutterPx = 16,
        int maxCanvasSide = PADDLE_DB_MAX_SIDE,
        int maxPackableSide = 480
) {
    std::vector<AtlasBatch> batches;
    if (requests.empty()) return batches;

    // Sort indices by height descending for tight shelf packing.
    std::vector<size_t> order(requests.size());
    for (size_t i = 0; i < requests.size(); ++i) order[i] = i;
    std::stable_sort(order.begin(), order.end(), [&](size_t a, size_t b) {
        return requests[a].height > requests[b].height;
    });

    AtlasBatch current;
    int cursorX = gutterPx;
    int cursorY = gutterPx;
    int shelfH = 0;
    int maxUsedX = 0;
    int maxUsedY = 0;

    auto flushCurrent = [&]() {
        if (current.placements.empty()) return;
        current.canvasWidth = std::min(maxCanvasSide, roundUpStride32(std::max(32, maxUsedX + gutterPx)));
        current.canvasHeight = std::min(maxCanvasSide, roundUpStride32(std::max(32, maxUsedY + gutterPx)));
        batches.push_back(std::move(current));
        current = AtlasBatch{};
        cursorX = gutterPx;
        cursorY = gutterPx;
        shelfH = 0;
        maxUsedX = 0;
        maxUsedY = 0;
    };

    for (size_t idx : order) {
        const auto& req = requests[idx];
        if (req.width <= 0 || req.height <= 0) continue;

        // Oversized ROI -> isolate in its own batch with standard DBNet sizing.
        if (std::max(req.width, req.height) > maxPackableSide) {
            const auto sz = paddleDbInputSize(req.width, req.height);
            AtlasBatch solo;
            solo.canvasWidth = sz.paddedWidth;
            solo.canvasHeight = sz.paddedHeight;
            const int cx = (sz.paddedWidth - sz.width) / 2;
            const int cy = (sz.paddedHeight - sz.height) / 2;
            solo.placements.push_back(AtlasPlacement{
                req.roiIndex, cx, cy, sz.width, sz.height, req.width, req.height,
                static_cast<float>(req.width) / static_cast<float>(sz.width),
                static_cast<float>(req.height) / static_cast<float>(sz.height),
                0
            });
            batches.push_back(std::move(solo));
            continue;
        }

        const int w = req.width;
        const int h = req.height;

        // Wrap to next shelf if horizontal space runs out.
        if (cursorX + w + gutterPx > maxCanvasSide && cursorX > gutterPx) {
            cursorX = gutterPx;
            cursorY += shelfH + gutterPx;
            shelfH = 0;
        }

        // Flush atlas if vertical space runs out.
        if (cursorY + h + gutterPx > maxCanvasSide) {
            flushCurrent();
        }

        current.placements.push_back(AtlasPlacement{
            req.roiIndex, cursorX, cursorY, w, h, w, h, 1.0f, 1.0f, gutterPx
        });
        cursorX += w + gutterPx;
        shelfH = std::max(shelfH, h);
        maxUsedX = std::max(maxUsedX, cursorX - gutterPx);
        maxUsedY = std::max(maxUsedY, cursorY + shelfH);
    }

    flushCurrent();
    return batches;
}

/**
 * Demultiplex an atlas score map strictly back into per-ROI boxes with gutter bleed checks.
 * Any ROI with a box touching the gutter border or an ambiguous peak score is marked
 * needsIsolatedFallback = true.
 */
inline std::vector<AtlasRoiBoxes> ocrDemuxAtlasScoreMap(
        const AtlasBatch& batch,
        const float* scoreMap,
        size_t scoreStrideFloats,
        float binaryThreshold = 0.30f,
        float minPeakScore = 0.50f,
        float ambiguousPeakCeiling = 0.58f,
        int gutterGuardPx = 2
) {
    std::vector<AtlasRoiBoxes> out;
    out.reserve(batch.placements.size());

    for (const auto& p : batch.placements) {
        AtlasRoiBoxes rb;
        rb.roiIndex = p.roiIndex;

        const float* roiScore = scoreMap +
                                static_cast<size_t>(p.atlasY) * scoreStrideFloats +
                                static_cast<size_t>(p.atlasX);

        // Check gutter perimeter ring for cross-ROI bleed (only for packed multi-ROI batches).
        if (batch.placements.size() > 1 && p.gutterPx >= gutterGuardPx) {
            bool bleed = false;
            const int xStart = std::max(0, p.atlasX - gutterGuardPx);
            const int xEnd = std::min(batch.canvasWidth, p.atlasX + p.scaledW + gutterGuardPx);
            const int yTop = std::max(0, p.atlasY - gutterGuardPx);
            const int yBot = std::min(batch.canvasHeight, p.atlasY + p.scaledH + gutterGuardPx);

            // Scan the full gutter guard band (not just the outer 1-px ring) for cross-ROI bleed.
            for (int y = yTop; y < p.atlasY && !bleed; ++y) {
                const float* row = scoreMap + static_cast<size_t>(y) * scoreStrideFloats;
                for (int x = xStart; x < xEnd; ++x) {
                    if (row[x] >= binaryThreshold) { bleed = true; break; }
                }
            }
            for (int y = p.atlasY + p.scaledH; y < yBot && !bleed; ++y) {
                const float* row = scoreMap + static_cast<size_t>(y) * scoreStrideFloats;
                for (int x = xStart; x < xEnd; ++x) {
                    if (row[x] >= binaryThreshold) { bleed = true; break; }
                }
            }
            for (int y = p.atlasY; y < p.atlasY + p.scaledH && !bleed; ++y) {
                const float* row = scoreMap + static_cast<size_t>(y) * scoreStrideFloats;
                for (int x = xStart; x < p.atlasX; ++x) {
                    if (row[x] >= binaryThreshold) { bleed = true; break; }
                }
                for (int x = p.atlasX + p.scaledW; x < xEnd && !bleed; ++x) {
                    if (row[x] >= binaryThreshold) { bleed = true; break; }
                }
            }
            if (bleed) {
                rb.needsIsolatedFallback = true;
                out.push_back(std::move(rb));
                continue;
            }
        }

        auto rawBoxes = ocrFastExtractLineBoxes(
                roiScore, scoreStrideFloats, p.scaledW, p.scaledH, binaryThreshold, minPeakScore);

        for (const auto& b : rawBoxes) {
            // Near-threshold peak score -> conservatively fall back to isolated DBNet.
            if (batch.placements.size() > 1 && b.maxScore < ambiguousPeakCeiling) {
                rb.needsIsolatedFallback = true;
                rb.boxes.clear();
                break;
            }
            const int ox = std::clamp(static_cast<int>(b.x * p.scaleX), 0, p.origW - 1);
            const int oy = std::clamp(static_cast<int>(b.y * p.scaleY), 0, p.origH - 1);
            const int ow = std::clamp(static_cast<int>(std::ceil(b.width * p.scaleX)), 1, p.origW - ox);
            const int oh = std::clamp(static_cast<int>(std::ceil(b.height * p.scaleY)), 1, p.origH - oy);
            rb.boxes.push_back(FastDbBox{ox, oy, ow, oh, b.maxScore});
        }
        out.push_back(std::move(rb));
    }

    return out;
}

} // namespace smartautoclicker

#endif // MACRION_OCR_DBNET_ATLAS_HPP
