/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */

#include "detector/matching/text/text_line_candidates.hpp"
#include "detector/matching/text/recognition/paddle_ctc_dictionary.hpp"
#include "detector/matching/text/recognition/paddle_ctc_decode.hpp"
#include "detector/matching/text/recognition/paddle_ctc_input.hpp"
#include "detector/matching/text/recognition/paddle_ctc_words.hpp"
#include "detector/matching/text/ocr_input_geometry.hpp"
#include "detector/matching/text/ocr_number_parser.hpp"
#include "detector/matching/text/detection/paddle_db_crop.hpp"
#include "detector/matching/text/detection/paddle_db_input.hpp"

#include <cmath>
#include <fstream>
#include <functional>
#include <iostream>
#include <limits>
#include <sstream>
#include <stdexcept>
#include <utility>

namespace {

struct Box {
    int x;
    int y;
    int width;
    int height;
};

struct Block {
    Box boundingBox;
    std::string text;
    float confidence;
};

void require(bool condition, const std::string& message) {
    if (!condition) throw std::runtime_error(message);
}

void requireBox(const Box& actual, const Box& expected, const std::string& message) {
    require(actual.x == expected.x && actual.y == expected.y &&
            actual.width == expected.width && actual.height == expected.height, message);
}

void adjacentWordsUseGeometryAndUnionBounds() {
    const std::vector<Block> blocks{
        {{75, 21, 62, 24}, "ROUND", 0.91f},
        {{10, 20, 50, 24}, "START", 0.98f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, false);
    require(candidates.size() == 1, "Adjacent out-of-order words must produce one phrase");
    require(candidates.front().text == "START ROUND", "Read words in spatial order, not detector order");
    requireBox(candidates.front().boundingBox, {10, 20, 127, 25}, "Phrase bounds must cover both words");
    require(blocks.front().text == "ROUND", "Generating phrases must preserve original blocks and order");
}

void lowercaseAndOriginalSingleBlocksArePreserved() {
    const std::vector<Block> lowercase{
        {{10, 20, 50, 24}, "start", 0.98f},
        {{75, 20, 62, 24}, "round", 0.91f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(lowercase, false);
    require(candidates.size() == 1 && candidates.front().text == "start round",
            "Phrase generation must preserve recognized lowercase text");

    const std::vector<Block> complete{{{10, 20, 120, 24}, "START ROUND", 0.87f}};
    require(smartautoclicker::textLineCandidates(complete, false).empty(),
            "A complete single block needs no generated phrase");
    require(complete.front().text == "START ROUND" && complete.front().confidence == 0.87f,
            "Existing single-block text and confidence must remain unchanged");
    requireBox(complete.front().boundingBox, {10, 20, 120, 24}, "Original single-block bounds changed");
}

void separateRowsNeverBecomeOnePhrase() {
    const std::vector<Block> blocks{
        {{10, 10, 50, 24}, "START", 0.98f},
        {{75, 50, 62, 24}, "ROUND", 0.91f},
    };
    require(smartautoclicker::textLineCandidates(blocks, false).empty(),
            "Words on separate rows must not become a matching phrase");
}

void largeColumnGapsNeverBecomeOnePhrase() {
    const std::vector<Block> blocks{
        {{10, 20, 50, 24}, "START", 0.98f},
        {{400, 20, 62, 24}, "ROUND", 0.91f},
    };
    require(smartautoclicker::textLineCandidates(blocks, false).empty(),
            "A large column margin must split phrase candidates");
}

void duplicateBoxesDoNotRepeatWordsOrLowerConfidence() {
    const std::vector<Block> blocks{
        {{10, 20, 110, 60}, "START", 0.60f},
        {{10, 20, 110, 60}, "START", 0.96f},
        {{140, 20, 130, 60}, "ROUND", 0.90f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, false);
    require(candidates.size() == 1 && candidates.front().text == "START ROUND",
            "Duplicate detector boxes must yield the phrase once, without repeated words");
    require(std::fabs(candidates.front().confidence - 0.90f) < 0.00001f,
            "Identical boxes must use the strongest recognition before combining confidence");
    require(blocks.size() == 3 && blocks.front().confidence == 0.60f,
            "Removing candidate duplicates must not mutate original matcher blocks");
}

void containedBoxesDoNotInventExtraWords() {
    const std::vector<Block> blocks{
        {{10, 20, 110, 60}, "START", 0.98f},
        {{60, 20, 40, 60}, "ART", 0.99f},
        {{140, 20, 130, 60}, "ROUND", 0.91f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, false);
    require(candidates.size() == 1 && candidates.front().text == "START ROUND",
            "Contained substring boxes must not invent ART ROUND or START ART ROUND");
    requireBox(candidates.front().boundingBox, {10, 20, 260, 60},
               "A phrase must use the outer recognized boxes");
    require(blocks[1].text == "ART", "Original substring blocks must remain available to the matcher");
}

void unrecognizedBlocksInterruptAPhrase() {
    const std::vector<Block> blocks{
        {{10, 20, 40, 24}, "START", 0.98f},
        {{55, 20, 15, 24}, " \t\r\n", 0.0f},
        {{80, 20, 62, 24}, "ROUND", 0.91f},
    };
    require(smartautoclicker::textLineCandidates(blocks, false).empty(),
            "An empty recognized block between words must prevent invented adjacency");
    require(smartautoclicker::textLineCandidates(std::vector<Block>{}, false).empty(),
            "No detector blocks must produce no phrase candidates");
}

void blockWhitespaceIsTrimmedWithoutMutatingRecognition() {
    const std::vector<Block> blocks{
        {{10, 20, 50, 24}, " \tSTART\r\n", 0.98f},
        {{75, 20, 62, 24}, "\nROUND \t", 0.91f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, false);
    require(candidates.size() == 1 && candidates.front().text == "START ROUND",
            "Trim each block's boundary whitespace and insert exactly one phrase separator");
    require(blocks.front().text == " \tSTART\r\n", "Original recognized whitespace must remain intact");
}

void rightToLeftUsesSpatialReadingOrder() {
    const std::vector<Block> blocks{
        {{10, 20, 50, 24}, "عالم", 0.91f},
        {{75, 20, 62, 24}, "مرحبا", 0.98f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, true);
    require(candidates.size() == 1 && candidates.front().text == "مرحبا عالم",
            "Right-to-left phrases must read the rightmost word first");
    requireBox(candidates.front().boundingBox, {10, 20, 127, 24},
               "Right-to-left phrase bounds must still cover both boxes");
}

void phraseConfidenceIsTheWeakestRecognizedWord() {
    const std::vector<Block> blocks{
        {{10, 20, 50, 24}, "START", 0.98f},
        {{75, 20, 62, 24}, "ROUND", 0.72f},
        {{150, 20, 45, 24}, "NOW", 0.93f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, false);
    require(candidates.size() == 1 && candidates.front().text == "START ROUND NOW",
            "Three adjacent words must produce one complete phrase");
    require(std::fabs(candidates.front().confidence - 0.72f) < 0.00001f,
            "Combining words must not inflate the weakest recognition confidence");
}

void dictionaryKeepsCtcBlankRawEntriesAndTrailingSpace() {
    std::istringstream dictionary(" \r\nA\r\n\r\n🙂\r\n");
    const auto labels = smartautoclicker::readPaddleCtcDictionary(dictionary);
    const std::vector<std::string> expected{"", " ", "A", "", "🙂", " "};
    require(labels == expected,
            "CTC dictionary must preserve raw entries and blank lines, strip CRLF, and append space");
    require(labels[1] == " " && labels.back() == " ",
            "The existing leading space must remain index 1 even when an appended space duplicates it");
}

void dictionaryDoesNotTrimOrDeduplicateEntries() {
    std::istringstream dictionary(" A \nA\nA\n ");
    const auto labels = smartautoclicker::readPaddleCtcDictionary(dictionary);
    const std::vector<std::string> expected{"", " A ", "A", "A", " ", " "};
    require(labels == expected,
            "Trimming labels or deduplicating entries would corrupt the model's character indices");
}

void resizedWidthUsesCeilingAndFixedTensorBounds() {
    require(smartautoclicker::PADDLE_CTC_INPUT_HEIGHT == 48 &&
            smartautoclicker::PADDLE_CTC_INPUT_WIDTH == 320,
            "The bundled SVTR_LCNet input must retain its fixed 48x320 dimensions");
    require(smartautoclicker::paddleCtcResizedWidth(101, 48) == 101,
            "An exact aspect ratio must retain its exact width");
    require(smartautoclicker::paddleCtcResizedWidth(101, 49) == 99,
            "Fractional aspect widths must round up rather than truncate");
    require(smartautoclicker::paddleCtcResizedWidth(1, 1000) == 1,
            "A very narrow positive crop must retain at least one pixel");
    require(smartautoclicker::paddleCtcResizedWidth(1000, 1) == 320,
            "Wide crops must remain bounded by the converted model's tensor width");
}

void resizedWidthDoesNotOverflowForLargeDimensions() {
    const int largest = std::numeric_limits<int>::max();
    require(smartautoclicker::paddleCtcResizedWidth(largest, largest) == 48,
            "Multiplication and ceiling addition must not overflow for maximum crop dimensions");
    require(smartautoclicker::paddleCtcResizedWidth(largest, 1) == 320,
            "Maximum crop width must clamp safely without integer overflow");
    require(smartautoclicker::paddleCtcResizedWidth(1, largest) == 1,
            "Maximum crop height must produce a positive bounded width");
}

void resizedWidthRejectsEmptyOrNegativeDimensions() {
    const std::vector<std::pair<int, int>> dimensions{{0, 48}, {10, 0}, {-1, 48}, {10, -1}};
    for (const auto& size : dimensions) {
        bool rejected = false;
        try {
            smartautoclicker::paddleCtcResizedWidth(size.first, size.second);
        } catch (const std::invalid_argument&) {
            rejected = true;
        }
        require(rejected, "Empty and negative source dimensions must be rejected before tensor preparation");
    }
}

void requireNormalizedZeroPadding(int resizedWidth, bool rightToLeft) {
    const int height = smartautoclicker::PADDLE_CTC_INPUT_HEIGHT;
    const int width = smartautoclicker::PADDLE_CTC_INPUT_WIDTH;
    std::vector<float> storage(static_cast<size_t>(height * width) + 2, -1.f);
    storage.front() = 1234.f;
    storage.back() = -1234.f;
    const int offset = rightToLeft ? width - resizedWidth : 0;
    for (int y = 0; y < height; ++y) {
        for (int x = offset; x < offset + resizedWidth; ++x) {
            storage[1 + y * width + x] = static_cast<float>((y * 13 + x * 7) % 201 - 100) / 100.f;
        }
    }
    const auto original = storage;
    smartautoclicker::clearPaddleCtcPadding(storage.data() + 1, resizedWidth, rightToLeft);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t index = static_cast<size_t>(1 + y * width + x);
            const bool inCrop = x >= offset && x < offset + resizedWidth;
            require(storage[index] == (inCrop ? original[index] : 0.f),
                    "Every row must retain normalized crop samples and reset only unused columns to exact zero");
        }
    }
    require(storage.front() == 1234.f && storage.back() == -1234.f,
            "Padding correction must remain inside one 48x320 channel");
}

void leftToRightPaddingIsNormalizedZeroOnEveryRow() {
    requireNormalizedZeroPadding(137, false);
    requireNormalizedZeroPadding(1, false);
}

void rightToLeftPaddingIsNormalizedZeroOnEveryRow() {
    requireNormalizedZeroPadding(123, true);
    requireNormalizedZeroPadding(1, true);
}

void fullWidthCropSamplesRemainUnchangedInBothDirections() {
    requireNormalizedZeroPadding(smartautoclicker::PADDLE_CTC_INPUT_WIDTH, false);
    requireNormalizedZeroPadding(smartautoclicker::PADDLE_CTC_INPUT_WIDTH, true);
}

void paddingRejectsInvalidWidthsWithoutMutatingChannel() {
    const int height = smartautoclicker::PADDLE_CTC_INPUT_HEIGHT;
    const int width = smartautoclicker::PADDLE_CTC_INPUT_WIDTH;
    std::vector<float> channel(static_cast<size_t>(height * width), -1.f);
    const auto original = channel;
    for (const int resizedWidth : {0, -1, width + 1, std::numeric_limits<int>::max()}) {
        for (const bool rightToLeft : {false, true}) {
            bool rejected = false;
            try {
                smartautoclicker::clearPaddleCtcPadding(channel.data(), resizedWidth, rightToLeft);
            } catch (const std::invalid_argument&) {
                rejected = true;
            }
            require(rejected, "Invalid resized widths must fail before modifying tensor padding");
            require(channel == original, "Rejected padding requests must preserve the entire tensor channel");
        }
    }
}

void largeTextCropRetainsPreviouslyClippedGlyphBars() {
    // The device's 120px START fixture has about 88px-tall glyphs. Its detector
    // interior was only 45px high, making the old 8px margins clip both T bars.
    const Box interior{79, 95, 329, 45};
    const Box expanded = smartautoclicker::paddleDbExpandedCrop(interior, 918, 240, 328, 44);
    requireBox(expanded, {49, 65, 389, 105}, "Large-word crop must use scale-dependent margins");
    require(expanded.y <= 75 && expanded.y + expanded.height >= 162,
            "The recovered crop must include the complete 88px-tall glyph, including both bars");
    require(interior.y - 8 > 75 && interior.y + interior.height + 8 < 162,
            "This regression fixture must demonstrate why the previous constant margin clipped the glyph");
}

void unclipDistanceScalesWithDetectedTextSize() {
    const double large = smartautoclicker::paddleDbUnclipDistance(328, 44);
    const double small = smartautoclicker::paddleDbUnclipDistance(164, 22);
    require(std::fabs(large - 2.0 * small) < 0.000001,
            "Doubling detected text dimensions must double the unclip distance");
    require(std::fabs(large - smartautoclicker::paddleDbUnclipDistance(44, 328)) < 0.000001,
            "Rotating the minimum-area rectangle must preserve its expansion distance");
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{60, 90, 165, 23}, 918, 240, 164, 22),
               {45, 75, 195, 53}, "Small text must not receive the large-word crop margin");
}

void tinyTextRetainsItsExistingMinimumMargins() {
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{20, 20, 6, 6}, 100, 100, 5, 5),
               {16, 12, 14, 22}, "Tiny words must retain at least the existing 4px/8px margins");
}

void expandedCropsStayInsideAllRoiEdges() {
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{2, 3, 100, 20}, 918, 240, 99, 19),
               {0, 0, 114, 35}, "Expansion must clamp at the ROI's left and top edges");
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{850, 205, 60, 35}, 918, 240, 59, 34),
               {833, 188, 85, 52}, "Expansion must clamp at the ROI's right and bottom edges");
}

