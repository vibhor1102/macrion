#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include "../../../../../common/display/src/main/cpp/tile_version_grid.hpp"
#include "../../main/cpp/detector/matching/template/hsv_window_search.hpp"
#include "../../main/cpp/detector/matching/template/pyramid_template_search.hpp"

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

// Keep PR #108's ORIGINAL shared-icon geometry verbatim (no cross-shape alteration)
// so C0 and decoyC3 share the exact same grayscale icon structure and differ only in color.
cv::Mat makeIcon(int w, int h, cv::Scalar bg, cv::Scalar fg, int ringThickness = 6) {
    cv::Mat m(h, w, CV_8UC4, bg);
    cv::rectangle(m, cv::Rect(4, 4, w - 8, h - 8), fg, ringThickness);
    cv::circle(m, cv::Point(w / 2, h / 2), std::min(w, h) / 4, fg, -1);
    return m;
}

cv::Mat makeSyntheticScreen(int w, int h) {
    cv::Mat screen(h, w, CV_8UC4, cv::Scalar(28, 32, 42, 255));
    for (int y = 0; y < h; y += 96) {
        cv::line(screen, cv::Point(0, y), cv::Point(w, y), cv::Scalar(38, 42, 54, 255), 1);
    }
    for (int x = 0; x < w; x += 96) {
        cv::line(screen, cv::Point(x, 0), cv::Point(x, h), cv::Scalar(38, 42, 54, 255), 1);
    }
    return screen;
}

void blit(cv::Mat& dst, const cv::Mat& src, int x, int y) {
    src.copyTo(dst(cv::Rect(x, y, src.cols, src.rows)));
}

struct ExactMatch {
    bool found = false;
    int x = 0;
    int y = 0;
    double score = 0.0;
};

struct ConditionSpec {
    std::string id;
    cv::Mat rgba;
    cv::Mat gray;
    std::array<double, 3> hsvMean{};
    int threshold = 10;
    cv::Rect roi;
    bool isFlat = false;
};

std::array<double, 3> computeHsvMean(const cv::Mat& rgba) {
    cv::Mat rgb, hsv;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(hsv);
    return {m[0], m[1], m[2]};
}

// Mirrors exact production TemplateMatcher::matchTemplate + parseMatchingResult
// including strict > minimumConfidence, std::isfinite, and findBestColorValidCandidateWithRowFiller.
ExactMatch runExactProdMatcher(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const ConditionSpec& cond,
        size_t* outMatrixBytes = nullptr
) {
    ExactMatch out;
    const cv::Mat colorCrop = screenRgba(cond.roi);
    const cv::Mat grayCrop = screenGray(cond.roi);
    const int effectiveThreshold = std::max(cond.threshold, 1);
    const double minimumConfidence = (100.0 - effectiveThreshold) / 100.0;

    cv::Mat res;
    cv::matchTemplate(
            cond.isFlat ? colorCrop : grayCrop,
            cond.isFlat ? cond.rgba : cond.gray,
            res,
            cond.isFlat ? cv::TM_SQDIFF : cv::TM_CCOEFF_NORMED);
    if (cond.isFlat) {
        const double maxError = 255.0 * 255.0 * cond.rgba.total() * cond.rgba.channels();
        res.convertTo(res, CV_32F, -1.0 / maxError, 1.0);
    }
    if (outMatrixBytes) {
        *outMatrixBytes = std::max(*outMatrixBytes, static_cast<size_t>(res.total()) * res.elemSize());
    }

    double highestRank = 0.0;
    cv::Point highestLoc;
    cv::minMaxLoc(res, nullptr, &highestRank, nullptr, &highestLoc);
    const auto size = cond.gray.size();
    const auto eligible = [&](double rank) {
        return std::isfinite(rank) && (cond.isFlat || rank > minimumConfidence);
    };

    if (std::isfinite(highestRank)) {
        if (!eligible(highestRank)) {
            return out;
        }
        if (smartautoclicker::exp::isColorMatch(
                colorCrop, cv::Rect(highestLoc, size), cond.hsvMean, effectiveThreshold)) {
            out.found = true;
            out.x = cond.roi.x + highestLoc.x;
            out.y = cond.roi.y + highestLoc.y;
            out.score = highestRank;
            return out;
        }
    }

    // Exact production HSV sliding-window decoy fallback.
    cv::Mat rowRgb;
    const smartautoclicker::HsvWindowSearchResult search =
            smartautoclicker::findBestColorValidCandidateWithRowFiller(
                    [&](int y, uint8_t* dst) {
                        const cv::Mat srcRow = colorCrop.row(y);
                        cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                        cv::Mat dstHsv(1, colorCrop.cols, CV_8UC3, dst);
                        cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
                    },
                    colorCrop.cols,
                    colorCrop.rows,
                    size.width,
                    size.height,
                    res.ptr<float>(0),
                    res.step / sizeof(float),
                    res.rows,
                    res.cols,
                    cond.hsvMean,
                    effectiveThreshold,
                    cond.isFlat,
                    minimumConfidence);
    if (search.found) {
        out.found = true;
        out.x = cond.roi.x + search.bestX;
        out.y = cond.roi.y + search.bestY;
        out.score = search.bestRank;
    }
    return out;
}

