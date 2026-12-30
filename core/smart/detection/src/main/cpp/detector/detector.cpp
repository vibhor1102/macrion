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
}

void Detector::setTemplateCacheMaxBytes(size_t maxBytes) {
    preparedTemplates.setMaxBytes(maxBytes);
}

void Detector::clearPreparedTemplates() {
    preparedTemplates.clear();
    queryCaches.clear();
}

void Detector::setSharedTexturedMode(int mode) {
    shared_exp::TexturedSearchMode parsed = shared_exp::TexturedSearchMode::Disabled;
    if (mode == static_cast<int>(shared_exp::TexturedSearchMode::ExactIntegral)) {
        parsed = shared_exp::TexturedSearchMode::ExactIntegral;
    } else if (mode == static_cast<int>(shared_exp::TexturedSearchMode::FastPyramid4Tier)) {
        parsed = shared_exp::TexturedSearchMode::FastPyramid4Tier;
    }
    if (templateMatcher->getSharedTexturedMode() != parsed) {
        templateMatcher->setSharedTexturedMode(parsed);
        // Drop cached query states and rebuild shared template handles lazily on next prepare.
        queryCaches.clear();
    }
}

int Detector::getSharedTexturedMode() const {
    return static_cast<int>(templateMatcher->getSharedTexturedMode());
}

int Detector::getLastSharedTexturedPathUsed() const {
    return templateMatcher->getLastSharedPathUsed();
}

size_t Detector::getPreparedTemplateCacheBytes() const {
    return preparedTemplates.currentBytes();
}

size_t Detector::getPreparedTemplateCacheCount() const {
    return preparedTemplates.size();
}

TemplateMatchingResult* Detector::detectPreparedImage(
        const std::string& cacheKey,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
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

    shared_exp::QueryCacheState* qCache =
            (templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::FastPyramid4Tier)
            ? &queryCaches[cacheKey]
            : nullptr;
    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            qCache);

    return templateMatcher->getMatchingResults();
}

TemplateMatchingResult* Detector::prepareAndDetectImage(
        const std::string& cacheKey,
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
) {
    templateMatcher->reset();
    if (!conditionMat || conditionMat->empty() || targetConditionWidth <= 0 || targetConditionHeight <= 0) {
        return templateMatcher->getMatchingResults();
    }

    const bool buildShared =
            (templateMatcher->getSharedTexturedMode() != shared_exp::TexturedSearchMode::Disabled);
    PreparedConditionData prepared = ConditionImage::prepareFromMat(
            *conditionMat,
            targetConditionWidth,
            targetConditionHeight,
            buildShared);
    if (prepared.grayMat.empty()) {
        return templateMatcher->getMatchingResults();
    }

    conditionImage->loadPrepared(prepared);
    const size_t entryBytes = prepared.byteSize;
    if (!preparedTemplates.put(cacheKey, std::move(prepared), entryBytes)) {
        // An oversized replacement must not leave the previous template accessible under cacheKey.
        preparedTemplates.erase(cacheKey);
    }

    // Invalidate any previous query cache entry for this key BEFORE ROI validation,
    // so replacing a template under an invalid ROI cannot leave a stale cached hit.
    auto cacheIt = queryCaches.find(cacheKey);
    if (cacheIt != queryCaches.end()) {
        cacheIt->second.invalidate();
    }

    if (!TemplateMatcher::isRoiValidForMatching(screenImage->getRoi(), conditionImage->getEffectiveRoi(), roi)) {
        return templateMatcher->getMatchingResults();
    }

    shared_exp::QueryCacheState* qCache = nullptr;
    if (templateMatcher->getSharedTexturedMode() == shared_exp::TexturedSearchMode::FastPyramid4Tier) {
        qCache = &queryCaches[cacheKey];
        qCache->invalidate();
    }
    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            qCache);

    return templateMatcher->getMatchingResults();
}

TemplateMatchingResult* Detector::detectImage(
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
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
            nullptr);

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
