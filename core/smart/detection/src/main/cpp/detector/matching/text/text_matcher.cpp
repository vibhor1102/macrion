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

#include <opencv2/imgproc/imgproc.hpp>
#include <opencv2/imgproc/imgproc_c.h>
#include <cctype>
#include <cmath>
#include <algorithm>
#include <limits>
#include <stdexcept>

#include "text_matcher.hpp"
#include "text_line_candidates.hpp"
#include "../../../logs/log.h"
#include "../../../utils/roi.h"

using namespace smartautoclicker;

void TextMatcher::setOcrMemoryConfig(const OcrMemoryConfig& config) {
    std::lock_guard<std::mutex> lock(stateMutex);
    memoryConfig = config;
}

OcrMemoryConfig TextMatcher::getOcrMemoryConfig() const {
    std::lock_guard<std::mutex> lock(stateMutex);
    return memoryConfig;
}

bool TextMatcher::init(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels) {
    if (recognitionModels.empty() || detectionModelPath.empty()) return false;

    OcrMemoryConfig cfg;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        cfg = memoryConfig;
    }

    const auto latin = recognitionModels.find("LATIN");
    std::string numberModel = (latin != recognitionModels.end() ? latin : recognitionModels.begin())->first;

    if (cfg.isLowMemoryEnabled()) {
        // Lazy mode: validate and store catalog paths without pinning any weights in RAM.
        auto recognizer = std::make_shared<TextRecognizer>();
        if (!recognizer->configureLazyModels(recognitionModels)) return false;

        std::lock_guard<std::mutex> lock(stateMutex);
        detectionModelCatalogPath = detectionModelPath;
        catalogConfigured = true;
        textLocator.reset();
        textRecognizer.swap(recognizer);
        defaultRecognitionModelId.swap(numberModel);
        detectorLastUsedNs = 0;
        ocrRoiCache.clear();
        cachedFrameId = 0;
        return true;
    }

    auto locator = std::make_shared<TextDetector>();
    auto recognizer = std::make_shared<TextRecognizer>();
    const uint64_t t0 = ocrMonotonicNowNs();
    const bool detOk = locator->init(detectionModelPath);
    const uint64_t detElapsed = ocrMonotonicNowNs() - t0;
    if (!detOk || !recognizer->init(recognitionModels)) {
        std::lock_guard<std::mutex> lock(stateMutex);
        if (!detOk) detectorLoadFailCount++;
        return false;
    }

    std::lock_guard<std::mutex> lock(stateMutex);
    detectionModelCatalogPath = detectionModelPath;
    catalogConfigured = true;
    textLocator.swap(locator);
    textRecognizer.swap(recognizer);
    defaultRecognitionModelId.swap(numberModel);
    detectorLoadCount++;
    totalDetectorLoadNs += detElapsed;
    detectorLastUsedNs = ocrMonotonicNowNs();
    ocrRoiCache.clear();
    cachedFrameId = 0;
    return true;
}

bool TextMatcher::isInitialized() const {
    std::lock_guard<std::mutex> lock(stateMutex);
    if (memoryConfig.isLowMemoryEnabled()) {
        return catalogConfigured && textRecognizer != nullptr;
    }
    return textLocator != nullptr && textRecognizer != nullptr;
}

std::shared_ptr<TextDetector> TextMatcher::acquireDetector(uint64_t nowNs) {
    std::string detPath;
    OcrMemoryConfig cfg;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        if (textLocator && textLocator->isInitialized) {
            detectorLastUsedNs = nowNs;
            detectorHitCount++;
            return textLocator;
        }
        if (detectionModelCatalogPath.empty()) {
            throw std::runtime_error("OCR detection model path is not configured");
        }
        detPath = detectionModelCatalogPath;
        cfg = memoryConfig;
    }

    // Load outside the registry lock so trim/cancel calls never block on disk I/O.
    auto fresh = std::make_shared<TextDetector>();
    const uint64_t t0 = ocrMonotonicNowNs();
    const bool ok = fresh->init(detPath, cfg);
    const uint64_t elapsed = ocrMonotonicNowNs() - t0;

    std::lock_guard<std::mutex> lock(stateMutex);
    if (!ok) {
        detectorLoadFailCount++;
        throw std::runtime_error("OCR detection model failed to load: " + detPath);
    }

    if (textLocator && textLocator->isInitialized) {
        detectorLastUsedNs = nowNs;
        detectorHitCount++;
        return textLocator;
    }

    textLocator = fresh;
    detectorLastUsedNs = nowNs;
    detectorLoadCount++;
    totalDetectorLoadNs += elapsed;
    return fresh;
}

