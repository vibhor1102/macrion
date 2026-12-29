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
#include <limits>
#include <map>
#include <net.h>
#include <string>
#include <vector>

#include "text_matching_result.hpp"
#include "fuzzy_substring.hpp"
#include "ocr_adaptive_glyph_bank.hpp"
#include "ocr_dbnet_atlas.hpp"
#include "ocr_direct_plane.hpp"
#include "ocr_number_parser.hpp"
#include "ocr_runtime_config.hpp"
#include "detection/text_detector.hpp"
#include "recognition/text_recognizer.hpp"
#include "../../images/screen_image.hpp"

namespace smartautoclicker {

    struct OcrBatchQuery {
        bool isNumber = false;
        std::string text;
        std::string recognitionModelId;
        cv::Rect detectionArea;
        int threshold = 80;
        NumberFormat numberFormat = NumberFormat::AUTO;
    };

    struct OcrBatchResult {
        bool detected = false;
        double confidenceRate = 0.0;
        int centerX = 0;
        int centerY = 0;
        double numberValue = std::numeric_limits<double>::lowest();
        std::string recognizedText;
    };

    /**
     * Orchestrates OCR matching (text & number) with the original baseline path by default
     * and independently opt-in exact & approximate runtime modes via OcrRuntimeConfig.
     */
    class TextMatcher {

    private:
        std::unique_ptr<TextDetector> textLocator;
        std::unique_ptr<TextRecognizer> textRecognizer;

        std::vector<int> comparisonPrevRow;
        std::vector<int> comparisonCurrRow;
        std::vector<int> comparisonPrevPrevRow;

        TextMatchingResult currentMatchingResult;
        std::string defaultRecognitionModelId;

        struct OcrRoiCacheEntry {
            cv::Rect detectionArea;
            std::string recognitionModelId;
            std::vector<TextRecognizerResult> results;
        };

        /** Baseline same-frame cache (used when exactSharedCache is false). */
        uint64_t cachedFrameId = 0;
        std::vector<OcrRoiCacheEntry> ocrRoiCache;
        static constexpr size_t kMaxOcrRoiCacheEntries = 16;

        /** Exact shared cross-frame & cross-ROI LRU keyed by (digest128, w, h, modelId). */
        OcrSharedLruCache<std::vector<TextRecognizerResult>> sharedRoiCache{32};
        FuzzySubstringScratch fuzzyScratch;

        /** Independent runtime flags (all false by default = original baseline path). */
        OcrRuntimeConfig runtimeConfig;
        OcrRuntimeStats runtimeStats;
        AdaptiveHudGlyphBank adaptiveHudBank;
        std::vector<TextRecognizerResult> recognizeText(
                const ScreenImage& screenImage,
                const cv::Rect& detectionArea,
                const std::string& recognitionModelId);

        void scoreTextResult(
                const OcrBatchQuery& query,
                const std::vector<TextRecognizerResult>& recognizerResults,
                TextMatchingResult& outResult);

        void scoreNumberResult(
                const OcrBatchQuery& query,
                const std::vector<TextRecognizerResult>& recognizerResults,
                TextMatchingResult& outResult);

        float similarity(const std::string& recognized, const std::string& target, float minSimilarity = 0.80f);
        float bestSubstringSimilarity(const std::string& recognized, const std::string& target, float minSimilarity = 0.80f);
        static char normalizeChar(char c);

    public:
        void clearResults();
        [[nodiscard]] const TextMatchingResult* getMatchingResult() const { return &currentMatchingResult; }

        bool init(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels);
        bool isInitialized() const;

        static bool isRoiValidForMatching(const cv::Rect& screenRoi, const cv::Rect& roi);

        void setRuntimeConfig(const OcrRuntimeConfig& config);
        [[nodiscard]] const OcrRuntimeConfig& getRuntimeConfig() const noexcept { return runtimeConfig; }
        void resetRuntimeStats() noexcept { runtimeStats.reset(); }
        [[nodiscard]] const OcrRuntimeStats& getRuntimeStats() const noexcept { return runtimeStats; }

        void setExperimentalOptions(bool enableDbnetAtlas, bool enableSvtrPack, bool enableAdaptiveHudFastPath) {
            OcrRuntimeConfig cfg = runtimeConfig;
            cfg.dbnetAtlas = enableDbnetAtlas;
            cfg.svtrPack = enableSvtrPack;
            cfg.adaptiveHudGlyphBank = enableAdaptiveHudFastPath;
            setRuntimeConfig(cfg);
        }

        void clearCaches();

        void setPooledAllocatorsEnabled(bool enabled) noexcept {
            if (textLocator) textLocator->setPooledAllocatorsEnabled(enabled);
        }

        void trimAllocatorPools(bool clearRoiCaches = false) noexcept {
            if (textLocator) textLocator->trimAllocatorPools();
            if (clearRoiCaches) {
                sharedRoiCache.clear();
                ocrRoiCache.clear();
                if (textRecognizer) textRecognizer->clearCropCache();
            }
        }

        TextMatchingResult* matchText(
                const ScreenImage& screenImage,
                const std::string& conditionText,
                const std::string& recognitionModelId,
                const cv::Rect& detectionArea,
                int threshold);

        TextMatchingResult* matchNumber(
                const ScreenImage& screenImage,
                const cv::Rect& detectionArea,
                int threshold,
                NumberFormat numberFormat = NumberFormat::AUTO);

        /**
         * Production batched OCR entry point.
         * Deduplicates identical-pixel ROIs within the batch, executes adaptive HUD glyph bank
         * (with real SVTR teacher bootstrapping), DBNet-Atlas multi-ROI detection (with isolated
         * fallback), and cross-ROI SVTR recognition (dynamic-width or packed).
         */
        std::vector<OcrBatchResult> matchBatch(
                const ScreenImage& screenImage,
                const std::vector<OcrBatchQuery>& queries);
    };
}

#endif //MACRION_TEXT_MATCHER_HPP
