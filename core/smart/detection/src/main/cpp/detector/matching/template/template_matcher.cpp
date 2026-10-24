/*
 * Copyright (C) 2025 Kevin Buzeau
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
#include <cmath>
#include <algorithm>
#include <stdexcept>

#include "template_matcher.hpp"
#include "../../../logs/log.h"
#include "../../../utils/roi.h"


using namespace smartautoclicker;


void TemplateMatcher::reset() {
    currentMatchingResult.reset();
}

TemplateMatchingResult *TemplateMatcher::getMatchingResults() {
    return &currentMatchingResult;
}

bool TemplateMatcher::isRoiValidForMatching(const cv::Rect& screenRoi, const cv::Rect& conditionRoi, const cv::Rect& roi) {
    if (!isRoiBiggerOrEquals(screenRoi, conditionRoi)) {
        LOGD("Detector", "Can't detectCondition, condition (w=%d, h=%d) is bigger than screen (w=%d, h=%d)",
             conditionRoi.width, conditionRoi.height, screenRoi.width, screenRoi.height);
        return false;
    }

    if (roi.width <= 0 || roi.height <= 0 || !isRoiContainsOrEquals(screenRoi, roi)) {
        LOGD("Detector", "Can't detectCondition, detection area (x=%d, y=%d, w=%d, h=%d) is not contained in screen (w=%d, h=%d)",
             roi.x, roi.y, roi.width, roi.height,
             screenRoi.width, screenRoi.height);
        return false;
    }

    if (!isRoiBiggerOrEquals(roi, conditionRoi)) {
        LOGD("Detector", "Can't detectCondition, condition (w=%d, h=%d) is bigger than detection area (x=%d, y=%d, w=%d, h=%d)",
             conditionRoi.width, conditionRoi.height, roi.x, roi.y, roi.width, roi.height);
        return false;
    }

    return true;
}

void TemplateMatcher::matchTemplate(
        const ScreenImage& screenImage,
        const ConditionImage& condition,
        const cv::Rect& detectionArea,
        int threshold
) {

    // Crop the gray screen image to get only the detection area
    cv::Mat screenCroppedGrayMat = screenImage.cropGray(detectionArea);
    if (screenCroppedGrayMat.empty()) {
        LOGE("TemplateMatcher", "screenCroppedGrayMat is empty after cropping.");
        return;
    }

    // Initialize result mat
    cv::Mat newResultsMat = cv::Mat(
            std::max(screenCroppedGrayMat.rows - condition.getGrayMat().rows + 1, 0),
            std::max(screenCroppedGrayMat.cols - condition.getGrayMat().cols + 1, 0),
            CV_32F);

    try {
        // Run OpenCv template matching
        cv::matchTemplate(
                screenCroppedGrayMat,
                condition.getGrayMat(),
                newResultsMat,
                cv::TM_CCOEFF_NORMED);
    } catch (const cv::Exception& e) {
        LOGE("TemplateMatcher", "OpenCV Exception caught: %s", e.what());
        throw;
    } catch (const std::exception& e) {
        LOGE("TemplateMatcher", "Standard Exception caught: %s", e.what());
        throw; // Rethrow
    } catch (...) {
        LOGE("TemplateMatcher", "Unknown exception caught!");
        throw std::runtime_error("Unknown exception in TemplateMatcher");
    } // Rethrow the Exceptions to be caught by the JNI wrapper

    // Parse result Mat to check for matching
    parseMatchingResult(screenImage, condition, detectionArea, threshold, newResultsMat);
}

void TemplateMatcher::parseMatchingResult(
        const ScreenImage& screenImage,
        const ConditionImage& condition,
        const cv::Rect& detectionArea,
        int threshold,
        cv::Mat& matchingResult
) {

    while (!currentMatchingResult.isDetected()) {

        // Mark previous results as invalid, if any
        if (!currentMatchingResult.getResultArea().empty()) {
            currentMatchingResult.invalidateCurrentResult(
                    condition.getGrayMat(),
                    matchingResult);
        }

        // Look for new best match
        currentMatchingResult.updateResults(
                detectionArea,
                condition.getGrayMat(),
                matchingResult);

        // Check if the highest result is above threshold. If not, we will never find.
        if (!isConfidenceValid(currentMatchingResult.getResultConfidence(), threshold)) break;

        // Check if result area is valid. If not, check next possible match
        if (!isRoiBiggerOrEquals(screenImage.getRoi(), currentMatchingResult.getResultArea())) continue;

        // Check if the colors are matching in the candidate area.
        cv::Mat hsvCrop = screenImage.cropHsv(currentMatchingResult.getResultArea());
        double colorDiff = getColorDiff(hsvCrop, condition.getHsvMean());

        // If the colors are OK, the result is valid
        if (colorDiff <= threshold) currentMatchingResult.markResultAsDetected();
    }
}

bool TemplateMatcher::isConfidenceValid(double confidence, int threshold) {
    return confidence > ((100.0 - threshold) / 100.0);
}

double TemplateMatcher::getColorDiff(const cv::Mat& hsvImage, const cv::Scalar& conditionHsvMean) {
    cv::Scalar imageHsvMean = cv::mean(hsvImage);

    // Compute shortest arc distance (H channel is circular [0, 180] in OpenCV)
    double hDiff = std::abs(imageHsvMean.val[0] - conditionHsvMean.val[0]);
    if (hDiff > 90.0) hDiff = 180.0 - hDiff;

    // S and V channels are linear [0, 255]
    double sDiff = std::abs(imageHsvMean.val[1] - conditionHsvMean.val[1]);
    double vDiff = std::abs(imageHsvMean.val[2] - conditionHsvMean.val[2]);

    // Normalize each channel to [0, 100] then average
    return ((hDiff / 90.0) + (sDiff / 255.0) + (vDiff / 255.0)) * (100.0 / 3.0);
}

std::vector<ImageSearchHit> TemplateMatcher::findImages(
        const ScreenImage& screen, const ConditionImage& condition,
        const cv::Rect& area, double similarity, double colorTolerance, int limit) {
    if (!std::isfinite(similarity) || similarity <= 0 || similarity > 1 ||
        !std::isfinite(colorTolerance) || (colorTolerance != -1 && (colorTolerance < 0 || colorTolerance > 100)) ||
        limit < 1 || limit > 256) {
        throw std::invalid_argument("Invalid image search acceptance options");
    }
    if (!isRoiValidForMatching(screen.getRoi(), condition.getRoi(), area)) {
        return {};
    }
    const auto& pattern = condition.getGrayMat();
    cv::Scalar mean, deviation;
    cv::meanStdDev(pattern, mean, deviation);
    if (deviation[0] < 1e-6) {
        throw std::invalid_argument("This image has no grayscale detail; use a color reading or capture a larger target");
    }
    cv::Mat scores;
    cv::matchTemplate(screen.cropGray(area), pattern, scores, cv::TM_CCOEFF_NORMED);
    std::vector<ImageSearchHit> hits;
    const auto conditionColor = colorTolerance >= 0 ? condition.getHsvMean() : cv::Scalar();
    int reviewed = 0;
    while (static_cast<int>(hits.size()) < limit) {
        double score;
        cv::Point location;
        cv::minMaxLoc(scores, nullptr, &score, nullptr, &location);
        if (!std::isfinite(score) || score < similarity) break;
        if (++reviewed > 10000) {
            throw std::runtime_error("Too many image candidates; narrow the region or increase similarity");
        }
        const cv::Rect bounds(area.x + location.x, area.y + location.y, pattern.cols, pattern.rows);
        if (colorTolerance >= 0 && getColorDiff(screen.cropHsv(bounds), conditionColor) > colorTolerance) {
            scores.at<float>(location) = -2;
            continue;
        }
        hits.push_back({bounds, std::max(0.0, std::min(score, 1.0))});
        // Suppress every candidate whose bounds overlap this accepted instance,
        // including candidates above/left of the peak. Adjacent instances remain.
        const cv::Rect excluded(location.x - pattern.cols + 1, location.y - pattern.rows + 1,
                                2 * pattern.cols - 1, 2 * pattern.rows - 1);
        scores(excluded & cv::Rect(0, 0, scores.cols, scores.rows)).setTo(-2);
    }
    return hits;
}
