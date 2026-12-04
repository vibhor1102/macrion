/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_CTC_INPUT_HPP
#define MACRION_PADDLE_CTC_INPUT_HPP

#include <algorithm>
#include <cstdint>
#include <stdexcept>

namespace smartautoclicker {

inline constexpr int PADDLE_CTC_INPUT_HEIGHT = 48;
inline constexpr int PADDLE_CTC_INPUT_WIDTH = 320;

/** PP-OCRv3 SVTR_LCNet uses ceil(height * crop aspect ratio), capped to its input width. */
inline int paddleCtcResizedWidth(int sourceWidth, int sourceHeight) {
    if (sourceWidth <= 0 || sourceHeight <= 0) {
        throw std::invalid_argument("OCR crop dimensions must be positive");
    }
    const int64_t numerator = static_cast<int64_t>(sourceWidth) * PADDLE_CTC_INPUT_HEIGHT;
    const int64_t width = (numerator + sourceHeight - 1) / sourceHeight;
    return static_cast<int>(std::clamp<int64_t>(width, 1, PADDLE_CTC_INPUT_WIDTH));
}

/** Restore normalized-zero padding in one contiguous 48x320 float channel. */
inline void clearPaddleCtcPadding(float* channel, int resizedWidth, bool rightToLeft) {
    if (resizedWidth <= 0 || resizedWidth > PADDLE_CTC_INPUT_WIDTH) {
        throw std::invalid_argument("OCR resized width is outside its input tensor");
    }
    const int begin = rightToLeft ? 0 : resizedWidth;
    const int end = rightToLeft ? PADDLE_CTC_INPUT_WIDTH - resizedWidth : PADDLE_CTC_INPUT_WIDTH;
    for (int y = 0; y < PADDLE_CTC_INPUT_HEIGHT; ++y) {
        float* row = channel + y * PADDLE_CTC_INPUT_WIDTH;
        std::fill(row + begin, row + end, 0.f);
    }
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_CTC_INPUT_HPP
