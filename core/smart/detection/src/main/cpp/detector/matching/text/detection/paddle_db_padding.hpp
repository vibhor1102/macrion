/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_DB_PADDING_HPP
#define MACRION_PADDLE_DB_PADDING_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <stdexcept>
#include <vector>

#include "paddle_db_input.hpp"

namespace smartautoclicker {

inline constexpr int PADDLE_DB_BORDER_PAD = 32;

struct PaddleDbCenteredLayout {
    int resizedWidth;
    int resizedHeight;
    int paddedWidth;
    int paddedHeight;
    int contentX;
    int contentY;
};

/**
 * Resize content within the 960 px detector cap, surround all four sides with
 * at least [borderPad] pixels, and center it inside the stride-32 canvas.
 */
inline PaddleDbCenteredLayout paddleDbCenteredInputLayout(
        int sourceWidth,
        int sourceHeight,
        int borderPad = PADDLE_DB_BORDER_PAD) {
    if (borderPad < 0) {
        throw std::invalid_argument("OCR detector border padding must be non-negative");
    }
    const PaddleDbInputSize base = paddleDbInputSize(sourceWidth, sourceHeight);
    const int minWidth = base.width + 2 * borderPad;
    const int minHeight = base.height + 2 * borderPad;
    const int paddedWidth = (minWidth + PADDLE_DB_INPUT_STRIDE - 1) /
        PADDLE_DB_INPUT_STRIDE * PADDLE_DB_INPUT_STRIDE;
    const int paddedHeight = (minHeight + PADDLE_DB_INPUT_STRIDE - 1) /
        PADDLE_DB_INPUT_STRIDE * PADDLE_DB_INPUT_STRIDE;
    const int extraWidth = paddedWidth - minWidth;
    const int extraHeight = paddedHeight - minHeight;
    return {
        base.width,
        base.height,
        paddedWidth,
        paddedHeight,
        borderPad + extraWidth / 2,
        borderPad + extraHeight / 2,
    };
}

struct RgbSample {
    uint8_t r;
    uint8_t g;
    uint8_t b;
};

struct PaddleDbEdgeColors {
    RgbSample top;
    RgbSample bottom;
    RgbSample left;
    RgbSample right;
    RgbSample fallback;
};

namespace detail {

inline uint8_t medianChannel(std::vector<uint8_t>& values) {
    if (values.empty()) return 0;
    const size_t mid = values.size() / 2;
    std::nth_element(values.begin(), values.begin() + static_cast<std::ptrdiff_t>(mid), values.end());
    return values[mid];
}

inline RgbSample dominantClusterMedianRgb(const std::vector<RgbSample>& samples) {
    if (samples.empty()) return {0, 0, 0};

    // Quantize to 16-level buckets per channel (4096 buckets max, sparse scan)
    // to isolate the primary flat background color when strokes touch the edge.
    struct BucketCount {
        uint16_t key;
        size_t count;
    };
    std::vector<BucketCount> counts;
    counts.reserve(samples.size());
    for (const auto& s : samples) {
        const uint16_t key = static_cast<uint16_t>(((s.r >> 4) << 8) | ((s.g >> 4) << 4) | (s.b >> 4));
        bool found = false;
        for (auto& entry : counts) {
            if (entry.key == key) {
                entry.count++;
                found = true;
                break;
            }
        }
        if (!found) counts.push_back({key, 1});
    }

    uint16_t bestKey = counts.front().key;
    size_t bestCount = 0;
    for (const auto& entry : counts) {
        if (entry.count > bestCount) {
            bestCount = entry.count;
            bestKey = entry.key;
        }
    }

    const int targetR = ((bestKey >> 8) & 0xF) * 16 + 8;
    const int targetG = ((bestKey >> 4) & 0xF) * 16 + 8;
    const int targetB = (bestKey & 0xF) * 16 + 8;

    std::vector<uint8_t> rs;
    std::vector<uint8_t> gs;
    std::vector<uint8_t> bs;
    rs.reserve(samples.size());
    gs.reserve(samples.size());
    bs.reserve(samples.size());

    // Keep samples within +/-24 per channel of the dominant bucket center.
    for (const auto& s : samples) {
        if (std::abs(static_cast<int>(s.r) - targetR) <= 24 &&
            std::abs(static_cast<int>(s.g) - targetG) <= 24 &&
            std::abs(static_cast<int>(s.b) - targetB) <= 24) {
            rs.push_back(s.r);
            gs.push_back(s.g);
            bs.push_back(s.b);
        }
    }

    if (rs.empty()) {
        for (const auto& s : samples) {
            rs.push_back(s.r);
            gs.push_back(s.g);
            bs.push_back(s.b);
        }
    }

    return {medianChannel(rs), medianChannel(gs), medianChannel(bs)};
}

template<typename PixelFn>
inline void collectEdgeSamples(
        int width,
        int height,
        int x0,
        int y0,
        int x1,
        int y1,
        PixelFn&& pixelAt,
        std::vector<RgbSample>& lowGradOut,
        std::vector<RgbSample>& allOut) {
    const int spanW = std::max(1, x1 - x0);
    const int spanH = std::max(1, y1 - y0);
    const int stepX = std::max(1, spanW / 32);
    const int stepY = std::max(1, spanH / 32);
    constexpr int maxGradient = 20;

    for (int y = y0; y < y1; y += stepY) {
        for (int x = x0; x < x1; x += stepX) {
            const RgbSample c = pixelAt(x, y);
            allOut.push_back(c);

            const int nx1 = std::min(width - 1, x + 1);
            const int nx2 = std::min(width - 1, x + 2);
            const int ny1 = std::min(height - 1, y + 1);
            const int ny2 = std::min(height - 1, y + 2);
            const RgbSample r1 = pixelAt(nx1, y);
            const RgbSample r2 = pixelAt(nx2, y);
            const RgbSample d1 = pixelAt(x, ny1);
            const RgbSample d2 = pixelAt(x, ny2);
            const int grad = std::max({
                std::abs(static_cast<int>(c.r) - static_cast<int>(r1.r)),
                std::abs(static_cast<int>(c.g) - static_cast<int>(r1.g)),
                std::abs(static_cast<int>(c.b) - static_cast<int>(r1.b)),
                std::abs(static_cast<int>(c.r) - static_cast<int>(r2.r)),
                std::abs(static_cast<int>(c.g) - static_cast<int>(r2.g)),
                std::abs(static_cast<int>(c.b) - static_cast<int>(r2.b)),
                std::abs(static_cast<int>(c.r) - static_cast<int>(d1.r)),
                std::abs(static_cast<int>(c.g) - static_cast<int>(d1.g)),
                std::abs(static_cast<int>(c.b) - static_cast<int>(d1.b)),
                std::abs(static_cast<int>(c.r) - static_cast<int>(d2.r)),
                std::abs(static_cast<int>(c.g) - static_cast<int>(d2.g)),
                std::abs(static_cast<int>(c.b) - static_cast<int>(d2.b)),
            });
            if (grad <= maxGradient) {
                lowGradOut.push_back(c);
            }
        }
    }
}

} // namespace detail

/**
 * Estimate background RGB colors from narrow strips strictly inside [width x height].
 * Uses low-gradient pixel medians per edge, falling back to the global perimeter median
 * if an edge is dominated by strokes or high-frequency noise.
 */
template<typename PixelFn>
inline PaddleDbEdgeColors paddleDbEstimateEdgeBackgroundColors(
        int width,
        int height,
        PixelFn&& pixelAt) {
    if (width <= 0 || height <= 0) {
        return {{0, 0, 0}, {0, 0, 0}, {0, 0, 0}, {0, 0, 0}, {0, 0, 0}};
    }

    const int stripX = std::min(4, width);
    const int stripY = std::min(4, height);

    std::vector<RgbSample> topLow, bottomLow, leftLow, rightLow;
    std::vector<RgbSample> topAll, bottomAll, leftAll, rightAll;

    detail::collectEdgeSamples(width, height, 0, 0, width, stripY, pixelAt, topLow, topAll);
    detail::collectEdgeSamples(width, height, 0, height - stripY, width, height, pixelAt, bottomLow, bottomAll);
    detail::collectEdgeSamples(width, height, 0, 0, stripX, height, pixelAt, leftLow, leftAll);
    detail::collectEdgeSamples(width, height, width - stripX, 0, width, height, pixelAt, rightLow, rightAll);

    std::vector<RgbSample> globalLow;
    globalLow.reserve(topLow.size() + bottomLow.size() + leftLow.size() + rightLow.size());
    globalLow.insert(globalLow.end(), topLow.begin(), topLow.end());
    globalLow.insert(globalLow.end(), bottomLow.begin(), bottomLow.end());
    globalLow.insert(globalLow.end(), leftLow.begin(), leftLow.end());
    globalLow.insert(globalLow.end(), rightLow.begin(), rightLow.end());

    std::vector<RgbSample> globalAll;
    if (globalLow.empty()) {
        globalAll.reserve(topAll.size() + bottomAll.size() + leftAll.size() + rightAll.size());
        globalAll.insert(globalAll.end(), topAll.begin(), topAll.end());
        globalAll.insert(globalAll.end(), bottomAll.begin(), bottomAll.end());
        globalAll.insert(globalAll.end(), leftAll.begin(), leftAll.end());
        globalAll.insert(globalAll.end(), rightAll.begin(), rightAll.end());
    }

    const RgbSample fallback = !globalLow.empty()
        ? detail::dominantClusterMedianRgb(globalLow)
        : detail::dominantClusterMedianRgb(globalAll);

    auto pickEdge = [&](const std::vector<RgbSample>& edgeLow, const std::vector<RgbSample>& edgeAll) -> RgbSample {
        // Require a reasonable fraction of low-gradient pixels on that edge before trusting per-edge fill.
        if (!edgeLow.empty() && edgeLow.size() * 4 >= edgeAll.size()) {
            return detail::dominantClusterMedianRgb(edgeLow);
        }
        return fallback;
    };

    return {
        pickEdge(topLow, topAll),
        pickEdge(bottomLow, bottomAll),
        pickEdge(leftLow, leftAll),
        pickEdge(rightLow, rightAll),
        fallback,
    };
}

struct PaddleDbRect {
    int x;
    int y;
    int width;
    int height;
};

/** Map a resized-content box outward to original ROI pixels, clamped strictly inside [originalWidth x originalHeight]. */
inline PaddleDbRect paddleDbScaleBoxOutward(
        const PaddleDbRect& contentBox,
        float scaleX,
        float scaleY,
        int originalWidth,
        int originalHeight) {
    if (contentBox.width <= 0 || contentBox.height <= 0 || originalWidth <= 0 || originalHeight <= 0) {
        return {0, 0, 0, 0};
    }
    const int left = std::clamp(static_cast<int>(std::floor(static_cast<float>(contentBox.x) * scaleX)), 0, originalWidth);
    const int top = std::clamp(static_cast<int>(std::floor(static_cast<float>(contentBox.y) * scaleY)), 0, originalHeight);
    const int right = std::clamp(static_cast<int>(std::ceil(static_cast<float>(contentBox.x + contentBox.width) * scaleX)), 0, originalWidth);
    const int bottom = std::clamp(static_cast<int>(std::ceil(static_cast<float>(contentBox.y + contentBox.height) * scaleY)), 0, originalHeight);
    return {left, top, std::max(0, right - left), std::max(0, bottom - top)};
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_DB_PADDING_HPP
