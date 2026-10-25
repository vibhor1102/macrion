/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_CTC_WORDS_HPP
#define MACRION_PADDLE_CTC_WORDS_HPP

#include "paddle_ctc_input.hpp"
#include <cmath>
#include <string>
#include <utility>
#include <vector>

namespace smartautoclicker {

/** A nonblank CTC emission, before reversing logical text for an RTL alphabet. */
struct CtcTextToken {
    std::string text;
    int begin;
    int end; // Exclusive time-step index, including repeated emissions of this label.
    float confidence;
};

struct CtcTextWord {
    std::string text;
    double left; // Estimated extent in the unpadded recognition crop, from zero through one.
    double right;
    float confidence;
};

inline bool ctcTokenIsWhitespace(const std::string& text) {
    if (text.empty()) return false;
    if (text.find_first_not_of(" \t\r\n\f\v") == std::string::npos) return true;
    return text == "\xC2\xA0" || text == "\xE1\x9A\x80" || text == "\xE2\x80\xA8" ||
        text == "\xE2\x80\xA9" || text == "\xE2\x80\xAF" || text == "\xE2\x81\x9F" ||
        text == "\xE3\x80\x80" || (text.size() == 3 && static_cast<unsigned char>(text[0]) == 0xE2 &&
        static_cast<unsigned char>(text[1]) == 0x80 && static_cast<unsigned char>(text[2]) >= 0x80 &&
        static_cast<unsigned char>(text[2]) <= 0x8A);
}

/** Split on recognized whitespace; use model time positions, never equal-width character boxes. */
inline std::vector<CtcTextWord> paddleCtcWords(const std::vector<CtcTextToken>& tokens,
        int steps, int resizedWidth, bool rightToLeft) {
    if (steps <= 0 || resizedWidth <= 0 || resizedWidth > PADDLE_CTC_INPUT_WIDTH) {
        throw std::invalid_argument("Invalid CTC word geometry");
    }
    const double padding = rightToLeft ? PADDLE_CTC_INPUT_WIDTH - resizedWidth : 0;
    auto center = [&](size_t i) { return (tokens[i].begin + static_cast<double>(tokens[i].end)) / 2; };
    std::vector<std::pair<double, double>> extents;
    extents.reserve(tokens.size());
    int previousEnd = 0;
    for (size_t i = 0; i < tokens.size(); ++i) {
        const auto& token = tokens[i];
        if (token.begin < previousEnd || token.begin >= token.end || token.end > steps) {
            throw std::invalid_argument("Invalid CTC token interval");
        }
        previousEnd = token.end;
        const double left = i == 0 ? padding : (center(i - 1) + center(i)) / 2 * PADDLE_CTC_INPUT_WIDTH / steps;
        const double right = i + 1 == tokens.size() ? padding + resizedWidth :
            (center(i) + center(i + 1)) / 2 * PADDLE_CTC_INPUT_WIDTH / steps;
        extents.emplace_back(std::clamp((left - padding) / resizedWidth, 0.0, 1.0),
            std::clamp((right - padding) / resizedWidth, 0.0, 1.0));
    }
    std::vector<CtcTextWord> words;
    CtcTextWord current{"", 1, 0, 0};
    int count = 0;
    auto flush = [&] {
        if (!current.text.empty() && current.right > current.left && count > 0) {
            current.confidence /= count;
            words.push_back(std::move(current));
        }
        current = {"", 1, 0, 0};
        count = 0;
    };
    for (size_t logical = 0; logical < tokens.size(); ++logical) {
        const size_t i = rightToLeft ? tokens.size() - 1 - logical : logical;
        const auto& token = tokens[i];
        if (ctcTokenIsWhitespace(token.text)) { flush(); continue; }
        current.text += token.text;
        current.left = std::min(current.left, extents[i].first);
        current.right = std::max(current.right, extents[i].second);
        current.confidence += token.confidence;
        ++count;
    }
    flush();
    return words;
}

/** Outward-rounded pixel interval; clockwise vertical crops run bottom-to-top in source space. */
inline std::pair<int, int> paddleCtcWordPixelExtent(const CtcTextWord& word, int extent, bool reversed) {
    if (extent <= 0 || !std::isfinite(word.left) || !std::isfinite(word.right) ||
        word.left < 0 || word.right > 1 || word.left >= word.right) {
        throw std::invalid_argument("Invalid CTC word extent");
    }
    const double left = reversed ? 1 - word.right : word.left;
    const double right = reversed ? 1 - word.left : word.right;
    return {static_cast<int>(std::floor(left * extent)), static_cast<int>(std::ceil(right * extent))};
}

} // namespace smartautoclicker
#endif // MACRION_PADDLE_CTC_WORDS_HPP
