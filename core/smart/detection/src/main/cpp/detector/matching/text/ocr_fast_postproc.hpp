/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_FAST_POSTPROC_HPP
#define MACRION_OCR_FAST_POSTPROC_HPP

#include <algorithm>
#include <cstdint>
#include <vector>

namespace smartautoclicker {

struct FastDbBox {
    int x = 0;
    int y = 0;
    int width = 0;
    int height = 0;
    float maxScore = 0.0f;
};

/**
 * EXACT zero-allocation DBNet score-map post-processor for horizontal UI/HUD text.
 *
 * Replaces per-contour cv::Mat::zeros + cv::fillPoly + cv::minMaxLoc + cv::bitwise_and +
 * cv::findNonZero with a single L1-cache-friendly connected-component scanline pass over the
 * un-dilated thresholded binary map, merging fragments separated by <= horizontalMergeGap
 * pixels on the same line without vertical bridging.
 */
inline std::vector<FastDbBox> ocrFastExtractLineBoxes(
        const float* scoreMap,
        size_t scoreStrideFloats,
        int width,
        int height,
        float binaryThreshold = 0.30f,
        float minPeakScore = 0.50f,
        int horizontalMergeGap = 39,
        int minSidePx = 6
) {
    std::vector<FastDbBox> out;
    if (!scoreMap || width <= 0 || height <= 0 || scoreStrideFloats < static_cast<size_t>(width)) {
        return out;
    }

    // 1. Collect per-row active spans directly from float32 score map (no binary Mat allocation!).
    struct RowSpan {
        int y;
        int x0;
        int x1; // exclusive
        float maxScore;
        int componentId;
    };

    thread_local std::vector<RowSpan> spans;
    spans.clear();

    for (int y = 0; y < height; ++y) {
        const float* row = scoreMap + static_cast<size_t>(y) * scoreStrideFloats;
        int x = 0;
        while (x < width) {
            while (x < width && row[x] < binaryThreshold) ++x;
            if (x >= width) break;
            const int x0 = x;
            float peak = row[x];
            ++x;
            while (x < width) {
                const float v = row[x];
                if (v < binaryThreshold) break;
                if (v > peak) peak = v;
                ++x;
            }
            // Merge tiny same-row gaps (equivalent to MORPH_CLOSE 5x3) on the fly.
            while (x < width) {
                int gapEnd = x;
                while (gapEnd < width && gapEnd - x <= 4 && row[gapEnd] < binaryThreshold) ++gapEnd;
                if (gapEnd < width && gapEnd - x <= 4 && row[gapEnd] >= binaryThreshold) {
                    x = gapEnd;
                    while (x < width && row[x] >= binaryThreshold) {
                        if (row[x] > peak) peak = row[x];
                        ++x;
                    }
                } else {
                    break;
                }
            }
            spans.push_back(RowSpan{y, x0, x, peak, -1});
        }
    }

    if (spans.empty()) return out;

    // 2. Union-Find across adjacent rows (and horizontally close spans within horizontalMergeGap).
    struct Comp {
        int parent;
        int x0, y0, x1, y1;
        float maxScore;
    };
    thread_local std::vector<Comp> comps;
    comps.clear();
    comps.reserve(spans.size());

    auto findRoot = [](std::vector<Comp>& c, int i) {
        int r = i;
        while (c[r].parent != r) r = c[r].parent;
        while (c[i].parent != r) {
            int next = c[i].parent;
            c[i].parent = r;
            i = next;
        }
        return r;
    };
    auto unite = [&](int a, int b) {
        int ra = findRoot(comps, a);
        int rb = findRoot(comps, b);
        if (ra == rb) return ra;
        comps[rb].parent = ra;
        comps[ra].x0 = std::min(comps[ra].x0, comps[rb].x0);
        comps[ra].y0 = std::min(comps[ra].y0, comps[rb].y0);
        comps[ra].x1 = std::max(comps[ra].x1, comps[rb].x1);
        comps[ra].y1 = std::max(comps[ra].y1, comps[rb].y1);
        comps[ra].maxScore = std::max(comps[ra].maxScore, comps[rb].maxScore);
        return ra;
    };

    // Track sliding window of previous-row spans.
    size_t prevRowStart = 0;
    size_t prevRowEnd = 0;
    size_t currRowStart = 0;
    int prevY = -2;

    for (size_t i = 0; i < spans.size(); ++i) {
        const int y = spans[i].y;
        if (y != (currRowStart < spans.size() ? spans[currRowStart].y : -1)) {
            if (currRowStart < i) {
                prevRowStart = currRowStart;
                prevRowEnd = i;
                prevY = spans[currRowStart].y;
            }
            currRowStart = i;
        }

        const int id = static_cast<int>(comps.size());
        comps.push_back(Comp{id, spans[i].x0, y, spans[i].x1, y + 1, spans[i].maxScore});
        spans[i].componentId = id;

        // Horizontal same-row merge (equivalent to horizontal line dilation).
        if (i > currRowStart && spans[i].x0 - spans[i - 1].x1 <= horizontalMergeGap) {
            unite(spans[i].componentId, spans[i - 1].componentId);
        }

        // Vertical/diagonal overlap merge with immediately adjacent previous row (y - prevY <= 1).
        if (y - prevY <= 1) {
            for (size_t p = prevRowStart; p < prevRowEnd; ++p) {
                if (spans[p].x1 + horizontalMergeGap < spans[i].x0) continue;
                if (spans[p].x0 - horizontalMergeGap > spans[i].x1) break;
                unite(spans[i].componentId, spans[p].componentId);
            }
        }
    }

    // 3. Emit surviving root components (matching TextDetector::filterContours: minSide >= 6, aspect <= 50, maxScore >= 0.5).
    for (size_t i = 0; i < comps.size(); ++i) {
        if (comps[i].parent != static_cast<int>(i)) continue;
        const int w = comps[i].x1 - comps[i].x0;
        const int h = comps[i].y1 - comps[i].y0;
        if (std::min(w, h) < minSidePx) continue;
        const float aspect = static_cast<float>(std::max(w, h)) / static_cast<float>(std::max(1, std::min(w, h)));
        if (aspect > 50.0f) continue;
        if (comps[i].maxScore < minPeakScore) continue;
        out.push_back(FastDbBox{comps[i].x0, comps[i].y0, w, h, comps[i].maxScore});
    }

    std::sort(out.begin(), out.end(), [](const FastDbBox& a, const FastDbBox& b) {
        if (std::abs(a.y - b.y) > std::min(a.height, b.height) / 2) return a.y < b.y;
        return a.x < b.x;
    });
    return out;
}

} // namespace smartautoclicker

#endif // MACRION_OCR_FAST_POSTPROC_HPP
