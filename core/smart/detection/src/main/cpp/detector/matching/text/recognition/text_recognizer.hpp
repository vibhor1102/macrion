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
#ifndef MACRION_TEXT_RECOGNIZER_HPP
#define MACRION_TEXT_RECOGNIZER_HPP

#include <opencv2/core.hpp>
#include <map>
#include <memory>
#include <net.h>

#include "../detection/text_detector_result.hpp"
#include "../ocr_svtr_pack.hpp"
#include "alphabet_recognizer.hpp"
#include "ocr_incremental_backbone.hpp"
#include "paddle_ctc_input.hpp"
#include "text_recognizer_result.hpp"

namespace smartautoclicker {

    /**
     * Opt-in execution mode for TextRecognizer::recognizeText().
     * Default is Baseline so existing production behavior is completely unchanged.
     */
    enum class TextRecognizerFastPathMode {
        /** Original unmodified fixed-320 SVTR (num_threads=1) path (default). */
        Baseline,
        /** Exact #150 5-stage incremental split-backbone (compTail=false, SHA-256 allowlisted). */
        ExactSplitBackbone,
        /** Approximate #132 single dynamic-width SVTR net [48..320] (num_threads=4). */
        SvtrDynamic,
        /** Approximate #132 gutter-isolated multi-crop packer with isolated dynamic fallback. */
        SvtrPackWithIsolatedFallback,
    };

    struct TextRecognizerFastPathStats {
        size_t packedBatches = 0;
        size_t packedCropsAccepted = 0;
        size_t isolatedFallbacks = 0;
        size_t dynamicCrops = 0;
        size_t splitBackboneCalls = 0;
        size_t splitBackboneFallbacks = 0;
    };

    /**
     * Handles the recognition of text (OCR) within detected text areas.
     * Uses an NCNN-based model (typically PaddleOCR's CRNN recognizer) to convert
     * image crops into character strings.
     */
    class TextRecognizer {

    public:

        bool isInitialized = false;

        /**
         * Initialize the recognizer and load models/dictionary.
         * @param assetManager The Android Asset Manager for loading assets.
         * @return true if initialization succeeded, false otherwise.
         */
        bool init(const std::map<std::string, std::string>& recognitionModels);

        /**
         * Recognizes text within the provided detection results.
         * @param recognitionModelId The identifier of the recognition model provided with [init].
         * @param detectionResults List of crops and their bounding boxes from a TextDetector.
         * @return A list of recognition results containing the text and confidence for each crop.
         */
        std::vector<TextRecognizerResult> recognizeText(
                const std::string& recognitionModelId,
                const std::vector<TextDetectorResult>& detectionResults,
                cv::Point roiOrigin = {0, 0});

        /** Opt-in fast-path selector (defaults to Baseline). */
        void setFastPathMode(TextRecognizerFastPathMode mode) { fastPathMode = mode; }
        [[nodiscard]] TextRecognizerFastPathMode getFastPathMode() const { return fastPathMode; }
        [[nodiscard]] const TextRecognizerFastPathStats& getLastStats() const { return lastStats; }

    private:

        /** PP-OCR normalization mean values. */
        static constexpr float meanVals[3] = {
                127.5f,
                127.5f,
                127.5f
        };

        /** PP-OCR normalization scale values. */
        static constexpr float normVals[3] = {
                1.f / 127.5f,
                1.f / 127.5f,
                1.f / 127.5f
        };

        std::map<std::string, AlphabetRecognizer> alphabetRecognizers;

        /** Reusable buffer for aspect-preserving height-48 strip resizing. */
        cv::Mat stripBuffer;
        /** Reusable buffer for padding, pre-allocated to max size in init. */
        cv::Mat paddedBuffer;

        /** Opt-in fast-path state (default-OFF: Baseline). Not thread-safe across concurrent calls. */
        TextRecognizerFastPathMode fastPathMode = TextRecognizerFastPathMode::Baseline;
        TextRecognizerFastPathStats lastStats{};
        SvtrPackConfig svtrPackConfig{};
        std::map<std::string, std::unique_ptr<OcrIncrementalBackbone>> incrementalBackbones;
        std::map<std::string, bool> incrementalInitAttempted;

        /** Preprocesses a single <=320x48 RGB window slice into a targetWidth (<=320) ncnn::Mat. */
        ncnn::Mat preprocessSliceWidth(const cv::Mat& slice, int targetWidth, bool isRtlAlphabet);

        /** Decodes CTC tokens with top1-top2 margin metadata for SVTR-Pack verification. */
        std::vector<SvtrPackToken> decodePackedTokens(
                const std::vector<std::string>& dictionary,
                int batchWidth,
                const ncnn::Mat& output) const;

        /**
         * Preprocesses a single <=320x48 RGB window slice for the recognition model.
         */
        ncnn::Mat preprocessSlice(const cv::Mat& slice, bool isRtlAlphabet);

        /**
         * Decodes raw CTC probabilities from one window into strip-positioned tokens (in visual order).
         */
        std::vector<smartautoclicker::PaddleCtcToken> decodeTokens(
                const std::vector<std::string>& dictionary,
                int windowStartX,
                int windowWidth,
                bool isRtlAlphabet,
                const ncnn::Mat& output) const;
    };

} // smartautoclicker

#endif //MACRION_TEXT_RECOGNIZER_HPP
