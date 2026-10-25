/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_TEMPLATE_ROTATION_HPP
#define MACRION_TEMPLATE_ROTATION_HPP

#include <cmath>
#include <stdexcept>
#include <opencv2/imgproc.hpp>

namespace smartautoclicker {

struct TemplateRotationGeometry {
    cv::Size size;
    cv::Matx23d matrix;
    bool active;
};

/** One sizing contract for capture-free preflight and actual template pixels. */
inline TemplateRotationGeometry templateRotationGeometry(int width, int height, double radians) {
    constexpr long long pixelBudget = 4LL * 1024 * 1024;
    if (width <= 0 || height <= 0 || static_cast<long long>(width) * height > pixelBudget || !std::isfinite(radians)) {
        throw std::invalid_argument("Invalid scaled template geometry or rotation");
    }
    const double angle = std::fmod(radians, 2.0 * CV_PI);
    if (angle == 0) return {{width, height}, cv::Matx23d::eye(), false};
    const double degrees = angle * (180.0 / CV_PI);
    // Use OpenCV's enclosing integer canvas, retaining its padding instead of
    // guessing a tight extent or special-casing approximate cardinal angles.
    const auto bounds = cv::RotatedRect(cv::Point2f(0, 0), cv::Size2f(width, height),
                                       static_cast<float>(-degrees)).boundingRect();
    if (bounds.width <= 0 || bounds.height <= 0 ||
        static_cast<long long>(bounds.width) * bounds.height > pixelBudget) {
        throw std::invalid_argument("The rotated template exceeds the supported pixel budget");
    }
    const cv::Point2f center(width / 2.0f, height / 2.0f);
    auto matrix = cv::getRotationMatrix2D_(center, degrees, 1.0);
    matrix(0, 2) += bounds.width / 2.0 - center.x;
    matrix(1, 2) += bounds.height / 2.0 - center.y;
    return {bounds.size(), matrix, true};
}

}
#endif // MACRION_TEMPLATE_ROTATION_HPP
