/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_DB_INPUT_HPP
#define MACRION_PADDLE_DB_INPUT_HPP

#include <algorithm>
#include <cstdint>
#include <stdexcept>

namespace smartautoclicker {

inline constexpr int PADDLE_DB_MAX_SIDE = 960;
inline constexpr int PADDLE_DB_INPUT_STRIDE = 32;

struct PaddleDbInputSize {
    int width;
    int height;
    int paddedWidth;
    int paddedHeight;
};

/** Fit the detector's longest side without discarding a thin region's final pixel. */
inline PaddleDbInputSize paddleDbInputSize(int sourceWidth, int sourceHeight) {
    if (sourceWidth <= 0 || sourceHeight <= 0) {
        throw std::invalid_argument("OCR detector dimensions must be positive");
    }
    int width = sourceWidth;
    int height = sourceHeight;
    const int longestSide = std::max(width, height);
    if (longestSide > PADDLE_DB_MAX_SIDE) {
        // Integer ratios keep the longest side exactly at the cap and avoid float rounding.
        width = static_cast<int>(std::max<int64_t>(1,
            static_cast<int64_t>(sourceWidth) * PADDLE_DB_MAX_SIDE / longestSide));
        height = static_cast<int>(std::max<int64_t>(1,
            static_cast<int64_t>(sourceHeight) * PADDLE_DB_MAX_SIDE / longestSide));
    }
    // Both resized dimensions are bounded by the cap before padding arithmetic.
    const int paddedWidth = (width + PADDLE_DB_INPUT_STRIDE - 1) /
        PADDLE_DB_INPUT_STRIDE * PADDLE_DB_INPUT_STRIDE;
    const int paddedHeight = (height + PADDLE_DB_INPUT_STRIDE - 1) /
        PADDLE_DB_INPUT_STRIDE * PADDLE_DB_INPUT_STRIDE;
    return {width, height, paddedWidth, paddedHeight};
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_DB_INPUT_HPP