void TextMatcher::trimPoolsAndStagingLocked(bool osHeapTrim) {
    blobPoolAllocator.clear();
    workspacePoolAllocator.clear();
    poolTrimCount++;
    fusedStaging.shrinkToFit();
    if (textRecognizer) {
        textRecognizer->trimStaging();
    }
    stagingTrimCount++;
    ocrRoiCache.clear();
    ocrRoiCache.shrink_to_fit();
    comparisonPrevRow.clear();
    comparisonPrevRow.shrink_to_fit();
    comparisonCurrRow.clear();
    comparisonCurrRow.shrink_to_fit();
    comparisonPrevPrevRow.clear();
    comparisonPrevPrevRow.shrink_to_fit();
    pendingPoolTrim = false;
    pendingStagingTrim = false;
    pendingOsHeapTrim = false;
    if (osHeapTrim) {
        ocrTrimOsHeap(true);
    }
}

void TextMatcher::onInferenceExit(bool clearPoolsNowIfDeferred) {
    bool callOsTrim = false;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        if (activeInferences > 0) {
            activeInferences--;
        }
        if (clearPoolsNowIfDeferred && activeInferences == 0 &&
                (pendingPoolTrim || pendingStagingTrim)) {
            callOsTrim = pendingOsHeapTrim;
            trimPoolsAndStagingLocked(false);
        }
    }
    if (callOsTrim) {
        ocrTrimOsHeap(true);
    }
}

void TextMatcher::trimOcrMemory(uint64_t nowNs, bool forceTrimAll) {
    OcrMemoryConfig cfg;
    bool callOsTrim = false;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        cfg = memoryConfig;
        if (!cfg.isLowMemoryEnabled() && !forceTrimAll) return;

        const uint64_t detTtlNs = cfg.detectorIdleTtlMs * 1000000ULL;
        const uint64_t poolTtlNs = cfg.poolTrimIdleTtlMs * 1000000ULL;

        const bool detIdleExpired = textLocator &&
                (forceTrimAll || (nowNs >= detectorLastUsedNs && (nowNs - detectorLastUsedNs) >= detTtlNs));
        if (detIdleExpired) {
            textLocator.reset();
            detectorUnloadCount++;
        }

        const bool poolsIdleExpired = forceTrimAll ||
                (detectorLastUsedNs > 0 && nowNs >= detectorLastUsedNs && (nowNs - detectorLastUsedNs) >= poolTtlNs) ||
                (!textLocator);

        if (textRecognizer) {
            textRecognizer->trimIdle(nowNs, cfg, forceTrimAll);
        }

        if (poolsIdleExpired) {
            if (activeInferences == 0) {
                trimPoolsAndStagingLocked(false);
                callOsTrim = cfg.callMallocTrim;
            } else {
                // Never clear pools or shrink staging while an extractor is active.
                pendingPoolTrim = true;
                pendingStagingTrim = true;
                pendingOsHeapTrim = pendingOsHeapTrim || cfg.callMallocTrim;
                deferredPoolTrimCount++;
            }
        }
    }
    if (callOsTrim) {
        ocrTrimOsHeap(true);
    }
}

void TextMatcher::unloadOcrModels() {
    bool callOsTrim = false;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        if (textLocator) {
            textLocator.reset();
            detectorUnloadCount++;
        }
        if (textRecognizer) {
            textRecognizer->unloadAll();
        }
        if (activeInferences == 0) {
            trimPoolsAndStagingLocked(false);
            callOsTrim = memoryConfig.callMallocTrim;
        } else {
            pendingPoolTrim = true;
            pendingStagingTrim = true;
            pendingOsHeapTrim = pendingOsHeapTrim || memoryConfig.callMallocTrim;
            deferredPoolTrimCount++;
        }
    }
    if (callOsTrim) {
        ocrTrimOsHeap(true);
    }
}

