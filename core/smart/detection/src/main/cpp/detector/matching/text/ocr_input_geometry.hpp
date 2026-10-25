/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_INPUT_GEOMETRY_HPP
#define MACRION_OCR_INPUT_GEOMETRY_HPP

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>
#include <stdexcept>

namespace smartautoclicker {

struct OcrInputSize { int width; int height; };

inline OcrInputSize ocrInputSize(int width, int height, double scale) {
    if (width <= 0 || height <= 0 || !std::isfinite(scale) || scale <= 0) {
        throw std::invalid_argument("OCR scale must be positive and finite");
    }
    const double scaledWidth = std::floor(width * scale + .5);
    const double scaledHeight = std::floor(height * scale + .5);
    const int64_t budget = std::max<int64_t>(4LL * 1024 * 1024, static_cast<int64_t>(width) * height);
    if (!std::isfinite(scaledWidth) || !std::isfinite(scaledHeight) || scaledWidth < 1 || scaledHeight < 1 ||
        scaledWidth > std::numeric_limits<int>::max() || scaledHeight > std::numeric_limits<int>::max() ||
        scaledWidth * scaledHeight > budget) {
        throw std::invalid_argument("The scaled OCR region exceeds its processing pixel budget");
    }
    return {static_cast<int>(scaledWidth), static_cast<int>(scaledHeight)};
}

/** Restore half-open bounds using the actual rounded raster sizes, not the requested factor. */
template<typename Box>
Box restoreOcrBounds(const Box& box, int sourceWidth, int sourceHeight, OcrInputSize input) {
    if (sourceWidth <= 0 || sourceHeight <= 0 || input.width <= 0 || input.height <= 0) {
        throw std::invalid_argument("OCR bounds require positive raster dimensions");
    }
    if (box.width <= 0 || box.height <= 0) return {};
    const int64_t left = std::clamp<int64_t>(box.x, 0, input.width);
    const int64_t top = std::clamp<int64_t>(box.y, 0, input.height);
    const int64_t right = std::clamp<int64_t>(static_cast<int64_t>(box.x) + box.width, 0, input.width);
    const int64_t bottom = std::clamp<int64_t>(static_cast<int64_t>(box.y) + box.height, 0, input.height);
    if (right <= left || bottom <= top) return {};
    const int x = static_cast<int>(left * sourceWidth / input.width);
    const int y = static_cast<int>(top * sourceHeight / input.height);
    const int endX = static_cast<int>((right * sourceWidth + input.width - 1) / input.width);
    const int endY = static_cast<int>((bottom * sourceHeight + input.height - 1) / input.height);
    return {x, y, endX - x, endY - y};
}

} // namespace smartautoclicker
#endif // MACRION_OCR_INPUT_GEOMETRY_HPP
