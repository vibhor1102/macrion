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
#include "screen_image.hpp"
#include "../../utils/correction.hpp"

using namespace smartautoclicker;


bool ScreenImage::shouldConvertGrayRoiOnly(
        int frameWidth,
        int frameHeight,
        int validRoiWidth,
        int validRoiHeight) {
    if (frameWidth <= 0 || frameHeight <= 0 || validRoiWidth <= 0 || validRoiHeight <= 0) {
        return false;
    }
    const int64_t roiArea = static_cast<int64_t>(validRoiWidth) * validRoiHeight;
    const int64_t frameArea = static_cast<int64_t>(frameWidth) * frameHeight;
    return roiArea * 2 < frameArea;
}

bool ScreenImage::processNewData(std::unique_ptr<cv::Mat> newData, const char* metricsTag) {
    if (!newData || newData->empty() || requiresCorrection(metricsTag)) return false;

    this->colorMat = std::move(*newData);
    grayValid = false;
    hsvValid = false;
    if (lowRamModeEnabled) {
        grayMat.release();
        hsvMat.release();
    }
    ++frameId;
    return true;
}

void ScreenImage::clear() {
    this->colorMat = cv::Mat();
    grayValid = false;
    hsvValid = false;
    grayMat.release();
    hsvMat.release();
}

void ScreenImage::setLowRamMode(bool enabled) {
    lowRamModeEnabled = enabled;
    if (enabled) {
        grayValid = false;
        hsvValid = false;
        grayMat.release();
        hsvMat.release();
    }
}

size_t ScreenImage::retainedDerivedBytes() const {
    size_t bytes = 0;
    if (!grayMat.empty()) bytes += grayMat.total() * grayMat.elemSize();
    if (!hsvMat.empty()) bytes += hsvMat.total() * hsvMat.elemSize();
    return bytes;
}

cv::Mat ScreenImage::cropColor(const cv::Rect &roi) const {
    if (this->colorMat.empty()) return {};
    return cropMat(this->colorMat, roi);
}

cv::Mat ScreenImage::cropGray(const cv::Rect &roi) const {
    if (!lowRamModeEnabled && grayValid) {
        return cropMat(grayMat, roi);
    }
    if (colorMat.empty()) return {};

    const cv::Rect imageBounds(0, 0, colorMat.cols, colorMat.rows);
    const cv::Rect validRoi = roi & imageBounds;
    if (validRoi.width <= 0 || validRoi.height <= 0) return {};

    // In low-RAM mode, never allocate or retain a full-frame grayscale buffer.
    if (lowRamModeEnabled || shouldConvertGrayRoiOnly(colorMat.cols, colorMat.rows, validRoi.width, validRoi.height)) {
        cv::Mat grayRoi;
        cv::cvtColor(colorMat(validRoi), grayRoi, cv::COLOR_RGBA2GRAY);
        return grayRoi;
    }

    const cv::Mat& gray = getGrayMat();
    if (gray.empty()) return {};
    return cropMat(gray, roi);
}

cv::Mat ScreenImage::cropHsv(const cv::Rect &roi) const {
    if (!lowRamModeEnabled && hsvValid) {
        return cropMat(hsvMat, roi);
    }
    if (colorMat.empty()) return {};

    if (lowRamModeEnabled) {
        const cv::Rect imageBounds(0, 0, colorMat.cols, colorMat.rows);
        const cv::Rect validRoi = roi & imageBounds;
        if (validRoi.width <= 0 || validRoi.height <= 0) return {};
        cv::Mat rgbRoi;
        cv::Mat hsvRoi;
        cv::cvtColor(colorMat(validRoi), rgbRoi, cv::COLOR_RGBA2RGB);
        cv::cvtColor(rgbRoi, hsvRoi, cv::COLOR_RGB2HSV);
        return hsvRoi;
    }

    const cv::Mat& hsv = getHsvMat();
    if (hsv.empty()) return {};
    return cropMat(hsv, roi);
}

cv::Mat ScreenImage::cropMat(const cv::Mat& mat, const cv::Rect& roi) {
    cv::Rect imageBounds(0, 0, mat.cols, mat.rows);
    cv::Rect validRoi = roi & imageBounds;

    if (validRoi.width <= 0 || validRoi.height <= 0) return {};

    return (mat)(validRoi);
}
