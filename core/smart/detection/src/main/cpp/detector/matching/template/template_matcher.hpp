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

#include "../../images/condition_image.hpp"
#include "../../images/screen_image.hpp"
#include "flat_sqdiff_search.hpp"
#include "orthogonal_haar_engine.hpp"
#include "template_matching_result.hpp"

namespace smartautoclicker {

    class TemplateMatcher {

    private:
        TemplateMatchingResult currentMatchingResult;
        FlatSqdiffScratch flatSqdiffScratch;
        ohpc_exp::FrameIntegrals ohpcIntegrals;
        ohpc_exp::OhpcSearchMode ohpcMode = ohpc_exp::OhpcSearchMode::Disabled;

        void parseMatchingResult(
                const ScreenImage& screenImage,
                const ConditionImage& condition,
                const cv::Rect& detectionArea,
                int threshold,
                bool flatTemplate,
                const cv::Mat& matchingResult);

        static double getColorDiff(const cv::Vec3d& imageHsvMean, const cv::Scalar& conditionHsvMean);

    public:
        void reset();
        void setOhpcSearchMode(ohpc_exp::OhpcSearchMode mode);
        [[nodiscard]] ohpc_exp::OhpcSearchMode getOhpcSearchMode() const { return ohpcMode; }
        static bool isRoiValidForMatching(
                const cv::Rect& screenRoi,
                const cv::Rect& conditionRoi,
                const cv::Rect& roi);
        void matchTemplate(
                const ScreenImage& screenImage,
                const ConditionImage& condition,
                const cv::Rect& detectionArea,
                int threshold,
                bool decisionOnly = false);

        TemplateMatchingResult* getMatchingResults();

    };
}

#endif //MACRION_TEMPLATE_MATCHER_HPP
