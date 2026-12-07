/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_DB_CROP_HPP
#define MACRION_PADDLE_DB_CROP_HPP

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <stdexcept>
#include <vector>

namespace smartautoclicker {

/** Paddle DB expands its minimum-area rectangle by area * 1.5 / perimeter. */
inline double paddleDbUnclipDistance(double width, double height) {
    if (!std::isfinite(width) || !std::isfinite(height) || width <= 0 || height <= 0) return 0;
    const double smaller = std::min(width, height);
    const double larger = std::max(width, height);
    // This is the rectangle's area/perimeter formula, without multiplying its sides.
    return smaller * (1.5 / (2.0 * (1.0 + smaller / larger)));
}

/** Expand an axis-aligned crop, retaining tiny-text margins and clamping to content. */
template<typename Box>
Box paddleDbExpandedCrop(const Box& box, int contentWidth, int contentHeight,
                         double detectedWidth, double detectedHeight) {
    if (contentWidth <= 0 || contentHeight <= 0) {
        throw std::invalid_argument("OCR crop content dimensions must be positive");
    }
    if (box.width <= 0 || box.height <= 0) return Box{0, 0, 0, 0};
    const double limit = std::max(contentWidth, contentHeight);
    const double unclip = paddleDbUnclipDistance(detectedWidth, detectedHeight);
    const double strokeAxis = std::min(detectedWidth, detectedHeight);
    const int64_t distance = static_cast<int64_t>(std::ceil(std::min(unclip, limit)));
    // Give the reading axis (~1 character width) extra horizontal slack for thin
    // leading/trailing punctuation like '-', '+', or serifs without bloating vertical row height.
    const int64_t readingMargin = static_cast<int64_t>(std::ceil(std::min(strokeAxis * 1.5, limit)));
    const bool isHorizontal = box.width >= box.height;
    const int64_t marginX = isHorizontal ? std::max<int64_t>(12, std::max(distance, readingMargin))
                                         : std::max<int64_t>(4, distance);
    const int64_t marginY = isHorizontal ? std::max<int64_t>(8, distance)
                                         : std::max<int64_t>(12, std::max(distance, readingMargin));
    const int64_t left = std::clamp<int64_t>(static_cast<int64_t>(box.x) - marginX, 0, contentWidth);
    const int64_t top = std::clamp<int64_t>(static_cast<int64_t>(box.y) - marginY, 0, contentHeight);
    const int64_t right = std::clamp<int64_t>(static_cast<int64_t>(box.x) + box.width + marginX, 0, contentWidth);
    const int64_t bottom = std::clamp<int64_t>(static_cast<int64_t>(box.y) + box.height + marginY, 0, contentHeight);
    return Box{static_cast<int>(left), static_cast<int>(top),
               static_cast<int>(std::max<int64_t>(0, right - left)),
               static_cast<int>(std::max<int64_t>(0, bottom - top))};
}

/** Keep horizontal unclip padding from capturing strokes of a neighboring word. */
template<typename Box>
std::vector<Box> paddleDbSeparateNeighborCrops(const std::vector<Box>& raw,
                                              const std::vector<Box>& expanded) {
    if (raw.size() != expanded.size()) {
        throw std::invalid_argument("OCR raw boxes and expanded crops must correspond");
    }
    auto crops = expanded;
    for (size_t first = 0; first < raw.size(); ++first) {
        for (size_t second = first + 1; second < raw.size(); ++second) {
            const size_t leftIndex = raw[first].x <= raw[second].x ? first : second;
            const size_t rightIndex = leftIndex == first ? second : first;
            const auto& left = raw[leftIndex];
            const auto& right = raw[rightIndex];
            // Vertical, empty, and overlapping/nested detector regions have no
            // reliable horizontal word gap. Keep their original expanded crops.
            if (left.width <= left.height || right.width <= right.height ||
                left.height <= 0 || right.height <= 0) continue;
            const int64_t shortHeight = std::min(left.height, right.height);
            const int64_t overlap = std::min(static_cast<int64_t>(left.y) + left.height,
                                             static_cast<int64_t>(right.y) + right.height) -
                                    std::max(left.y, right.y);
            const int64_t centerDistance = std::abs(2LL * left.y + left.height -
                                                    (2LL * right.y + right.height));
            if (std::max(left.height, right.height) > 2 * shortHeight ||
                overlap * 5 < shortHeight * 3 || centerDistance * 3 > shortHeight * 2) continue;
            const int64_t rawRight = static_cast<int64_t>(left.x) + left.width;
            const int64_t gap = static_cast<int64_t>(right.x) - rawRight;
            if (gap < 0 || gap > shortHeight) continue;
            const int64_t boundary = rawRight + gap / 2;
            auto& leftCrop = crops[leftIndex];
            auto& rightCrop = crops[rightIndex];
            if (leftCrop.width <= 0 || rightCrop.width <= 0) continue;
            const int64_t leftRight = static_cast<int64_t>(leftCrop.x) + leftCrop.width;
            const int64_t rightRight = static_cast<int64_t>(rightCrop.x) + rightCrop.width;
            // Updates only narrow existing horizontal padding. Applying multiple
            // neighbor constraints cannot widen a crop or change its vertical span.
            const int64_t end = std::clamp<int64_t>(boundary, leftCrop.x, leftRight);
            const int64_t start = std::clamp<int64_t>(boundary, rightCrop.x, rightRight);
            leftCrop.width = static_cast<int>(end - leftCrop.x);
            rightCrop.x = static_cast<int>(start);
            rightCrop.width = static_cast<int>(rightRight - start);
        }
        for (size_t second = first + 1; second < raw.size(); ++second) {
            const size_t topIndex = raw[first].y <= raw[second].y ? first : second;
            const size_t bottomIndex = topIndex == first ? second : first;
            const auto& top = raw[topIndex];
            const auto& bottom = raw[bottomIndex];
            if (top.width <= 0 || top.height <= 0 || bottom.width <= 0 || bottom.height <= 0) continue;
            const int64_t rawBottom = static_cast<int64_t>(top.y) + top.height;
            const int64_t gapY = static_cast<int64_t>(bottom.y) - rawBottom;
            if (gapY < 0 || gapY > std::max(expanded[topIndex].height, expanded[bottomIndex].height)) continue;
            const int64_t overlapX = std::min(static_cast<int64_t>(top.x) + top.width,
                                              static_cast<int64_t>(bottom.x) + bottom.width) -
                                     std::max(top.x, bottom.x);
            if (overlapX <= 0) continue;
            const int64_t boundaryY = rawBottom + gapY / 2;
            auto& topCrop = crops[topIndex];
            auto& bottomCrop = crops[bottomIndex];
            if (topCrop.height <= 0 || bottomCrop.height <= 0) continue;
            const int64_t topBottom = static_cast<int64_t>(topCrop.y) + topCrop.height;
            const int64_t botBottom = static_cast<int64_t>(bottomCrop.y) + bottomCrop.height;
            const int64_t endY = std::clamp<int64_t>(boundaryY, topCrop.y, topBottom);
            const int64_t startY = std::clamp<int64_t>(boundaryY, bottomCrop.y, botBottom);
            topCrop.height = static_cast<int>(endY - topCrop.y);
            bottomCrop.y = static_cast<int>(startY);
            bottomCrop.height = static_cast<int>(botBottom - startY);
        }
    }
    return crops;
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_DB_CROP_HPP
