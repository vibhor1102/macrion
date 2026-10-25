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

#ifndef MACRION_TEMPLATE_MATCHER_HPP
#define MACRION_TEMPLATE_MATCHER_HPP

#include <opencv2/core/types.hpp>
#include <vector>

#include "../../images/condition_image.hpp"
#include "../../images/screen_image.hpp"
#include "template_matching_result.hpp"

namespace smartautoclicker {

    struct ImageSearchHit {
        cv::Rect bounds;
        double score;
    };

    class TemplateMatcher {

    private:
        TemplateMatchingResult currentMatchingResult;

        void parseMatchingResult(
                const ScreenImage& screenImage,
                const ConditionImage& condition,
                const cv::Rect& detectionArea,
                int threshold,
                cv::Mat& matchingResult);

        static bool isConfidenceValid(double confidence, int threshold);
        static double getColorDiff(const cv::Mat& hsvImage, const cv::Scalar& conditionHsvMean,
                                   const cv::Mat& selection = cv::Mat());

    public:
        void reset();
        static bool isRoiValidForMatching(
                const cv::Rect& screenRoi,
                const cv::Rect& conditionRoi,
                const cv::Rect& roi);
        void matchTemplate(
                const ScreenImage& screenImage,
                const ConditionImage& condition,
                const cv::Rect& detectionArea,
                int threshold);

        TemplateMatchingResult* getMatchingResults();

        // Independent Advanced contract: normalized resemblance and optional
        // HSV verification, returning non-overlapping occurrences best first.
        static std::vector<ImageSearchHit> findImages(
                const ScreenImage& screen, const ConditionImage& condition,
                const cv::Rect& area, double similarity, double colorTolerance, int limit, int method, bool grayscale,
                const cv::Mat& mask, double threshold);

    };
}

#endif //MACRION_TEMPLATE_MATCHER_HPP
