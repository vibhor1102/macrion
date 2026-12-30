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
#include <atomic>
#include <cstdint>
#include <map>
#include <memory>
#include <mutex>
#include <net.h>

#include "../detection/text_detector_result.hpp"
#include "alphabet_recognizer.hpp"
#include "paddle_ctc_input.hpp"
#include "text_recognizer_result.hpp"

namespace smartautoclicker {

    struct OcrMemoryConfig;

    /**
     * Handles the recognition of text (OCR) within detected text areas.
     * Uses an NCNN-based model (typically PaddleOCR's CRNN recognizer) to convert
     * image crops into character strings.
     */
    class TextRecognizer {

    public:

        bool isInitialized = false;

        /**
         * Initialize the recognizer and load models/dictionary eagerly (baseline path).
         */
        bool init(const std::map<std::string, std::string>& recognitionModels);

        /**
         * Register recognition model paths for lazy per-language loading without
         * loading any model weights into RAM.
         */
        bool configureLazyModels(const std::map<std::string, std::string>& recognitionModels);

        /**
         * Recognizes text within the provided detection results (baseline path).
         */
        std::vector<TextRecognizerResult> recognizeText(
                const std::string& recognitionModelId,
                const std::vector<TextDetectorResult>& detectionResults);

        /**
         * Low-memory recognition path with lazy per-language loading, adaptive
         * retention, thread-safe allocator ownership, and cancellation checks.
         */
        std::vector<TextRecognizerResult> recognizeTextLowMem(
                const std::string& recognitionModelId,
                const std::vector<TextDetectorResult>& detectionResults,
                const OcrMemoryConfig& config,
                uint64_t nowNs,
                ncnn::Allocator* blobAllocator,
                ncnn::Allocator* workspaceAllocator,
                const std::atomic<bool>* cancelFlag = nullptr);

        /** Evict idle recognition models according to TTL and adaptive retention. */
        size_t trimIdle(uint64_t nowNs, const OcrMemoryConfig& config, bool forceUnloadAll = false);

        /** Unload all recognition models from the registry (in-flight snapshots remain valid). */
        size_t unloadAll();

        /** Release reusable staging buffers back to the OS. */
        bool trimStaging();

        [[nodiscard]] bool hasModelInCatalog(const std::string& id) const;
        [[nodiscard]] size_t getLoadedModelCount() const;
        [[nodiscard]] size_t getAdaptiveRetentionTarget(uint64_t nowNs, const OcrMemoryConfig& config) const;
        [[nodiscard]] size_t getStagingCapacityBytes() const;

        struct Counters {
            uint64_t loadCount = 0;
            uint64_t unloadCount = 0;
            uint64_t loadFailCount = 0;
            uint64_t cacheHitCount = 0;
            uint64_t evictCount = 0;
            uint64_t totalLoadNs = 0;
        };

        [[nodiscard]] Counters getCounters() const;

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

        struct LoadedEntry {
            std::shared_ptr<AlphabetRecognizer> recognizer;
            uint64_t lastUsedNs = 0;
            uint64_t useCount = 0;
        };

        mutable std::mutex registryMutex;
        std::map<std::string, std::string> modelCatalog;
        std::map<std::string, LoadedEntry> alphabetRecognizers;
        std::map<std::string, uint64_t> recentAccessNs;
        Counters counters;

        /** Reusable buffer for aspect-preserving height-48 strip resizing. */
        cv::Mat stripBuffer;
        /** Reusable buffer for padding, pre-allocated when needed. */
        cv::Mat paddedBuffer;
        std::atomic<size_t> cachedStagingBytes{0};

        void updateStagingBytesAtomic() noexcept;

        std::shared_ptr<AlphabetRecognizer> acquireRecognizer(
                const std::string& recognitionModelId,
                const OcrMemoryConfig& config,
                uint64_t nowNs);

        size_t computeAdaptiveRetentionTargetLocked(
                uint64_t nowNs,
                const OcrMemoryConfig& config) const;

        void evictExcessLocked(
                const std::string& protectedId,
                uint64_t nowNs,
                const OcrMemoryConfig& config);

        std::vector<TextRecognizerResult> recognizeWithInstance(
                const AlphabetRecognizer& recognizer,
                const std::vector<TextDetectorResult>& detectionResults,
                ncnn::Allocator* blobAllocator,
                ncnn::Allocator* workspaceAllocator,
                const std::atomic<bool>* cancelFlag);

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
