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

double TemplateMatcher::getColorDiff(const cv::Mat& hsvImage, const cv::Scalar& conditionHsvMean,
                                     const cv::Mat& selection) {
    cv::Scalar imageHsvMean = cv::mean(hsvImage, selection);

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
        const cv::Rect& area, double similarity, double colorTolerance, int limit, int method, bool grayscale,
        const cv::Mat& mask, double threshold) {
    if (!std::isfinite(similarity) || similarity <= 0 || similarity > 1 ||
        !std::isfinite(colorTolerance) || (colorTolerance != -1 && (colorTolerance < 0 || colorTolerance > 100)) ||
        limit < 1 || limit > 256 || method < 0 || method > 2 ||
        !std::isfinite(threshold) || threshold < 0 || threshold > 255) {
        throw std::invalid_argument("Invalid image search acceptance options");
    }
    if (!isRoiValidForMatching(screen.getRoi(), condition.getRoi(), area)) {
        return {};
    }
    const auto& original = grayscale ? condition.getGrayMat() : condition.getColorMat();
    cv::Mat pattern;
    // Threshold only matching pixels, after sizing/grayscale. Use a separate
    // output so cached colors, the owned bitmap and later searches stay intact.
    if (threshold > 0) cv::threshold(original, pattern, threshold, 255, cv::THRESH_BINARY);
    else pattern = original;
    cv::Mat selection;
    if (!mask.empty()) {
        if (mask.size() != pattern.size() || mask.depth() != CV_8U || (mask.channels() != 1 && mask.channels() != 4)) {
            throw std::invalid_argument("The mask must match the transformed image dimensions");
        }
        if (mask.channels() == 1) {
            cv::threshold(mask, selection, 0, 255, cv::THRESH_BINARY);
        } else {
            // A mask's alpha never keeps RGB-black pixels active. Collapse the
            // selection to one binary plane shared by every matching channel.
            cv::inRange(mask, cv::Scalar(0, 0, 0, 0), cv::Scalar(0, 0, 0, 255), selection);
            cv::bitwise_not(selection, selection);
        }
        if (cv::countNonZero(selection) == 0) {
            throw std::invalid_argument("The image mask excludes every pixel");
        }
    }
    cv::Scalar mean, deviation;
    cv::meanStdDev(pattern, mean, deviation, selection);
    double variation = 0;
    for (int channel = 0; channel < pattern.channels(); ++channel) variation += deviation[channel] * deviation[channel];
    if (method == 0 && variation < 1e-12) {
        throw std::invalid_argument("CCOEFF requires image detail; use ccorr, sqdiff, a color reading or a larger target");
    }
    cv::Mat scores;
    const int cvMethod = method == 0 ? cv::TM_CCOEFF_NORMED : method == 1 ? cv::TM_CCORR_NORMED : cv::TM_SQDIFF_NORMED;
    cv::matchTemplate(grayscale ? screen.cropGray(area) : screen.cropColor(area), pattern, scores, cvMethod, selection);
    const float excludedScore = method == 2 ? 2.0f : -2.0f;
    if (!selection.empty()) {
        // Constant candidate patches can have undefined normalized scores.
        // Ignore only those candidates, leaving other valid occurrences usable.
        for (int y = 0; y < scores.rows; ++y) {
            auto* row = scores.ptr<float>(y);
            for (int x = 0; x < scores.cols; ++x) if (!std::isfinite(row[x])) row[x] = excludedScore;
        }
    }
    std::vector<ImageSearchHit> hits;
    const auto conditionColor = colorTolerance >= 0 ? cv::mean(condition.getHsvMat(), selection) : cv::Scalar();
    int reviewed = 0;
    while (static_cast<int>(hits.size()) < limit) {
        double rawScore;
        cv::Point location;
        cv::minMaxLoc(scores, method == 2 ? &rawScore : nullptr, method == 2 ? nullptr : &rawScore,
                      method == 2 ? &location : nullptr, method == 2 ? nullptr : &location);
        if (!std::isfinite(rawScore)) break;
        // Preserve the public higher-is-better score for every method. The
        // SQDIFF conversion follows Macrorify's observable score contract.
        const double resemblance = 1.0 - std::max(0.0, std::min(rawScore, 1.0));
        const double score = method == 2 ? resemblance * resemblance * resemblance : rawScore;
        if (score < similarity) break;
        if (++reviewed > 10000) {
            throw std::runtime_error("Too many image candidates; narrow the region or increase similarity");
        }
        const cv::Rect bounds(area.x + location.x, area.y + location.y, pattern.cols, pattern.rows);
        if (colorTolerance >= 0 && getColorDiff(screen.cropHsv(bounds), conditionColor, selection) > colorTolerance) {
            scores.at<float>(location) = excludedScore;
            continue;
        }
        hits.push_back({bounds, std::max(0.0, std::min(score, 1.0))});
        // Suppress every candidate whose bounds overlap this accepted instance,
        // including candidates above/left of the peak. Adjacent instances remain.
        const cv::Rect excluded(location.x - pattern.cols + 1, location.y - pattern.rows + 1,
                                2 * pattern.cols - 1, 2 * pattern.rows - 1);
        scores(excluded & cv::Rect(0, 0, scores.cols, scores.rows)).setTo(excludedScore);
    }
    return hits;
}
