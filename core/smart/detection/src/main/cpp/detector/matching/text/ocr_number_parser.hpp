/* SPDX-License-Identifier: GPL-3.0-or-later */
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

inline std::optional<double> parseOcrNumber(std::string_view observed, NumberFormat format) {
    using ocr_number_detail::digits;
    using ocr_number_detail::grouped;
    if (format != NumberFormat::AUTO && format != NumberFormat::DOT_DECIMAL && format != NumberFormat::COMMA_DECIMAL) {
        return std::nullopt;
    }
    const auto isOuterNoise = [](char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\f' || c == '\v' ||
               c == '(' || c == ')' || c == '[' || c == ']' || c == '{' || c == '}' || c == '|';
    };
    bool strippedLeadingParen = false;
    bool strippedTrailingParen = false;
    while (!observed.empty() && isOuterNoise(observed.front())) {
        if (observed.front() == '(') strippedLeadingParen = true;
        observed.remove_prefix(1);
    }
    while (!observed.empty() && isOuterNoise(observed.back())) {
        if (observed.back() == ')') strippedTrailingParen = true;
        observed.remove_suffix(1);
    }
    if (observed.empty()) return std::nullopt;
    if (observed.size() > 4096) return std::nullopt;
    std::string text(observed);
    std::string sign;
    if (text.front() == '+' || text.front() == '-') {
        sign = text.substr(0, 1);
        text.erase(0, 1);
    }
    if (sign.empty() && strippedLeadingParen && strippedTrailingParen) {
        return std::nullopt;
    }
    if (text.empty() || !std::all_of(text.begin(), text.end(), [](char c) {
            return (c >= '0' && c <= '9') || c == '.' || c == ',' || c == ' ';
        })) return std::nullopt;

    const bool spaceGrouped = text.find(' ') != std::string::npos;
    if (spaceGrouped) {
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
        } else if (comma != std::string::npos) {
            const bool legacyGrouping = !spaceGrouped && (comma > 0 || !sign.empty()) &&
                text.size() - comma - 1 == 3;
            if (legacyGrouping && comma == text.find(',')) {
                // The legacy single-comma rule allowed any number of leading digits.
                text.erase(comma, 1);
            } else {
                decimal = legacyGrouping ? '.' : ',';
            }
        } else if (dot != std::string::npos) {
            decimal = dot == text.find('.') ? '.' : ',';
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

    std::istringstream stream(sign + text);
    stream.imbue(std::locale::classic());
    double value = 0;
    if (!(stream >> value) || stream.peek() != std::char_traits<char>::eof() || !std::isfinite(value)) return std::nullopt;
    return value;
}

} // namespace smartautoclicker
#endif // MACRION_OCR_NUMBER_PARSER_HPP
