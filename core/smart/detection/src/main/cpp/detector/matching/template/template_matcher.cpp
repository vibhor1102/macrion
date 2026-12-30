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
#include <limits>
#include "../../../logs/log.h"
#include "../../../utils/roi.h"


using namespace smartautoclicker;


void TemplateMatcher::reset() {
    currentMatchingResult.reset();
    lastMatchUsedExactFallback = false;
    lastMatchUsedUniformFlatFastPath = false;
    lastMatchPeakScratchBytes = 0;
}

void TemplateMatcher::setLowRamMatchMode(LowRamMatchMode mode) {
    lowRamMode = mode;
}

void TemplateMatcher::setStripOutRows(int rows) {
    stripOutRows = std::max(1, rows);
}

void TemplateMatcher::setExactFallbackEpsilon(double epsilon) {
    exactFallbackEpsilon = std::max(0.0, epsilon);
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
    const int effectiveThreshold = std::max(threshold, 1);
    const cv::Mat& conditionGray = condition.getGrayMat();
    bool flatTemplate;
    double conditionStdDev = -1.0;
    if (condition.hasPreparedMetadata()) {
        flatTemplate = condition.isPreparedFlat();
    } else {
        cv::Scalar mean, deviation;
        cv::meanStdDev(conditionGray, mean, deviation);
        conditionStdDev = deviation[0];
        flatTemplate = deviation[0] == 0.0;
    }

    if (lowRamMode != LowRamMatchMode::DISABLED) {
        // Low-contrast templates amplify OpenCV TM_CCOEFF_NORMED float32 DFT rounding relative to
        // template variance (measured up to ~0.005 diff on identical stddev=0.82 copies over
        // textured 0..255 backgrounds). In EXACT_FALLBACK mode, route low-contrast non-flat
        // templates directly to full-frame OpenCV matching for exact parity.
        constexpr double LOW_CONTRAST_EXACT_FALLBACK_STDDEV = 5.0;
        if (lowRamMode == LowRamMatchMode::BOUNDED_STRIP_EXACT_FALLBACK && !flatTemplate) {
            if (conditionStdDev < 0.0) {
                cv::Scalar mean, deviation;
                cv::meanStdDev(conditionGray, mean, deviation);
                conditionStdDev = deviation[0];
            }
        }
        const bool isLowContrastFallback = lowRamMode == LowRamMatchMode::BOUNDED_STRIP_EXACT_FALLBACK
                && !flatTemplate
                && conditionStdDev < LOW_CONTRAST_EXACT_FALLBACK_STDDEV;

        if (isLowContrastFallback) {
            lastMatchUsedExactFallback = true;
        } else {
        const cv::Mat colorCrop = screenImage.cropColor(detectionArea);
        if (colorCrop.empty()) {
            LOGE("TemplateMatcher", "colorCrop is empty in low-RAM template matching.");
            return;
        }
        const auto color = condition.hasPreparedMetadata() ? condition.getPreparedHsvMean() : condition.getHsvMean();
        const std::array<double, 3> conditionHsv = {color.val[0], color.val[1], color.val[2]};

        BoundedMatchOutput boundedOut;
        std::array<uint8_t, 4> uniformColor{};
        if (flatTemplate && isUniformRgbaMat(condition.getColorMat(), uniformColor)) {
            boundedOut = matchUniformFlatSliding(
                    colorCrop,
                    uniformColor,
                    conditionGray.cols,
                    conditionGray.rows,
                    conditionHsv,
                    effectiveThreshold);
        } else {
            boundedOut = matchTemplateStripped(
                    colorCrop,
                    condition.getColorMat(),
                    conditionGray,
                    conditionHsv,
                    effectiveThreshold,
                    flatTemplate,
                    stripOutRows);
        }

        lastMatchUsedUniformFlatFastPath = boundedOut.usedUniformFlatFastPath;
        lastMatchPeakScratchBytes = boundedOut.peakScratchBytes;

        // Optional exact fallback for non-flat stripped matches near threshold boundaries,
        // same-strip or cross-strip near-ties, or non-finite ranks where DFT rounding can flip.
        const bool needExactFallback = lowRamMode == LowRamMatchMode::BOUNDED_STRIP_EXACT_FALLBACK
                && !flatTemplate
                && boundedOut.stripsProcessed > 1
                && (
                    !boundedOut.hasGlobalBest
                    || !std::isfinite(boundedOut.globalBestRank)
                    || boundedOut.hasNearTie
                    || std::abs(boundedOut.globalBestRank - ((100.0 - effectiveThreshold) / 100.0)) <= exactFallbackEpsilon
                    || (boundedOut.found && std::abs(boundedOut.bestValidRank - ((100.0 - effectiveThreshold) / 100.0)) <= exactFallbackEpsilon)
                );

        if (!needExactFallback) {
            const auto size = conditionGray.size();
            if (boundedOut.found) {
                currentMatchingResult.updateResults(
                        cv::Rect(detectionArea.tl() + boundedOut.bestValidLoc, size),
                        flatTemplate ? 1.0 : boundedOut.bestValidRank);
                currentMatchingResult.markResultAsDetected();
            } else if (!flatTemplate && boundedOut.hasGlobalBest) {
                // Production parseMatchingResult leaves currentMatchingResult untouched for flat
                // templates when no candidate passes HSV tolerance (eligible() is always true).
                currentMatchingResult.updateResults(
                        cv::Rect(detectionArea.tl() + boundedOut.globalBestLoc, size),
                        boundedOut.globalBestRank);
            }
            return;
        }
        lastMatchUsedExactFallback = true;
        }
    }

    // Standard full-frame production path (default when lowRamMode == DISABLED, or exact fallback).
    // Crop the gray screen image to get only the detection area
    cv::Mat screenCroppedGrayMat = screenImage.cropGray(detectionArea);
    if (screenCroppedGrayMat.empty()) {
        LOGE("TemplateMatcher", "screenCroppedGrayMat is empty after cropping.");
        return;
    }

    // Initialize result mat
    cv::Mat newResultsMat = cv::Mat(
            std::max(screenCroppedGrayMat.rows - conditionGray.rows + 1, 0),
            std::max(screenCroppedGrayMat.cols - conditionGray.cols + 1, 0),
            CV_32F);
    try {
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
        parseMatchingResult(screenImage, condition, detectionArea, effectiveThreshold, flatTemplate, newResultsMat);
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
    const auto size = condition.getGrayMat().size();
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
