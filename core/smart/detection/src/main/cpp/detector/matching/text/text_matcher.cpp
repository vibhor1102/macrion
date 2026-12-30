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
#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstring>
#include <limits>
#include <stdexcept>
#include <unordered_map>

#include "text_matcher.hpp"
#include "text_line_candidates.hpp"
#include "../../../logs/log.h"
#include "../../../utils/roi.h"

using namespace smartautoclicker;

bool TextMatcher::init(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels) {
    if (recognitionModels.empty()) return false;

    auto locator = std::make_unique<TextDetector>();
    auto recognizer = std::make_unique<TextRecognizer>();
    locator->setRuntimeConfig(runtimeConfig);
    recognizer->setRuntimeConfig(runtimeConfig);
    if (!locator->init(detectionModelPath) || !recognizer->init(recognitionModels)) return false;

    const auto latin = recognitionModels.find("LATIN");
    std::string numberModel = (latin != recognitionModels.end() ? latin : recognitionModels.begin())->first;
    textLocator.swap(locator);
    textRecognizer.swap(recognizer);
    defaultRecognitionModelId.swap(numberModel);
    clearCaches();
    return true;
}

bool TextMatcher::isInitialized() const {
    return textLocator && textRecognizer;
}

void TextMatcher::setRuntimeConfig(const OcrRuntimeConfig& config) {
    const bool resultAffectingChanged =
            config.exactSharedCache != runtimeConfig.exactSharedCache ||
            config.exactFuzzyMatcher != runtimeConfig.exactFuzzyMatcher ||
            config.ncnnTuning != runtimeConfig.ncnnTuning ||
            config.flatRoiSkip != runtimeConfig.flatRoiSkip ||
            config.directPlanePreprocess != runtimeConfig.directPlanePreprocess ||
            config.fastPostProc != runtimeConfig.fastPostProc ||
            config.dbnetAtlas != runtimeConfig.dbnetAtlas ||
            config.svtrDynamicWidth != runtimeConfig.svtrDynamicWidth ||
            config.svtrPack != runtimeConfig.svtrPack ||
            config.adaptiveHudGlyphBank != runtimeConfig.adaptiveHudGlyphBank ||
            std::fabs(config.atlasDetScale - runtimeConfig.atlasDetScale) > 1e-6f;
    runtimeConfig = config;
    if (textLocator) textLocator->setRuntimeConfig(config);
    if (textRecognizer) textRecognizer->setRuntimeConfig(config);
    if (resultAffectingChanged) clearCaches();
}

void TextMatcher::clearCaches() {
    ocrRoiCache.clear();
    cachedFrameId = 0;
    sharedRoiCache.clear();
    adaptiveHudBank.clear();
    if (textRecognizer) textRecognizer->clearCropCache();
}

void TextMatcher::clearResults() {
    currentMatchingResult.reset();
}

