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
#include <cmath>
#include <stdexcept>
#include <opencv2/imgproc.hpp>

#include "../logs/log.h"
#include "../utils/roi.h"
#include "detector.hpp"
#include "images/template_rotation.hpp"

using namespace cv;
using namespace smartautoclicker;


bool Detector::loadModels(const std::string& detectionModelPath, const std::map<std::string, std::string>& recognitionModels) {
    return textMatcher->init(detectionModelPath, recognitionModels);
}

void Detector::setScreenImage(std::unique_ptr<cv::Mat> screenColorMat, const char* metricsTag) {
    screenImage->processNewData(std::move(screenColorMat), metricsTag);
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

std::vector<ImageSearchHit> Detector::findImages(
        std::unique_ptr<cv::Mat> conditionMat, int width, int height,
        const cv::Rect& area, double similarity, double colorTolerance, int limit, int method, bool grayscale,
        std::unique_ptr<cv::Mat> maskMat, bool maskGrayscale, double threshold, double maskThreshold,
        double rotation, int maskWidth, int maskHeight, double maskRotation) {
    if (!conditionMat || conditionMat->empty() || width <= 0 || height <= 0) {
        throw std::invalid_argument("Invalid image template dimensions");
    }
    const auto geometry = templateRotationGeometry(width, height, rotation);
    if (maskMat && templateRotationGeometry(maskWidth, maskHeight, maskRotation).size != geometry.size) {
        throw std::invalid_argument("The transformed mask must have the same dimensions as its image template");
    }
    conditionImage->processNewData(std::move(conditionMat), width, height, rotation);
    ConditionImage mask;
    cv::Mat maskPixels;
    if (!std::isfinite(maskThreshold) || maskThreshold < 0 || maskThreshold > 255) {
        throw std::invalid_argument("Invalid mask threshold");
    }
    if (maskMat) {
        if (maskMat->empty()) throw std::invalid_argument("The image mask has no pixels");
        mask.processNewData(std::move(maskMat), maskWidth, maskHeight, maskRotation);
        const auto& source = maskGrayscale ? mask.getGrayMat() : mask.getColorMat();
        if (maskThreshold > 0) cv::threshold(source, maskPixels, maskThreshold, 255, cv::THRESH_BINARY);
        else maskPixels = source;
    }
    return TemplateMatcher::findImages(*screenImage, *conditionImage, area, similarity, colorTolerance, limit, method,
                                      grayscale, maskPixels, threshold);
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

std::vector<TextRecognizerResult> Detector::readText(const std::string& modelId, const cv::Rect& roi, double inputScale) {
    return textMatcher->readText(*screenImage, roi, modelId, inputScale);
}