void invalidCropGeometryDoesNotCreateAFalseRegion() {
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{20, 20, 0, 10}, 100, 100, 0, 9),
               {0, 0, 0, 0}, "An empty detector box must remain empty");
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{110, 110, 5, 5}, 100, 100, 4, 4),
               {100, 100, 0, 0}, "A box wholly outside content must not create a crop");
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{20, 20, 10, 10}, 100, 100,
                   std::numeric_limits<double>::quiet_NaN(), 9),
               {16, 12, 18, 26}, "Invalid minimum-area dimensions must retain bounded minimum margins");
    for (const auto& dimensions : std::vector<std::pair<int, int>>{{0, 100}, {100, 0}, {-1, 100}}) {
        bool rejected = false;
        try {
            smartautoclicker::paddleDbExpandedCrop(Box{20, 20, 10, 10}, dimensions.first, dimensions.second, 9, 9);
        } catch (const std::invalid_argument&) {
            rejected = true;
        }
        require(rejected, "Invalid ROI dimensions must be rejected before cropping");
    }
}

void expansionArithmeticDoesNotOverflow() {
    const int largest = std::numeric_limits<int>::max();
    const double largestDouble = std::numeric_limits<double>::max();
    require(std::isfinite(smartautoclicker::paddleDbUnclipDistance(largestDouble, largestDouble)),
            "Area/perimeter computation must avoid overflow for large finite dimensions");
    requireBox(smartautoclicker::paddleDbExpandedCrop(Box{largest - 12, largest - 11, 11, 10},
                   largest, largest, largestDouble, largestDouble),
               {0, 0, largest, largest}, "Expansion must clamp safely without overflowing integer coordinates");
}

