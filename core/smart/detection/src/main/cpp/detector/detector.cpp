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
}

size_t Detector::getPreparedTemplateCacheBytes() const {
    return preparedTemplates.currentBytes();
}

size_t Detector::getPreparedTemplateCacheCount() const {
    return preparedTemplates.size();
}

void Detector::setCensusMatcherConfig(const CensusConfig& config) {
    const bool templateDescriptorChanged =
            censusConfig.minTemplateDim != config.minTemplateDim ||
            censusConfig.coarseGradThreshold != config.coarseGradThreshold ||
            censusConfig.midGradThreshold != config.midGradThreshold ||
            censusConfig.fineGradThreshold != config.fineGradThreshold ||
            censusConfig.minCoarseActiveBits != config.minCoarseActiveBits ||
            censusConfig.minFineActiveBits != config.minFineActiveBits;
    const bool screenDescriptorChanged =
            censusConfig.minScreenGrad != config.minScreenGrad ||
            config.maxScreenCacheBytes < censusScreenPyramid.byteSize;

    censusConfig = config;
    censusTemplates.setMaxBytes(config.enabled ? config.maxTemplateCacheBytes : 0);
    if (!config.enabled || templateDescriptorChanged) {
        censusTemplates.clear();
    }
    if (!config.enabled || screenDescriptorChanged) {
        censusScreenPyramid.clear();
    }
}

const CensusConfig& Detector::getCensusMatcherConfig() const {
    return censusConfig;
}

const CensusMatchResult& Detector::getLastCensusResult() const {
    return lastCensusResult;
}

void Detector::clearCensusCache() {
    censusTemplates.clear();
    censusScreenPyramid.clear();
}

size_t Detector::getCensusTemplateCacheBytes() const {
    return censusTemplates.currentBytes();
}

size_t Detector::getCensusScreenCacheBytes() const {
    return censusScreenPyramid.byteSize;
}

TemplateMatchingResult* Detector::detectImageWithCensus(
        const std::string& cacheKey,
        std::unique_ptr<cv::Mat> conditionMat,
        int targetConditionWidth,
        int targetConditionHeight,
        const cv::Rect& roi,
        int threshold
) {
    lastCensusResult = CensusMatchResult{};

    const auto fallbackOrEmpty = [&](CensusFallbackReason reason) -> TemplateMatchingResult* {
        lastCensusResult.fellBack = true;
        lastCensusResult.fallbackReason = reason;
        if (!conditionMat || conditionMat->empty()) {
            templateMatcher->reset();
            return templateMatcher->getMatchingResults();
        }
        return detectImage(std::move(conditionMat), targetConditionWidth, targetConditionHeight, roi, threshold);
    };

    if (!censusConfig.enabled) {
        return fallbackOrEmpty(CensusFallbackReason::Disabled);
    }

    const cv::Mat& screenColor = screenImage->getColorMat();
    const int screenChannels = screenColor.channels();
    if (screenColor.empty() || screenColor.depth() != CV_8U ||
        (screenChannels != 1 && screenChannels != 3 && screenChannels != 4)) {
        return fallbackOrEmpty(CensusFallbackReason::InvalidRoi);
    }

    const bool pyrOk = censusScreenPyramid.build(
            screenImage->getFrameId(),
            screenColor.data,
            screenColor.cols,
            screenColor.rows,
            screenColor.step,
            screenChannels,
            /*isBgrOrder=*/false,  // Android Bitmap / ScreenImage is RGBA
            censusConfig.maxScreenCacheBytes,
            censusConfig.minScreenGrad);
    if (!pyrOk) {
        return fallbackOrEmpty(CensusFallbackReason::CacheBudgetExceeded);
    }

    const census_detail::PreparedCensusTemplate* tmpl = censusTemplates.get(cacheKey);
    census_detail::PreparedCensusTemplate localTmpl;
    if (!tmpl || tmpl->width != targetConditionWidth || tmpl->height != targetConditionHeight) {
        tmpl = nullptr;
        if (!conditionMat || conditionMat->empty() || conditionMat->depth() != CV_8U ||
            (conditionMat->channels() != 1 && conditionMat->channels() != 3 && conditionMat->channels() != 4) ||
            targetConditionWidth <= 0 || targetConditionHeight <= 0) {
            return fallbackOrEmpty(CensusFallbackReason::InvalidRoi);
        }

        cv::Mat resized;
        const cv::Mat* srcMat = conditionMat.get();
        if (conditionMat->cols != targetConditionWidth || conditionMat->rows != targetConditionHeight) {
            cv::resize(*conditionMat, resized, cv::Size(targetConditionWidth, targetConditionHeight), 0, 0, cv::INTER_AREA);
            srcMat = &resized;
        }

        localTmpl = census_detail::prepareTemplate(
                srcMat->data,
                srcMat->cols,
                srcMat->rows,
                srcMat->step,
                srcMat->channels(),
                /*isBgrOrder=*/false,
                censusConfig);
        if (!cacheKey.empty() && censusTemplates.maxBytes() > 0 && localTmpl.byteSize <= censusTemplates.maxBytes()) {
            const size_t entryBytes = localTmpl.byteSize;
            if (censusTemplates.put(cacheKey, std::move(localTmpl), entryBytes)) {
                tmpl = censusTemplates.get(cacheKey);
            }
        } else {
            tmpl = &localTmpl;
        }
    }

    if (!tmpl) {
        return fallbackOrEmpty(CensusFallbackReason::CacheBudgetExceeded);
    }

    lastCensusResult = census_detail::match(
            censusScreenPyramid,
            *tmpl,
            screenColor.data,
            screenColor.step,
            screenChannels,
            /*isBgrOrder=*/false,
            roi.x,
            roi.y,
            roi.width,
            roi.height,
            threshold,
            censusConfig);

    if (lastCensusResult.fellBack) {
        return fallbackOrEmpty(lastCensusResult.fallbackReason);
    }

    templateMatcher->reset();
    auto* out = templateMatcher->getMatchingResults();
    const cv::Rect matchArea(lastCensusResult.x, lastCensusResult.y, lastCensusResult.width, lastCensusResult.height);
    out->updateResults(matchArea, lastCensusResult.confidence);
    if (lastCensusResult.matched) {
        out->markResultAsDetected();
    }
    return out;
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

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold);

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

    PreparedConditionData prepared = ConditionImage::prepareFromMat(
            *conditionMat,
            targetConditionWidth,
            targetConditionHeight);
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
            threshold);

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
            threshold);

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
