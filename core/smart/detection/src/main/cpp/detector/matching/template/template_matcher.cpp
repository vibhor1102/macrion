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
#include "flat_sqdiff_search.hpp"
#include "hsv_window_search.hpp"
#include <algorithm>
#include <cmath>
#include <limits>
#include "../../../logs/log.h"
#include "../../../utils/roi.h"


using namespace smartautoclicker;


void TemplateMatcher::reset() {
    currentMatchingResult.reset();
    lastSharedPathUsed = 0;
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
        int threshold,
        exp::LastMatchAnchor* anchor,
        shared_exp::QueryCacheState* queryCache
) {
    const cv::Mat& conditionGray = condition.getGrayMat();
    if (conditionGray.empty()) {
        LOGE("TemplateMatcher", "conditionGray is empty.");
        return;
    }
    const int effectiveThreshold = std::max(threshold, 1);

    bool flatTemplate;
    bool uniformRgba = false;
    std::array<uint8_t, 4> constantRgba{};
    if (condition.hasPreparedMetadata()) {
        flatTemplate = condition.isPreparedFlat();
        uniformRgba = condition.isPreparedUniformRgba();
        constantRgba = condition.getPreparedConstantRgba();
    } else {
        cv::Scalar mean, deviation;
        cv::meanStdDev(conditionGray, mean, deviation);
        flatTemplate = deviation[0] == 0.0;
        if (flatTemplate) {
            const cv::Mat& condColor = condition.getColorMat();
            uniformRgba = isUniformRgba(condColor.data, condColor.step, condColor.cols, condColor.rows, constantRgba);
        }
    }

    // Exact fast path for uniform RGBA flat templates: single scalar error integral +
    // row-sliding L1-resident window sums + exact float32/tie/HSV parity, zero CV_32F allocation.
    // Iso-luminance non-uniform RGBA templates fall through to OpenCV's general 4-channel TM_SQDIFF.
    if (flatTemplate && uniformRgba) {
        const cv::Mat colorCrop = screenImage.cropColor(detectionArea);
        if (!colorCrop.empty()) {
            const auto color = condition.hasPreparedMetadata() ? condition.getPreparedHsvMean() : condition.getHsvMean();
            const std::array<double, 3> conditionHsv = {color.val[0], color.val[1], color.val[2]};
            const FlatSqdiffSearchResult search = findBestFlatTemplateMatchWithHsvFn(
                    colorCrop.data,
                    colorCrop.step,
                    colorCrop.cols,
                    colorCrop.rows,
                    conditionGray.cols,
                    conditionGray.rows,
                    constantRgba,
                    conditionHsv,
                    effectiveThreshold,
                    flatSqdiffScratch,
                    [&](int matchX, int matchY, int matchW, int matchH) -> std::array<double, 3> {
                        const cv::Rect candidateArea(
                                detectionArea.tl() + cv::Point(matchX, matchY),
                                cv::Size(matchW, matchH));
                        cv::Mat roiRgb;
                        cv::Mat roiHsv;
                        cv::cvtColor(screenImage.cropColor(candidateArea), roiRgb, cv::COLOR_RGBA2RGB);
                        cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
                        const auto mean = cv::mean(roiHsv);
                        return {mean[0], mean[1], mean[2]};
                    });
            if (search.found) {
                currentMatchingResult.updateResults(
                        cv::Rect(detectionArea.tl() + cv::Point(search.bestX, search.bestY), conditionGray.size()),
                        1.0);
                currentMatchingResult.markResultAsDetected();
                if (anchor != nullptr) {
                    *anchor = {detectionArea.x + search.bestX, detectionArea.y + search.bestY, true};
                }
            } else if (anchor != nullptr) {
                anchor->valid = false;
            }
            return;
        }
    }

    // Opt-in shared textured-template pipeline (default Disabled = 0 -> zero behavior change).
    if (!flatTemplate && sharedTexturedMode != shared_exp::TexturedSearchMode::Disabled) {
        shared_exp::SharedFrameContext& ctx = screenImage.getSharedTexturedContext();
        if (!ctx.gray.empty() && !ctx.rgba.empty()) {
            const auto& cachedTpl = condition.getSharedTemplate();
            shared_exp::PreparedTemplate localTpl;
            const shared_exp::PreparedTemplate* tplPtr = cachedTpl.get();
            if (!tplPtr) {
                const auto color = condition.hasPreparedMetadata()
                        ? condition.getPreparedHsvMean()
                        : condition.getHsvMean();
                localTpl = shared_exp::PreparedTemplate::prepareFromGrayAndHsv(
                        conditionGray, {color.val[0], color.val[1], color.val[2]});
                tplPtr = &localTpl;
            }
            const shared_exp::ExactMatchResult res = shared_exp::matchWithMode(
                    sharedTexturedMode,
                    ctx,
                    *tplPtr,
                    detectionArea,
                    threshold,
                    queryCache);
            lastSharedPathUsed = res.pathUsed;
            if (res.found) {
                currentMatchingResult.updateResults(
                        cv::Rect(res.x, res.y, conditionGray.cols, conditionGray.rows),
                        res.score);
                currentMatchingResult.markResultAsDetected();
                if (anchor != nullptr) {
                    *anchor = {res.x, res.y, true};
                }
            } else {
                if (res.hasBestIneligible) {
                    currentMatchingResult.updateResults(
                            cv::Rect(res.bestIneligibleX, res.bestIneligibleY, conditionGray.cols, conditionGray.rows),
                            res.bestIneligibleScore);
                }
                if (anchor != nullptr) {
                    anchor->valid = false;
                }
            }
            return;
        }
    }

    // Crop the gray screen image to get only the detection area
    cv::Mat screenCroppedGrayMat = screenImage.cropGray(detectionArea);
    if (screenCroppedGrayMat.empty()) {
        LOGE("TemplateMatcher", "screenCroppedGrayMat is empty after cropping.");
        return;
    }

    // Experimental anchor + 4x pyramid fast path for non-flat templates.
    // Falls through to exact full-res matchTemplate + parseMatchingResult on any miss.
    if (!flatTemplate && experimentalPyramidEnabled) {
        const cv::Mat screenCroppedColorMat = screenImage.cropColor(detectionArea);
        if (!screenCroppedColorMat.empty()) {
            const auto color = condition.hasPreparedMetadata()
                    ? condition.getPreparedHsvMean()
                    : condition.getHsvMean();
            const std::array<double, 3> targetHsv = {color.val[0], color.val[1], color.val[2]};
            // Reuse the lazy shared full-screen 4x pyramid when searching the entire screen.
            const cv::Rect screenRoi = screenImage.getRoi();
            const cv::Mat* sharedGray4x = (detectionArea == screenRoi)
                    ? &screenImage.getGray4x()
                    : nullptr;
            const exp::PyramidMatchResult pyr = exp::matchAnchorAndPyramidInRoi(
                    screenCroppedColorMat,
                    screenCroppedGrayMat,
                    conditionGray,
                    targetHsv,
                    detectionArea,
                    anchor,
                    effectiveThreshold,
                    16,
                    0.25,
                    8,
                    sharedGray4x);
            if (pyr.found) {
                currentMatchingResult.updateResults(
                        cv::Rect(detectionArea.x + pyr.x, detectionArea.y + pyr.y,
                                 conditionGray.cols, conditionGray.rows),
                        pyr.score);
                currentMatchingResult.markResultAsDetected();
                return;
            }
        }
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

    if (anchor != nullptr) {
        if (currentMatchingResult.isDetected()) {
            const cv::Rect matched = currentMatchingResult.getResultArea();
            *anchor = {matched.x, matched.y, true};
        } else {
            anchor->valid = false;
        }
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