void unclipOverlapStillAllowsDistinctAdjacentWords() {
    const std::vector<Block> blocks{
        {{10, 20, 110, 60}, "START", 0.98f},
        {{86, 20, 130, 60}, "ROUND", 0.91f},
    };
    const auto candidates = smartautoclicker::textLineCandidates(blocks, false);
    require(candidates.size() == 1 && candidates.front().text == "START ROUND",
            "Distinct expanded word boxes with 34px overlap must remain a phrase");
    requireBox(candidates.front().boundingBox, {10, 20, 206, 60}, "Expanded phrase must cover both word crops");
    const auto reversed = smartautoclicker::textLineCandidates(blocks, true);
    require(reversed.size() == 1 && reversed.front().text == "ROUND START",
            "Expanded overlap must support spatial right-to-left reading as well");
}

void extremeWordOverlapDoesNotInventAPhrase() {
    const std::vector<Block> blocks{
        {{10, 20, 110, 60}, "START", 0.98f},
        {{40, 20, 130, 60}, "ROUND", 0.91f},
    };
    require(smartautoclicker::textLineCandidates(blocks, false).empty(),
            "Boxes overlapping by more than half the smaller word width must not become a phrase");
    require(smartautoclicker::textLineCandidates(blocks, true).empty(),
            "Extreme overlap must remain invalid in right-to-left reading order");
}

void expandingWordsOnSeparateRowsDoesNotJoinThem() {
    const Box first = smartautoclicker::paddleDbExpandedCrop(Box{20, 30, 50, 20}, 300, 150, 49, 19);
    const Box second = smartautoclicker::paddleDbExpandedCrop(Box{84, 85, 62, 20}, 300, 150, 61, 19);
    const std::vector<Block> blocks{{first, "START", 0.98f}, {second, "ROUND", 0.91f}};
    require(smartautoclicker::textLineCandidates(blocks, false).empty(),
            "Size-dependent unclip must not join independent text rows");
}

void smallWordCropsExcludeNeighborStrokesWithoutLosingHeight() {
    const std::vector<Box> raw{{294, 106, 157, 29}, {453, 107, 171, 28}};
    const std::vector<Box> expanded{
        smartautoclicker::paddleDbExpandedCrop(raw[0], 918, 240, 156, 28),
        smartautoclicker::paddleDbExpandedCrop(raw[1], 918, 240, 170, 27),
    };
    const auto crops = smartautoclicker::paddleDbSeparateNeighborCrops(raw, expanded);
    requireBox(crops[0], {276, 88, 176, 65}, "START must end at the raw gap midpoint before the partial R");
    requireBox(crops[1], {452, 89, 190, 64}, "ROUND must begin at that same boundary after the partial T");
    require(crops[0].x + crops[0].width >= 444 && crops[1].x <= 462,
            "The boundary must retain the measured full T and R glyph edges");
    requireBox(raw[0], {294, 106, 157, 29}, "Boundary correction must not mutate original detector geometry");
}