void TextMatcher::onOcrMemoryPressure(int level) {
    const uint64_t nowNs = ocrMonotonicNowNs();
    if (level >= 3) {
        unloadOcrModels();
    } else if (level >= 2) {
        trimOcrMemory(nowNs, true);
    } else if (level >= 1) {
        bool callOsTrim = false;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            if (activeInferences == 0) {
                trimPoolsAndStagingLocked(false);
                callOsTrim = memoryConfig.callMallocTrim;
            } else {
                pendingPoolTrim = true;
                pendingStagingTrim = true;
                pendingOsHeapTrim = pendingOsHeapTrim || memoryConfig.callMallocTrim;
                deferredPoolTrimCount++;
            }
        }
        if (callOsTrim) {
            ocrTrimOsHeap(true);
        }
    }
}

OcrMemoryStats TextMatcher::getOcrMemoryStats(uint64_t nowNs) const {
    if (nowNs == 0) nowNs = ocrMonotonicNowNs();
    std::lock_guard<std::mutex> lock(stateMutex);
    OcrMemoryStats stats;
    stats.detectorLoaded = (textLocator != nullptr && textLocator->isInitialized);
    stats.activeInferences = activeInferences;
    stats.detectorLoadCount = detectorLoadCount;
    stats.detectorUnloadCount = detectorUnloadCount;
    stats.detectorLoadFailCount = detectorLoadFailCount;
    stats.detectorHitCount = detectorHitCount;
    stats.totalDetectorLoadNs = totalDetectorLoadNs;
    stats.poolTrimCount = poolTrimCount;
    stats.deferredPoolTrimCount = deferredPoolTrimCount;
    stats.stagingTrimCount = stagingTrimCount;
    stats.cancelledCount = cancelledCount;
    stats.stagingCapacityBytes = fusedStaging.capacityBytes();
    stats.fullScreenRgbAllocsAvoided = fusedStaging.fullScreenRgbAllocsAvoided.load(std::memory_order_relaxed);
    stats.fusedCropCount = fusedStaging.fusedCropCount.load(std::memory_order_relaxed);
    stats.blobPoolAllocs = blobPoolAllocator.getAllocCount();
    stats.blobPoolFrees = blobPoolAllocator.getFreeCount();
    stats.wsPoolAllocs = workspacePoolAllocator.getAllocCount();
    stats.wsPoolFrees = workspacePoolAllocator.getFreeCount();
    if (textRecognizer) {
        const auto rc = textRecognizer->getCounters();
        stats.loadedRecModelCount = textRecognizer->getLoadedModelCount();
        stats.adaptiveRetentionTarget = textRecognizer->getAdaptiveRetentionTarget(nowNs, memoryConfig);
        stats.recLoadCount = rc.loadCount;
        stats.recUnloadCount = rc.unloadCount;
        stats.recLoadFailCount = rc.loadFailCount;
        stats.recCacheHitCount = rc.cacheHitCount;
        stats.recEvictCount = rc.evictCount;
        stats.totalRecLoadNs = rc.totalLoadNs;
        stats.stagingCapacityBytes += textRecognizer->getStagingCapacityBytes();
    }
    return stats;
}

void TextMatcher::clearResults() {
    currentMatchingResult.reset();
}

