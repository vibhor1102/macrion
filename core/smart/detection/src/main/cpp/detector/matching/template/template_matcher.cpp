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

#include "template_matcher.hpp"
#include <algorithm>
#include <cmath>
#include <limits>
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

    cv::Scalar mean, deviation;
    cv::meanStdDev(condition.getGrayMat(), mean, deviation);
    const bool flatTemplate = deviation[0] == 0.0;
    try {
        cv::matchTemplate(
                flatTemplate ? screenImage.cropColor(detectionArea) : screenCroppedGrayMat,
                flatTemplate ? condition.getColorMat() : condition.getGrayMat(),
                newResultsMat,
                flatTemplate ? cv::TM_SQDIFF : cv::TM_CCOEFF_NORMED);
        if (flatTemplate) {
            const auto& color = condition.getColorMat();
            const double maxError = 255.0 * 255.0 * color.total() * color.channels();
            newResultsMat.convertTo(newResultsMat, CV_32F, -1.0 / maxError, 1.0);
        }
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
    parseMatchingResult(screenImage, condition, detectionArea, std::max(threshold, 1), flatTemplate, newResultsMat);
}

void TemplateMatcher::parseMatchingResult(
        const ScreenImage& screenImage,
        const ConditionImage& condition,
        const cv::Rect& detectionArea,
        int threshold,
        bool flatTemplate,
        const cv::Mat& matchingResult
) {
    const auto size = condition.getGrayMat().size();
    const auto color = condition.getHsvMean();
    const double minimumConfidence = (100.0 - threshold) / 100.0;
    const auto eligible = [&](double rank) {
        // Flat-template scores rank candidates. HSV tolerance determines acceptance.
        return std::isfinite(rank) && (flatTemplate || rank > minimumConfidence);
    };
    const auto recordMatch = [&](cv::Point relativeLocation, double rank) {
        currentMatchingResult.updateResults(
                cv::Rect(detectionArea.tl() + relativeLocation, size), flatTemplate ? 1.0 : rank);
        currentMatchingResult.markResultAsDetected();
    };

    double highestRank;
    cv::Point highestLocation;
    cv::minMaxLoc(matchingResult, nullptr, &highestRank, nullptr, &highestLocation);
    const cv::Rect highestArea(detectionArea.tl() + highestLocation, size);
    if (std::isfinite(highestRank)) {
        if (!eligible(highestRank)) {
            currentMatchingResult.updateResults(highestArea, highestRank);
            return;
        }
        const auto mean = cv::mean(screenImage.cropHsv(highestArea));
        if (getColorDiff({mean[0], mean[1], mean[2]}, color) <= threshold) {
            recordMatch(highestLocation, highestRank);
            return;
        }
    }

    // Use summed HSV areas after a wrong-color hit so overlapping candidates cost one lookup each.
    cv::Mat colorSums;
    cv::integral(screenImage.cropHsv(detectionArea), colorSums, CV_64F);
    const double area = static_cast<double>(size.width) * size.height;
    double bestRank = -std::numeric_limits<double>::infinity();
    cv::Point bestLocation;
    for (int y = 0; y < matchingResult.rows; ++y) {
        const auto* ranks = matchingResult.ptr<float>(y);
        const auto* top = colorSums.ptr<cv::Vec3d>(y);
        const auto* bottom = colorSums.ptr<cv::Vec3d>(y + size.height);
        for (int x = 0; x < matchingResult.cols; ++x) {
            const double rank = ranks[x];
            if (rank <= bestRank || !eligible(rank)) continue;
            const int right = x + size.width;
            const cv::Vec3d mean = (bottom[right] - top[right] - bottom[x] + top[x]) / area;
            if (getColorDiff(mean, color) > threshold) continue;
            bestRank = rank;
            bestLocation = {x, y};
        }
    }
    if (std::isfinite(bestRank)) recordMatch(bestLocation, bestRank);
}

double TemplateMatcher::getColorDiff(const cv::Vec3d& imageHsvMean, const cv::Scalar& conditionHsvMean) {
    // Compute shortest arc distance (H channel is circular [0, 180] in OpenCV)
    double hDiff = std::abs(imageHsvMean.val[0] - conditionHsvMean.val[0]);
    if (hDiff > 90.0) hDiff = 180.0 - hDiff;

    // S and V channels are linear [0, 255]
    double sDiff = std::abs(imageHsvMean.val[1] - conditionHsvMean.val[1]);
    double vDiff = std::abs(imageHsvMean.val[2] - conditionHsvMean.val[2]);

    // Normalize each channel to [0, 100] then average
    return ((hDiff / 90.0) + (sDiff / 255.0) + (vDiff / 255.0)) * (100.0 / 3.0);
}
