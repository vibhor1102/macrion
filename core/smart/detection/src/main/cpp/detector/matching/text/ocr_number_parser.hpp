/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_NUMBER_PARSER_HPP
#define MACRION_OCR_NUMBER_PARSER_HPP

#include <algorithm>
#include <cmath>
#include <locale>
#include <optional>
#include <sstream>
#include <string>
#include <string_view>

namespace smartautoclicker {

/** Ordinals are shared with Android's NumberFormatType. */
enum class NumberFormat { AUTO = 0, DOT_DECIMAL = 1, COMMA_DECIMAL = 2 };

namespace ocr_number_detail {

inline bool digits(std::string_view value) {
    return !value.empty() && std::all_of(value.begin(), value.end(), [](char c) { return c >= '0' && c <= '9'; });
}

inline bool grouped(std::string_view value, char separator) {
    const auto first = value.find(separator);
    if (first == std::string_view::npos || first == 0 || first > 3 || !digits(value.substr(0, first))) return false;
    size_t start = first + 1;
    while (true) {
        const auto end = value.find(separator, start);
        const auto group = value.substr(start, end == std::string_view::npos ? end : end - start);
        if (group.size() != 3 || !digits(group)) return false;
        if (end == std::string_view::npos) return true;
        start = end + 1;
    }
}

} // namespace ocr_number_detail

/** Strict parsing for the native numeric matcher's existing ASCII recognition vocabulary.
 * Separator/grouping cases are shared with Python raw reading; Unicode normalization stays there.
 * Ambiguous Auto values and malformed grouping have no value. Parse failure is not a numeric sentinel.
 */
inline std::optional<double> parseOcrNumber(std::string_view observed, NumberFormat format) {
    using ocr_number_detail::digits;
    using ocr_number_detail::grouped;
    if (format != NumberFormat::AUTO && format != NumberFormat::DOT_DECIMAL && format != NumberFormat::COMMA_DECIMAL) {
        return std::nullopt;
    }
    const auto first = observed.find_first_not_of(" \t\r\n\f\v");
    if (first == std::string_view::npos) return std::nullopt;
    const auto last = observed.find_last_not_of(" \t\r\n\f\v");
    observed = observed.substr(first, last - first + 1);
    if (observed.size() > 4096) return std::nullopt;
    std::string text(observed);
    std::string sign;
    if (text.front() == '+' || text.front() == '-') {
        sign = text.substr(0, 1);
        text.erase(0, 1);
    }
    if (text.empty() || !std::all_of(text.begin(), text.end(), [](char c) {
            return (c >= '0' && c <= '9') || c == '.' || c == ',' || c == ' ';
        })) return std::nullopt;

    if (text.find(' ') != std::string::npos) {
        const auto decimal = text.find_first_of(".,");
        if (!grouped(std::string_view(text).substr(0, decimal), ' ') ||
            (decimal != std::string::npos && !digits(std::string_view(text).substr(decimal + 1)))) {
            return std::nullopt;
        }
        text.erase(std::remove(text.begin(), text.end(), ' '), text.end());
    }

    char decimal = format == NumberFormat::DOT_DECIMAL ? '.' : format == NumberFormat::COMMA_DECIMAL ? ',' : '\0';
    if (format == NumberFormat::AUTO) {
        const auto dot = text.rfind('.');
        const auto comma = text.rfind(',');
        if (dot != std::string::npos && comma != std::string::npos) {
            decimal = dot > comma ? '.' : ',';
        } else if (dot != std::string::npos || comma != std::string::npos) {
            const char separator = dot != std::string::npos ? '.' : ',';
            if (std::count(text.begin(), text.end(), separator) > 1) {
                if (!grouped(text, separator)) return std::nullopt;
                text.erase(std::remove(text.begin(), text.end(), separator), text.end());
            } else {
                const auto position = text.find(separator);
                const auto before = std::string_view(text).substr(0, position);
                const auto after = std::string_view(text).substr(position + 1);
                if (after.size() == 3 && !before.empty() && before.size() <= 3 && before != "0") return std::nullopt;
                decimal = separator;
            }
        }
    }

    if (decimal != '\0') {
        const char grouping = decimal == '.' ? ',' : '.';
        if (std::count(text.begin(), text.end(), decimal) > 1) return std::nullopt;
        const auto position = text.find(decimal);
        const bool hasDecimal = position != std::string::npos;
        std::string integer = text.substr(0, position);
        const std::string fraction = hasDecimal ? text.substr(position + 1) : "";
        if (integer.find(grouping) != std::string::npos) {
            if (!grouped(integer, grouping)) return std::nullopt;
            integer.erase(std::remove(integer.begin(), integer.end(), grouping), integer.end());
        }
        if ((!integer.empty() && !digits(integer)) || (hasDecimal && !digits(fraction)) ||
            (!hasDecimal && integer.empty())) return std::nullopt;
        text = integer + (hasDecimal ? "." + fraction : "");
    } else if (!digits(text)) {
        return std::nullopt;
    }

    // Explicit formats must not depend on the host process's current numeric locale.
    std::istringstream stream(sign + text);
    stream.imbue(std::locale::classic());
    double value = 0;
    if (!(stream >> value) || stream.peek() != std::char_traits<char>::eof() || !std::isfinite(value)) return std::nullopt;
    return value;
}

} // namespace smartautoclicker
#endif // MACRION_OCR_NUMBER_PARSER_HPP
