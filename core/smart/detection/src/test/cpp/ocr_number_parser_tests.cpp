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
        // Outer icon-rim bracket / delimiter leeway while rejecting interior noise and letters
        {"25 304 349 (", 25304349.0},
        {"31 000 000(", 31000000.0},
        {"481 675", 481675.0},
        {"( -1,250.75 )", -1250.75},
        {"(1,250.75)", std::nullopt},
        {"[+450]", 450.0},
        {"|", std::nullopt},
        {"()", std::nullopt},
        {"1(23)4", std::nullopt},
        {"x4.25", std::nullopt},
        {"12 45", std::nullopt},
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
