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
#include <android/log.h>
#include <android/bitmap.h>
#include <cmath>
#include <limits>
#include <memory>
#include <opencv2/imgproc/imgproc_c.h>

#include "../logs/log.h"
#include "../utils/roi.h"
#include "detector.hpp"

using namespace cv;
using namespace smartautoclicker;


bool Detector::loadModels(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels) {
    return textMatcher->init(detectionModelPath, recognitionModels);
}

void Detector::setScreenImage(std::unique_ptr<cv::Mat> screenColorMat, const char* metricsTag) {
    screenImage->processNewData(std::move(screenColorMat), metricsTag);
    if (selectiveRoiTrackingEnabled) {
        const cv::Mat& color = screenImage->getColorMat();
        selectiveRoiTracker.beginFrame(screenImage->getFrameId(), color.cols, color.rows);
    }
}

bool Detector::setBorrowedScreenImage(std::unique_ptr<cv::Mat> borrowedColorMat, const char* metricsTag) {
    if (!screenImage->processBorrowedData(std::move(borrowedColorMat), metricsTag)) {
        return false;
    }
    if (selectiveRoiTrackingEnabled) {
        const cv::Mat& color = screenImage->getColorMat();
        selectiveRoiTracker.beginFrame(screenImage->getFrameId(), color.cols, color.rows);
    }
    return true;
}

void Detector::clearScreenImage() {
    if (selectiveRoiTrackingEnabled) {
        selectiveRoiTracker.endFrame();
    }
    screenImage->clearData();
}

void Detector::setOhpcSearchMode(int rawMode) {
    const auto mode = ohpc_exp::sanitizeOhpcSearchMode(rawMode);
    const bool needOhpc = (mode != ohpc_exp::OhpcSearchMode::Disabled);
    if (needOhpc != ohpcPreparationEnabled) {
        ohpcPreparationEnabled = needOhpc;
        // Clear cached templates so subsequent prepares build or drop OHPC descriptors cleanly.
        preparedTemplates.clear();
    }
    selectiveRoiTracker.invalidateQueryOutcomes();
    templateMatcher->setOhpcSearchMode(mode);
}

void Detector::setSelectiveRoiTrackingEnabled(bool enabled) {
    selectiveRoiTrackingEnabled = enabled;
    if (!enabled) {
        selectiveRoiTracker.reset();
    }
}

void Detector::invalidateTrackedRoi(const cv::Rect& roi) {
    selectiveRoiTracker.invalidateRoi(roi);
}

void Detector::resetSelectiveRoiTracker() {
    selectiveRoiTracker.reset();
}

void Detector::setTemplateCacheMaxBytes(size_t maxBytes) {
    preparedTemplates.setMaxBytes(maxBytes);
}

void Detector::clearPreparedTemplates() {
    preparedTemplates.clear();
    selectiveRoiTracker.invalidateQueryOutcomes();
}

size_t Detector::getPreparedTemplateCacheBytes() const {
    return preparedTemplates.currentBytes();
}

size_t Detector::getPreparedTemplateCacheCount() const {
    return preparedTemplates.size();
}

int Detector::registerTemplateKey(const std::string& cacheKey, int expectedWidth, int expectedHeight) {
    const std::string lookup = cacheKey + "|" + std::to_string(expectedWidth) + "x" + std::to_string(expectedHeight);
    auto it = templateKeyToHandle.find(lookup);
    if (it != templateKeyToHandle.end()) return it->second;
    const int handle = static_cast<int>(registeredTemplates.size());
    registeredTemplates.push_back(RegisteredTemplateKey{cacheKey, expectedWidth, expectedHeight});
    templateKeyToHandle.emplace(lookup, handle);
    return handle;
}

void Detector::clearTemplateKeys() {
    registeredTemplates.clear();
    templateKeyToHandle.clear();
    selectiveRoiTracker.invalidateQueryOutcomes();
}

int Detector::registerTextQuery(const std::string& conditionText, const std::string& recognitionModelId) {
    const std::string lookup = recognitionModelId + "\n" + conditionText;
    auto it = textQueryToHandle.find(lookup);
    if (it != textQueryToHandle.end()) return it->second;
    const int handle = static_cast<int>(registeredTextQueries.size());
    registeredTextQueries.push_back(RegisteredTextQuery{conditionText, recognitionModelId});
    textQueryToHandle.emplace(lookup, handle);
    return handle;
}

void Detector::clearTextQueries() {
    registeredTextQueries.clear();
    textQueryToHandle.clear();
    selectiveRoiTracker.invalidateQueryOutcomes();
}