TextMatchingResult* TextMatcher::matchText(
        const ScreenImage& screenImage,
        const std::string& conditionText,
        const std::string& recognitionModelId,
        const cv::Rect& detectionArea,
        int threshold)
{
    clearResults();

    if (!isInitialized()) throw std::runtime_error("OCR models are not loaded");
    if (!isRoiValidForMatching(screenImage.getRoi(), detectionArea)) {
        LOGE("TextMatcher", "Can't match text, invalid state or RoI (x=%d, y=%d, w=%d, h=%d)",
             detectionArea.x, detectionArea.y, detectionArea.width, detectionArea.height);
        return &currentMatchingResult;
    }

    // Snapshot config + recognizer once at entry so a concurrent init()/setOcrMemoryConfig()
    // cannot split ActiveMatchGuard from recognizeText() or UAF textRecognizer.
    OcrMemoryConfig cfgSnapshot;
    std::shared_ptr<TextRecognizer> recognizerSnapshot;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        cfgSnapshot = memoryConfig;
        recognizerSnapshot = textRecognizer;
    }

    // Hold activeInferences across the entire matchText call (including Levenshtein
    // scratch buffer usage in similarity()) so concurrent trim/unload always defers
    // shrinking staging/scratch buffers until this call exits.
    struct ActiveMatchGuard {
        TextMatcher* self;
        bool active;
        explicit ActiveMatchGuard(TextMatcher* s, bool enable) : self(s), active(enable) {
            if (active) {
                std::lock_guard<std::mutex> lock(self->stateMutex);
                self->activeInferences++;
            }
        }
        ~ActiveMatchGuard() {
            if (active) {
                self->onInferenceExit(true);
            }
        }
    } matchGuard(this, cfgSnapshot.isLowMemoryEnabled());

    // Recognize the text in the regions detected
    auto recognizerResults = recognizeText(screenImage, detectionArea, recognitionModelId, cfgSnapshot, recognizerSnapshot);

    std::vector<TextCandidate> candidates;
    candidates.reserve(recognizerResults.size());
    std::string fallbackRecognizedText;
    float fallbackRecognizedConfidence = -1.0f;
    for (const auto& recognizerResult: recognizerResults) {
        float candidateScore = recognizerResult.text.empty()
                ? 0.0f
                : bestSubstringSimilarity(recognizerResult.text, conditionText, threshold / 100.f) * 100;
        candidates.push_back(TextCandidate{
                cv::Rect(
                        detectionArea.x + recognizerResult.boundingBox.x,
                        detectionArea.y + recognizerResult.boundingBox.y,
                        recognizerResult.boundingBox.width,
                        recognizerResult.boundingBox.height),
                recognizerResult.text,
                recognizerResult.confidence,
                candidateScore
        });
        if (!recognizerResult.text.empty() && recognizerResult.confidence > fallbackRecognizedConfidence) {
            fallbackRecognizedConfidence = recognizerResult.confidence;
            fallbackRecognizedText = recognizerResult.text;
        }
    }
    const size_t originalCandidateCount = candidates.size();
    currentMatchingResult.setCandidates(std::move(candidates));

    // DB detection can split a phrase at a wide word gap. Match original blocks
    // first, then nearby words on the same line; never join across different rows.
    if (std::any_of(conditionText.begin(), conditionText.end(), [](unsigned char c) { return std::isspace(c); })) {
        std::vector<TextRecognizerResult> plausibleBlocks;
        plausibleBlocks.reserve(originalCandidateCount);
        for (size_t i = 0; i < originalCandidateCount; ++i) {
            if (paddleCtcIsPlausibleRecognition(recognizerResults[i].text, recognizerResults[i].confidence)) {
                plausibleBlocks.push_back(recognizerResults[i]);
            }
        }
        auto phrases = textLineCandidates(plausibleBlocks, recognitionModelId == "ARABIC");
        recognizerResults.insert(recognizerResults.end(), phrases.begin(), phrases.end());
    }

    // Parse results and find matching candidate, if any
    for (size_t i = 0; i < recognizerResults.size(); ++i) {
        const auto& recognizerResult = recognizerResults[i];
        if (!paddleCtcIsPlausibleRecognition(recognizerResult.text, recognizerResult.confidence)) continue;
        float score = i < originalCandidateCount
                ? currentMatchingResult.getCandidates()[i].matchScore
                : bestSubstringSimilarity(recognizerResult.text, conditionText, threshold / 100.f) * 100;
        LOGD("TextMatcher", "Score=%f; recognized=%s", score, recognizerResult.text.c_str());

        if (score <= 0.0f || score < currentMatchingResult.getResultConfidence()) continue;

        currentMatchingResult.updateResults(
                detectionArea,
                recognizerResult.boundingBox,
                score,
                std::numeric_limits<double>::lowest(),
                recognizerResult.text);
        if ((int) score >= threshold) {
            currentMatchingResult.markResultAsDetected();
            if (score >= 100.0f) break;
        }
    }

    if (currentMatchingResult.getRecognizedText().empty() && !fallbackRecognizedText.empty()) {
        currentMatchingResult.setRecognizedText(fallbackRecognizedText);
    }

    return &currentMatchingResult;
}

