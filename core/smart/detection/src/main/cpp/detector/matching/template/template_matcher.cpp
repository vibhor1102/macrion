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
#include "hsv_window_search.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>
#include <vector>
#include "../../../logs/log.h"
#include "../../../utils/roi.h"


using namespace smartautoclicker;

namespace {

/**
 * Exact TM_SQDIFF score surface for a truly uniform-RGBA flat template without materializing a
 * 4-channel template Mat. Uses O(screenWidth) uint64_t column sums (no full-screen integral image).
 */
void matchUniformRgbaSqdiff(
        const cv::Mat& screenColor,
        const cv::Vec4b& pixel,
        int templateWidth,
        int templateHeight,
        cv::Mat& outNormalizedRanks
) {
    const int rankRows = screenColor.rows - templateHeight + 1;
    const int rankCols = screenColor.cols - templateWidth + 1;
    if (screenColor.empty() || screenColor.type() != CV_8UC4 ||
        rankRows <= 0 || rankCols <= 0 || templateWidth <= 0 || templateHeight <= 0) {
        outNormalizedRanks.release();
        return;
    }

    const int cols = screenColor.cols;
    const int p0 = pixel[0];
    const int p1 = pixel[1];
    const int p2 = pixel[2];
    const int p3 = pixel[3];

    auto rowSqDiff = [&](int y, int x) -> uint64_t {
        const auto* ptr = screenColor.ptr<uint8_t>(y) + static_cast<size_t>(x) * 4u;
        const int d0 = static_cast<int>(ptr[0]) - p0;
        const int d1 = static_cast<int>(ptr[1]) - p1;
        const int d2 = static_cast<int>(ptr[2]) - p2;
        const int d3 = static_cast<int>(ptr[3]) - p3;
        return static_cast<uint64_t>(d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3);
    };

    std::vector<uint64_t> colSums(static_cast<size_t>(cols), 0u);
    for (int y = 0; y < templateHeight; ++y) {
        for (int x = 0; x < cols; ++x) {
            colSums[static_cast<size_t>(x)] += rowSqDiff(y, x);
        }
    }

    const double maxError = 255.0 * 255.0
            * static_cast<double>(templateWidth) * static_cast<double>(templateHeight) * 4.0;

    for (int y = 0; y < rankRows; ++y) {
        if (y > 0) {
            const int oldY = y - 1;
            const int newY = y + templateHeight - 1;
            for (int x = 0; x < cols; ++x) {
                colSums[static_cast<size_t>(x)] =
                        colSums[static_cast<size_t>(x)] + rowSqDiff(newY, x) - rowSqDiff(oldY, x);
            }
        }

        uint64_t windowSum = 0;
        for (int x = 0; x < templateWidth; ++x) {
            windowSum += colSums[static_cast<size_t>(x)];
        }

        auto* dstRow = outNormalizedRanks.ptr<float>(y);
        dstRow[0] = static_cast<float>(1.0 - static_cast<double>(windowSum) / maxError);
        for (int x = 1; x < rankCols; ++x) {
            windowSum = windowSum + colSums[static_cast<size_t>(x + templateWidth - 1)]
                    - colSums[static_cast<size_t>(x - 1)];
            dstRow[x] = static_cast<float>(1.0 - static_cast<double>(windowSum) / maxError);
        }
    }
}

} // namespace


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
    const cv::Size conditionSize = condition.getEffectiveRoi().size();
    cv::Mat newResultsMat = cv::Mat(
            std::max(screenCroppedGrayMat.rows - conditionSize.height + 1, 0),
            std::max(screenCroppedGrayMat.cols - conditionSize.width + 1, 0),
            CV_32F);

    const bool uniformRgba = condition.hasPreparedMetadata() && condition.isPreparedUniformRgba();
    bool flatTemplate;
    if (condition.hasPreparedMetadata()) {
        flatTemplate = condition.isPreparedFlat();
    } else {
        cv::Scalar mean, deviation;
        cv::meanStdDev(condition.getGrayMat(), mean, deviation);
        flatTemplate = deviation[0] == 0.0;
    }
    try {
        if (uniformRgba) {
            matchUniformRgbaSqdiff(
                    screenImage.cropColor(detectionArea),
                    condition.getPreparedUniformPixel(),
                    conditionSize.width,
                    conditionSize.height,
                    newResultsMat);
        } else {
            const cv::Mat& conditionGray = condition.getGrayMat();
            cv::matchTemplate(
                    flatTemplate ? screenImage.cropColor(detectionArea) : screenCroppedGrayMat,
                    flatTemplate ? condition.getColorMat() : conditionGray,
                    newResultsMat,
                    flatTemplate ? cv::TM_SQDIFF : cv::TM_CCOEFF_NORMED);
            if (flatTemplate) {
                const auto& color = condition.getColorMat();
                const double maxError = 255.0 * 255.0 * color.total() * color.channels();
                newResultsMat.convertTo(newResultsMat, CV_32F, -1.0 / maxError, 1.0);
            }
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
    try {
        parseMatchingResult(screenImage, condition, detectionArea, std::max(threshold, 1), flatTemplate, newResultsMat);
    } catch (const std::exception& e) {
        LOGE("TemplateMatcher", "Exception caught in parseMatchingResult: %s", e.what());
        throw;
    }
}

void TemplateMatcher::parseMatchingResult(
        const ScreenImage& screenImage,
        const ConditionImage& condition,
        const cv::Rect& detectionArea,
        int threshold,
        bool flatTemplate,
        const cv::Mat& matchingResult
) {
    const auto size = condition.getEffectiveRoi().size();
    const auto color = condition.hasPreparedMetadata() ? condition.getPreparedHsvMean() : condition.getHsvMean();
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

    if (matchingResult.empty()) return;

    double highestRank;
    cv::Point highestLocation;
    cv::minMaxLoc(matchingResult, nullptr, &highestRank, nullptr, &highestLocation);
    const cv::Rect highestArea(detectionArea.tl() + highestLocation, size);
    if (std::isfinite(highestRank)) {
        if (!eligible(highestRank)) {
            currentMatchingResult.updateResults(highestArea, highestRank);
            return;
        }
        // Convert only the matched candidate ROI instead of materializing a full-screen HSV buffer (~15.6 MB).
        cv::Mat roiRgb;
        cv::Mat roiHsv;
        cv::cvtColor(screenImage.cropColor(highestArea), roiRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
        const auto mean = cv::mean(roiHsv);
        if (getColorDiff({mean[0], mean[1], mean[2]}, color) <= threshold) {
            recordMatch(highestLocation, highestRank);
            return;
        }
    }

    // Convert RGBA rows directly into caller-owned distinct dst buffers using OpenCV's exact
    // COLOR_RGBA2RGB -> COLOR_RGB2HSV ops, keeping peak HSV + sliding-window memory under ~65 KB
    // on 1080x2400 with zero retained screen HSV Mat and zero buffer aliasing.
    const cv::Mat colorCrop = screenImage.cropColor(detectionArea);
    if (colorCrop.empty()) return;
    cv::Mat rowRgb;
    const std::array<double, 3> conditionHsv = {color.val[0], color.val[1], color.val[2]};
    const HsvWindowSearchResult search = findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                const cv::Mat srcRow = colorCrop.row(y);
                cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                cv::Mat dstHsv(1, colorCrop.cols, CV_8UC3, dst);
                cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
            },
            colorCrop.cols,
            colorCrop.rows,
            size.width,
            size.height,
            matchingResult.ptr<float>(0),
            matchingResult.step / sizeof(float),
            matchingResult.rows,
            matchingResult.cols,
            conditionHsv,
            threshold,
            flatTemplate,
            minimumConfidence);
    if (search.found) recordMatch({search.bestX, search.bestY}, search.bestRank);
}

double TemplateMatcher::getColorDiff(const cv::Vec3d& imageHsvMean, const cv::Scalar& conditionHsvMean) {
    return computeHsvColorDiff(
            {imageHsvMean.val[0], imageHsvMean.val[1], imageHsvMean.val[2]},
            {conditionHsvMean.val[0], conditionHsvMean.val[1], conditionHsvMean.val[2]});
}
