/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_DB_FAST_PATH_HPP
#define MACRION_PADDLE_DB_FAST_PATH_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <vector>

#include <net.h>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "paddle_db_padding.hpp"

namespace smartautoclicker {

/**
 * Reusable scratch buffers for the exact TextDetector preprocess + postprocess fast path.
 * Eliminates per-frame heap allocations for padded RGB canvases, float32 threshold maps,
 * contour masks, and point vectors while preserving baseline box/decision parity.
 */
struct PaddleDbFastWorkspace {
    cv::Mat resized;
    cv::Mat rawBinary;
    cv::Mat binary;
    cv::Mat maskScratch;
    std::vector<cv::Point> shiftedContour;
    std::vector<cv::Point> rawPoints;

    static const std::array<float, 256>& normLut() {
        static const std::array<float, 256> lut = [] {
            std::array<float, 256> table{};
            constexpr float mean = 127.5f;
            constexpr float scale = 1.f / 127.5f;
            for (int i = 0; i < 256; ++i) {
                table[static_cast<size_t>(i)] = (static_cast<float>(i) - mean) * scale;
            }
            return table;
        }();
        return lut;
    }
};

/**
 * Fused resize + edge-background border padding + RGB->planar float32 normalization.
 * Writes directly into an ncnn::Mat(paddedWidth, paddedHeight, 3) using a 256-entry LUT,
 * skipping the intermediate padded cv::Mat allocation, border setTo(), content copyTo(),
 * ncnn::Mat::from_pixels(), and substract_mean_normalize() pass.
 */
inline ncnn::Mat paddleDbBuildNormalizedInput(
        const cv::Mat& rgbScreenCrop,
        const PaddleDbCenteredLayout& layout,
        PaddleDbFastWorkspace& ws) {
    if (rgbScreenCrop.empty() || rgbScreenCrop.type() != CV_8UC3) {
        throw std::invalid_argument("paddleDbBuildNormalizedInput requires a non-empty CV_8UC3 image");
    }
    const cv::Size resizedSize(layout.resizedWidth, layout.resizedHeight);
    const cv::Mat* src = &rgbScreenCrop;
    if (rgbScreenCrop.cols != layout.resizedWidth || rgbScreenCrop.rows != layout.resizedHeight) {
        cv::resize(rgbScreenCrop, ws.resized, resizedSize);
        src = &ws.resized;
    }

    const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
            src->cols,
            src->rows,
            [&](int x, int y) -> RgbSample {
                const cv::Vec3b& px = src->at<cv::Vec3b>(y, x);
                return {px[0], px[1], px[2]};
            });

    const int padW = layout.paddedWidth;
    const int padH = layout.paddedHeight;
    const int cx = layout.contentX;
    const int cy = layout.contentY;
    const int cw = resizedSize.width;
    const int ch = resizedSize.height;
    const int cRight = cx + cw;
    const int cBottom = cy + ch;

    ncnn::Mat input(padW, padH, 3);
    const auto& lut = PaddleDbFastWorkspace::normLut();

    float* pR = input.channel(0);
    float* pG = input.channel(1);
    float* pB = input.channel(2);

    const float fbR = lut[edgeColors.fallback.r], fbG = lut[edgeColors.fallback.g], fbB = lut[edgeColors.fallback.b];
    const float tR = lut[edgeColors.top.r], tG = lut[edgeColors.top.g], tB = lut[edgeColors.top.b];
    const float bR = lut[edgeColors.bottom.r], bG = lut[edgeColors.bottom.g], bB = lut[edgeColors.bottom.b];
    const float lR = lut[edgeColors.left.r], lG = lut[edgeColors.left.g], lB = lut[edgeColors.left.b];
    const float rR = lut[edgeColors.right.r], rG = lut[edgeColors.right.g], rB = lut[edgeColors.right.b];

    // Fill top padding band (corners get fallback, center gets top edge color)
    for (int y = 0; y < cy; ++y) {
        const size_t rowOff = static_cast<size_t>(y) * padW;
        if (cx > 0) {
            std::fill_n(pR + rowOff, cx, fbR);
            std::fill_n(pG + rowOff, cx, fbG);
            std::fill_n(pB + rowOff, cx, fbB);
        }
        std::fill_n(pR + rowOff + cx, cw, tR);
        std::fill_n(pG + rowOff + cx, cw, tG);
        std::fill_n(pB + rowOff + cx, cw, tB);
        const int tail = padW - cRight;
        if (tail > 0) {
            std::fill_n(pR + rowOff + cRight, tail, fbR);
            std::fill_n(pG + rowOff + cRight, tail, fbG);
            std::fill_n(pB + rowOff + cRight, tail, fbB);
        }
    }

    // Fill middle band: left border + direct LUT-normalized RGB content + right border
    for (int y = 0; y < ch; ++y) {
        const size_t rowOff = static_cast<size_t>(cy + y) * padW;
        if (cx > 0) {
            std::fill_n(pR + rowOff, cx, lR);
            std::fill_n(pG + rowOff, cx, lG);
            std::fill_n(pB + rowOff, cx, lB);
        }
        const uint8_t* srcRow = src->ptr<uint8_t>(y);
        float* dR = pR + rowOff + cx;
        float* dG = pG + rowOff + cx;
        float* dB = pB + rowOff + cx;
        for (int x = 0; x < cw; ++x) {
            dR[x] = lut[srcRow[x * 3 + 0]];
            dG[x] = lut[srcRow[x * 3 + 1]];
            dB[x] = lut[srcRow[x * 3 + 2]];
        }
        const int tail = padW - cRight;
        if (tail > 0) {
            std::fill_n(pR + rowOff + cRight, tail, rR);
            std::fill_n(pG + rowOff + cRight, tail, rG);
            std::fill_n(pB + rowOff + cRight, tail, rB);
        }
    }