void TextMatcher::scoreTextResult(
        const OcrBatchQuery& query,
        const std::vector<TextRecognizerResult>& rawResults,
        TextMatchingResult& outResult)
{
    outResult.reset();
    std::vector<TextRecognizerResult> recognizerResults = rawResults;
    std::vector<TextCandidate> candidates;
    candidates.reserve(recognizerResults.size());
    std::string fallbackRecognizedText;
    float fallbackRecognizedConfidence = -1.0f;

    for (const auto& recognizerResult : recognizerResults) {
        float candidateScore = recognizerResult.text.empty()
                ? 0.0f
                : bestSubstringSimilarity(recognizerResult.text, query.text, query.threshold / 100.f) * 100;
        candidates.push_back(TextCandidate{
                cv::Rect(
                        query.detectionArea.x + recognizerResult.boundingBox.x,
                        query.detectionArea.y + recognizerResult.boundingBox.y,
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
    outResult.setCandidates(std::move(candidates));

    if (std::any_of(query.text.begin(), query.text.end(), [](unsigned char c) { return std::isspace(c); })) {
        std::vector<TextRecognizerResult> plausibleBlocks;
        plausibleBlocks.reserve(originalCandidateCount);
        for (size_t i = 0; i < originalCandidateCount; ++i) {
            if (paddleCtcIsPlausibleRecognition(recognizerResults[i].text, recognizerResults[i].confidence)) {
                plausibleBlocks.push_back(recognizerResults[i]);
            }
        }
        auto phrases = textLineCandidates(plausibleBlocks, query.recognitionModelId == "ARABIC");
        recognizerResults.insert(recognizerResults.end(), phrases.begin(), phrases.end());
    }

    for (size_t i = 0; i < recognizerResults.size(); ++i) {
        const auto& recognizerResult = recognizerResults[i];
        if (!paddleCtcIsPlausibleRecognition(recognizerResult.text, recognizerResult.confidence)) continue;
        float score = i < originalCandidateCount
                ? outResult.getCandidates()[i].matchScore
                : bestSubstringSimilarity(recognizerResult.text, query.text, query.threshold / 100.f) * 100;
        if (score <= 0.0f || score < outResult.getResultConfidence()) continue;

        outResult.updateResults(
                query.detectionArea,
                recognizerResult.boundingBox,
                score,
                std::numeric_limits<double>::lowest(),
                recognizerResult.text);
        if ((int) score >= query.threshold) {
            outResult.markResultAsDetected();
            if (score >= 100.0f) break;
        }
    }

    if (outResult.getRecognizedText().empty() && !fallbackRecognizedText.empty()) {
        outResult.setRecognizedText(fallbackRecognizedText);
    }
}

void TextMatcher::scoreNumberResult(
        const OcrBatchQuery& query,
        const std::vector<TextRecognizerResult>& recognizerResults,
        TextMatchingResult& outResult)
{
    outResult.reset();
    std::vector<TextCandidate> candidates;
    candidates.reserve(recognizerResults.size());
    std::string fallbackRecognizedText;
    float fallbackRecognizedConfidence = -1.0f;

    for (const auto& recognizerResult : recognizerResults) {
        const auto recognizedNumber = parseOcrNumber(recognizerResult.text, query.numberFormat);
        float candidateScore = recognizedNumber ? recognizerResult.confidence * 100 : 0.0f;
        candidates.push_back(TextCandidate{
                cv::Rect(
                        query.detectionArea.x + recognizerResult.boundingBox.x,
                        query.detectionArea.y + recognizerResult.boundingBox.y,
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
        if (score < outResult.getResultConfidence()) continue;

        outResult.updateResults(
                query.detectionArea,
                recognizerResult.boundingBox,
                score,
                *recognizedNumber,
                recognizerResult.text);
        if ((int) score >= query.threshold) {
            outResult.markResultAsDetected();
        }
    }

    if (outResult.getRecognizedText().empty() && !fallbackRecognizedText.empty()) {
        outResult.setRecognizedText(fallbackRecognizedText);
    }
    outResult.setCandidates(std::move(candidates));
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
    ++runtimeStats.queriesTotal;

    if (!isRoiValidForMatching(screenImage.getRoi(), detectionArea)) {
        return &currentMatchingResult;
    }

    auto recognizerResults = recognizeText(screenImage, detectionArea, recognitionModelId);
    OcrBatchQuery q{false, conditionText, recognitionModelId, detectionArea, threshold, NumberFormat::AUTO};
    scoreTextResult(q, recognizerResults, currentMatchingResult);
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
    ++runtimeStats.queriesTotal;

    if (!isRoiValidForMatching(screenImage.getRoi(), detectionArea) || defaultRecognitionModelId.empty()) {
        return &currentMatchingResult;
    }

    adaptiveHudBank.notifyFrameGeometry(screenImage.getRoi().width, screenImage.getRoi().height);
    if (runtimeConfig.adaptiveHudGlyphBank) {
        cv::Mat crop = screenImage.cropColor(detectionArea);
        if (!crop.empty()) {
            auto seg = segmentAdaptiveHudLine(crop.data, crop.step, crop.cols, crop.rows, crop.channels());
            auto fast = adaptiveHudBank.match(seg, /*requireNumber=*/true, numberFormat, 0.82f, 0.05f, /*shadowVerifyInterval=*/20);
            if (fast.accepted) {
                ++runtimeStats.hudBankHits;
                const double score = static_cast<double>(fast.minSimilarity) * 100.0;
                currentMatchingResult.updateResults(
                        detectionArea, cv::Rect(0, 0, detectionArea.width, detectionArea.height),
                        score, fast.parsedNumber, fast.text);
                if (static_cast<int>(score) >= threshold) {
                    currentMatchingResult.markResultAsDetected();
                }
                return &currentMatchingResult;
            }
            ++runtimeStats.hudBankFallbacks;
        }
    }

    auto recognizerResults = recognizeText(screenImage, detectionArea, defaultRecognitionModelId);
    OcrBatchQuery q{true, "", defaultRecognitionModelId, detectionArea, threshold, numberFormat};
    scoreNumberResult(q, recognizerResults, currentMatchingResult);

    // Bootstrap the HUD glyph bank from high-confidence real SVTR teacher outputs.
    if (runtimeConfig.adaptiveHudGlyphBank && recognizerResults.size() == 1 &&
        currentMatchingResult.getRecognizedNumber() != std::numeric_limits<double>::lowest() &&
        recognizerResults.front().confidence >= 0.88f) {
        cv::Mat crop = screenImage.cropColor(detectionArea);
        if (!crop.empty()) {
            auto seg = segmentAdaptiveHudLine(crop.data, crop.step, crop.cols, crop.rows, crop.channels());
            if (adaptiveHudBank.learnFromTeacher(seg, recognizerResults.front().text, recognizerResults.front().confidence)) {
                ++runtimeStats.hudBankTeacherLearns;
            }
        }
    }
    return &currentMatchingResult;
}

std::vector<OcrBatchResult> TextMatcher::matchBatch(
        const ScreenImage& screenImage,
        const std::vector<OcrBatchQuery>& queries)
{
    if (!isInitialized()) throw std::runtime_error("OCR models are not loaded");
    std::vector<OcrBatchResult> results(queries.size());
    if (queries.empty()) return results;

    const cv::Rect screenRoi = screenImage.getRoi();
    adaptiveHudBank.notifyFrameGeometry(screenRoi.width, screenRoi.height);

    // If all experimental modes are off, run exact sequential baseline for clean matched comparison.
    const bool anyBatchedOpt = runtimeConfig.dbnetAtlas || runtimeConfig.svtrPack ||
                               runtimeConfig.svtrDynamicWidth || runtimeConfig.exactSharedCache ||
                               runtimeConfig.adaptiveHudGlyphBank || runtimeConfig.flatRoiSkip;
    if (!anyBatchedOpt) {
        for (size_t i = 0; i < queries.size(); ++i) {
            const auto& q = queries[i];
            TextMatchingResult* r = q.isNumber
                    ? matchNumber(screenImage, q.detectionArea, q.threshold, q.numberFormat)
                    : matchText(screenImage, q.text, q.recognitionModelId, q.detectionArea, q.threshold);
            results[i] = OcrBatchResult{
                    r->isDetected(), r->getResultConfidence() / 100.0,
                    r->getResultAreaCenterX(), r->getResultAreaCenterY(),
                    r->getRecognizedNumber(), r->getRecognizedText()};
        }
        return results;
    }

    // 1. Deduplicate identical-pixel ROIs across the batch, check shared cache / flat skip / HUD bank.
    struct UniqueWork {
        OcrSharedCacheKey key;
        std::string modelId;
        cv::Mat rgbaCrop;
        cv::Mat rgbCrop;
        bool resolved = false;
        std::vector<TextRecognizerResult> recResults;
        std::vector<size_t> queryIndices;
    };

    std::vector<UniqueWork> uniques;
    std::unordered_map<OcrSharedCacheKey, std::vector<size_t>, OcrSharedCacheKeyHash> batchDedup;
    std::vector<size_t> dirtyIndices;
    TextMatchingResult scratchResult;

    auto cropsEqualBytes = [](const cv::Mat& a, const cv::Mat& b) -> bool {
        if (a.cols != b.cols || a.rows != b.rows || a.type() != b.type() || a.channels() != b.channels()) {
            return false;
        }
        const size_t rowBytes = static_cast<size_t>(a.cols) * a.elemSize();
        for (int y = 0; y < a.rows; ++y) {
            if (std::memcmp(a.ptr(y), b.ptr(y), rowBytes) != 0) return false;
        }
        return true;
    };

    for (size_t qi = 0; qi < queries.size(); ++qi) {
        ++runtimeStats.queriesTotal;
        const auto& q = queries[qi];
        if (!isRoiValidForMatching(screenRoi, q.detectionArea)) continue;
        const std::string& modelId = q.isNumber ? defaultRecognitionModelId : q.recognitionModelId;
        if (modelId.empty()) continue;

        cv::Mat rgbaCrop = screenImage.cropColor(q.detectionArea);
        if (rgbaCrop.empty()) continue;

        // Opt-in fast path for numeric HUD queries before touching neural inference.
        if (q.isNumber && runtimeConfig.adaptiveHudGlyphBank) {
            auto seg = segmentAdaptiveHudLine(rgbaCrop.data, rgbaCrop.step, rgbaCrop.cols, rgbaCrop.rows, rgbaCrop.channels());
            auto fast = adaptiveHudBank.match(seg, /*requireNumber=*/true, q.numberFormat, 0.82f, 0.05f, /*shadowVerifyInterval=*/20);
            if (fast.accepted) {
                ++runtimeStats.hudBankHits;
                const double score = static_cast<double>(fast.minSimilarity) * 100.0;
                results[qi] = OcrBatchResult{
                        static_cast<int>(score) >= q.threshold,
                        score / 100.0,
                        q.detectionArea.x + q.detectionArea.width / 2,
                        q.detectionArea.y + q.detectionArea.height / 2,
                        fast.parsedNumber,
                        fast.text};
                continue;
            }
            ++runtimeStats.hudBankFallbacks;
        }

        const OcrDigestResult digest = ocrComputePlaneDigest(
                rgbaCrop.data, rgbaCrop.step, rgbaCrop.cols, rgbaCrop.rows, rgbaCrop.channels(), /*maxFlatSpread=*/2);
        if (runtimeConfig.flatRoiSkip && digest.isFlat) {
            ++runtimeStats.flatRoiSkips;
            continue;
        }

        OcrSharedCacheKey key{digest.digest, rgbaCrop.cols, rgbaCrop.rows, modelId};

        // Check cross-frame pixel-verified shared LRU cache first.
        if (runtimeConfig.exactSharedCache) {
            if (const auto* cached = sharedRoiCache.getVerified(
                    key, rgbaCrop.data, rgbaCrop.step, rgbaCrop.channels())) {
                ++runtimeStats.sharedCacheHits;
                if (q.isNumber) scoreNumberResult(q, *cached, scratchResult);
                else scoreTextResult(q, *cached, scratchResult);
                results[qi] = OcrBatchResult{
                        scratchResult.isDetected(), scratchResult.getResultConfidence() / 100.0,
                        scratchResult.getResultAreaCenterX(), scratchResult.getResultAreaCenterY(),
                        scratchResult.getRecognizedNumber(), scratchResult.getRecognizedText()};
                continue;
            }
        }

        // Intra-batch deduplication: share one inference across pixel-identical ROIs only!
        auto it = batchDedup.find(key);
        bool matchedExisting = false;
        if (it != batchDedup.end()) {
            for (size_t existingUid : it->second) {
                if (cropsEqualBytes(uniques[existingUid].rgbaCrop, rgbaCrop)) {
                    ++runtimeStats.batchDedupHits;
                    uniques[existingUid].queryIndices.push_back(qi);
                    matchedExisting = true;
                    break;
                }
            }
        }
        if (matchedExisting) continue;

        const size_t uid = uniques.size();
        UniqueWork uw;
        uw.key = key;
        uw.modelId = modelId;
        uw.rgbaCrop = rgbaCrop;
        uw.queryIndices.push_back(qi);
        batchDedup[key].push_back(uid);
        uniques.push_back(std::move(uw));
        dirtyIndices.push_back(uid);
    }

    if (dirtyIndices.empty()) return results;

    // 2. Run DBNet (atlas-packed across all dirty ROIs when enabled, else standalone).
    std::vector<cv::Mat> dirtyRgb;
    dirtyRgb.reserve(dirtyIndices.size());
    for (size_t uid : dirtyIndices) {
        cv::cvtColor(uniques[uid].rgbaCrop, uniques[uid].rgbCrop, cv::COLOR_RGBA2RGB);
        dirtyRgb.push_back(uniques[uid].rgbCrop);
    }
    const auto allDetections = textLocator->detectTextsAtlas(dirtyRgb, runtimeStats);

    // 3. Group detected crops by recognition modelId for cross-ROI SVTR batching / packing!
    std::map<std::string, std::vector<std::pair<size_t, size_t>>> modelToSlots;
    std::map<std::string, std::vector<TextDetectorResult>> modelToCrops;
    for (size_t di = 0; di < dirtyIndices.size(); ++di) {
        const size_t uid = dirtyIndices[di];
        const auto& modelId = uniques[uid].modelId;
        auto& slots = modelToSlots[modelId];
        auto& crops = modelToCrops[modelId];
        for (const auto& det : allDetections[di]) {
            slots.emplace_back(uid, crops.size());
            crops.push_back(det);
        }
    }

    for (auto& [modelId, crops] : modelToCrops) {
        std::vector<uint8_t> valid;
        const auto recognized = textRecognizer->recognizeTextIndexed(modelId, crops, valid, &runtimeStats);
        const auto& slots = modelToSlots[modelId];
        for (size_t k = 0; k < slots.size(); ++k) {
            if (k < valid.size() && valid[k]) {
                uniques[slots[k].first].recResults.push_back(recognized[k]);
            }
        }
    }

    // 4. Populate shared cache, bootstrap HUD glyph bank, and score every query sharing each ROI.
    for (size_t uid : dirtyIndices) {
        auto& uw = uniques[uid];
        if (runtimeConfig.exactSharedCache) {
            sharedRoiCache.put(
                    uw.key, uw.rgbaCrop.data, uw.rgbaCrop.step, uw.rgbaCrop.channels(), uw.recResults);
        }
        for (size_t qi : uw.queryIndices) {
            const auto& q = queries[qi];
            if (q.isNumber) scoreNumberResult(q, uw.recResults, scratchResult);
            else scoreTextResult(q, uw.recResults, scratchResult);
            results[qi] = OcrBatchResult{
                    scratchResult.isDetected(), scratchResult.getResultConfidence() / 100.0,
                    scratchResult.getResultAreaCenterX(), scratchResult.getResultAreaCenterY(),
                    scratchResult.getRecognizedNumber(), scratchResult.getRecognizedText()};

            if (q.isNumber && runtimeConfig.adaptiveHudGlyphBank && uw.recResults.size() == 1 &&
                scratchResult.getRecognizedNumber() != std::numeric_limits<double>::lowest() &&
                uw.recResults.front().confidence >= 0.88f) {
                auto seg = segmentAdaptiveHudLine(
                        uw.rgbaCrop.data, uw.rgbaCrop.step, uw.rgbaCrop.cols, uw.rgbaCrop.rows, uw.rgbaCrop.channels());
                if (adaptiveHudBank.learnFromTeacher(seg, uw.recResults.front().text, uw.recResults.front().confidence)) {
                    ++runtimeStats.hudBankTeacherLearns;
                }
            }
        }
    }

    return results;
}

bool TextMatcher::isRoiValidForMatching(const cv::Rect& screenRoi, const cv::Rect& roi) {
    if (roi.width <= 0 || roi.height <= 0 || !isRoiContainsOrEquals(screenRoi, roi)) {
        return false;
    }
    return true;
}

std::vector<TextRecognizerResult> TextMatcher::recognizeText(
        const ScreenImage& screenImage,
        const cv::Rect& detectionArea,
        const std::string& recognitionModelId
) {
    // Baseline path (when exactSharedCache and flatRoiSkip are both off).
    if (!runtimeConfig.exactSharedCache && !runtimeConfig.flatRoiSkip) {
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
        cv::Mat screenCrop = screenImage.cropColor(detectionArea);
        if (screenCrop.empty()) return {};
        cv::Mat rgbScreenCrop;
        cv::cvtColor(screenCrop, rgbScreenCrop, cv::COLOR_RGBA2RGB);
        if (rgbScreenCrop.empty()) return {};
        ++runtimeStats.dbnetCalls;
        auto detectorResults = textLocator->detectText(rgbScreenCrop);
        auto results = textRecognizer->recognizeText(recognitionModelId, detectorResults, &runtimeStats);
        if (ocrRoiCache.size() < kMaxOcrRoiCacheEntries) {
            ocrRoiCache.push_back(OcrRoiCacheEntry{detectionArea, recognitionModelId, results});
        }
        return results;
    }

    cv::Mat screenCrop = screenImage.cropColor(detectionArea);
    if (screenCrop.empty()) return {};

    const OcrDigestResult digest = ocrComputePlaneDigest(
            screenCrop.data, screenCrop.step, screenCrop.cols, screenCrop.rows, screenCrop.channels(), /*maxFlatSpread=*/2);
    if (runtimeConfig.flatRoiSkip && digest.isFlat) {
        ++runtimeStats.flatRoiSkips;
        return {};
    }

    OcrSharedCacheKey cacheKey{digest.digest, screenCrop.cols, screenCrop.rows, recognitionModelId};
    if (runtimeConfig.exactSharedCache) {
        if (const auto* cached = sharedRoiCache.getVerified(
                cacheKey, screenCrop.data, screenCrop.step, screenCrop.channels())) {
            ++runtimeStats.sharedCacheHits;
            return *cached;
        }
    }

    cv::Mat rgbScreenCrop;
    cv::cvtColor(screenCrop, rgbScreenCrop, cv::COLOR_RGBA2RGB);
    if (rgbScreenCrop.empty()) return {};
    ++runtimeStats.dbnetCalls;
    auto detectorResults = textLocator->detectText(rgbScreenCrop);
    auto results = textRecognizer->recognizeText(recognitionModelId, detectorResults, &runtimeStats);
    if (runtimeConfig.exactSharedCache) {
        sharedRoiCache.put(
                cacheKey, screenCrop.data, screenCrop.step, screenCrop.channels(), results);
    }
    return results;
}

float TextMatcher::bestSubstringSimilarity(const std::string& recognized, const std::string& target, float minSimilarity) {
    if (runtimeConfig.exactFuzzyMatcher) {
        return exactBestSubstringSimilarity(recognized, target, minSimilarity, fuzzyScratch);
    }
    if (recognized.empty() || target.empty()) return 0.f;
    if (recognized.find(target) != std::string::npos) return 1.f;
    const int targetLen = static_cast<int>(target.size());
    const int recognizedLen = static_cast<int>(recognized.size());
    if (recognizedLen <= targetLen) return similarity(recognized, target, minSimilarity);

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
            int value = std::min({deletion, insertion, substitution});
            if (i > 1 && j > 1 && ca == normalizeChar(target[j - 2]) && normalizeChar(recognized[i - 2]) == cb) {
                value = std::min(value, comparisonPrevPrevRow[j - 2] + 1);
            }
            comparisonCurrRow[j] = value;
            rowMin = std::min(rowMin, value);
        }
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
