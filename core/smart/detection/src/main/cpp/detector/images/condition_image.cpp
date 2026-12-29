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
#include "condition_image.hpp"
#include "../matching/template/flat_sqdiff_search.hpp"

using namespace smartautoclicker;

void ConditionImage::processNewData(std::unique_ptr<cv::Mat> newData, int targetWidth, int targetHeight) {
    if (!newData || newData->empty()) return;

    if (newData->cols == targetWidth && newData->rows == targetHeight) {
        this->colorMat = std::move(*newData);
    } else {
        // colorMat may still reference a previously unlocked Android bitmap.
        cv::resize(
                *newData,
                resizedColorMat,
                cv::Size(targetWidth, targetHeight),
                0, 0,
                cv::INTER_AREA);
        colorMat = resizedColorMat;
    }

    grayValid = false;
    hsvValid = false;
    preparedMetadataValid = false;
    preparedSharedTemplate.reset();
}

PreparedConditionData ConditionImage::prepareFromMat(
        const cv::Mat& input,
        int targetWidth,
        int targetHeight,
        bool buildSharedTemplate
) {
    PreparedConditionData out;
    if (input.empty() || targetWidth <= 0 || targetHeight <= 0) return out;

    cv::Mat ownedColor;
    if (input.cols == targetWidth && input.rows == targetHeight) {
        ownedColor = input.clone();
    } else {
        cv::resize(
                input,
                ownedColor,
                cv::Size(targetWidth, targetHeight),
                0, 0,
                cv::INTER_AREA);
    }

    cv::cvtColor(ownedColor, out.grayMat, cv::COLOR_RGBA2GRAY);

    cv::Scalar mean, deviation;
    cv::meanStdDev(out.grayMat, mean, deviation);
    out.flatTemplate = deviation[0] == 0.0;

    cv::Mat rgbMat;
    cv::Mat hsvMat;
    cv::cvtColor(ownedColor, rgbMat, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgbMat, hsvMat, cv::COLOR_RGB2HSV);
    out.hsvMean = cv::mean(hsvMat);

    // Only flat templates need the 4-channel color Mat for TM_SQDIFF fallback (iso-luminance).
    if (out.flatTemplate) {
        out.uniformRgba = isUniformRgba(
                ownedColor.data,
                ownedColor.step,
                ownedColor.cols,
                ownedColor.rows,
                out.constantRgba);
        if (!out.uniformRgba) {
            out.colorMat = std::move(ownedColor);
        }
    } else if (buildSharedTemplate && !out.grayMat.empty()) {
        const std::array<double, 3> hsv = {out.hsvMean.val[0], out.hsvMean.val[1], out.hsvMean.val[2]};
        out.sharedTemplate = std::make_shared<shared_exp::PreparedTemplate>(
                shared_exp::PreparedTemplate::prepareFromGrayAndHsv(out.grayMat, hsv));
    }

    out.width = targetWidth;
    out.height = targetHeight;
    out.byteSize = out.grayMat.total() * out.grayMat.elemSize()
            + (out.colorMat.empty() ? 0 : out.colorMat.total() * out.colorMat.elemSize())
            + (out.sharedTemplate ? out.sharedTemplate->byteSize() : 0)
            + sizeof(PreparedConditionData);
    return out;
}

void ConditionImage::loadPrepared(const PreparedConditionData& prepared) {
    colorMat = prepared.colorMat;
    grayMat = prepared.grayMat;
    grayValid = !grayMat.empty();
    hsvValid = false;
    preparedMetadataValid = true;
    preparedFlatTemplate = prepared.flatTemplate;
    preparedUniformRgba = prepared.uniformRgba;
    preparedConstantRgba = prepared.constantRgba;
    preparedHsvMean = prepared.hsvMean;
    preparedSharedTemplate = prepared.sharedTemplate;
}

cv::Rect ConditionImage::getEffectiveRoi() const {
    if (!grayMat.empty() && grayValid) {
        return {0, 0, grayMat.cols, grayMat.rows};
    }
    return getRoi();
}
