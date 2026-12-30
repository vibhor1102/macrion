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
 * along with this program.  See <http://www.gnu.org/licenses/>.
 */
#include "text_recognizer.hpp"
#include "paddle_ctc_input.hpp"
#include "../ocr_memory_policy.hpp"
#include "../../../../logs/log.h"

#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cmath>
#include <stdexcept>
#include <vector>

using namespace smartautoclicker;

bool TextRecognizer::init(const std::map<std::string, std::string>& models) {
    std::lock_guard<std::mutex> lock(registryMutex);
    alphabetRecognizers.clear();
    modelCatalog.clear();
    recentAccessNs.clear();

    std::map<std::string, LoadedEntry> loaded;
    const uint64_t nowNs = ocrMonotonicNowNs();
    for (auto const& [id, path] : models) {
        auto recognizer = std::make_shared<AlphabetRecognizer>();

        const uint64_t t0 = ocrMonotonicNowNs();
        if (!recognizer->loadModel(id, path)) {
            LOGE("TextRecognizer", "Can't load model %s", id.c_str());
            counters.loadFailCount++;
            isInitialized = false;
            return false;
        }
        counters.loadCount++;
        counters.totalLoadNs += (ocrMonotonicNowNs() - t0);

        loaded[id] = LoadedEntry{std::move(recognizer), nowNs, 0};
        recentAccessNs[id] = nowNs;
    }

    modelCatalog = models;
    alphabetRecognizers = std::move(loaded);

    // Pre-allocate padded buffer to the maximum possible width to avoid runtime reallocations
    paddedBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    stripBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    updateStagingBytesAtomic();

    isInitialized = true;
    return true;
}

bool TextRecognizer::configureLazyModels(const std::map<std::string, std::string>& models) {
    if (models.empty()) return false;
    std::lock_guard<std::mutex> lock(registryMutex);
    modelCatalog = models;
    alphabetRecognizers.clear();
    recentAccessNs.clear();
    stripBuffer.release();
    paddedBuffer.release();
    cachedStagingBytes.store(0, std::memory_order_relaxed);
    isInitialized = true;
    return true;
}

size_t TextRecognizer::computeAdaptiveRetentionTargetLocked(
        uint64_t nowNs,
        const OcrMemoryConfig& config) const {
    if (config.maxRetainedRecModels == 0) return 0;
    const uint64_t windowNs = config.adaptiveBurstWindowMs * 1000000ULL;
    size_t recentlyActive = 0;
    for (const auto& [id, lastNs] : recentAccessNs) {
        if (nowNs >= lastNs && (nowNs - lastNs) <= windowNs) {
            ++recentlyActive;
        }
    }
    const size_t base = std::min(config.baseRetainedRecModels, config.maxRetainedRecModels);
    return std::clamp(recentlyActive, base, config.maxRetainedRecModels);
}

void TextRecognizer::evictExcessLocked(
        const std::string& protectedId,
        uint64_t nowNs,
        const OcrMemoryConfig& config) {
    const size_t target = computeAdaptiveRetentionTargetLocked(nowNs, config);
    while (alphabetRecognizers.size() > target) {
        auto victim = alphabetRecognizers.end();
        for (auto it = alphabetRecognizers.begin(); it != alphabetRecognizers.end(); ++it) {
            if (it->first == protectedId) continue;
            if (victim == alphabetRecognizers.end() || it->second.lastUsedNs < victim->second.lastUsedNs) {
                victim = it;
            }
        }
        if (victim == alphabetRecognizers.end()) break;
        alphabetRecognizers.erase(victim);
        counters.evictCount++;
        counters.unloadCount++;
    }
}