    // Fill bottom padding band (corners get fallback, center gets bottom edge color)
    for (int y = cBottom; y < padH; ++y) {
        const size_t rowOff = static_cast<size_t>(y) * padW;
        if (cx > 0) {
            std::fill_n(pR + rowOff, cx, fbR);
            std::fill_n(pG + rowOff, cx, fbG);
            std::fill_n(pB + rowOff, cx, fbB);
        }
        std::fill_n(pR + rowOff + cx, cw, bR);
        std::fill_n(pG + rowOff + cx, cw, bG);
        std::fill_n(pB + rowOff + cx, cw, bB);
        const int tail = padW - cRight;
        if (tail > 0) {
            std::fill_n(pR + rowOff + cRight, tail, fbR);
            std::fill_n(pG + rowOff + cRight, tail, fbG);
            std::fill_n(pB + rowOff + cRight, tail, fbB);
        }
    }

    return input;
}

/**
 * Threshold float32 score map directly into CV_8UC1 (0 or 255) without allocating
 * an intermediate CV_32FC1 binary image or calling convertTo().
 */
inline void paddleDbThresholdDirectU8(
        const cv::Mat& scoreMap,
        float threshold,
        cv::Mat& outRawBinary) {
    outRawBinary.create(scoreMap.rows, scoreMap.cols, CV_8UC1);
    const int rows = scoreMap.rows;
    const int cols = scoreMap.cols;
    for (int y = 0; y < rows; ++y) {
        const float* s = scoreMap.ptr<float>(y);
        uint8_t* d = outRawBinary.ptr<uint8_t>(y);
        for (int x = 0; x < cols; ++x) {
            d[x] = (s[x] > threshold) ? 255u : 0u;
        }
    }
}

/**
 * Check whether the score map inside a contour polygon has max >= minScore.
 * Fast-rejects using the unmasked bounding-box max before rasterizing the polygon,
 * and reuses a scratch mask buffer instead of allocating per contour.
 */
inline bool paddleDbContourPassesMaxScore(
        const cv::Mat& scoreMap,
        const std::vector<cv::Point>& contour,
        const cv::Rect& expandedBox,
        float minScore,
        PaddleDbFastWorkspace& ws) {
    const cv::Mat scoreROI = scoreMap(expandedBox);

    // Fast-reject: if the unmasked ROI max is already below minScore,
    // the polygon-masked max cannot possibly pass.
    float unmaskedMax = -std::numeric_limits<float>::infinity();
    for (int y = 0; y < scoreROI.rows; ++y) {
        const float* row = scoreROI.ptr<float>(y);
        for (int x = 0; x < scoreROI.cols; ++x) {
            if (row[x] > unmaskedMax) unmaskedMax = row[x];
        }
    }
    if (unmaskedMax < minScore) return false;

    ws.maskScratch.create(scoreROI.rows, scoreROI.cols, CV_8UC1);
    ws.maskScratch.setTo(cv::Scalar(0));
    ws.shiftedContour.clear();
    ws.shiftedContour.reserve(contour.size());
    for (const auto& p : contour) {
        ws.shiftedContour.emplace_back(p.x - expandedBox.x, p.y - expandedBox.y);
    }
    const cv::Point* polyPts = ws.shiftedContour.data();
    const int nPolyPts = static_cast<int>(ws.shiftedContour.size());
    cv::fillPoly(ws.maskScratch, &polyPts, &nPolyPts, 1, cv::Scalar(255));

    for (int y = 0; y < scoreROI.rows; ++y) {
        const float* s = scoreROI.ptr<float>(y);
        const uint8_t* m = ws.maskScratch.ptr<uint8_t>(y);
        for (int x = 0; x < scoreROI.cols; ++x) {
            if (m[x] != 0 && s[x] >= minScore) return true;
        }
    }
    return false;
}

/**
 * Collect un-dilated raw binary pixels inside a contour polygon without allocating
 * a temporary maskedRaw Mat or calling bitwise_and + findNonZero.
 */
inline void paddleDbCollectRawPointsInContour(
        const cv::Mat& rawBinary,
        const std::vector<cv::Point>& contour,
        const cv::Rect& contourBounds,
        PaddleDbFastWorkspace& ws,
        std::vector<cv::Point>& outPoints) {
    outPoints.clear();
    ws.maskScratch.create(contourBounds.height, contourBounds.width, CV_8UC1);
    ws.maskScratch.setTo(cv::Scalar(0));
    ws.shiftedContour.clear();
    ws.shiftedContour.reserve(contour.size());
    for (const auto& p : contour) {
        ws.shiftedContour.emplace_back(p.x - contourBounds.x, p.y - contourBounds.y);
    }
    const cv::Point* polyPts = ws.shiftedContour.data();
    const int nPolyPts = static_cast<int>(ws.shiftedContour.size());
    cv::fillPoly(ws.maskScratch, &polyPts, &nPolyPts, 1, cv::Scalar(255));

    const cv::Mat rawROI = rawBinary(contourBounds);
    for (int y = 0; y < contourBounds.height; ++y) {
        const uint8_t* r = rawROI.ptr<uint8_t>(y);
        const uint8_t* m = ws.maskScratch.ptr<uint8_t>(y);
        const int absY = contourBounds.y + y;
        for (int x = 0; x < contourBounds.width; ++x) {
            if (r[x] != 0 && m[x] != 0) {
                outPoints.emplace_back(contourBounds.x + x, absY);
            }
        }
    }
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_DB_FAST_PATH_HPP
