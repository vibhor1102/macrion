/*
 * Copyright (C) 2026 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
#ifndef MACRION_TEXT_MATCHER_HPP
#define MACRION_TEXT_MATCHER_HPP

#include <opencv2/core/types.hpp>
#include <map>
#include <net.h>
#include <limits>

#include "text_matching_result.hpp"
#include "fuzzy_substring.hpp"
#include "ocr_number_parser.hpp"
#include "ocr_roi_skip.hpp"
#include "detection/text_detector.hpp"
#include "recognition/text_recognizer.hpp"
#include "../../images/screen_image.hpp"

namespace smartautoclicker {

    /**
     * Orchestrates the text matching process by combining text detection and recognition.
     * It locates text areas on the screen, converts them to strings using OCR, and compares
     * the results against a target condition using fuzzy string matching.
     */
    class TextMatcher {

    private:
        /** Handles the localization of text bounding boxes. */
        std::unique_ptr<TextDetector> textLocator;
        /** Handles the conversion of image crops to text. */
        std::unique_ptr<TextRecognizer> textRecognizer;

        /** Reusable scratch buffers for exact multi-window fuzzy substring matching. */
        FuzzySubstringScratch fuzzyScratch;

        /** Stores the result of the most recent match operation. */
        TextMatchingResult currentMatchingResult;

        std::string defaultRecognitionModelId;

        struct OcrRoiCacheEntry {
            cv::Rect detectionArea;
            std::string recognitionModelId;
            std::vector<TextRecognizerResult> results;
        };

        /** Bounded cache of raw OCR results for repeated checks on the same frame and ROI. */
        uint64_t cachedFrameId = 0;
        std::vector<OcrRoiCacheEntry> ocrRoiCache;
        static constexpr size_t kMaxOcrRoiCacheEntries = 16;

        /** Cross-frame 3-tier exact pixel-hash LRU cache (32 entries) surviving unrelated screen motion. */
        static constexpr size_t kMaxCrossFrameOcrEntries = 32;
        ocr_opt::BoundedLruCache<uint64_t, std::vector<TextRecognizerResult>> crossFrameOcrCache{kMaxCrossFrameOcrEntries};

        /**
         * Runs the text detection and recognition on a specific area of the screen.
         * @param screenImage The source screen capture.
         * @param detectionArea The region of the screen to search in.
         * @param recognitionModelId The identifier of the recognition model to use.
         *
         * @return A list of recognition results containing the text and confidence for each detected block.
         */
        std::vector<TextRecognizerResult> recognizeText(
                const ScreenImage& screenImage,
                const cv::Rect& detectionArea,
                const std::string& recognitionModelId);

        /**
         * Finds the best substring match within the recognized text.
         * Useful when the target text is part of a larger detected block.
         *
         * @return The highest similarity score found.
         */
        float bestSubstringSimilarity(const std::string& recognized, const std::string& target, float minSimilarity = 0.80f);

    public:
        /** Resets the matcher state for a new search. */
        void clearResults();
        [[nodiscard]] const TextMatchingResult* getMatchingResult() const { return &currentMatchingResult; }

        /**
         * Initializes the underlying detector and recognizer.
         * @param detectionModelPath Path to the detection model folder.
         * @param recognitionModelPath Path to the recognition model directory.
         *
         * @return true if both components initialized successfully.
         */
        bool init(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels);

        bool isInitialized() const;

        static bool isRoiValidForMatching(const cv::Rect& screenRoi, const cv::Rect& roi);

        /**
         * Performs text detection and recognition on a specific area of the screen.
         * Results are stored internally and can be retrieved with getMatchingResults().
         *
         * @param screenImage The source screen capture.
         * @param conditionText The text to look for.
         * @param recognitionModelId The identifier of the recognition model provided with [init].
         * @param detectionArea The region of the screen to search in.
         * @param threshold Confidence threshold for the detection/recognition.
         */
        TextMatchingResult* matchText(
                const ScreenImage& screenImage,
                const std::string& conditionText,
                const std::string& recognitionModelId,
                const cv::Rect& detectionArea,
                int threshold);

        /**
         * Performs text detection and recognition on a specific area of the screen to find a number.
         * Results are stored internally and can be retrieved with getMatchingResults().
         *
         * @param screenImage The source screen capture.
         * @param detectionArea The region of the screen to search in.
         * @param threshold Confidence threshold for the detection/recognition.
         */
        TextMatchingResult* matchNumber(
                const ScreenImage& screenImage,
                const cv::Rect& detectionArea,
                int threshold,
                NumberFormat numberFormat = NumberFormat::AUTO);
    };
}

#endif //MACRION_TEXT_MATCHER_HPP
