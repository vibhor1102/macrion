/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_CTC_DECODE_HPP
#define MACRION_PADDLE_CTC_DECODE_HPP

#include "paddle_ctc_words.hpp"
#include <algorithm>
#include <cmath>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

namespace smartautoclicker {

struct PaddleCtcDecoding {
    std::string text;
    float confidence;
    std::vector<CtcTextToken> alignedTokens;
};

/** Decode unpacked probability rows. A valid blank-only sequence means no text;
 * a broken tensor or dictionary is a recognition failure, never absence.
 */
template<typename RowAt>
PaddleCtcDecoding decodePaddleCtc(const std::vector<std::string>& dictionary, int steps, int classes,
        bool rightToLeft, bool includeWordPositions, RowAt rowAt) {
    if (steps <= 0 || classes < 2 || static_cast<size_t>(classes) != dictionary.size() || !dictionary.front().empty()) {
        throw std::runtime_error("OCR recognition output does not match its character dictionary");
    }
    std::vector<std::string> tokens;
    std::vector<CtcTextToken> aligned;
    float totalConfidence = 0;
    int count = 0;
    int previousIndex = 0;
    int activeToken = -1;
    for (int t = 0; t < steps; ++t) {
        const float* scores = rowAt(t);
        if (scores == nullptr) throw std::runtime_error("OCR recognition returned an empty probability row");
        int best = 0;
        for (int c = 0; c < classes; ++c) {
            if (!std::isfinite(scores[c]) || scores[c] < 0 || scores[c] > 1) {
                throw std::runtime_error("OCR recognition returned invalid character probabilities");
            }
            if (scores[c] > scores[best]) best = c;
        }
        if (best == 0) {
            previousIndex = 0;
            activeToken = -1;
            continue;
        }
        if (best == previousIndex) {
            if (activeToken >= 0) aligned[activeToken].end = t + 1;
            continue;
        }
        previousIndex = best;
        activeToken = -1;
        tokens.push_back(dictionary[best]);
        if (includeWordPositions) {
            aligned.push_back({dictionary[best], t, t + 1, scores[best]});
            activeToken = static_cast<int>(aligned.size()) - 1;
        }
        totalConfidence += scores[best];
        ++count;
    }
    if (rightToLeft) std::reverse(tokens.begin(), tokens.end());
    std::string text;
    size_t length = 0;
    for (const auto& token : tokens) length += token.size();
    text.reserve(length);
    for (const auto& token : tokens) text += token;
    return {std::move(text), count > 0 ? totalConfidence / static_cast<float>(count) : 0.f, std::move(aligned)};
}

} // namespace smartautoclicker
#endif // MACRION_PADDLE_CTC_DECODE_HPP
