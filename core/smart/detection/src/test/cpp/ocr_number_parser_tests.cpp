#include "ocr_number_parser.hpp"

#include <iostream>

using smartautoclicker::NumberFormat;
using smartautoclicker::parseOcrNumber;

int main() {
    struct TestCase {
        std::string_view input;
        std::optional<double> expected;
    };

    const TestCase cases[] = {
        {"-,123", -123.0},
        {"1234,567", 1234567.0},
        {"1 234,567", 1234.567},
        {"1.234.567", 1234567.0},
        {"12.3.4", std::nullopt},
        {"12x", std::nullopt},
    };

    bool passed = true;
    for (const auto& test : cases) {
        const auto actual = parseOcrNumber(test.input, NumberFormat::AUTO);
        if (actual != test.expected) {
            std::cerr << "Unexpected OCR number parse result for: " << test.input << '\n';
            passed = false;
        }
    }
    return passed ? 0 : 1;
}