void largeGlyphRecoveryRemainsUnchangedByNeighborCorrection() {
    const std::vector<Box> raw{{79, 95, 329, 45}, {471, 97, 365, 43}};
    const std::vector<Box> expanded{
        smartautoclicker::paddleDbExpandedCrop(raw[0], 918, 240, 328, 44),
        smartautoclicker::paddleDbExpandedCrop(raw[1], 918, 240, 364, 42),
    };
    const auto crops = smartautoclicker::paddleDbSeparateNeighborCrops(raw, expanded);
    requireBox(crops[0], expanded[0], "Large START must retain its recovered complete glyph crop");
    requireBox(crops[1], expanded[1], "Large ROUND must retain its existing safe crop");
}

void cropSeamsUseSpatialOrderAndSupportBothReadingDirections() {
    const std::vector<Box> raw{{453, 107, 171, 28}, {294, 106, 157, 29}};
    const std::vector<Box> expanded{{435, 89, 207, 64}, {276, 88, 193, 65}};
    const auto crops = smartautoclicker::paddleDbSeparateNeighborCrops(raw, expanded);
    requireBox(crops[0], {452, 89, 190, 64}, "Reversed detector order must preserve the ROUND crop slot");
    requireBox(crops[1], {276, 88, 176, 65}, "Reversed detector order must preserve the START crop slot");
    const std::vector<Block> blocks{{crops[0], "ROUND", 0.91f}, {crops[1], "START", 0.98f}};
    const auto ltr = smartautoclicker::textLineCandidates(blocks, false);
    const auto rtl = smartautoclicker::textLineCandidates(blocks, true);
    require(ltr.size() == 1 && ltr.front().text == "START ROUND" &&
            rtl.size() == 1 && rtl.front().text == "ROUND START",
            "Shared crop seams must preserve both spatial reading directions");
}

void threeWordSeamsOnlyNarrowPadding() {
    const std::vector<Box> raw{{30, 30, 60, 20}, {92, 31, 80, 20}, {174, 30, 50, 20}};
    const std::vector<Box> expanded{{10, 10, 100, 60}, {72, 11, 120, 60}, {154, 10, 90, 60}};
    const auto crops = smartautoclicker::paddleDbSeparateNeighborCrops(raw, expanded);
    requireBox(crops[0], {10, 10, 81, 60}, "First word must stop at its nearest neighbor seam");
    requireBox(crops[1], {91, 11, 82, 60}, "Middle word must retain both nearest neighbor constraints");
    requireBox(crops[2], {173, 10, 71, 60}, "Final word must begin at its nearest neighbor seam");
}

void differentRowsHeightsAndDiagonalLabelsKeepTheirCrops() {
    const Box first{30, 30, 60, 20};
    const std::vector<Box> neighbors{{92, 60, 80, 20}, {92, 15, 80, 50}, {92, 38, 80, 20}, {130, 30, 80, 20}};
    for (const auto& next : neighbors) {
        const std::vector<Box> raw{first, next};
        const std::vector<Box> expanded{{10, 10, 100, 60}, {next.x - 20, next.y - 20, next.width + 40, next.height + 40}};
        const auto crops = smartautoclicker::paddleDbSeparateNeighborCrops(raw, expanded);
        requireBox(crops[0], expanded[0], "Unrelated row, height, diagonal or column must not clip the first crop");
        requireBox(crops[1], expanded[1], "Unrelated row, height, diagonal or column must not clip the second crop");
    }
}

void verticalOverlappingAndNestedRawBoxesRemainUnchanged() {
    const std::vector<std::vector<Box>> examples{
        {{30, 30, 15, 40}, {47, 30, 15, 40}},
        {{30, 30, 60, 20}, {80, 30, 80, 20}},
        {{30, 30, 100, 20}, {50, 30, 40, 20}},
    };
    for (const auto& raw : examples) {
        std::vector<Box> expanded;
        for (const auto& box : raw) expanded.push_back({box.x - 20, box.y - 20, box.width + 40, box.height + 40});
        const auto crops = smartautoclicker::paddleDbSeparateNeighborCrops(raw, expanded);
        requireBox(crops[0], expanded[0], "Vertical, overlapping or nested text has no reliable horizontal seam");
        requireBox(crops[1], expanded[1], "Unsafe raw geometry must retain both original expansions");
    }
}

void sharedMidpointUsesSafeIntegerCoordinates() {
    const auto oddGap = smartautoclicker::paddleDbSeparateNeighborCrops(
        std::vector<Box>{{30, 30, 60, 20}, {93, 30, 80, 20}},
        std::vector<Box>{{10, 10, 100, 60}, {73, 10, 120, 60}});
    require(oddGap[0].x + oddGap[0].width == 91 && oddGap[1].x == 91,
            "An odd detector gap must use one shared exclusive integer boundary");
    const int largest = std::numeric_limits<int>::max();
    const auto largeCoordinates = smartautoclicker::paddleDbSeparateNeighborCrops(
        std::vector<Box>{{largest - 140, 10, 60, 20}, {largest - 78, 10, 60, 20}},
        std::vector<Box>{{largest - 160, 0, 100, 40}, {largest - 98, 0, 98, 40}});
    requireBox(largeCoordinates[0], {largest - 160, 0, 81, 40}, "Midpoint addition must not overflow large coordinates");
    requireBox(largeCoordinates[1], {largest - 79, 0, 79, 40}, "Crop narrowing must stay within original integer bounds");
}

void neighborCorrectionRequiresCorrespondingBoxes() {
    require(smartautoclicker::paddleDbSeparateNeighborCrops(std::vector<Box>{}, std::vector<Box>{}).empty(),
            "An empty detection must remain empty");
    bool rejected = false;
    try {
        smartautoclicker::paddleDbSeparateNeighborCrops(std::vector<Box>{{30, 30, 60, 20}}, std::vector<Box>{});
    } catch (const std::invalid_argument&) {
        rejected = true;
    }
    require(rejected, "Raw detector regions and expanded crops must have matching indices");
}

