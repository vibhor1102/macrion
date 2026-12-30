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

#include <cstdint>
#include <cstring>
#include <opencv2/imgproc/imgproc.hpp>
#include "condition_image.hpp"

using namespace smartautoclicker;

namespace {

bool isUniformRgbaMat(const cv::Mat& rgba, cv::Vec4b& outPixel) {
    if (rgba.empty() || rgba.type() != CV_8UC4) return false;
    const cv::Vec4b first = rgba.at<cv::Vec4b>(0, 0);
    uint32_t firstWord = 0;
    std::memcpy(&firstWord, first.val, sizeof(firstWord));

    const int rows = rgba.rows;
    const int cols = rgba.cols;
    for (int y = 0; y < rows; ++y) {
        const auto* row = rgba.ptr<uint32_t>(y);
        for (int x = 0; x < cols; ++x) {
            if (row[x] != firstWord) return false;
        }
    }
    outPixel = first;
    return true;
}

cv::Scalar computeHsvMeanRowByRow(const cv::Mat& rgba) {
    if (rgba.empty()) return {};
    cv::Mat rowRgb;
    cv::Mat rowHsv;
    uint64_t sumH = 0;
    uint64_t sumS = 0;
    uint64_t sumV = 0;

    const int rows = rgba.rows;
    const int cols = rgba.cols;
    for (int y = 0; y < rows; ++y) {
        const cv::Mat srcRow = rgba.row(y);
        cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(rowRgb, rowHsv, cv::COLOR_RGB2HSV);
        const auto* hsvPtr = rowHsv.ptr<uint8_t>(0);
        for (int x = 0; x < cols; ++x) {
            const int base = x * 3;
            sumH += hsvPtr[base];
            sumS += hsvPtr[base + 1];
            sumV += hsvPtr[base + 2];
        }
    }

    const double total = static_cast<double>(rows) * static_cast<double>(cols);
    return cv::Scalar(
            static_cast<double>(sumH) / total,
            static_cast<double>(sumS) / total,
            static_cast<double>(sumV) / total,
            0.0);
}

} // namespace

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
    preparedUniformRgba = false;
}

PreparedConditionData ConditionImage::prepareFromMat(
        const cv::Mat& input,
        int targetWidth,
        int targetHeight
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

    // Only flat templates need the 4-channel color Mat for TM_SQDIFF.
    if (out.flatTemplate) {
        out.colorMat = std::move(ownedColor);
    }

    out.width = targetWidth;
    out.height = targetHeight;
    out.byteSize = out.grayMat.total() * out.grayMat.elemSize()
            + (out.colorMat.empty() ? 0 : out.colorMat.total() * out.colorMat.elemSize())
            + sizeof(PreparedConditionData);
    return out;
}

PreparedConditionData ConditionImage::prepareFromMatCompact(
        const cv::Mat& input,
        int targetWidth,
        int targetHeight
) {
    PreparedConditionData out;
    if (input.empty() || targetWidth <= 0 || targetHeight <= 0) return out;

    cv::Mat resized;
    const bool needsResize = input.cols != targetWidth || input.rows != targetHeight;
    if (needsResize) {
        cv::resize(
                input,
                resized,
                cv::Size(targetWidth, targetHeight),
                0, 0,
                cv::INTER_AREA);
    }
    const cv::Mat& sourceColor = needsResize ? resized : input;

    cv::cvtColor(sourceColor, out.grayMat, cv::COLOR_RGBA2GRAY);

    cv::Scalar mean, deviation;
    cv::meanStdDev(out.grayMat, mean, deviation);
    out.flatTemplate = deviation[0] == 0.0;
    out.hsvMean = computeHsvMeanRowByRow(sourceColor);

    if (out.flatTemplate) {
        if (isUniformRgbaMat(sourceColor, out.uniformPixel)) {
            // Truly uniform RGBA template: store only the 4-byte scalar + dimensions + HSV mean.
            out.uniformRgba = true;
            out.grayMat.release();
        } else {
            // Non-uniform RGBA pixels sharing identical luma: retain deep-owned colorMat for exact TM_SQDIFF.
            out.colorMat = needsResize ? std::move(resized) : sourceColor.clone();
        }
    }

    out.width = targetWidth;
    out.height = targetHeight;
    out.byteSize = (out.grayMat.empty() ? 0 : out.grayMat.total() * out.grayMat.elemSize())
            + (out.colorMat.empty() ? 0 : out.colorMat.total() * out.colorMat.elemSize())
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
    preparedUniformPixel = prepared.uniformPixel;
    preparedWidth = prepared.width;
    preparedHeight = prepared.height;
    preparedHsvMean = prepared.hsvMean;
}

void ConditionImage::reset() {
    colorMat.release();
    grayMat.release();
    hsvMat.release();
    resizedColorMat.release();
    grayValid = false;
    hsvValid = false;
    preparedMetadataValid = false;
    preparedFlatTemplate = false;
    preparedUniformRgba = false;
    preparedUniformPixel = cv::Vec4b();
    preparedWidth = 0;
    preparedHeight = 0;
    preparedHsvMean = cv::Scalar();
}

cv::Rect ConditionImage::getEffectiveRoi() const {
    if (preparedMetadataValid && preparedUniformRgba && preparedWidth > 0 && preparedHeight > 0) {
        return {0, 0, preparedWidth, preparedHeight};
    }
    if (!grayMat.empty() && grayValid) {
        return {0, 0, grayMat.cols, grayMat.rows};
    }
    return getRoi();
}