int Detector::evaluateConditionsBatch(
        int conditionOperator,
        const int* descriptors,
        int count,
        double* outResults
) {
    if (!descriptors || !outResults || count <= 0) return 0;

    // conditionOperator: 1 = AND, 2 = OR (matching Domain ConditionOperator)
    constexpr int OPERATOR_AND = 1;
    constexpr int OPERATOR_OR = 2;

    int inspected = 0;
    const double nanVal = std::numeric_limits<double>::quiet_NaN();

    for (int i = 0; i < count; ++i) {
        const int* d = descriptors + (i * BATCH_DESCRIPTOR_STRIDE);
        double* out = outResults + (i * BATCH_RESULT_STRIDE);
        const int type = d[0];
        const int handleOrColor = d[1];
        const bool shouldBeDetected = d[2] != 0;
        const cv::Rect roi(d[3], d[4], d[5], d[6]);
        const int threshold = d[7];
        const int flags = d[8];
        const bool stopAfterEval = (flags & BATCH_FLAG_STOP_AFTER_EVAL) != 0;
        const bool decisionOnly = (flags & BATCH_FLAG_DECISION_ONLY) != 0;

        ++inspected;
        out[0] = static_cast<double>(BATCH_STATUS_NOT_EVALUATED);
        out[1] = 0.0;
        out[2] = 0.0;
        out[3] = 0.0;
        out[4] = 0.0;
        out[5] = 0.0;
        out[6] = 0.0;
        out[7] = nanVal;

        auto writeCommonResult = [&](const DetectionResult* res, int status = BATCH_STATUS_EVALUATED) {
            out[0] = static_cast<double>(status);
            out[1] = res->isDetected() ? 1.0 : 0.0;
            out[2] = res->getResultConfidence();
            out[3] = static_cast<double>(res->getResultAreaCenterX());
            out[4] = static_cast<double>(res->getResultAreaCenterY());
            out[5] = static_cast<double>(res->getResultAreaWidth());
            out[6] = static_cast<double>(res->getResultAreaHeight());
        };

        // Check byte-exact selective ROI tracker before invoking any matcher.
        bool roiCheckAllRetained = false;
        uint64_t roiMaxTileModFrame = 0;
        demand_driven::CachedQueryKey cacheKey;
        const bool canUseSelectiveRoi = selectiveRoiTrackingEnabled &&
                !screenImage->getColorMat().empty() &&
                screenImage->getColorMat().type() == CV_8UC4;
        if (canUseSelectiveRoi) {
            // OCR queries use a small boundary margin for preprocessing/padding safety.
            const int marginPx = (type == BATCH_COND_TEXT || type == BATCH_COND_NUMBER) ? 2 : 0;
            const cv::Mat& screenColor = screenImage->getColorMat();
            const bool roiClean = selectiveRoiTracker.isRoiUnchanged(
                    screenColor.data,
                    screenColor.step,
                    4,
                    roi,
                    marginPx,
                    &roiMaxTileModFrame,
                    &roiCheckAllRetained);
            cacheKey = selectiveRoiTracker.makeKey(type, handleOrColor, roi, threshold, decisionOnly);
            if (roiClean) {
                if (const auto* cached = selectiveRoiTracker.lookupCachedOutcome(
                        cacheKey, roiCheckAllRetained, roiMaxTileModFrame)) {
                    out[0] = static_cast<double>(BATCH_STATUS_SKIPPED_CLEAN_ROI);
                    out[1] = cached->isDetected ? 1.0 : 0.0;
                    out[2] = cached->confidence;
                    out[3] = static_cast<double>(cached->centerX);
                    out[4] = static_cast<double>(cached->centerY);
                    out[5] = static_cast<double>(cached->width);
                    out[6] = static_cast<double>(cached->height);
                    out[7] = cached->parsedNumber;

                    const bool cachedFulfilled = (cached->isDetected == shouldBeDetected);
                    if (stopAfterEval) return inspected;
                    if (conditionOperator == OPERATOR_AND && !cachedFulfilled) return inspected;
                    if (conditionOperator == OPERATOR_OR && cachedFulfilled) return inspected;
                    continue;
                }
            }
        }

        auto storeIfTracked = [&](const DetectionResult* res, double parsedNum) {
            if (!canUseSelectiveRoi) return;
            demand_driven::CachedQueryOutcome outcome;
            outcome.isDetected = res->isDetected();
            outcome.confidence = res->getResultConfidence();
            outcome.centerX = res->getResultAreaCenterX();
            outcome.centerY = res->getResultAreaCenterY();
            outcome.width = res->getResultAreaWidth();
            outcome.height = res->getResultAreaHeight();
            outcome.parsedNumber = parsedNum;
            selectiveRoiTracker.storeQueryOutcome(cacheKey, outcome);
        };

        bool isDetected = false;
        switch (type) {
            case BATCH_COND_IMAGE: {
                if (handleOrColor < 0 || static_cast<size_t>(handleOrColor) >= registeredTemplates.size()) {
                    out[0] = static_cast<double>(BATCH_STATUS_CACHE_MISS);
                    return inspected;
                }
                const auto& key = registeredTemplates[static_cast<size_t>(handleOrColor)];
                const TemplateMatchingResult* res = detectPreparedImage(
                        key.cacheKey, key.width, key.height, roi, threshold, decisionOnly);
                if (!res) {
                    out[0] = static_cast<double>(BATCH_STATUS_CACHE_MISS);
                    return inspected;
                }
                isDetected = res->isDetected();
                writeCommonResult(res);
                storeIfTracked(res, nanVal);
                break;
            }
            case BATCH_COND_COLOR: {
                const ColorMatchingResult* res = detectColor(handleOrColor, roi, threshold);
                isDetected = res->isDetected();
                writeCommonResult(res);
                storeIfTracked(res, nanVal);
                break;
            }
            case BATCH_COND_TEXT: {
                if (handleOrColor < 0 || static_cast<size_t>(handleOrColor) >= registeredTextQueries.size()) {
                    out[0] = static_cast<double>(BATCH_STATUS_CACHE_MISS);
                    return inspected;
                }
                const auto& q = registeredTextQueries[static_cast<size_t>(handleOrColor)];
                const TextMatchingResult* res = detectText(q.text.c_str(), q.modelId.c_str(), roi, threshold);
                isDetected = res->isDetected();
                writeCommonResult(res);
                storeIfTracked(res, nanVal);
                break;
            }
            case BATCH_COND_NUMBER: {
                const auto fmt = static_cast<NumberFormat>(handleOrColor);
                const TextMatchingResult* res = detectNumber(roi, threshold, fmt);
                isDetected = res->isDetected();
                writeCommonResult(res);
                const double num = res->getRecognizedNumber();
                const double parsed = (num == std::numeric_limits<double>::lowest()) ? nanVal : num;
                out[7] = parsed;
                storeIfTracked(res, parsed);
                break;
            }
            default:
                out[0] = static_cast<double>(BATCH_STATUS_CACHE_MISS);
                return inspected;
        }

        const bool fulfilled = (isDetected == shouldBeDetected);
        if (stopAfterEval) {
            return inspected;
        }
        if (conditionOperator == OPERATOR_AND && !fulfilled) {
            return inspected;
        }
        if (conditionOperator == OPERATOR_OR && fulfilled) {
            return inspected;
        }
    }

    return inspected;
}

