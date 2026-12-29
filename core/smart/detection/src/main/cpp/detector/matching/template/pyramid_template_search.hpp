#pragma once

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <vector>

namespace smartautoclicker::exp {

struct PyramidMatchResult {
    bool found = false;
    int x = 0;
    int y = 0;
    double score = 0.0;
    size_t resultMatrixBytes = 0;
    int candidatesRefined = 0;
    int stageUsed = 0;  // 1=anchor_exact, 2=anchor_window, 3=pyramid_4x, 4=full_res_fallback
};

struct LastMatchAnchor {
    int x = 0;
    int y = 0;
    bool valid = false;
};

struct PyramidTemplateData {
    cv::Mat gray1x;
    cv::Mat gray4x;
    std::array<double, 3> hsvMean{0.0, 0.0, 0.0};
    bool has4x = false;
};

inline bool isColorMatch(
        const cv::Mat& screenRgba,
        const cv::Rect& matchRect,
        const std::array<double, 3>& targetHsvMean,
        int threshold
) {
    if (matchRect.x < 0 || matchRect.y < 0 ||
            matchRect.x + matchRect.width > screenRgba.cols ||
            matchRect.y + matchRect.height > screenRgba.rows) {
        return false;
    }
    const int effectiveThreshold = std::max(threshold, 1);
    cv::Mat roiRgb, roiHsv;
    cv::cvtColor(screenRgba(matchRect), roiRgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(roiHsv);
    const double dh = std::min(std::abs(m[0] - targetHsvMean[0]), 180.0 - std::abs(m[0] - targetHsvMean[0]));
    const double ds = std::abs(m[1] - targetHsvMean[1]);
    const double dv = std::abs(m[2] - targetHsvMean[2]);
    const double diff = ((dh / 90.0) + (ds / 255.0) + (dv / 255.0)) * (100.0 / 3.0);
    return diff <= static_cast<double>(effectiveThreshold);
}

inline PyramidTemplateData preparePyramidTemplate(const cv::Mat& templateRgba) {
    PyramidTemplateData out;
    cv::cvtColor(templateRgba, out.gray1x, cv::COLOR_RGBA2GRAY);
    cv::Mat rgb, hsv;
    cv::cvtColor(templateRgba, rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(hsv);
    out.hsvMean = {m[0], m[1], m[2]};

    if (std::min(out.gray1x.cols, out.gray1x.rows) >= 32) {
        cv::resize(
                out.gray1x,
                out.gray4x,
                cv::Size(std::max(1, out.gray1x.cols / 4), std::max(1, out.gray1x.rows / 4)),
                0.0, 0.0, cv::INTER_AREA);
        cv::Scalar mean4x, stddev4x;
        cv::meanStdDev(out.gray4x, mean4x, stddev4x);
        out.has4x = stddev4x[0] > 1.0;
    }
    return out;
}

inline double exactNccAt(const cv::Mat& screenGray, const cv::Mat& tplGray, int x, int y) {
    if (x < 0 || y < 0 || x + tplGray.cols > screenGray.cols || y + tplGray.rows > screenGray.rows) {
        return -1.0;
    }
    cv::Mat patch = screenGray(cv::Rect(x, y, tplGray.cols, tplGray.rows));
    cv::Mat score(1, 1, CV_32F);
    cv::matchTemplate(patch, tplGray, score, cv::TM_CCOEFF_NORMED);
    return static_cast<double>(score.at<float>(0, 0));
}

inline PyramidMatchResult matchFullResBaseline(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const PyramidTemplateData& tpl,
        double minConfidence,
        int colorThreshold
) {
    PyramidMatchResult out;
    out.stageUsed = 4;
    if (tpl.gray1x.cols > screenGray.cols || tpl.gray1x.rows > screenGray.rows) return out;
    cv::Mat results;
    cv::matchTemplate(screenGray, tpl.gray1x, results, cv::TM_CCOEFF_NORMED);
    out.resultMatrixBytes = static_cast<size_t>(results.total()) * results.elemSize();

    double maxVal = 0.0;
    cv::Point maxLoc;
    cv::minMaxLoc(results, nullptr, &maxVal, nullptr, &maxLoc);
    out.score = maxVal;
    out.x = maxLoc.x;
    out.y = maxLoc.y;
    if (maxVal >= minConfidence) {
        out.found = isColorMatch(
                screenRgba,
                cv::Rect(maxLoc.x, maxLoc.y, tpl.gray1x.cols, tpl.gray1x.rows),
                tpl.hsvMean,
                colorThreshold);
    }
    return out;
}

inline PyramidMatchResult matchAnchorAndPyramid(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const cv::Mat& screenGray4x,
        const PyramidTemplateData& tpl,
        LastMatchAnchor& anchor,
        double minConfidence,
        int colorThreshold,
        int topK = 16,
        double coarseMargin = 0.25,
        int anchorRadius = 8
) {
    PyramidMatchResult out;
    const int tw = tpl.gray1x.cols;
    const int th = tpl.gray1x.rows;
    if (tw > screenGray.cols || th > screenGray.rows) return out;

    // Stage 1a: Exact last-known position (0-byte result matrix)
    if (anchor.valid) {
        const double s = exactNccAt(screenGray, tpl.gray1x, anchor.x, anchor.y);
        if (std::isfinite(s) && s > minConfidence && isColorMatch(screenRgba, cv::Rect(anchor.x, anchor.y, tw, th), tpl.hsvMean, colorThreshold)) {
            out.found = true;
            out.x = anchor.x;
            out.y = anchor.y;
            out.score = s;
            out.resultMatrixBytes = sizeof(float);
            out.candidatesRefined = 1;
            out.stageUsed = 1;
            return out;
        }

        // Stage 1b: Tight local window around anchor
        const int rx = std::max(0, anchor.x - anchorRadius);
        const int ry = std::max(0, anchor.y - anchorRadius);
        const int rw = std::min(screenGray.cols, anchor.x + tw + anchorRadius) - rx;
        const int rh = std::min(screenGray.rows, anchor.y + th + anchorRadius) - ry;
        if (rw >= tw && rh >= th) {
            cv::Mat localRes;
            cv::matchTemplate(screenGray(cv::Rect(rx, ry, rw, rh)), tpl.gray1x, localRes, cv::TM_CCOEFF_NORMED);
            out.resultMatrixBytes = static_cast<size_t>(localRes.total()) * localRes.elemSize();
            double maxVal = 0.0;
            cv::Point maxLoc;
            cv::minMaxLoc(localRes, nullptr, &maxVal, nullptr, &maxLoc);
            const int fx = rx + maxLoc.x;
            const int fy = ry + maxLoc.y;
            out.candidatesRefined = 1;
            if (std::isfinite(maxVal) && maxVal > minConfidence && isColorMatch(screenRgba, cv::Rect(fx, fy, tw, th), tpl.hsvMean, colorThreshold)) {
                anchor = {fx, fy, true};
                out.found = true;
                out.x = fx;
                out.y = fy;
                out.score = maxVal;
                out.stageUsed = 2;
                return out;
            }
        }
    }

    // Stage 2: 4x coarse-to-fine pyramid + top-K full-res refinement
    if (tpl.has4x && !screenGray4x.empty() &&
            tpl.gray4x.cols <= screenGray4x.cols && tpl.gray4x.rows <= screenGray4x.rows) {
        cv::Mat coarse;
        cv::matchTemplate(screenGray4x, tpl.gray4x, coarse, cv::TM_CCOEFF_NORMED);
        out.resultMatrixBytes = std::max(out.resultMatrixBytes, static_cast<size_t>(coarse.total()) * coarse.elemSize());
        out.stageUsed = 3;

        const float coarseMin = static_cast<float>(std::max(0.15, minConfidence - coarseMargin));
        const int suppressW = std::max(2, tpl.gray4x.cols / 2);
        const int suppressH = std::max(2, tpl.gray4x.rows / 2);

        for (int k = 0; k < topK; ++k) {
            double peakVal = 0.0;
            cv::Point peakLoc;
            cv::minMaxLoc(coarse, nullptr, &peakVal, nullptr, &peakLoc);
            if (!std::isfinite(peakVal) || peakVal < coarseMin) break;

            // Suppress neighborhood around this peak for the next candidate slot
            const int sx0 = std::max(0, peakLoc.x - suppressW);
            const int sy0 = std::max(0, peakLoc.y - suppressH);
            const int sx1 = std::min(coarse.cols, peakLoc.x + suppressW + 1);
            const int sy1 = std::min(coarse.rows, peakLoc.y + suppressH + 1);
            coarse(cv::Rect(sx0, sy0, sx1 - sx0, sy1 - sy0)).setTo(-1.0f);

            // Refine at full resolution in a +/-6 px window around (4*peakX, 4*peakY)
            constexpr int kRefinePad = 6;
            const int rx = std::max(0, peakLoc.x * 4 - kRefinePad);
            const int ry = std::max(0, peakLoc.y * 4 - kRefinePad);
            const int rw = std::min(screenGray.cols, peakLoc.x * 4 + tw + kRefinePad) - rx;
            const int rh = std::min(screenGray.rows, peakLoc.y * 4 + th + kRefinePad) - ry;
            if (rw < tw || rh < th) continue;

            cv::Mat refineRes;
            cv::matchTemplate(screenGray(cv::Rect(rx, ry, rw, rh)), tpl.gray1x, refineRes, cv::TM_CCOEFF_NORMED);
            ++out.candidatesRefined;
            double rVal = 0.0;
            cv::Point rLoc;
            cv::minMaxLoc(refineRes, nullptr, &rVal, nullptr, &rLoc);
            const int fx = rx + rLoc.x;
            const int fy = ry + rLoc.y;
            if (std::isfinite(rVal) && rVal > minConfidence && isColorMatch(screenRgba, cv::Rect(fx, fy, tw, th), tpl.hsvMean, colorThreshold)) {
                anchor = {fx, fy, true};
                out.found = true;
                out.x = fx;
                out.y = fy;
                out.score = rVal;
                return out;
            }
        }
        return out;
    }

    // Stage 3: Full-res fallback for tiny/flat templates
    out = matchFullResBaseline(screenRgba, screenGray, tpl, minConfidence, colorThreshold);
    if (out.found) anchor = {out.x, out.y, true};
    return out;
}

/**
 * Production-safe fast-path search restricted to detectionArea.
 *
 * Uses exact production eligibility semantics: finite score, strict > minConfidence,
 * clamped color threshold >= 1, and returns {found=false} on any miss so the caller
 * falls through to the exact full-res TemplateMatcher + HSV window search.
 */
inline PyramidMatchResult matchAnchorAndPyramidInRoi(
        const cv::Mat& screenRgbaCrop,
        const cv::Mat& screenGrayCrop,
        const cv::Mat& tplGray1x,
        const std::array<double, 3>& targetHsvMean,
        const cv::Rect& detectionArea,
        LastMatchAnchor* screenAnchor,
        int threshold,
        int topK = 16,
        double coarseMargin = 0.25,
        int anchorRadius = 8,
        const cv::Mat* precomputedScreenGray4x = nullptr
) {
    PyramidMatchResult out;
    const int tw = tplGray1x.cols;
    const int th = tplGray1x.rows;
    if (tw <= 0 || th <= 0 || tw > screenGrayCrop.cols || th > screenGrayCrop.rows) {
        return out;
    }

    const int effectiveThreshold = std::max(threshold, 1);
    const double minConfidence = (100.0 - effectiveThreshold) / 100.0;

    // Stage 1: anchor-local fast path when screenAnchor falls inside detectionArea.
    if (screenAnchor != nullptr && screenAnchor->valid) {
        const int relX = screenAnchor->x - detectionArea.x;
        const int relY = screenAnchor->y - detectionArea.y;
        const bool anchorInsideRoi =
                relX >= 0 && relY >= 0 &&
                relX + tw <= screenGrayCrop.cols &&
                relY + th <= screenGrayCrop.rows;
        if (anchorInsideRoi) {
            const double s = exactNccAt(screenGrayCrop, tplGray1x, relX, relY);
            out.candidatesRefined = 1;
            out.resultMatrixBytes = sizeof(float);
            if (std::isfinite(s) && s > minConfidence &&
                    isColorMatch(screenRgbaCrop, cv::Rect(relX, relY, tw, th), targetHsvMean, effectiveThreshold)) {
                out.found = true;
                out.x = relX;
                out.y = relY;
                out.score = s;
                out.stageUsed = 1;
                return out;
            }

            const int rx = std::max(0, relX - anchorRadius);
            const int ry = std::max(0, relY - anchorRadius);
            const int rw = std::min(screenGrayCrop.cols, relX + tw + anchorRadius) - rx;
            const int rh = std::min(screenGrayCrop.rows, relY + th + anchorRadius) - ry;
            if (rw >= tw && rh >= th) {
                cv::Mat localRes;
                cv::matchTemplate(screenGrayCrop(cv::Rect(rx, ry, rw, rh)), tplGray1x, localRes, cv::TM_CCOEFF_NORMED);
                out.resultMatrixBytes = static_cast<size_t>(localRes.total()) * localRes.elemSize();
                double maxVal = 0.0;
                cv::Point maxLoc;
                cv::minMaxLoc(localRes, nullptr, &maxVal, nullptr, &maxLoc);
                const int fx = rx + maxLoc.x;
                const int fy = ry + maxLoc.y;
                if (std::isfinite(maxVal) && maxVal > minConfidence &&
                        isColorMatch(screenRgbaCrop, cv::Rect(fx, fy, tw, th), targetHsvMean, effectiveThreshold)) {
                    *screenAnchor = {detectionArea.x + fx, detectionArea.y + fy, true};
                    out.found = true;
                    out.x = fx;
                    out.y = fy;
                    out.score = maxVal;
                    out.stageUsed = 2;
                    return out;
                }
            }
        }
    }

    // Stage 2: 4x coarse-to-fine pyramid + top-K full-res refinement.
    if (std::min(tw, th) >= 32 &&
            screenGrayCrop.cols >= 128 && screenGrayCrop.rows >= 128) {
        cv::Mat tplGray4x;
        cv::resize(
                tplGray1x,
                tplGray4x,
                cv::Size(std::max(1, tw / 4), std::max(1, th / 4)),
                0.0, 0.0, cv::INTER_AREA);
        cv::Scalar mean4x, stddev4x;
        cv::meanStdDev(tplGray4x, mean4x, stddev4x);
        if (stddev4x[0] > 1.0) {
            cv::Mat localGray4x;
            const cv::Mat* screenGray4xPtr = precomputedScreenGray4x;
            if (screenGray4xPtr == nullptr || screenGray4xPtr->empty()) {
                cv::resize(
                        screenGrayCrop,
                        localGray4x,
                        cv::Size(std::max(1, screenGrayCrop.cols / 4), std::max(1, screenGrayCrop.rows / 4)),
                        0.0, 0.0, cv::INTER_AREA);
                screenGray4xPtr = &localGray4x;
            }
            const cv::Mat& screenGray4x = *screenGray4xPtr;
            if (tplGray4x.cols <= screenGray4x.cols && tplGray4x.rows <= screenGray4x.rows) {
                cv::Mat coarse;
                cv::matchTemplate(screenGray4x, tplGray4x, coarse, cv::TM_CCOEFF_NORMED);
                out.resultMatrixBytes = std::max(out.resultMatrixBytes, static_cast<size_t>(coarse.total()) * coarse.elemSize());
                out.stageUsed = 3;

                const float coarseMin = static_cast<float>(std::max(0.15, minConfidence - coarseMargin));
                const int suppressW = std::max(2, tplGray4x.cols / 2);
                const int suppressH = std::max(2, tplGray4x.rows / 2);

                for (int k = 0; k < topK; ++k) {
                    double peakVal = 0.0;
                    cv::Point peakLoc;
                    cv::minMaxLoc(coarse, nullptr, &peakVal, nullptr, &peakLoc);
                    if (!std::isfinite(peakVal) || peakVal < coarseMin) break;

                    const int sx0 = std::max(0, peakLoc.x - suppressW);
                    const int sy0 = std::max(0, peakLoc.y - suppressH);
                    const int sx1 = std::min(coarse.cols, peakLoc.x + suppressW + 1);
                    const int sy1 = std::min(coarse.rows, peakLoc.y + suppressH + 1);
                    coarse(cv::Rect(sx0, sy0, sx1 - sx0, sy1 - sy0)).setTo(-1.0f);

                    constexpr int kRefinePad = 6;
                    const int rx = std::max(0, peakLoc.x * 4 - kRefinePad);
                    const int ry = std::max(0, peakLoc.y * 4 - kRefinePad);
                    const int rw = std::min(screenGrayCrop.cols, peakLoc.x * 4 + tw + kRefinePad) - rx;
                    const int rh = std::min(screenGrayCrop.rows, peakLoc.y * 4 + th + kRefinePad) - ry;
                    if (rw < tw || rh < th) continue;

                    cv::Mat refineRes;
                    cv::matchTemplate(screenGrayCrop(cv::Rect(rx, ry, rw, rh)), tplGray1x, refineRes, cv::TM_CCOEFF_NORMED);
                    ++out.candidatesRefined;
                    double rVal = 0.0;
                    cv::Point rLoc;
                    cv::minMaxLoc(refineRes, nullptr, &rVal, nullptr, &rLoc);
                    const int fx = rx + rLoc.x;
                    const int fy = ry + rLoc.y;
                    if (std::isfinite(rVal) && rVal > minConfidence &&
                            isColorMatch(screenRgbaCrop, cv::Rect(fx, fy, tw, th), targetHsvMean, effectiveThreshold)) {
                        if (screenAnchor != nullptr) {
                            *screenAnchor = {detectionArea.x + fx, detectionArea.y + fy, true};
                        }
                        out.found = true;
                        out.x = fx;
                        out.y = fy;
                        out.score = rVal;
                        return out;
                    }
                }
            }
        }
    }

    // Caller falls through to exact full-res TemplateMatcher + HSV window search.
    return out;
}

}  // namespace smartautoclicker::exp
