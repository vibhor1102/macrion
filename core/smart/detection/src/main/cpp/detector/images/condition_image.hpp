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

#include <array>
#include <cstddef>
#include <cstdint>
#include <memory>
#include "detection_image.hpp"
#include "../matching/template/orthogonal_haar_engine.hpp"

namespace smartautoclicker {

    /**
     * Deep-owned preprocessed condition template data matching [TemplateMatcher]'s exact OpenCV ops.
     *
     * Non-flat templates keep only the 1-channel gray Mat plus scalar HSV mean (no 4-channel RGBA copy),
     * and optionally a prepared OHPC projection descriptor when [prepareOhpc] is enabled.
     * Flat templates additionally retain the 4-channel color Mat required by TM_SQDIFF, plus uniform
     * RGBA metadata for the exact flat-SQDIFF integral fast path (#121).
     */
    struct PreparedConditionData {
        cv::Mat grayMat;
        cv::Mat colorMat;
        cv::Scalar hsvMean;
        bool flatTemplate = false;
        bool uniformRgba = false;
        std::array<uint8_t, 4> constantRgba{};
        std::shared_ptr<const ohpc_exp::PreparedOhpcTemplate> ohpcTemplate;
        int width = 0;
        int height = 0;
        size_t byteSize = 0;
    };

    class ConditionImage : public DetectionImage {

    public:
        void processNewData(std::unique_ptr<cv::Mat> newData, int targetWidth, int targetHeight);

        [[nodiscard]] static PreparedConditionData prepareFromMat(
                const cv::Mat& input,
                int targetWidth,
                int targetHeight,
                bool prepareOhpc = false);

        void loadPrepared(const PreparedConditionData& prepared);

        [[nodiscard]] bool hasPreparedMetadata() const { return preparedMetadataValid; }
        [[nodiscard]] bool isPreparedFlat() const { return preparedFlatTemplate; }
        [[nodiscard]] bool isPreparedUniformRgba() const { return preparedUniformRgba; }
        [[nodiscard]] std::array<uint8_t, 4> getPreparedConstantRgba() const { return preparedConstantRgba; }
        [[nodiscard]] const ohpc_exp::PreparedOhpcTemplate* getOhpcTemplate() const { return preparedOhpc.get(); }
        [[nodiscard]] cv::Scalar getPreparedHsvMean() const { return preparedHsvMean; }
        [[nodiscard]] cv::Rect getEffectiveRoi() const;

    private:
        cv::Mat resizedColorMat;
        bool preparedMetadataValid = false;
        bool preparedFlatTemplate = false;
        bool preparedUniformRgba = false;
        std::array<uint8_t, 4> preparedConstantRgba{};
        std::shared_ptr<const ohpc_exp::PreparedOhpcTemplate> preparedOhpc;
        cv::Scalar preparedHsvMean;
    };
}

#endif //MACRION_CONDITION_IMAGE_HPP