void bundledLatinLabelsMatchTheRecognitionOutput(const char* dictionaryPath, const char* modelPath) {
    std::ifstream dictionary(dictionaryPath);
    require(dictionary.is_open(), "The bundled Latin dictionary must be readable");
    const auto labels = smartautoclicker::readPaddleCtcDictionary(dictionary);
    require(labels.size() == 187, "Bundled Latin recognition must have exactly 187 CTC labels");
    require(labels.front().empty() && labels[1] == " " && labels.back() == " ",
            "Bundled Latin CTC blank and both space indices must match training");

    std::ifstream model(modelPath);
    require(model.is_open(), "The bundled Latin NCNN parameter file must be readable");
    int outputLabels = -1;
    std::string line;
    while (std::getline(model, line)) {
        std::istringstream tokens(line);
        std::string layer;
        tokens >> layer;
        if (layer != "Gemm") continue;
        std::string token;
        while (tokens >> token) {
            if (token.rfind("8=", 0) == 0) outputLabels = std::stoi(token.substr(2));
        }
    }
    require(outputLabels == 187, "Bundled Latin output Gemm must expose 187 recognition labels");
    require(static_cast<size_t>(outputLabels) == labels.size(),
            "The dictionary and recognition tensor widths must agree");
}

void wordPositionsUseCtcTimeRatherThanEqualCharacterWidths() {
    const std::vector<smartautoclicker::CtcTextToken> tokens{
        {"A", 10, 12, .9f}, {" ", 30, 32, .1f}, {"B", 50, 52, .7f},
    };
    const auto words = smartautoclicker::paddleCtcWords(tokens, 80, 320, false);
    require(words.size() == 2 && words[0].text == "A" && words[1].text == "B", "CTC spaces split words");
    require(std::abs(words[0].right - 84.0 / 320) < 1e-9 &&
            std::abs(words[1].left - 164.0 / 320) < 1e-9, "CTC alignment determines unequal word extents");
    require(words[0].left == 0 && words[1].right == 1, "Crop ends bound the first and last words");
    require(std::abs(words[0].confidence - .9f) < 1e-6 && std::abs(words[1].confidence - .7f) < 1e-6,
            "Whitespace confidence does not dilute word confidence");
}

void wordPositionsExcludePaddingAndPreserveLogicalRtlOrder() {
    const std::vector<smartautoclicker::CtcTextToken> rtl{
        {"ب", 44, 46, .8f}, {"\xC2\xA0", 54, 56, .9f}, {"ا", 64, 66, .7f},
    };
    const auto words = smartautoclicker::paddleCtcWords(rtl, 80, 160, true);
    require(words.size() == 2 && words[0].text == "ا" && words[1].text == "ب", "Logical RTL text is reversed once");
    require(words[0].left == .5 && words[0].right == 1 && words[1].left == 0 && words[1].right == .25,
            "Right-aligned tensor padding must not become crop pixels");
    const std::vector<smartautoclicker::CtcTextToken> ltr{
        {"A", 10, 12, .9f}, {" ", 20, 22, .1f}, {"B", 30, 32, .7f},
    };
    const auto padded = smartautoclicker::paddleCtcWords(ltr, 80, 160, false);
    require(std::abs(padded[0].right - .4) < 1e-9 && std::abs(padded[1].left - .65) < 1e-9,
            "Left-aligned content is mapped through its actual resized width");
}

void wordPixelExtentsAccountForClockwiseVerticalCrops() {
    const smartautoclicker::CtcTextWord word{"word", .25, .5, .9f};
    require(smartautoclicker::paddleCtcWordPixelExtent(word, 101, false) == std::make_pair(25, 51),
            "Horizontal bounds round outward");
    require(smartautoclicker::paddleCtcWordPixelExtent(word, 200, true) == std::make_pair(100, 150),
            "Clockwise crop positions map back along the original vertical axis");
    require(smartautoclicker::paddleCtcWords({}, 80, 320, false).empty(), "Empty recognition invents no word");
    require(smartautoclicker::paddleCtcWords({{" ", 1, 2, .5f}}, 80, 320, false).empty(),
            "Whitespace-only recognition invents no word");
    for (const auto& invalid : std::vector<std::vector<smartautoclicker::CtcTextToken>>{
            {{"x", -1, 2, .9f}}, {{"x", 2, 2, .9f}}, {{"x", 1, 81, .9f}},
            {{"x", 1, 5, .9f}, {"y", 4, 6, .9f}}}) {
        bool rejected = false;
        try { smartautoclicker::paddleCtcWords(invalid, 80, 320, false); }
        catch (const std::invalid_argument&) { rejected = true; }
        require(rejected, "Invalid model alignments must not invent geometry");
    }
}

void detectorInputPreservesOrdinarySizesAndStridePadding() {
    const auto small = smartautoclicker::paddleDbInputSize(321, 479);
    require(small.width == 321 && small.height == 479 &&
            small.paddedWidth == 352 && small.paddedHeight == 480,
            "Below-cap OCR regions retain their pixels and receive only stride padding");
    const auto landscape = smartautoclicker::paddleDbInputSize(1920, 1080);
    require(landscape.width == 960 && landscape.height == 540 &&
            landscape.paddedWidth == 960 && landscape.paddedHeight == 544,
            "Ordinary landscape OCR input still fits its existing detector cap");
    const auto portrait = smartautoclicker::paddleDbInputSize(1080, 1920);
    require(portrait.width == 540 && portrait.height == 960 &&
            portrait.paddedWidth == 544 && portrait.paddedHeight == 960,
            "Portrait OCR input applies the same scaling on the transposed axes");
    const auto boundary = smartautoclicker::paddleDbInputSize(961, 640);
    require(boundary.width == 960 && boundary.height == 639 &&
            boundary.paddedWidth == 960 && boundary.paddedHeight == 640,
            "Just-over-cap OCR regions use exact integer ratios before stride padding");
}

void detectorInputKeepsThinRegionsNonempty() {
    const auto wide = smartautoclicker::paddleDbInputSize(4000, 1);
    require(wide.width == 960 && wide.height == 1 &&
            wide.paddedWidth == 960 && wide.paddedHeight == 32,
            "Downscaling a wide one-pixel region must not produce an empty resize");
    const auto tall = smartautoclicker::paddleDbInputSize(1, 4000);
    require(tall.width == 1 && tall.height == 960 &&
            tall.paddedWidth == 32 && tall.paddedHeight == 960,
            "Downscaling a tall one-pixel region must not produce an empty resize");
    const auto pixel = smartautoclicker::paddleDbInputSize(1, 1);
    require(pixel.width == 1 && pixel.height == 1 &&
            pixel.paddedWidth == 32 && pixel.paddedHeight == 32,
            "A single pixel remains a valid padded detector input");
    const auto scaled = smartautoclicker::ocrInputSize(2000, 1, 2);
    const auto detector = smartautoclicker::paddleDbInputSize(scaled.width, scaled.height);
    require(detector.width == 960 && detector.height == 1,
            "Explicit OCR input scaling must not reintroduce an empty detector axis");
}

