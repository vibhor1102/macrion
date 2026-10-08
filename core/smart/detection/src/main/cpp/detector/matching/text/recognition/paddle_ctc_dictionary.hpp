/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_CTC_DICTIONARY_HPP
#define MACRION_PADDLE_CTC_DICTIONARY_HPP

#include <istream>
#include <string>
#include <vector>

namespace smartautoclicker {

/** Label order for app-managed PaddleOCR models trained with use_space_char=true. */
inline std::vector<std::string> readPaddleCtcDictionary(std::istream& input) {
    std::vector<std::string> labels{""}; // index 0 = CTC blank
    std::string line;
    while (std::getline(input, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        labels.push_back(line);
    }

    // PaddleOCR appends this label after the file's entries, even when the file
    // already contains a space. Deduplicating would change the model's indices.
    labels.emplace_back(" ");
    return labels;
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_CTC_DICTIONARY_HPP
