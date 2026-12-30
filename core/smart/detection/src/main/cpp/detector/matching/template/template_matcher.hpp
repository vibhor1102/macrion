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
#include "adaptive_shift_orbit_engine.hpp"
#include "template_matching_result.hpp"

namespace smartautoclicker {

    class TemplateMatcher {

    private:
        TemplateMatchingResult currentMatchingResult;
        AsHocMode asHocMode = AsHocMode::Disabled;
        AdaptiveShiftOrbitEngine::FrameData asHocFrame;
        AsHocStats lastAsHocStats{};

        void parseMatchingResult(
                const ScreenImage& screenImage,
                const ConditionImage& condition,
                const cv::Rect& detectionArea,
                int threshold,
                bool flatTemplate,
                const cv::Mat& matchingResult);

        static double getColorDiff(const cv::Vec3d& imageHsvMean, const cv::Scalar& conditionHsvMean);

        bool ensureAsHocFrame(const ScreenImage& screenImage, const cv::Rect& detectionArea);

    public:
        void reset();
        void clearAsHocFrameCache();
        void setAsHocMode(AsHocMode mode);
        [[nodiscard]] AsHocMode getAsHocMode() const { return asHocMode; }
        [[nodiscard]] const AsHocStats& getLastAsHocStats() const { return lastAsHocStats; }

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

    };
}

#endif //MACRION_TEMPLATE_MATCHER_HPP