std::shared_ptr<AlphabetRecognizer> TextRecognizer::acquireRecognizer(
        const std::string& recognitionModelId,
        const OcrMemoryConfig& config,
        uint64_t nowNs) {
    std::string modelPath;
    {
        std::lock_guard<std::mutex> lock(registryMutex);
        auto it = alphabetRecognizers.find(recognitionModelId);
        if (it != alphabetRecognizers.end() && it->second.recognizer) {
            it->second.lastUsedNs = nowNs;
            it->second.useCount++;
            recentAccessNs[recognitionModelId] = nowNs;
            counters.cacheHitCount++;
            return it->second.recognizer;
        }
        auto catIt = modelCatalog.find(recognitionModelId);
        if (catIt == modelCatalog.end()) {
            throw std::runtime_error("OCR recognition model is not loaded: " + recognitionModelId);
        }
        modelPath = catIt->second;
    }

    // Load outside the registry lock so concurrent trim/unload calls do not block on disk I/O.
    auto fresh = std::make_shared<AlphabetRecognizer>();
    const uint64_t t0 = ocrMonotonicNowNs();
    const bool ok = fresh->loadModel(recognitionModelId, modelPath, config);
    const uint64_t elapsedNs = ocrMonotonicNowNs() - t0;

    std::lock_guard<std::mutex> lock(registryMutex);
    if (!ok) {
        counters.loadFailCount++;
        throw std::runtime_error("OCR recognition model failed to load: " + recognitionModelId);
    }

    // Another thread may have loaded this model concurrently; reuse it and drop the duplicate.
    auto existing = alphabetRecognizers.find(recognitionModelId);
    if (existing != alphabetRecognizers.end() && existing->second.recognizer) {
        existing->second.lastUsedNs = nowNs;
        existing->second.useCount++;
        recentAccessNs[recognitionModelId] = nowNs;
        counters.cacheHitCount++;
        return existing->second.recognizer;
    }

    recentAccessNs[recognitionModelId] = nowNs;
    alphabetRecognizers[recognitionModelId] = LoadedEntry{fresh, nowNs, 1};
    counters.loadCount++;
    counters.totalLoadNs += elapsedNs;
    evictExcessLocked(recognitionModelId, nowNs, config);
    return fresh;
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeText(
        const std::string& recognitionModelId,
        const std::vector<TextDetectorResult>& detectionResults)
{
    std::shared_ptr<AlphabetRecognizer> recognizer;
    {
        std::lock_guard<std::mutex> lock(registryMutex);
        auto it = alphabetRecognizers.find(recognitionModelId);
        if (it == alphabetRecognizers.end() || !it->second.recognizer) {
            throw std::runtime_error("OCR recognition model is not loaded: " + recognitionModelId);
        }
        recognizer = it->second.recognizer;
    }
    return recognizeWithInstance(*recognizer, detectionResults, nullptr, nullptr, nullptr);
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeTextLowMem(
        const std::string& recognitionModelId,
        const std::vector<TextDetectorResult>& detectionResults,
        const OcrMemoryConfig& config,
        uint64_t nowNs,
        ncnn::Allocator* blobAllocator,
        ncnn::Allocator* workspaceAllocator,
        const std::atomic<bool>* cancelFlag) {
    if (cancelFlag && cancelFlag->load(std::memory_order_acquire)) {
        return {};
    }
    if (detectionResults.empty()) {
        // Don't even load the SVTR model if DBNet found zero text boxes!
        return {};
    }
    auto recognizer = acquireRecognizer(recognitionModelId, config, nowNs);
    return recognizeWithInstance(*recognizer, detectionResults, blobAllocator, workspaceAllocator, cancelFlag);
}

std::vector<TextRecognizerResult> TextRecognizer::recognizeWithInstance(
        const AlphabetRecognizer& recognizer,
        const std::vector<TextDetectorResult>& detectionResults,
        ncnn::Allocator* blobAllocator,
        ncnn::Allocator* workspaceAllocator,
        const std::atomic<bool>* cancelFlag) {
    std::vector<TextRecognizerResult> results;
    results.reserve(detectionResults.size());

    if (paddedBuffer.empty() || paddedBuffer.rows != PADDLE_CTC_INPUT_HEIGHT ||
            paddedBuffer.cols != PADDLE_CTC_INPUT_WIDTH || paddedBuffer.type() != CV_8UC3) {
        paddedBuffer = cv::Mat::zeros(PADDLE_CTC_INPUT_HEIGHT, PADDLE_CTC_INPUT_WIDTH, CV_8UC3);
    }

    const bool isRtl = recognizer.isRtlAlphabet();

    for (const auto& detectionResult : detectionResults) {
        if (cancelFlag && cancelFlag->load(std::memory_order_acquire)) {
            return {};
        }
        const cv::Mat& crop = detectionResult.crop;
        if (crop.empty()) continue;

        const int naturalWidth = paddleCtcNaturalWidth(crop.cols, crop.rows);
        const int interpolation = (naturalWidth < crop.cols || PADDLE_CTC_INPUT_HEIGHT < crop.rows)
                ? cv::INTER_AREA
                : cv::INTER_LINEAR;
        cv::resize(
                crop,
                stripBuffer,
                cv::Size(naturalWidth, PADDLE_CTC_INPUT_HEIGHT),
                0, 0,
                interpolation);
        updateStagingBytesAtomic();

        const auto windows = paddleCtcWindowPlan(naturalWidth);
        std::vector<PaddleCtcWindowTokens> windowResults;
        windowResults.reserve(windows.size());

        for (const auto& window : windows) {
            if (cancelFlag && cancelFlag->load(std::memory_order_acquire)) {
                return {};
            }
            cv::Mat slice = stripBuffer(cv::Rect(window.startX, 0, window.width, PADDLE_CTC_INPUT_HEIGHT));
            ncnn::Mat input = preprocessSlice(slice, isRtl);

            ncnn::Extractor extractor = (blobAllocator || workspaceAllocator)
                    ? recognizer.create_extractor(blobAllocator, workspaceAllocator)
                    : recognizer.create_extractor();
            if (!blobAllocator && !workspaceAllocator) {
                extractor.set_light_mode(true);
            }

            ncnn::Mat output;
            if (extractor.input("in0", input) != 0 || extractor.extract("out0", output) != 0) {
                throw std::runtime_error("OCR recognition inference failed");
            }
            if (output.empty() || output.c != 1 || output.elempack != 1 || output.elemsize != sizeof(float) ||
                    (output.dims != 2 && output.dims != 3)) {
                throw std::runtime_error("OCR recognition returned an invalid probability tensor");
            }

            windowResults.push_back(PaddleCtcWindowTokens{
                    window.startX,
                    window.width,
                    decodeTokens(recognizer.getDictionary(), window.startX, window.width, isRtl, output),
            });
        }

        const auto stitchedTokens = paddleCtcStitchWindows(windowResults, isRtl);
        std::string recognizedText;
        size_t totalLen = 0;
        float totalConfidence = 0.f;
        for (const auto& token : stitchedTokens) {
            totalLen += token.text.size();
            totalConfidence += token.confidence;
        }
        recognizedText.reserve(totalLen);
        for (const auto& token : stitchedTokens) {
            recognizedText += token.text;
        }

        const float confidence = !stitchedTokens.empty()
                ? totalConfidence / static_cast<float>(stitchedTokens.size())
                : 0.f;
        LOGD("TextRecognizer", "\"%s\" (conf=%.3f, windows=%zu)",
             recognizedText.c_str(), confidence, windows.size());
        if (!paddleCtcIsNonBlankRecognition(recognizedText, confidence)) continue;

        results.push_back({detectionResult.boundingBox, recognizedText, confidence});
    }

    return results;
}

size_t TextRecognizer::trimIdle(uint64_t nowNs, const OcrMemoryConfig& config, bool forceUnloadAll) {
    std::lock_guard<std::mutex> lock(registryMutex);
    size_t unloaded = 0;
    if (forceUnloadAll) {
        unloaded = alphabetRecognizers.size();
        alphabetRecognizers.clear();
        counters.unloadCount += unloaded;
        return unloaded;
    }

    const uint64_t ttlNs = config.recognizerIdleTtlMs * 1000000ULL;
    for (auto it = alphabetRecognizers.begin(); it != alphabetRecognizers.end(); ) {
        if (nowNs >= it->second.lastUsedNs && (nowNs - it->second.lastUsedNs) >= ttlNs) {
            it = alphabetRecognizers.erase(it);
            counters.unloadCount++;
            unloaded++;
        } else {
            ++it;
        }
    }

    // Also prune stale burst-window timestamps and enforce adaptive target.
    const uint64_t windowNs = config.adaptiveBurstWindowMs * 1000000ULL;
    for (auto it = recentAccessNs.begin(); it != recentAccessNs.end(); ) {
        if (nowNs >= it->second && (nowNs - it->second) > windowNs) {
            it = recentAccessNs.erase(it);
        } else {
            ++it;
        }
    }

    const size_t before = alphabetRecognizers.size();
    evictExcessLocked("", nowNs, config);
    unloaded += (before - alphabetRecognizers.size());
    return unloaded;
}

size_t TextRecognizer::unloadAll() {
    std::lock_guard<std::mutex> lock(registryMutex);
    const size_t count = alphabetRecognizers.size();
    alphabetRecognizers.clear();
    counters.unloadCount += count;
    return count;
}

bool TextRecognizer::trimStaging() {
    const bool hadData = !stripBuffer.empty() || !paddedBuffer.empty();
    stripBuffer.release();
    paddedBuffer.release();
    cachedStagingBytes.store(0, std::memory_order_relaxed);
    return hadData;
}

void TextRecognizer::updateStagingBytesAtomic() noexcept {
    auto matBytes = [](const cv::Mat& m) -> size_t {
        return m.empty() ? 0 : static_cast<size_t>(m.step[0]) * static_cast<size_t>(m.rows);
    };
    cachedStagingBytes.store(matBytes(stripBuffer) + matBytes(paddedBuffer), std::memory_order_relaxed);
}

bool TextRecognizer::hasModelInCatalog(const std::string& id) const {
    std::lock_guard<std::mutex> lock(registryMutex);
    return modelCatalog.find(id) != modelCatalog.end();
}

size_t TextRecognizer::getLoadedModelCount() const {
    std::lock_guard<std::mutex> lock(registryMutex);
    return alphabetRecognizers.size();
}

size_t TextRecognizer::getAdaptiveRetentionTarget(uint64_t nowNs, const OcrMemoryConfig& config) const {
    std::lock_guard<std::mutex> lock(registryMutex);
    return computeAdaptiveRetentionTargetLocked(nowNs, config);
}

size_t TextRecognizer::getStagingCapacityBytes() const {
    return cachedStagingBytes.load(std::memory_order_relaxed);
}

TextRecognizer::Counters TextRecognizer::getCounters() const {
    std::lock_guard<std::mutex> lock(registryMutex);
    return counters;
}

ncnn::Mat TextRecognizer::preprocessSlice(const cv::Mat& slice, bool isRtlAlphabet) {
    constexpr int targetHeight = PADDLE_CTC_INPUT_HEIGHT;
    constexpr int maxWidth = PADDLE_CTC_INPUT_WIDTH;
    const int sliceWidth = slice.cols;

    // Always clear and use the full 320px buffer — SVTR requires fixed width
    paddedBuffer.setTo(cv::Scalar(0, 0, 0));
    int xOffset = isRtlAlphabet ? (maxWidth - sliceWidth) : 0;
    slice.copyTo(paddedBuffer(cv::Rect(xOffset, 0, sliceWidth, targetHeight)));

    // Always pass maxWidth — SVTR attention is frozen at 320px
    ncnn::Mat input = ncnn::Mat::from_pixels(
            paddedBuffer.data,
            ncnn::Mat::PIXEL_RGB,
            maxWidth,
            targetHeight);

    input.substract_mean_normalize(meanVals, normVals);
    // The recognition model expects padding to be zero after normalization.
    for (int c = 0; c < input.c; ++c) {
        ncnn::Mat channel = input.channel(c);
        clearPaddleCtcPadding(channel.row(0), sliceWidth, isRtlAlphabet);
    }
    return input;
}

std::vector<PaddleCtcToken> TextRecognizer::decodeTokens(
        const std::vector<std::string>& dictionary,
        int windowStartX,
        int windowWidth,
        bool isRtlAlphabet,
        const ncnn::Mat& output) const
{
    const int numClasses = output.w;
    const int sequenceLength = output.h;
    if (dictionary.size() != static_cast<size_t>(numClasses) || dictionary.empty() ||
            !dictionary.front().empty() || sequenceLength <= 0) {
        throw std::runtime_error("OCR recognition returned an incompatible dictionary size");
    }

    std::vector<PaddleCtcToken> decoded;
    decoded.reserve(static_cast<size_t>(sequenceLength));
    int previousIndex = 0;

    for (int t = 0; t < sequenceLength; t++) {
        const float* scores = output.row(t);
        int bestIndex = 0;
        float bestScore = -1.f;

        for (int c = 0; c < numClasses; c++) {
            const float score = scores[c];
            if (!std::isfinite(score) || score < 0.f || score > 1.f) {
                throw std::runtime_error("OCR recognition returned an invalid character probability");
            }
            if (score > bestScore) {
                bestScore = score;
                bestIndex = c;
            }
        }

        if (bestIndex == 0) { // blank token
            previousIndex = 0;
            continue;
        }

        if (bestIndex == previousIndex) continue;
        previousIndex = bestIndex;

        decoded.push_back(PaddleCtcToken{
                dictionary[bestIndex],
                bestScore,
                paddleCtcTokenStripX(windowStartX, windowWidth, t, sequenceLength, isRtlAlphabet),
        });
    }

    return decoded;
}
