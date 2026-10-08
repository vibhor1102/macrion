/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */

#include "detector/matching/text/text_line_candidates.hpp"
#include "detector/matching/text/recognition/paddle_ctc_dictionary.hpp"

#include <cmath>
#include <fstream>
#include <functional>
#include <iostream>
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

} // namespace

int main(int argc, char** argv) {
    if (argc != 3) {
        std::cerr << "Expected bundled Latin dictionary and NCNN parameter paths\n";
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
