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


#ifndef MACRION_CONDITION_IMAGE_HPP
#define MACRION_CONDITION_IMAGE_HPP

#include <cstddef>
#include <memory>
#include "detection_image.hpp"
#include "../matching/template/adaptive_shift_orbit_engine.hpp"

namespace smartautoclicker {

    /**
     * Deep-owned preprocessed condition template data matching [TemplateMatcher]'s exact OpenCV ops.
     *
     * Non-flat templates keep only the 1-channel gray Mat plus scalar HSV mean (no 4-channel RGBA copy).
     * Flat templates additionally retain the 4-channel color Mat required by TM_SQDIFF.
     */
    struct PreparedConditionData {
        cv::Mat grayMat;
        cv::Mat colorMat;
        cv::Scalar hsvMean;
        bool flatTemplate = false;
        int width = 0;
        int height = 0;
        size_t byteSize = 0;
        // Lazy-populated only when opt-in ASOHC mode is enabled; null in default baseline mode.
        mutable std::shared_ptr<const AdaptiveShiftOrbitEngine::CompiledTemplate> asHocCompiled;
    };

    class ConditionImage : public DetectionImage {

    public:
        void processNewData(std::unique_ptr<cv::Mat> newData, int targetWidth, int targetHeight);

        [[nodiscard]] static PreparedConditionData prepareFromMat(
                const cv::Mat& input,
                int targetWidth,
                int targetHeight);

        void loadPrepared(const PreparedConditionData& prepared);

        [[nodiscard]] bool hasPreparedMetadata() const { return preparedMetadataValid; }
        [[nodiscard]] bool isPreparedFlat() const { return preparedFlatTemplate; }
        [[nodiscard]] cv::Scalar getPreparedHsvMean() const { return preparedHsvMean; }
        [[nodiscard]] std::shared_ptr<const AdaptiveShiftOrbitEngine::CompiledTemplate> getAsHocCompiled() const {
            return preparedAsHocCompiled;
        }
        [[nodiscard]] cv::Rect getEffectiveRoi() const;

    private:
        cv::Mat resizedColorMat;
        bool preparedMetadataValid = false;
        bool preparedFlatTemplate = false;
        cv::Scalar preparedHsvMean;
        std::shared_ptr<const AdaptiveShiftOrbitEngine::CompiledTemplate> preparedAsHocCompiled;
    };
}

#endif //MACRION_CONDITION_IMAGE_HPP
