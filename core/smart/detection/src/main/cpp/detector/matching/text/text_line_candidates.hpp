/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_TEXT_LINE_CANDIDATES_HPP
#define MACRION_TEXT_LINE_CANDIDATES_HPP

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <cstdlib>
#include <limits>
#include <string>
#include <vector>

namespace smartautoclicker {

    inline std::string trimTextBlockWhitespace(const std::string& text) {
        auto first = std::find_if_not(text.begin(), text.end(), [](unsigned char c) { return std::isspace(c); });
        auto last = std::find_if_not(text.rbegin(), text.rend(), [](unsigned char c) { return std::isspace(c); }).base();
        return first < last ? std::string(first, last) : std::string();
    }

    /**
     * Additional phrase candidates for words the detector split into adjacent boxes.
     * Keep original blocks: single-word matching and numeric recognition remain unchanged.
     * Geometry, rather than recognition order, determines the reading order. Separate
     * rows, large column gaps, and unrecognized blocks never become one phrase.
     * Result is generic so this production logic can be tested without Android/OpenCV.
     */
    template<typename Result>
    std::vector<Result> textLineCandidates(const std::vector<Result>& blocks, bool rightToLeft) {
        std::vector<const Result*> ordered;
        for (size_t index = 0; index < blocks.size(); ++index) {
            const auto& block = blocks[index];
            const auto& box = block.boundingBox;
            if (box.width <= 0 || box.height <= 0) continue;
            bool contained = false;
            for (size_t otherIndex = 0; otherIndex < blocks.size(); ++otherIndex) {
                if (otherIndex == index || trimTextBlockWhitespace(blocks[otherIndex].text).empty()) continue;
                const auto& other = blocks[otherIndex].boundingBox;
                if (other.width <= 0 || other.height <= 0) continue;
                const bool sameBox = box.x == other.x && box.y == other.y &&
                    box.width == other.width && box.height == other.height;
                if (box.x >= other.x && box.y >= other.y &&
                    box.x + box.width <= other.x + other.width && box.y + box.height <= other.y + other.height &&
                    (!sameBox || blocks[otherIndex].confidence > block.confidence ||
                        (blocks[otherIndex].confidence == block.confidence && otherIndex < index))) {
                    contained = true;
                    break;
                }
            }
            // Duplicate or nested OCR boxes must not add a word twice to a phrase.
            if (!contained) ordered.push_back(&block);
        }
        auto centerY = [](const auto& box) { return 2LL * box.y + box.height; };
        std::stable_sort(ordered.begin(), ordered.end(), [&](const auto* a, const auto* b) {
            return centerY(a->boundingBox) < centerY(b->boundingBox);
        });

        std::vector<std::vector<const Result*>> lines;
        for (const auto* block : ordered) {
            const auto& box = block->boundingBox;
            auto nearest = lines.end();
            int64_t nearestDistance = std::numeric_limits<int64_t>::max();
            for (auto line = lines.begin(); line != lines.end(); ++line) {
                const auto& anchor = line->front()->boundingBox;
                const int shortHeight = std::min(box.height, anchor.height);
                const int overlap = std::min(box.y + box.height, anchor.y + anchor.height) - std::max(box.y, anchor.y);
                const int64_t distance = std::abs(centerY(box) - centerY(anchor));
                if (std::max(box.height, anchor.height) <= 2 * shortHeight &&
                    overlap * 5 >= shortHeight * 3 && distance <= shortHeight && distance < nearestDistance) {
                    nearest = line;
                    nearestDistance = distance;
                }
            }
            if (nearest == lines.end()) lines.push_back({block});
            else nearest->push_back(block);
        }

        std::vector<Result> candidates;
        for (auto& line : lines) {
            std::stable_sort(line.begin(), line.end(), [&](const auto* a, const auto* b) {
                return rightToLeft ? a->boundingBox.x > b->boundingBox.x : a->boundingBox.x < b->boundingBox.x;
            });
            Result phrase;
            const Result* previous = nullptr;
            size_t count = 0;
            auto flush = [&] {
                if (count > 1) candidates.push_back(phrase);
                previous = nullptr;
                count = 0;
            };
            for (const auto* block : line) {
                const std::string text = trimTextBlockWhitespace(block->text);
                if (text.empty()) { flush(); continue; }
                if (previous != nullptr) {
                    const auto& before = previous->boundingBox;
                    const auto& box = block->boundingBox;
                    const int gap = rightToLeft ? before.x - (box.x + box.width) : box.x - (before.x + before.width);
                    const int shortHeight = std::min(before.height, box.height);
                    // DB unclip can make distinct neighboring words overlap.
                    // Their centers must still advance by at least half the
                    // smaller box width; duplicate/contained boxes were filtered.
                    const int shortWidth = std::min(before.width, box.width);
                    if (gap > shortHeight || gap < -shortWidth / 2) flush();
                }
                if (count == 0) {
                    phrase = *block;
                    phrase.text = text;
                } else {
                    const auto& box = block->boundingBox;
                    const int right = std::max(phrase.boundingBox.x + phrase.boundingBox.width, box.x + box.width);
                    const int bottom = std::max(phrase.boundingBox.y + phrase.boundingBox.height, box.y + box.height);
                    phrase.boundingBox.x = std::min(phrase.boundingBox.x, box.x);
                    phrase.boundingBox.y = std::min(phrase.boundingBox.y, box.y);
                    phrase.boundingBox.width = right - phrase.boundingBox.x;
                    phrase.boundingBox.height = bottom - phrase.boundingBox.y;
                    phrase.text += " " + text;
                    phrase.confidence = std::min(phrase.confidence, block->confidence);
                }
                previous = block;
                ++count;
            }
            flush();
        }
        return candidates;
    }
}

#endif // MACRION_TEXT_LINE_CANDIDATES_HPP