void detectorInputBoundsLargeDimensionsAndRejectsEmptyRegions() {
    const int largest = std::numeric_limits<int>::max();
    const auto square = smartautoclicker::paddleDbInputSize(largest, largest);
    require(square.width == 960 && square.height == 960 &&
            square.paddedWidth == 960 && square.paddedHeight == 960,
            "Source dimension multiplication must not overflow before fitting the detector");
    const auto wide = smartautoclicker::paddleDbInputSize(largest, 1);
    const auto tall = smartautoclicker::paddleDbInputSize(1, largest);
    require(wide.width == 960 && wide.height == 1 && tall.width == 1 && tall.height == 960,
            "Extreme aspect ratios preserve nonempty axes without overflowing");
    for (const auto& size : std::vector<std::pair<int, int>>{
            {0, 1}, {1, 0}, {-1, 10}, {10, -1}, {0, 0},
            {std::numeric_limits<int>::min(), largest}}) {
        bool rejected = false;
        try { smartautoclicker::paddleDbInputSize(size.first, size.second); }
        catch (const std::invalid_argument&) { rejected = true; }
        require(rejected, "Empty or negative OCR regions must fail before resize or padding");
    }
}

void ocrInputScalingUsesRoundedRasterSizesAndPreservesLargeDefaultRegions() {
    const auto up = smartautoclicker::ocrInputSize(101, 51, 1.5);
    require(up.width == 152 && up.height == 77, "OCR input dimensions round independently");
    const auto down = smartautoclicker::ocrInputSize(201, 101, .5);
    require(down.width == 101 && down.height == 51, "Fractional OCR scale remains meaningful");
    const auto large = smartautoclicker::ocrInputSize(3840, 2160, 1);
    require(large.width == 3840 && large.height == 2160, "Unscaled large display reads must not regress");
    const auto smaller = smartautoclicker::ocrInputSize(3840, 2160, .9);
    require(smaller.width == 3456 && smaller.height == 1944, "Downscaling a large region remains available");
}

void scaledOcrBoxesRestoreOriginalPixelsAndClipAtRoiEdges() {
    const auto input = smartautoclicker::ocrInputSize(101, 51, 1.5);
    requireBox(smartautoclicker::restoreOcrBounds(Box{15, 7, 31, 20}, 101, 51, input),
        Box{9, 4, 22, 14}, "Outward bounds use actual rounded input ratios");
    requireBox(smartautoclicker::restoreOcrBounds(Box{-10, -20, 200, 120}, 101, 51, input),
        Box{0, 0, 101, 51}, "Restored boxes stay inside the original ROI");
    const auto down = smartautoclicker::ocrInputSize(201, 101, .5);
    requireBox(smartautoclicker::restoreOcrBounds(Box{100, 50, 1, 1}, 201, 101, down),
        Box{199, 99, 2, 2}, "The final downscaled pixel includes the source's final row and column");
    requireBox(smartautoclicker::restoreOcrBounds(Box{200, 200, 20, 20}, 101, 51, input),
        Box{}, "Completely outside observations remain empty");
    requireBox(smartautoclicker::restoreOcrBounds(Box{10, 20, 30, 40}, 100, 100, {100, 100}),
        Box{10, 20, 30, 40}, "Scale one preserves existing coordinates exactly");
}

void ocrInputScalingRejectsUnsafeDimensionsBeforeAllocatingPixels() {
    for (double scale : {0.0, -1.0, 1e-300, 1e300, std::numeric_limits<double>::infinity(),
            std::numeric_limits<double>::quiet_NaN(), 100.0}) {
        bool rejected = false;
        try { smartautoclicker::ocrInputSize(100, 100, scale); }
        catch (const std::invalid_argument&) { rejected = true; }
        require(rejected, "Invalid or excessive OCR scale must fail before resize");
    }
    bool rejected = false;
    try { smartautoclicker::ocrInputSize(3840, 2160, 1.1); }
    catch (const std::invalid_argument&) { rejected = true; }
    require(rejected, "Upscaling a large ROI must not exceed its existing pixel allocation budget");
}

void nativeNumberParsingFollowsTheSharedFormatCases(const std::string& path) {
    std::ifstream input(path);
    require(input.is_open(), "The shared numeric grammar fixture is missing");
    std::string row;
    size_t cases = 0;
    while (std::getline(input, row)) {
        if (!row.empty() && row.back() == '\r') row.pop_back();
        if (row.empty() || row.front() == '#') continue;
        const auto first = row.find('\t');
        const auto second = row.find('\t', first == std::string::npos ? first : first + 1);
        require(first != std::string::npos && second != std::string::npos && row.find('\t', second + 1) == std::string::npos,
                "Numeric fixture rows must have exactly three fields");
        const auto formatName = row.substr(0, first);
        smartautoclicker::NumberFormat format;
        if (formatName == "auto") format = smartautoclicker::NumberFormat::AUTO;
        else if (formatName == "dot_decimal") format = smartautoclicker::NumberFormat::DOT_DECIMAL;
        else if (formatName == "comma_decimal") format = smartautoclicker::NumberFormat::COMMA_DECIMAL;
        else throw std::runtime_error("Unknown numeric fixture format");
        const auto encoded = row.substr(first + 1, second - first - 1);
        std::string text;
        for (size_t i = 0; i < encoded.size(); ++i) {
            if (encoded[i] != '\\') text += encoded[i];
            else {
                require(++i < encoded.size(), "Unfinished numeric fixture escape");
                if (encoded[i] == 'n') text += '\n';
                else if (encoded[i] == 'r') text += '\r';
                else if (encoded[i] == 't') text += '\t';
                else throw std::runtime_error("Unknown numeric fixture escape");
            }
        }
        const auto expected = row.substr(second + 1);
        const auto actual = smartautoclicker::parseOcrNumber(text, format);
        const std::string message = "Numeric grammar disagreed for " + formatName + ": " + encoded;
        if (expected == "None") require(!actual, message);
        else {
            const double value = std::stod(expected);
            require(actual && std::abs(*actual - value) <= std::max(1.0, std::abs(value)) * 1e-12, message);
        }
        ++cases;
    }
    require(cases >= 60, "The shared numeric grammar fixture lost its normal and invalid cases");
}

