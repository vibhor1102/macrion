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
#include "template_rotation.hpp"

using namespace smartautoclicker;

void ConditionImage::processNewData(std::unique_ptr<cv::Mat> newData, int targetWidth, int targetHeight, double rotation) {
    if (!newData || newData->empty()) return;
    // Legacy Smart sizing remains unchanged. Advanced callers preflight the
    // bounded rotated canvas before allocating or pinning a screen observation.
    TemplateRotationGeometry geometry{{targetWidth, targetHeight}, cv::Matx23d::eye(), false};
    if (rotation != 0) geometry = templateRotationGeometry(targetWidth, targetHeight, rotation);

    if (newData->cols == targetWidth && newData->rows == targetHeight) {
        this->colorMat = std::move(*newData);
    } else {
        // colorMat may still borrow a previous Android bitmap. A fresh owned
        // destination prevents resize from reusing and overwriting that asset.
        cv::Mat resized;
        cv::resize(
                *newData,
                resized,
                cv::Size(targetWidth, targetHeight),
                0, 0,
                cv::INTER_AREA);
        colorMat = std::move(resized);
    }

    if (geometry.active) {
        cv::Mat rotated;
        cv::warpAffine(colorMat, rotated, cv::Mat(geometry.matrix), geometry.size,
                       cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar(0, 0, 0, 0));
        colorMat = std::move(rotated);
    }

    grayValid = false;
    hsvValid = false;
}