TemplateMatchingResult* Detector::detectPreparedImage(
        const std::string& cacheKey,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold,
        bool decisionOnly
) {
    const PreparedConditionData* cached = preparedTemplates.get(cacheKey);
    if (!cached || cached->width != targetConditionWidth || cached->height != targetConditionHeight) {
        return nullptr;
    }

    templateMatcher->reset();
    conditionImage->loadPrepared(*cached);

    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            decisionOnly);

    return templateMatcher->getMatchingResults();
}

TemplateMatchingResult* Detector::prepareAndDetectImage(
        const std::string& cacheKey,
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold,
        bool decisionOnly
) {
    templateMatcher->reset();
    if (!conditionMat || conditionMat->empty() || targetConditionWidth <= 0 || targetConditionHeight <= 0) {
        return templateMatcher->getMatchingResults();
    }

    PreparedConditionData prepared = ConditionImage::prepareFromMat(
            *conditionMat,
            targetConditionWidth,
            targetConditionHeight,
            ohpcPreparationEnabled);
    if (prepared.grayMat.empty()) {
        return templateMatcher->getMatchingResults();
    }

    conditionImage->loadPrepared(prepared);
    const size_t entryBytes = prepared.byteSize;
    preparedTemplates.put(cacheKey, std::move(prepared), entryBytes);

    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            decisionOnly);

    return templateMatcher->getMatchingResults();
}

TemplateMatchingResult* Detector::detectImage(
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold,
        bool decisionOnly
) {
    templateMatcher->reset();

    // Load condition and resize to requested size
    conditionImage->processNewData(
            std::move(conditionMat),
            targetConditionWidth,
            targetConditionHeight);

    // Check if the condition fits in the detection area
    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    // Apply template matching and get global results
    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            decisionOnly);

    return templateMatcher->getMatchingResults();
}

ColorMatchingResult* Detector::detectColor(int colorCondition, const cv::Rect& roi, int threshold) {
    colorMatcher->reset();

    // Verify area validity
    if (!ColorMatcher::isRoiValidForMatching(screenImage->getRoi(), roi)) {
        return colorMatcher->getMatchingResults();
    }

    // Create the color int (RGBA) into a scalar of size 3 (RGB)
    cv::Scalar conditionColor(
            (double)((colorCondition >> 16) & 0xFF),
            (double)((colorCondition >> 8) & 0xFF),
            (double)(colorCondition & 0xFF));

    // Apply color matching and get global results.
    colorMatcher->matchColor(
            *screenImage,
            conditionColor,
            roi,
            threshold);

    return colorMatcher->getMatchingResults();
}

TextMatchingResult* Detector::detectText(const char* textCondition, const char* recognitionModelId, const cv::Rect& roi, int threshold) {
    return textMatcher->matchText(
            *screenImage,
            std::string(textCondition),
            std::string(recognitionModelId),
            roi,
            threshold);
}

TextMatchingResult* Detector::detectNumber(const cv::Rect& roi, int threshold, NumberFormat numberFormat) {
    return textMatcher->matchNumber(*screenImage, roi, threshold, numberFormat);
}

const TextMatchingResult* Detector::getLastTextMatchingResult() const {
    return textMatcher ? textMatcher->getMatchingResult() : nullptr;
}
