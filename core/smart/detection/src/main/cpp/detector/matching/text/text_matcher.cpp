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

bool TextMatcher::init(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels) {
    if (recognitionModels.empty()) return false;

    auto locator = std::make_unique<TextDetector>();
    auto recognizer = std::make_unique<TextRecognizer>();
    if (!locator->init(detectionModelPath) || !recognizer->init(recognitionModels)) return false;

    const auto latin = recognitionModels.find("LATIN");
    std::string numberModel = (latin != recognitionModels.end() ? latin : recognitionModels.begin())->first;
    textLocator.swap(locator);
    textRecognizer.swap(recognizer);
    defaultRecognitionModelId.swap(numberModel);
    ocrRoiCache.clear();
    hudNumericRoiCache.clear();
    cachedFrameId = 0;
    return true;
}

bool TextMatcher::isInitialized() const {
    return textLocator && textRecognizer;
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

    // Recognize the text in the regions detected
    auto recognizerResults = recognizeText(screenImage, detectionArea, recognitionModelId);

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

    if (defaultRecognitionModelId.empty()) {
        LOGE("TextMatcher", "Can't match number, no recognition model available");
        return &currentMatchingResult;
    }

    // Opt-in approximate HUD numeric fast path (disabled by default; strictly isolated from ocrRoiCache).
    // Uses self-bootstrapped 16x24 1-bit glyph signatures taught by existing rec.ncnn OCR.
    // On any miss, ambiguity, multi-line crop, or parse rejection, falls through to full DBNet+SVTR.
    std::vector<uint8_t> hudBinaryMask;
    HudLineCropResult hudLine;
    HudRoiBankKey hudKey;
    bool hudAttempted = false;
    if (hudNumericFastPathEnabled) {
        const cv::Mat screenCrop = screenImage.cropColor(detectionArea);
        if (!screenCrop.empty()) {
            hudLine = findHudSingleLineCrop(
                    screenCrop.data,
                    screenCrop.step,
                    screenCrop.cols,
                    screenCrop.rows,
                    &hudBinaryMask);
            if (hudLine.eligible) {
                hudAttempted = true;
                const cv::Rect screenRoi = screenImage.getRoi();
                hudKey = HudRoiBankKey{
                        screenRoi.width,
                        screenRoi.height,
                        detectionArea.x,
                        detectionArea.y,
                        detectionArea.width,
                        detectionArea.height,
                        hudLine.bgLuma < 128};
                if (HudGlyphBank* bank = hudNumericRoiCache.find(hudKey)) {
                    const HudGlyphMatchResult fast = bank->matchNumber(
                            hudBinaryMask.data(),
                            screenCrop.cols,
                            hudLine.tightBox,
                            numberFormat);
                    constexpr float kApproxFastPathScore = 95.0f;
                    if (fast.matched && static_cast<int>(kApproxFastPathScore) >= threshold) {
                        hudNumericRoiCache.recordHit(hudKey);
                        currentMatchingResult.updateResults(
                                detectionArea,
                                cv::Rect(hudLine.tightBox.x, hudLine.tightBox.y, hudLine.tightBox.width, hudLine.tightBox.height),
                                kApproxFastPathScore,
                                fast.parsedNumber,
                                fast.recognizedText);
                        currentMatchingResult.setCandidates({TextCandidate{
                                cv::Rect(detectionArea.x + hudLine.tightBox.x,
                                         detectionArea.y + hudLine.tightBox.y,
                                         hudLine.tightBox.width,
                                         hudLine.tightBox.height),
                                fast.recognizedText,
                                kApproxFastPathScore / 100.0f,
                                kApproxFastPathScore}});
                        currentMatchingResult.markResultAsDetected();
                        return &currentMatchingResult;
                    }
                    hudNumericRoiCache.recordFallback(hudKey);
                }
            }
        }
    }

    // Recognize the text in the detectionArea (exact teacher / default pipeline)
    auto recognizerResults = recognizeText(screenImage, detectionArea, defaultRecognitionModelId);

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

    // Bootstrap per-ROI glyph bank from a single clean, high-confidence numeric teacher read.
    if (hudAttempted && recognizerResults.size() == 1 && currentMatchingResult.isDetected()) {
        const auto& teacher = recognizerResults.front();
        const cv::Mat screenCrop = screenImage.cropColor(detectionArea);
        if (!screenCrop.empty() && !hudBinaryMask.empty()) {
            hudNumericRoiCache.bootstrapFromTeacher(
                    hudKey,
                    hudBinaryMask.data(),
                    screenCrop.cols,
                    hudLine.tightBox,
                    teacher.text,
                    teacher.confidence);
        }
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
        const std::string& recognitionModelId
) {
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

    // Get the region of interest within the screen image and convert to RGB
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

    // Find all regions containing text within the screen crop
    auto detectorResults = textLocator->detectText(rgbScreenCrop);

    // Recognize the text in the regions detected
    auto results = textRecognizer->recognizeText(recognitionModelId, detectorResults);
    if (ocrRoiCache.size() < kMaxOcrRoiCacheEntries) {
        ocrRoiCache.push_back(OcrRoiCacheEntry{detectionArea, recognitionModelId, results});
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