ExactMatch runProdWithPyramidAndFallback(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const ConditionSpec& cond,
        smartautoclicker::exp::LastMatchAnchor& anchor,
        size_t* outMatrixBytes = nullptr
) {
    if (!cond.isFlat) {
        const auto pyr = smartautoclicker::exp::matchAnchorAndPyramidInRoi(
                screenRgba(cond.roi),
                screenGray(cond.roi),
                cond.gray,
                cond.hsvMean,
                cond.roi,
                &anchor,
                std::max(cond.threshold, 1));
        if (outMatrixBytes) {
            *outMatrixBytes = std::max(*outMatrixBytes, pyr.resultMatrixBytes);
        }
        if (pyr.found) {
            return {true, cond.roi.x + pyr.x, cond.roi.y + pyr.y, pyr.score};
        }
    }

    const ExactMatch exact = runExactProdMatcher(screenRgba, screenGray, cond, outMatrixBytes);
    if (exact.found) {
        anchor = {exact.x, exact.y, true};
    } else {
        anchor.valid = false;
    }
    return exact;
}

double percentile(std::vector<double> values, double p) {
    if (values.empty()) return 0.0;
    std::sort(values.begin(), values.end());
    const size_t idx = std::min(values.size() - 1, static_cast<size_t>(std::floor(p * (values.size() - 1))));
    return values[idx];
}

}  // namespace