void numberParsingRejectsSentinelsOverflowAndInvalidFormatsAndIgnoresGlobalLocale() {
    using smartautoclicker::NumberFormat;
    using smartautoclicker::parseOcrNumber;
    require(!parseOcrNumber(std::string(400, '9'), NumberFormat::AUTO), "Overflow must have no numeric value, never a sentinel");
    require(!parseOcrNumber(std::string(4097, '0'), NumberFormat::AUTO), "Oversized number input must be rejected");
    require(!parseOcrNumber("1", static_cast<NumberFormat>(99)), "Unknown native formats must not guess a value");
    const auto zero = parseOcrNumber("0", NumberFormat::AUTO);
    require(zero && *zero == 0, "A parsed zero must remain a present numeric observation");
    struct CommaPunctuation : std::numpunct<char> {
        char do_decimal_point() const override { return ','; }
        char do_thousands_sep() const override { return '.'; }
        std::string do_grouping() const override { return "\3"; }
    };
    struct RestoreLocale {
        std::locale original;
        ~RestoreLocale() { std::locale::global(original); }
    } restore{std::locale()};
    std::locale::global(std::locale(restore.original, new CommaPunctuation));
    const auto dot = parseOcrNumber("1,234.5", NumberFormat::DOT_DECIMAL);
    const auto comma = parseOcrNumber("1.234,5", NumberFormat::COMMA_DECIMAL);
    require(dot && comma && *dot == 1234.5 && *comma == 1234.5,
            "Explicit numeric formats must not depend on the process locale");
    require(!parseOcrNumber("1,234", NumberFormat::AUTO), "Changing locale must not resolve an ambiguous Auto reading");
}

void ctcDecodingPreservesBlankSeparationRepeatedLabelsAndWordAlignments() {
    const std::vector<std::string> dictionary{"", "A", "B", " "};
    const std::vector<std::vector<float>> probabilities{
        {1.f, 0.f, 0.f, 0.f}, {0.f, .9f, 0.f, 0.f}, {0.f, .7f, 0.f, 0.f},
        {.99f, 0.f, 0.f, 0.f}, {0.f, .8f, 0.f, 0.f}, {0.f, 0.f, 0.f, .5f},
        {0.f, 0.f, .6f, 0.f}, {0.f, 0.f, .4f, 0.f},
    };
    const auto decode = [&](bool aligned) {
        return smartautoclicker::decodePaddleCtc(dictionary, probabilities.size(), dictionary.size(), false, aligned,
            [&](int row) { return probabilities[row].data(); });
    };
    const auto plain = decode(false);
    const auto aligned = decode(true);
    require(plain.text == "AA B" && aligned.text == plain.text, "A blank separates repeated CTC characters");
    require(std::abs(plain.confidence - .7f) < 1e-6 && aligned.confidence == plain.confidence,
            "CTC confidence counts emitted labels once, preserving its existing first-emission policy");
    require(plain.alignedTokens.empty() && aligned.alignedTokens.size() == 4,
            "Word positions are optional and do not change recognized text/confidence");
    const auto& first = aligned.alignedTokens[0];
    const auto& second = aligned.alignedTokens[1];
    const auto& last = aligned.alignedTokens[3];
    require(first.text == "A" && first.begin == 1 && first.end == 3 && second.begin == 4 && second.end == 5 &&
            last.text == "B" && last.begin == 6 && last.end == 8,
            "Repeated CTC emissions extend their existing aligned token without duplicating it");
    const auto words = smartautoclicker::paddleCtcWords(aligned.alignedTokens, probabilities.size(), 320, false);
    require(words.size() == 2 && words[0].text == "AA" && words[1].text == "B",
            "Decoded labels must remain compatible with model-aligned word geometry");
}

void ctcDecodingPreservesUtf8RtlAndDuplicateDictionaryEntries() {
    const std::vector<std::string> dictionary{"", "ب", "ا", " ", " "};
    const std::vector<std::vector<float>> probabilities{{0, .8f, 0, 0, 0}, {0, 0, .9f, 0, 0},
        {0, 0, 0, .9f, 0}, {0, 0, 0, 0, .9f}};
    const auto result = smartautoclicker::decodePaddleCtc(dictionary, probabilities.size(), dictionary.size(), true, true,
        [&](int row) { return probabilities[row].data(); });
    require(result.text == "  اب", "RTL reverses token order once, preserving UTF-8 bytes and distinct space labels");
    require(result.alignedTokens.size() == 4 && result.alignedTokens[0].text == "ب" && result.alignedTokens[1].text == "ا",
            "Aligned tokens stay in tensor order for the separate RTL word mapping");
}

void ctcDecodingDistinguishesRealBlankSequencesFromInvalidModelOutput() {
    using smartautoclicker::decodePaddleCtc;
    const std::vector<std::string> dictionary{"", "A"};
    const std::vector<float> blank{1.f, 0.f};
    const auto empty = decodePaddleCtc(dictionary, 3, 2, false, true, [&](int) { return blank.data(); });
    require(empty.text.empty() && empty.confidence == 0 && empty.alignedTokens.empty(),
            "Successful blank recognition remains an ordinary empty observation");
    for (const auto& shape : std::vector<std::pair<int, int>>{{0, 2}, {-1, 2}, {1, 0}, {1, 1}, {1, 3}}) {
        bool rejected = false;
        int rows = 0;
        try { decodePaddleCtc(dictionary, shape.first, shape.second, false, false,
            [&](int) { ++rows; return blank.data(); }); }
        catch (const std::runtime_error&) { rejected = true; }
        require(rejected && rows == 0, "Invalid CTC shapes/dictionary lengths must fail before reading tensor memory");
    }
    bool rejected = false;
    try { decodePaddleCtc(std::vector<std::string>{"not blank", "A"}, 1, 2, false, false,
        [&](int) { return blank.data(); }); }
    catch (const std::runtime_error&) { rejected = true; }
    require(rejected, "CTC label zero must agree with the blank dictionary entry");
    rejected = false;
    try { decodePaddleCtc(dictionary, 1, 2, false, false, [](int) -> const float* { return nullptr; }); }
    catch (const std::runtime_error&) { rejected = true; }
    require(rejected, "An absent probability row must be an error, not an empty string");
    for (const float invalid : {-.1f, 1.1f, std::numeric_limits<float>::infinity(),
            -std::numeric_limits<float>::infinity(), std::numeric_limits<float>::quiet_NaN()}) {
        const std::vector<float> scores{1.f, invalid};
        rejected = false;
        try { decodePaddleCtc(dictionary, 1, 2, false, false, [&](int) { return scores.data(); }); }
        catch (const std::runtime_error&) { rejected = true; }
        require(rejected, "Invalid probabilities must fail even when the winning label would be blank");
    }
    const std::vector<float> valid{0.f, .95f};
    const auto recovered = decodePaddleCtc(dictionary, 1, 2, false, false, [&](int) { return valid.data(); });
    require(recovered.text == "A", "A failed decode must not poison a later valid observation");
}

} // namespace

