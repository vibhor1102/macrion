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
    if (screenImage->processNewData(std::move(screenColorMat), metricsTag)) {
        const cv::Rect roi = screenImage->getRoi();
        if (roi.width != lastScreenWidth || roi.height != lastScreenHeight) {
            lastScreenWidth = roi.width;
            lastScreenHeight = roi.height;
            lastMatchAnchors.clear();
            haloCaches.clear();
        }
    }
}

void Detector::setExperimentalPyramidEnabled(bool enabled) {
    templateMatcher->setExperimentalPyramidEnabled(enabled);
    if (!enabled) lastMatchAnchors.clear();
}

bool Detector::isExperimentalPyramidEnabled() const {
    return templateMatcher->isExperimentalPyramidEnabled();
}

void Detector::setExperimentalHaloCacheEnabled(bool enabled) {
    experimentalHaloCacheEnabled = enabled;
    if (!enabled) haloCaches.clear();
}

bool Detector::isExperimentalHaloCacheEnabled() const {
    return experimentalHaloCacheEnabled;
}

void Detector::setScreenTileGrid(
        uint64_t frameGen,
        uint64_t epoch,
        int width,
        int height,
        int gridW,
        int gridH,
        uint64_t frameMaxVersion,
        std::vector<uint64_t> rowMaxVersion,
        std::vector<uint64_t> tileVersion
) {
    const size_t expectedTiles = static_cast<size_t>(gridW) * static_cast<size_t>(gridH);
    if (width <= 0 || height <= 0 || gridW <= 0 || gridW > macrion::display::exp::TileVersionGrid::kMaxGridW ||
            gridH <= 0 || rowMaxVersion.size() != static_cast<size_t>(gridH) ||
            tileVersion.size() != expectedTiles) {
        clearScreenTileGrid();
        return;
    }
    if (!hasActiveTileGrid || epoch != activeTileGridEpoch ||
            width != activeTileGrid.width || height != activeTileGrid.height ||
            frameGen < activeTileGridGen) {
        haloCaches.clear();
    }
    activeTileGrid.width = width;
    activeTileGrid.height = height;
    activeTileGrid.gridW = gridW;
    activeTileGrid.gridH = gridH;
    activeTileGrid.frameMaxVersion = frameMaxVersion;
    activeTileGrid.rowMaxVersion = std::move(rowMaxVersion);
    activeTileGrid.tileVersion = std::move(tileVersion);
    activeTileGridGen = frameGen;
    activeTileGridEpoch = epoch;
    hasActiveTileGrid = true;
}

void Detector::clearScreenTileGrid() {
    hasActiveTileGrid = false;
    activeTileGridGen = 0;
    activeTileGridEpoch = 0;
    haloCaches.clear();
}

void Detector::setTemplateCacheMaxBytes(size_t maxBytes) {
    preparedTemplates.setMaxBytes(maxBytes);
    lastMatchAnchors.clear();
    haloCaches.clear();
}

void Detector::clearPreparedTemplates() {
    preparedTemplates.clear();
    lastMatchAnchors.clear();
    haloCaches.clear();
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

    if (experimentalHaloCacheEnabled && hasActiveTileGrid &&
            activeTileGrid.width == screenImage->getRoi().width &&
            activeTileGrid.height == screenImage->getRoi().height) {
        const auto hsvScalar = conditionImage->hasPreparedMetadata()
                ? conditionImage->getPreparedHsvMean()
                : conditionImage->getHsvMean();
        const std::array<double, 3> targetHsv = {hsvScalar.val[0], hsvScalar.val[1], hsvScalar.val[2]};
        const bool isFlat = conditionImage->hasPreparedMetadata() && conditionImage->isPreparedFlat();
        const exp::HaloMatchResult halo = haloCaches[cacheKey].match(
                screenImage->getColorMat(),
                screenImage->getGrayMat(),
                conditionImage->getColorMat(),
                conditionImage->getGrayMat(),
                targetHsv,
                roi,
                threshold,
                isFlat,
                activeTileGrid,
                activeTileGridGen,
                /*allowColorPrePass=*/true);
        auto* out = templateMatcher->getMatchingResults();
        if (halo.found) {
            out->updateResults(
                    cv::Rect(halo.x, halo.y, conditionImage->getGrayMat().cols, conditionImage->getGrayMat().rows),
                    halo.score);
            out->markResultAsDetected();
            lastMatchAnchors[cacheKey] = {halo.x, halo.y, true};
        } else {
            lastMatchAnchors[cacheKey].valid = false;
        }
        return out;
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            &lastMatchAnchors[cacheKey]);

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
    lastMatchAnchors.erase(cacheKey);
    haloCaches.erase(cacheKey);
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

    if (experimentalHaloCacheEnabled && hasActiveTileGrid &&
            activeTileGrid.width == screenImage->getRoi().width &&
            activeTileGrid.height == screenImage->getRoi().height) {
        const auto hsvScalar = conditionImage->hasPreparedMetadata()
                ? conditionImage->getPreparedHsvMean()
                : conditionImage->getHsvMean();
        const std::array<double, 3> targetHsv = {hsvScalar.val[0], hsvScalar.val[1], hsvScalar.val[2]};
        const bool isFlat = conditionImage->hasPreparedMetadata() && conditionImage->isPreparedFlat();
        const exp::HaloMatchResult halo = haloCaches[cacheKey].match(
                screenImage->getColorMat(),
                screenImage->getGrayMat(),
                conditionImage->getColorMat(),
                conditionImage->getGrayMat(),
                targetHsv,
                roi,
                threshold,
                isFlat,
                activeTileGrid,
                activeTileGridGen,
                /*allowColorPrePass=*/true);
        auto* out = templateMatcher->getMatchingResults();
        if (halo.found) {
            out->updateResults(
                    cv::Rect(halo.x, halo.y, conditionImage->getGrayMat().cols, conditionImage->getGrayMat().rows),
                    halo.score);
            out->markResultAsDetected();
            lastMatchAnchors[cacheKey] = {halo.x, halo.y, true};
        } else {
            lastMatchAnchors[cacheKey].valid = false;
        }
        return out;
    }

    templateMatcher->matchTemplate(
            *screenImage,
            *conditionImage,
            roi,
            threshold,
            &lastMatchAnchors[cacheKey]);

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