int main() {
    constexpr int kW = 1080;
    constexpr int kH = 2400;
    constexpr int kFrames = 50;
    const cv::Rect fullScreen(0, 0, kW, kH);

    // Original PR #108 shared-icon + decoyC3 workload preserved verbatim:
    // C0 is green (40, 200, 80), decoyC3 has the SAME geometry in orange (220, 120, 40).
    // C1 moves across frames, C2 sits in bottom-right, C4 is tiny 24x24, C5 is negative (absent).
    const cv::Mat tplC0 = makeIcon(96, 96, cv::Scalar(40, 200, 80, 255), cv::Scalar(240, 255, 240, 255));
    const cv::Mat decoyC3 = makeIcon(96, 96, cv::Scalar(220, 120, 40, 255), cv::Scalar(240, 255, 240, 255));
    const cv::Mat tplC1 = makeIcon(80, 80, cv::Scalar(40, 120, 220, 255), cv::Scalar(255, 230, 80, 255));
    const cv::Mat tplC2 = makeIcon(72, 72, cv::Scalar(180, 60, 200, 255), cv::Scalar(255, 255, 255, 255));
    const cv::Mat tplC4 = makeIcon(24, 24, cv::Scalar(220, 200, 40, 255), cv::Scalar(20, 20, 20, 255), 2);
    const cv::Mat tplC5 = makeIcon(88, 88, cv::Scalar(200, 40, 60, 255), cv::Scalar(255, 255, 255, 255));

    auto makeCond = [&](const std::string& id, const cv::Mat& rgba, int threshold) {
        ConditionSpec c;
        c.id = id;
        c.rgba = rgba;
        cv::cvtColor(rgba, c.gray, cv::COLOR_RGBA2GRAY);
        c.hsvMean = computeHsvMean(rgba);
        c.threshold = threshold;
        c.roi = fullScreen;
        return c;
    };

    const std::vector<ConditionSpec> conditions = {
            makeCond("C0_shared_icon_green", tplC0, 10),
            makeCond("C1_moving", tplC1, 10),
            makeCond("C2_static_bottom", tplC2, 10),
            makeCond("C4_tiny_24x24", tplC4, 10),
            makeCond("C5_negative_absent", tplC5, 10),
    };

    std::vector<cv::Mat> frames;
    frames.reserve(kFrames);
    for (int f = 0; f < kFrames; ++f) {
        cv::Mat s = makeSyntheticScreen(kW, kH);
        // C0 is hidden on frames 15..24 while decoyC3 stays visible at (120, 1900).
        if (f < 15 || f >= 25) {
            blit(s, tplC0, 180, 320);
        }
        blit(s, decoyC3, 120, 1900);
        // C1 moves smoothly starting at frame 10.
        const int c1x = (f < 10) ? 500 : 500 + ((f - 10) * 9) % 360;
        const int c1y = (f < 10) ? 900 : 900 + ((f - 10) * 7) % 500;
        blit(s, tplC1, c1x, c1y);
        blit(s, tplC2, 820, 1800);
        blit(s, tplC4, 900, 140);
        frames.push_back(std::move(s));
    }

    // 1. Exact production baseline (no tile grid, no pyramid)
    std::vector<double> baseMs;
    size_t basePeakMat = 0;
    std::vector<std::vector<ExactMatch>> baseResults(kFrames, std::vector<ExactMatch>(conditions.size()));
    for (int f = 0; f < kFrames; ++f) {
        const auto t0 = Clock::now();
        cv::Mat gray;
        cv::cvtColor(frames[f], gray, cv::COLOR_RGBA2GRAY);
        for (size_t i = 0; i < conditions.size(); ++i) {
            baseResults[f][i] = runExactProdMatcher(frames[f], gray, conditions[i], &basePeakMat);
        }
        baseMs.push_back(msSince(t0));
    }

    // 2. Integrated production pipeline (TileVersionGrid + Anchor/Pyramid + exact fallback)
    std::vector<double> optMs;
    size_t optPeakMat = 0;
    macrion::display::exp::TileVersionGrid grid;
    grid.reset(kW, kH);
    cv::Mat dstBuffer(kH, kW, CV_8UC4, cv::Scalar(0, 0, 0, 0));
    std::vector<smartautoclicker::exp::LastMatchAnchor> anchors(conditions.size());
    std::vector<ExactMatch> cached(conditions.size());
    std::vector<uint64_t> cachedGen(conditions.size(), 0);
    std::vector<std::vector<ExactMatch>> optResults(kFrames, std::vector<ExactMatch>(conditions.size()));

    for (int f = 0; f < kFrames; ++f) {
        const uint64_t gen = static_cast<uint64_t>(f + 1);
        const auto t0 = Clock::now();
        if (f == 0) {
            grid.copyAllAndMarkDirty(
                    frames[f].data, static_cast<int>(frames[f].step),
                    dstBuffer.data, static_cast<int>(dstBuffer.step), gen);
        } else {
            grid.copyAndUpdateRowMajor(
                    frames[f].data, static_cast<int>(frames[f].step),
                    dstBuffer.data, static_cast<int>(dstBuffer.step), gen);
        }
        cv::Mat gray;
        cv::cvtColor(dstBuffer, gray, cv::COLOR_RGBA2GRAY);
        for (size_t i = 0; i < conditions.size(); ++i) {
            const cv::Rect r = conditions[i].roi;
            if (cachedGen[i] > 0 && grid.isRoiCleanSince(r.x, r.y, r.width, r.height, cachedGen[i])) {
                optResults[f][i] = cached[i];
                continue;
            }
            const ExactMatch m = runProdWithPyramidAndFallback(
                    dstBuffer, gray, conditions[i], anchors[i], &optPeakMat);
            cached[i] = m;
            cachedGen[i] = gen;
            optResults[f][i] = m;
        }
        optMs.push_back(msSince(t0));
    }

    // 3. Exact parity comparison across every (frame, condition) pair.
    int total = 0;
    int matches = 0;
    int mismatches = 0;
    int c0DecoyFramesBase = 0;
    int c0DecoyFramesOpt = 0;
    for (int f = 0; f < kFrames; ++f) {
        for (size_t i = 0; i < conditions.size(); ++i) {
            ++total;
            const ExactMatch& b = baseResults[f][i];
            const ExactMatch& o = optResults[f][i];
            if (i == 0 && f >= 15 && f < 25) {
                if (b.found) ++c0DecoyFramesBase;
                if (o.found) ++c0DecoyFramesOpt;
            }
            const bool same = (b.found == o.found) && (!b.found || (b.x == o.x && b.y == o.y));
            if (same) {
                ++matches;
            } else {
                ++mismatches;
                if (mismatches <= 10) {
                    std::cout << "MISMATCH frame=" << f << " cond=" << conditions[i].id
                              << " base=(found=" << b.found << ",x=" << b.x << ",y=" << b.y << ",s=" << b.score << ")"
                              << " opt=(found=" << o.found << ",x=" << o.x << ",y=" << o.y << ",s=" << o.score << ")\n";
                }
            }
        }
    }

    const double baseMed = percentile(baseMs, 0.50);
    const double baseP95 = percentile(baseMs, 0.95);
    const double optMed = percentile(optMs, 0.50);
    const double optP95 = percentile(optMs, 0.95);

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "=== Exact Production Parity Bench (PR #108 shared-icon/decoyC3 verbatim) ===\n";
    std::cout << "Parity: " << matches << "/" << total << " (mismatches=" << mismatches << ")\n";
    std::cout << "C0 decoy frames (15..24): exact_base_found=" << c0DecoyFramesBase
              << "/10, prod_pyramid_found=" << c0DecoyFramesOpt << "/10\n";
    std::cout << "Baseline (exact prod): median=" << baseMed << " ms, p95=" << baseP95
              << " ms, peakMat=" << (basePeakMat / 1024.0) << " KiB\n";
    std::cout << "Pyramid+Grid+Fallback: median=" << optMed << " ms, p95=" << optP95
              << " ms, peakMat=" << (optPeakMat / 1024.0) << " KiB\n";
    std::cout << "Speedup: median=" << (baseMed / std::max(optMed, 0.001))
              << "x, p95=" << (baseP95 / std::max(optP95, 0.001)) << "x\n";
    return mismatches == 0 ? 0 : 1;
}
