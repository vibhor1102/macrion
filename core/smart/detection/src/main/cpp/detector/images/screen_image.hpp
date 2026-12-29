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


#ifndef MACRION_SCREEN_IMAGE_HPP
#define MACRION_SCREEN_IMAGE_HPP

#include <cstdint>
#include "detection_image.hpp"
#include "../matching/template/shared_textured_engine.hpp"

namespace smartautoclicker {

    class ScreenImage : public DetectionImage {

    private:
        uint64_t frameId = 0;
        mutable cv::Mat gray4xMat;
        mutable bool gray4xValid = false;
        mutable shared_exp::SharedFrameContext sharedTexturedContext;

        static cv::Mat cropMat(const cv::Mat& mat, const cv::Rect& roi);

        void invalidateDerivedCaches();

    public:
        static bool shouldConvertGrayRoiOnly(
                int frameWidth,
                int frameHeight,
                int validRoiWidth,
                int validRoiHeight);

        bool processNewData(std::unique_ptr<cv::Mat> newData, const char* metricsTag);
        void clear();

        [[nodiscard]] uint64_t getFrameId() const { return frameId; }
        [[nodiscard]] const cv::Mat& getGray4x() const;
        [[nodiscard]] cv::Mat cropColor(const cv::Rect& roi) const;
        [[nodiscard]] cv::Mat cropGray(const cv::Rect& roi) const;
        [[nodiscard]] cv::Mat cropHsv(const cv::Rect& roi) const;
        [[nodiscard]] shared_exp::SharedFrameContext& getSharedTexturedContext() const;
    };
}

#endif //MACRION_SCREEN_IMAGE_HPP
