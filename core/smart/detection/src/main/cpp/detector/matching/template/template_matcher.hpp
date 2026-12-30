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
#include "pyramid_template_search.hpp"
#include "shared_textured_engine.hpp"
#include "template_matching_result.hpp"

namespace smartautoclicker {

    class TemplateMatcher {

    private:
        TemplateMatchingResult currentMatchingResult;
        FlatSqdiffScratch flatSqdiffScratch;
        bool experimentalPyramidEnabled = true;
        shared_exp::TexturedSearchMode sharedTexturedMode = shared_exp::TexturedSearchMode::Disabled;
        int lastSharedPathUsed = 0;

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
        void setExperimentalPyramidEnabled(bool enabled) { experimentalPyramidEnabled = enabled; }
        [[nodiscard]] bool isExperimentalPyramidEnabled() const { return experimentalPyramidEnabled; }
        void setSharedTexturedMode(shared_exp::TexturedSearchMode mode) { sharedTexturedMode = mode; }
        [[nodiscard]] shared_exp::TexturedSearchMode getSharedTexturedMode() const { return sharedTexturedMode; }
        [[nodiscard]] int getLastSharedPathUsed() const { return lastSharedPathUsed; }
        static bool isRoiValidForMatching(
                const cv::Rect& screenRoi,
                const cv::Rect& conditionRoi,
                const cv::Rect& roi);
        void matchTemplate(
                const ScreenImage& screenImage,
                const ConditionImage& condition,
                const cv::Rect& detectionArea,
                int threshold,
                exp::LastMatchAnchor* anchor = nullptr,
                shared_exp::QueryCacheState* queryCache = nullptr);

        TemplateMatchingResult* getMatchingResults();

    };
}

#endif //MACRION_TEMPLATE_MATCHER_HPP