TextMatchingResult* TextMatcher::matchNumber(
        const ScreenImage& screenImage,
        const cv::Rect& detectionArea,
        int threshold,
        NumberFormat numberFormat
) {
    clearResults();

    if (!isInitialized()) throw std::runtime_error("OCR models are not loaded");
    if (!isRoiValidForMatching(screenImage.getRoi(), detectionArea)) {
        LOGE("TextMatcher", "Can't match text, invalid state or RoI (x=%d, y=%d, w=%d, h=%d)",
             detectionArea.x, detectionArea.y, detectionArea.width, detectionArea.height);
        return &currentMatchingResult;
    }

    OcrMemoryConfig cfgSnapshot;
    std::shared_ptr<TextRecognizer> recognizerSnapshot;
    std::string numberModelId;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        cfgSnapshot = memoryConfig;
        recognizerSnapshot = textRecognizer;
        numberModelId = defaultRecognitionModelId;
    }

    if (numberModelId.empty()) {
        LOGE("TextMatcher", "Can't match number, no recognition model available");
        return &currentMatchingResult;
    }

    struct ActiveMatchGuard {
        TextMatcher* self;
        bool active;
        explicit ActiveMatchGuard(TextMatcher* s, bool enable) : self(s), active(enable) {
            if (active) {
                std::lock_guard<std::mutex> lock(self->stateMutex);
                self->activeInferences++;
            }
        }
        ~ActiveMatchGuard() {
            if (active) {
                self->onInferenceExit(true);
            }
        }
    } matchGuard(this, cfgSnapshot.isLowMemoryEnabled());

    // Recognize the text in the detectionArea
    auto recognizerResults = recognizeText(screenImage, detectionArea, numberModelId, cfgSnapshot, recognizerSnapshot);

    std::vector<TextCandidate> candidates;
    candidates.reserve(recognizerResults.size());
    std::string fallbackRecognizedText;
    float fallbackRecognizedConfidence = -1.0f;

    // Parse results and find matching candidate, if any
    for (const auto& recognizerResult: recognizerResults) {
        LOGD("TextMatcher", "Number candidate text=%s; conf=%f",
             recognizerResult.text.c_str(), recognizerResult.confidence);

        const auto recognizedNumber = parseOcrNumber(recognizerResult.text, numberFormat);
        float candidateScore = recognizedNumber ? recognizerResult.confidence * 100 : 0.0f;
        candidates.push_back(TextCandidate{
                cv::Rect(
                        detectionArea.x + recognizerResult.boundingBox.x,
                        detectionArea.y + recognizerResult.boundingBox.y,
                        recognizerResult.boundingBox.width,
                        recognizerResult.boundingBox.height),
                recognizerResult.text,
                recognizerResult.confidence,
                candidateScore
        });

        if (!recognizerResult.text.empty() && recognizerResult.confidence > fallbackRecognizedConfidence) {
            fallbackRecognizedConfidence = recognizerResult.confidence;
            fallbackRecognizedText = recognizerResult.text;
        }

        if (!recognizedNumber) continue;
        float score = recognizerResult.confidence * 100;
        LOGD("TextMatcher", "Score=%f; recognized=%f", score, *recognizedNumber);

        // Score is below the best confidence, skip
        if (score < currentMatchingResult.getResultConfidence()) continue;

        currentMatchingResult.updateResults(
                detectionArea,
                recognizerResult.boundingBox,
                score,
                *recognizedNumber,
                recognizerResult.text);

        if ((int) score >= threshold) {
            currentMatchingResult.markResultAsDetected();
        }
    }

    if (currentMatchingResult.getRecognizedText().empty() && !fallbackRecognizedText.empty()) {
        currentMatchingResult.setRecognizedText(fallbackRecognizedText);
    }
    currentMatchingResult.setCandidates(std::move(candidates));

    return &currentMatchingResult;
}