int main(int argc, char** argv) {
    if (argc != 4) {
        std::cerr << "Expected bundled Latin dictionary, NCNN parameters and numeric grammar paths\n";
        return 2;
    }
    const std::vector<std::pair<std::string, std::function<void()>>> tests{
        {"adjacent words and union bounds", adjacentWordsUseGeometryAndUnionBounds},
        {"lowercase and unchanged single blocks", lowercaseAndOriginalSingleBlocksArePreserved},
        {"separate rows", separateRowsNeverBecomeOnePhrase},
        {"large column gaps", largeColumnGapsNeverBecomeOnePhrase},
        {"duplicate boxes", duplicateBoxesDoNotRepeatWordsOrLowerConfidence},
        {"contained boxes", containedBoxesDoNotInventExtraWords},
        {"unrecognized and empty blocks", unrecognizedBlocksInterruptAPhrase},
        {"block whitespace", blockWhitespaceIsTrimmedWithoutMutatingRecognition},
        {"right-to-left reading order", rightToLeftUsesSpatialReadingOrder},
        {"recognition confidence", phraseConfidenceIsTheWeakestRecognizedWord},
        {"CTC CRLF and blank labels", dictionaryKeepsCtcBlankRawEntriesAndTrailingSpace},
        {"CTC raw duplicate labels", dictionaryDoesNotTrimOrDeduplicateEntries},
        {"CTC decode repeat and blank alignment", ctcDecodingPreservesBlankSeparationRepeatedLabelsAndWordAlignments},
        {"CTC decode UTF-8 RTL and duplicate dictionary entries", ctcDecodingPreservesUtf8RtlAndDuplicateDictionaryEntries},
        {"CTC decode absence versus invalid output", ctcDecodingDistinguishesRealBlankSequencesFromInvalidModelOutput},
        {"CTC aligned word extents", wordPositionsUseCtcTimeRatherThanEqualCharacterWidths},
        {"CTC word padding and RTL", wordPositionsExcludePaddingAndPreserveLogicalRtlOrder},
        {"CTC vertical word mapping and invalid intervals", wordPixelExtentsAccountForClockwiseVerticalCrops},
        {"DB detector input fit and stride padding", detectorInputPreservesOrdinarySizesAndStridePadding},
        {"DB detector nonempty thin regions", detectorInputKeepsThinRegionsNonempty},
        {"DB detector bounded and invalid dimensions", detectorInputBoundsLargeDimensionsAndRejectsEmptyRegions},
        {"OCR input scaling and large defaults", ocrInputScalingUsesRoundedRasterSizesAndPreservesLargeDefaultRegions},
        {"OCR original-pixel bounds after input scaling", scaledOcrBoxesRestoreOriginalPixelsAndClipAtRoiEdges},
        {"OCR invalid scale and allocation limits", ocrInputScalingRejectsUnsafeDimensionsBeforeAllocatingPixels},
        {"number parsing shared grammar", [&] { nativeNumberParsingFollowsTheSharedFormatCases(argv[3]); }},
        {"number parsing failures and locale", numberParsingRejectsSentinelsOverflowAndInvalidFormatsAndIgnoresGlobalLocale},
        {"CTC resize ceiling and fixed tensor bounds", resizedWidthUsesCeilingAndFixedTensorBounds},
        {"CTC resize dimension overflow", resizedWidthDoesNotOverflowForLargeDimensions},
        {"CTC resize invalid dimensions", resizedWidthRejectsEmptyOrNegativeDimensions},
        {"CTC normalized-zero left-to-right padding", leftToRightPaddingIsNormalizedZeroOnEveryRow},
        {"CTC normalized-zero right-to-left padding", rightToLeftPaddingIsNormalizedZeroOnEveryRow},
        {"CTC full-width crop preservation", fullWidthCropSamplesRemainUnchangedInBothDirections},
        {"CTC invalid padding widths", paddingRejectsInvalidWidthsWithoutMutatingChannel},
        {"DB large glyph crop recovery", largeTextCropRetainsPreviouslyClippedGlyphBars},
        {"DB size-dependent unclip", unclipDistanceScalesWithDetectedTextSize},
        {"DB tiny-text minimum margins", tinyTextRetainsItsExistingMinimumMargins},
        {"DB ROI edge clamping", expandedCropsStayInsideAllRoiEdges},
        {"DB invalid crop geometry", invalidCropGeometryDoesNotCreateAFalseRegion},
        {"DB expansion arithmetic overflow", expansionArithmeticDoesNotOverflow},
        {"unclipped adjacent word overlap", unclipOverlapStillAllowsDistinctAdjacentWords},
        {"extreme word overlap", extremeWordOverlapDoesNotInventAPhrase},
        {"unclipped independent rows", expandingWordsOnSeparateRowsDoesNotJoinThem},
        {"DB small-word neighbor stroke exclusion", smallWordCropsExcludeNeighborStrokesWithoutLosingHeight},
        {"DB large glyph recovery preservation", largeGlyphRecoveryRemainsUnchangedByNeighborCorrection},
        {"DB geometric seams and reading direction", cropSeamsUseSpatialOrderAndSupportBothReadingDirections},
        {"DB three-word padding seams", threeWordSeamsOnlyNarrowPadding},
        {"DB unrelated text regions", differentRowsHeightsAndDiagonalLabelsKeepTheirCrops},
        {"DB vertical and overlapping raw regions", verticalOverlappingAndNestedRawBoxesRemainUnchanged},
        {"DB shared midpoint arithmetic", sharedMidpointUsesSafeIntegerCoordinates},
        {"DB corresponding crop indices", neighborCorrectionRequiresCorrespondingBoxes},
        {"bundled Latin model label alignment", [&] {
            bundledLatinLabelsMatchTheRecognitionOutput(argv[1], argv[2]);
        }},
    };
    try {
        for (const auto& test : tests) {
            test.second();
            std::cout << "PASS " << test.first << '\n';
        }
        std::cout << "Native OCR contracts passed: " << tests.size() << " checks\n";
        return 0;
    } catch (const std::exception& error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
