/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_CTC_INPUT_HPP
#define MACRION_PADDLE_CTC_INPUT_HPP

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <vector>

namespace smartautoclicker {

inline constexpr int PADDLE_CTC_INPUT_HEIGHT = 48;
inline constexpr int PADDLE_CTC_INPUT_WIDTH = 320;
inline constexpr int PADDLE_CTC_WINDOW_MIN_OVERLAP = 96;
inline constexpr float PADDLE_CTC_MIN_CONFIDENCE = 0.40f;

/** Compute ceil(height * crop aspect ratio) without clamping to the 320px window width. */
inline int paddleCtcNaturalWidth(int sourceWidth, int sourceHeight) {
    if (sourceWidth <= 0 || sourceHeight <= 0) {
        throw std::invalid_argument("OCR crop dimensions must be positive");
    }
    const int64_t numerator = static_cast<int64_t>(sourceWidth) * PADDLE_CTC_INPUT_HEIGHT;
    const int64_t width = (numerator + sourceHeight - 1) / sourceHeight;
    return static_cast<int>(std::max<int64_t>(width, 1));
}

/** PP-OCRv3 SVTR_LCNet uses ceil(height * crop aspect ratio), capped to its input width. */
inline int paddleCtcResizedWidth(int sourceWidth, int sourceHeight) {
    return std::min(paddleCtcNaturalWidth(sourceWidth, sourceHeight), PADDLE_CTC_INPUT_WIDTH);
}

/** One horizontal 48px-tall strip slice fed into the 320x48 recognizer. */
struct PaddleCtcWindow {
    int startX;
    int width;
};

/** Plan overlapping 320px windows across a height-48 strip so wide lines are not squished. */
inline std::vector<PaddleCtcWindow> paddleCtcWindowPlan(int naturalWidth) {
    if (naturalWidth <= 0) {
        throw std::invalid_argument("OCR natural strip width must be positive");
    }
    if (naturalWidth <= PADDLE_CTC_INPUT_WIDTH) {
        return {PaddleCtcWindow{0, naturalWidth}};
    }
    constexpr int maxStep = PADDLE_CTC_INPUT_WIDTH - PADDLE_CTC_WINDOW_MIN_OVERLAP;
    const int64_t remaining = naturalWidth - PADDLE_CTC_INPUT_WIDTH;
    const int numSteps = static_cast<int>((remaining + maxStep - 1) / maxStep);
    std::vector<PaddleCtcWindow> windows;
    windows.reserve(static_cast<size_t>(numSteps) + 1);
    for (int step = 0; step <= numSteps; ++step) {
        const int startX = static_cast<int>((remaining * step) / numSteps);
        windows.push_back(PaddleCtcWindow{startX, PADDLE_CTC_INPUT_WIDTH});
    }
    return windows;
}

/** One CTC-decoded token paired with its horizontal center in height-48 strip coordinates. */
struct PaddleCtcToken {
    std::string text;
    float confidence;
    float centerX;
};

struct PaddleCtcWindowTokens {
    int startX;
    int width;
    std::vector<PaddleCtcToken> tokens;
};

/** Map a CTC output timestep inside a padded 320x48 window back to strip X coordinates. */
inline float paddleCtcTokenStripX(int windowStartX, int windowWidth, int timestep,
                                   int sequenceLength, bool isRtlAlphabet) {
    if (windowWidth <= 0 || windowWidth > PADDLE_CTC_INPUT_WIDTH || sequenceLength <= 0) {
        throw std::invalid_argument("Invalid CTC window geometry");
    }
    const int xOffset = isRtlAlphabet ? (PADDLE_CTC_INPUT_WIDTH - windowWidth) : 0;
    const float stepWidth = static_cast<float>(PADDLE_CTC_INPUT_WIDTH) / static_cast<float>(sequenceLength);
    return static_cast<float>(windowStartX) + (static_cast<float>(timestep) + 0.5f) * stepWidth -
           static_cast<float>(xOffset);
}

/** Merge overlapping horizontal recognizer windows along clean interior seam tokens. */
inline std::vector<PaddleCtcToken> paddleCtcStitchWindows(
        const std::vector<PaddleCtcWindowTokens>& windows,
        bool isRtlAlphabet) {
    if (windows.empty()) return {};

    std::vector<PaddleCtcToken> merged = windows.front().tokens;
    for (size_t index = 1; index < windows.size(); ++index) {
        const auto& prevWindow = windows[index - 1];
        const auto& nextWindow = windows[index];
        const int leftEnd = prevWindow.startX + prevWindow.width;
        const int rightStart = nextWindow.startX;
        const int overlap = leftEnd - rightStart;
        if (overlap <= 0) {
            merged.insert(merged.end(), nextWindow.tokens.begin(), nextWindow.tokens.end());
            continue;
        }

        const float seamX = 0.5f * static_cast<float>(rightStart + leftEnd);
        const float edgeMargin = overlap >= 48 ? 16.0f : static_cast<float>(overlap) * 0.25f;

        std::vector<PaddleCtcToken> rightSafe;
        rightSafe.reserve(nextWindow.tokens.size());
        for (const auto& token : nextWindow.tokens) {
            if (token.centerX >= static_cast<float>(rightStart) + edgeMargin) {
                rightSafe.push_back(token);
            }
        }
        if (rightSafe.empty()) continue;

        while (!merged.empty() && merged.back().centerX > static_cast<float>(leftEnd) - edgeMargin) {
            merged.pop_back();
        }

        size_t leftStartIdx = merged.size();
        while (leftStartIdx > 0 && merged[leftStartIdx - 1].centerX >= static_cast<float>(rightStart)) {
            --leftStartIdx;
        }
        size_t rightLimitIdx = 0;
        while (rightLimitIdx < rightSafe.size() && rightSafe[rightLimitIdx].centerX <= static_cast<float>(leftEnd)) {
            ++rightLimitIdx;
        }

        bool foundAnchor = false;
        size_t bestLeftIdx = 0;
        size_t bestRightIdx = 0;
        size_t bestLen = 0;
        float bestScore = -1e9f;

        for (size_t i = leftStartIdx; i < merged.size(); ++i) {
            for (size_t j = 0; j < rightLimitIdx; ++j) {
                size_t len = 0;
                size_t nonSpaceCount = 0;
                float totalDelta = 0.f;
                while (i + len < merged.size() && j + len < rightSafe.size() &&
                       merged[i + len].text == rightSafe[j + len].text &&
                       std::abs(merged[i + len].centerX - rightSafe[j + len].centerX) <= 32.0f) {
                    if (merged[i + len].text != " ") ++nonSpaceCount;
                    totalDelta += std::abs(merged[i + len].centerX - rightSafe[j + len].centerX);
                    ++len;
                }
                if (len == 0) continue;
                if (len == 1 && (nonSpaceCount == 0 ||
                                 std::abs(merged[i].centerX - rightSafe[j].centerX) > 16.0f)) {
                    continue;
                }
                const float avgDelta = totalDelta / static_cast<float>(len);
                const float driftBucket = std::floor(avgDelta / 4.0f);
                const float runMidX = 0.5f * (merged[i + len / 2].centerX + rightSafe[j + len / 2].centerX);
                const float score = -driftBucket * 100000.0f +
                                    static_cast<float>(len) * 1000.0f -
                                    avgDelta * 10.0f -
                                    std::abs(runMidX - seamX);
                if (!foundAnchor || score > bestScore) {
                    foundAnchor = true;
                    bestScore = score;
                    bestLeftIdx = i;
                    bestRightIdx = j;
                    bestLen = len;
                }
            }
        }

        if (foundAnchor) {
            const size_t cut = bestLen / 2;
            merged.resize(bestLeftIdx + cut + 1);
            merged.insert(merged.end(),
                          rightSafe.begin() + static_cast<std::ptrdiff_t>(bestRightIdx + cut + 1),
                          rightSafe.end());
        } else {
            while (!merged.empty() && merged.back().centerX >= seamX) {
                merged.pop_back();
            }
            for (const auto& token : rightSafe) {
                if (token.centerX >= seamX) {
                    merged.push_back(token);
                }
            }
        }
    }

    if (isRtlAlphabet) {
        std::reverse(merged.begin(), merged.end());
    }

    auto isWhitespaceToken = [](const PaddleCtcToken& token) {
        return !token.text.empty() && std::all_of(token.text.begin(), token.text.end(), [](unsigned char c) {
            return std::isspace(c) != 0;
        });
    };
    while (!merged.empty() && isWhitespaceToken(merged.front())) {
        merged.erase(merged.begin());
    }
    while (!merged.empty() && isWhitespaceToken(merged.back())) {
        merged.pop_back();
    }
    return merged;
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

/** Preserve non-blank recognitions so Try Condition and configurable thresholds see low-confidence reads. */
inline bool paddleCtcIsNonBlankRecognition(const std::string& text, float confidence) {
    if (!std::isfinite(confidence)) {
        return false;
    }
    return std::any_of(text.begin(), text.end(), [](unsigned char c) {
        return std::isspace(c) == 0;
    });
}

/** Filter out blank crops and pure-noise CTC hallucinations during text matching. */
inline bool paddleCtcIsPlausibleRecognition(const std::string& text, float confidence) {
    return confidence >= PADDLE_CTC_MIN_CONFIDENCE && paddleCtcIsNonBlankRecognition(text, confidence);
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_CTC_INPUT_HPP