bool TextMatcher::isRoiValidForMatching(const cv::Rect& screenRoi, const cv::Rect& roi) {
    if (roi.width <= 0 || roi.height <= 0 || !isRoiContainsOrEquals(screenRoi, roi)) {
        LOGD("TextMatcher", "Can't detect text, detection area (x=%d, y=%d, w=%d, h=%d) is not contained in screen (w=%d, h=%d)",
             roi.x, roi.y, roi.width, roi.height,
             screenRoi.width, screenRoi.height);
        return false;
    }

    return true;
}

std::vector<TextRecognizerResult> TextMatcher::recognizeText(
        const ScreenImage& screenImage,
        const cv::Rect& detectionArea,
        const std::string& recognitionModelId,
        const OcrMemoryConfig& cfg,
        const std::shared_ptr<TextRecognizer>& recognizerSnapshot
) {
    std::shared_ptr<TextDetector> baselineLocator;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        const uint64_t frameId = screenImage.getFrameId();
        if (frameId != cachedFrameId) {
            ocrRoiCache.clear();
            cachedFrameId = frameId;
        } else {
            for (const auto& entry : ocrRoiCache) {
                if (entry.detectionArea == detectionArea && entry.recognitionModelId == recognitionModelId) {
                    return entry.results;
                }
            }
        }
        if (!cfg.isLowMemoryEnabled()) {
            baselineLocator = textLocator;
        }
    }

    if (!cfg.isLowMemoryEnabled()) {
        if (!baselineLocator || !recognizerSnapshot) {
            throw std::runtime_error("OCR models are not loaded");
        }
        // Baseline path (default OFF): unchanged eager full-ROI RGB copy.
        cv::Mat screenCrop = screenImage.cropColor(detectionArea);
        if (screenCrop.empty()) {
            LOGE("TextMatcher", "Can't get screen crop");
            return {};
        }
        cv::Mat rgbScreenCrop;
        cv::cvtColor(screenCrop, rgbScreenCrop, cv::COLOR_RGBA2RGB);
        if (rgbScreenCrop.empty()) {
            LOGE("TextMatcher", "Can't get rgb screen crop");
            return {};
        }

        auto detectorResults = baselineLocator->detectText(rgbScreenCrop);
        auto results = recognizerSnapshot->recognizeText(recognitionModelId, detectorResults);
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            if (ocrRoiCache.size() < kMaxOcrRoiCacheEntries) {
                ocrRoiCache.push_back(OcrRoiCacheEntry{detectionArea, recognitionModelId, results});
            }
        }
        return results;
    }

    // Opt-in low-memory path: lazy load, fused RGBA staging, thread-safe pools,
    // cancellation checkpoints, and deferred trim safety during active inference.
    if (cancelRequested.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(stateMutex);
        cancelledCount++;
        return {};
    }

    const uint64_t nowNs = ocrMonotonicNowNs();
    std::lock_guard<std::mutex> inferLock(inferenceMutex);
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        activeInferences++;
    }
    struct ActiveInferenceGuard {
        TextMatcher* self;
        ~ActiveInferenceGuard() { self->onInferenceExit(true); }
    } guard{this};

    if (cancelRequested.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(stateMutex);
        cancelledCount++;
        return {};
    }

    cv::Mat screenCrop = screenImage.cropColor(detectionArea);
    if (screenCrop.empty()) {
        LOGE("TextMatcher", "Can't get screen crop");
        return {};
    }

    auto locator = acquireDetector(nowNs);
    if (cancelRequested.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(stateMutex);
        cancelledCount++;
        return {};
    }

    auto detectorResults = locator->detectTextLowMem(
            screenCrop,
            &blobPoolAllocator,
            &workspacePoolAllocator,
            fusedStaging,
            &cancelRequested);

    if (cancelRequested.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(stateMutex);
        cancelledCount++;
        return {};
    }

    if (!recognizerSnapshot) {
        throw std::runtime_error("OCR recognition catalog is not loaded");
    }

    auto results = recognizerSnapshot->recognizeTextLowMem(
            recognitionModelId,
            detectorResults,
            cfg,
            nowNs,
            &blobPoolAllocator,
            &workspacePoolAllocator,
            &cancelRequested);

    if (cancelRequested.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(stateMutex);
        cancelledCount++;
        return {};
    }

    {
        std::lock_guard<std::mutex> lock(stateMutex);
        if (ocrRoiCache.size() < kMaxOcrRoiCacheEntries) {
            ocrRoiCache.push_back(OcrRoiCacheEntry{detectionArea, recognitionModelId, results});
        }
    }
    return results;
}

