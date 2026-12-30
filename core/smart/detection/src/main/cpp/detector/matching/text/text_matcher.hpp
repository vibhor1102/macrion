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
#include <atomic>
#include <map>
#include <memory>
#include <mutex>
#include <net.h>
#include <limits>

#include "ocr_memory_policy.hpp"
#include "text_matching_result.hpp"
#include "ocr_number_parser.hpp"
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
        /** Serializes staging buffer usage across concurrent low-mem inferences. */
        std::mutex inferenceMutex;
        /** Protects lazy model registry, pool-trim deferral flags, and counters. */
        mutable std::mutex stateMutex;

        /** Handles the localization of text bounding boxes (shared_ptr keeps in-flight calls safe). */
        std::shared_ptr<TextDetector> textLocator;
        /** Handles the conversion of image crops to text (shared_ptr keeps in-flight calls safe). */
        std::shared_ptr<TextRecognizer> textRecognizer;

        /** Memory lifecycle configuration (defaults to BASELINE = off). */
        OcrMemoryConfig memoryConfig;
        std::string detectionModelCatalogPath;
        bool catalogConfigured = false;
        uint64_t detectorLastUsedNs = 0;
        uint64_t detectorLoadCount = 0;
        uint64_t detectorUnloadCount = 0;
        uint64_t detectorLoadFailCount = 0;
        uint64_t detectorHitCount = 0;
        uint64_t totalDetectorLoadNs = 0;
        uint64_t poolTrimCount = 0;
        uint64_t deferredPoolTrimCount = 0;
        uint64_t stagingTrimCount = 0;
        uint64_t cancelledCount = 0;

        size_t activeInferences = 0;
        bool pendingPoolTrim = false;
        bool pendingStagingTrim = false;
        bool pendingOsHeapTrim = false;
        std::atomic<bool> cancelRequested{false};

        /** Thread-safe ncnn allocator pools (never UnlockedPoolAllocator with OMP). */
        SafeCountingPoolAllocator blobPoolAllocator;
        SafeCountingPoolAllocator workspacePoolAllocator;
        /** Reusable fused RGBA -> padded RGB and box-only crop staging buffers. */
        OcrFusedStaging fusedStaging;

        /** Buffer for Levenshtein distance calculations (previous row). */
        std::vector<int> comparisonPrevRow;
        /** Buffer for Levenshtein distance calculations (current row). */
        std::vector<int> comparisonCurrRow;
        /** Buffer for Levenshtein distance calculations (two rows back). */
        std::vector<int> comparisonPrevPrevRow;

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

        std::shared_ptr<TextDetector> acquireDetector(uint64_t nowNs);
        void trimPoolsAndStagingLocked(bool osHeapTrim);
        void onInferenceExit(bool clearPoolsNowIfDeferred);

        /**
         * Runs the text detection and recognition on a specific area of the screen
         * using a consistent config snapshot captured at match entry.
         */
        std::vector<TextRecognizerResult> recognizeText(
                const ScreenImage& screenImage,
                const cv::Rect& detectionArea,
                const std::string& recognitionModelId,
                const OcrMemoryConfig& configSnapshot,
                const std::shared_ptr<TextRecognizer>& recognizerSnapshot);

        /**
         * Calculates the similarity between two strings.
         */
        float similarity(const std::string& recognized, const std::string& target, float minSimilarity = 0.80f);

        /**
         * Finds the best substring match within the recognized text.
         */
        float bestSubstringSimilarity(const std::string& recognized, const std::string& target, float minSimilarity = 0.80f);

        static char normalizeChar(char c);

    public:
        /** Resets the matcher state for a new search. */
        void clearResults();
        [[nodiscard]] const TextMatchingResult* getMatchingResult() const { return &currentMatchingResult; }

        /** Configure opt-in OCR memory lifecycle policy (default BASELINE = off). */
        void setOcrMemoryConfig(const OcrMemoryConfig& config);
        [[nodiscard]] OcrMemoryConfig getOcrMemoryConfig() const;

        /**
         * Initializes the underlying detector and recognizer.
         * When memoryConfig.mode == BASELINE, eagerly loads all models (original behavior).
         * When low-memory mode is enabled, registers model paths for lazy per-language load.
         */
        bool init(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels);

        bool isInitialized() const;

        /** Trim idle models, allocator pools, and staging buffers (safe during active inference). */
        void trimOcrMemory(uint64_t nowNs, bool forceTrimAll = false);

        /** Drop all cached models immediately (in-flight calls keep shared_ptr snapshots). */
        void unloadOcrModels();

        /** Handle OS memory-pressure levels (1=pools/staging, 2=idle models, 3=all unpinned). */
        void onOcrMemoryPressure(int level);

        /** Cooperative cancellation flag checked between load, detect, and recognize stages. */
        void requestCancelOcr(bool cancel) noexcept { cancelRequested.store(cancel, std::memory_order_release); }
        [[nodiscard]] bool isOcrCancelled() const noexcept { return cancelRequested.load(std::memory_order_acquire); }

        /** Snapshot runtime lifecycle and allocator telemetry. */
        [[nodiscard]] OcrMemoryStats getOcrMemoryStats(uint64_t nowNs = 0) const;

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