float TextMatcher::bestSubstringSimilarity(const std::string& recognized, const std::string& target, float minSimilarity) {
    if (recognized.empty() || target.empty()) return 0.f;

    // Fast exact substring match
    if (recognized.find(target) != std::string::npos) return 1.f;

    const int targetLen = static_cast<int>(target.size());
    const int recognizedLen = static_cast<int>(recognized.size());

    // Fast path
    if (recognizedLen <= targetLen) return similarity(recognized, target, minSimilarity);

    // Allow small OCR insertions/deletions
    float bestScore = 0.f;
    const int minWindow = std::max(1, targetLen - 2);
    const int maxWindow = std::min(recognizedLen, targetLen + 4);

    std::string window;
    for (int windowSize = minWindow; windowSize <= maxWindow; ++windowSize) {
        for (int start = 0; start <= recognizedLen - windowSize; ++start) {
            window.assign(recognized.data() + start, windowSize);

            float score = similarity(window, target, minSimilarity);
            if (score > bestScore) {
                bestScore = score;

                // Early success exit
                if (bestScore == 1.f) return bestScore;
            }
        }
    }

    return bestScore;
}

float TextMatcher::similarity(const std::string &recognized, const std::string &target, float minSimilarity) {
    if (recognized.empty() || target.empty()) return 0.f;

    const int n = static_cast<int>(recognized.size());
    const int m = static_cast<int>(target.size());
    const int maxLen = std::max(n, m);

    // Early impossible length check
    int maxAllowedDistance = static_cast<int>(std::ceil((1.f - minSimilarity) * maxLen));
    if (std::abs(n - m) > maxAllowedDistance) return 0.f;

    comparisonPrevPrevRow.resize(m + 1);
    comparisonPrevRow.resize(m + 1);
    comparisonCurrRow.resize(m + 1);

    for (int j = 0; j <= m; ++j) comparisonPrevRow[j] = j;

    for (int i = 1; i <= n; ++i) {
        comparisonCurrRow[0] = i;
        int rowMin = comparisonCurrRow[0];

        char ca = normalizeChar(recognized[i - 1]);
        for (int j = 1; j <= m; ++j) {
            char cb = normalizeChar(target[j - 1]);

            int cost = (ca == cb) ? 0 : 1;

            int deletion = comparisonPrevRow[j] + 1;
            int insertion = comparisonCurrRow[j - 1] + 1;
            int substitution = comparisonPrevRow[j - 1] + cost;
            int value = std::min({ deletion, insertion, substitution });

            // Damerau transposition
            if (i > 1 && j > 1 && ca == normalizeChar(target[j - 2]) && normalizeChar(recognized[i - 2]) == cb) {
                value = std::min(value, comparisonPrevPrevRow[j - 2] + 1);
            }

            comparisonCurrRow[j] = value;
            rowMin = std::min(rowMin, value);
        }

        // Early exit
        if (rowMin > maxAllowedDistance) return 0.f;

        std::swap(comparisonPrevPrevRow, comparisonPrevRow);
        std::swap(comparisonPrevRow, comparisonCurrRow);
    }

    int distance = comparisonPrevRow[m];

    float score = 1.f - (float)distance / (float)maxLen;
    return std::max(0.f, score);
}

char TextMatcher::normalizeChar(char c) {
    if (c >= 'A' && c <= 'Z') return static_cast<char>(c + 32);
    return c;
}
