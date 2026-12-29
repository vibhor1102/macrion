#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <limits>
#include <numeric>
#include <random>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/template/hsv_window_search.hpp"
#include "../../main/cpp/detector/matching/template/shared_textured_engine.hpp"

using namespace smartautoclicker;
using namespace smartautoclicker::shared_exp;
using Clock = std::chrono::steady_clock;

static double msSince(Clock::time_point t0, Clock::time_point t1) {
    return std::chrono::duration<double, std::milli>(t1 - t0).count();
}

static double median(std::vector<double> v) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    return v[v.size() / 2];
}

// =========================================================================
// Exact Baseline (83bce70ba TemplateMatcher::matchTemplate + parseMatchingResult)
// =========================================================================
static ExactMatchResult runBaseline(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const cv::Mat& tplGray,
        const std::array<double, 3>& tplHsv,
        const cv::Rect& roi,
        int threshold
) {
    ExactMatchResult out;
    out.pathUsed = 0;
    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const cv::Mat grayCrop = screenGray(roi);
    const cv::Mat colorCrop = screenRgba(roi);
    if (tplGray.cols > grayCrop.cols || tplGray.rows > grayCrop.rows) return out;

    cv::Mat res(grayCrop.rows - tplGray.rows + 1, grayCrop.cols - tplGray.cols + 1, CV_32F);
    cv::matchTemplate(grayCrop, tplGray, res, cv::TM_CCOEFF_NORMED);

    double maxVal = 0.0;
    cv::Point maxLoc;
    cv::minMaxLoc(res, nullptr, &maxVal, nullptr, &maxLoc);
    if (std::isfinite(maxVal)) {
        if (maxVal <= minConf) {
            out.score = maxVal;
            return out;
        }
        cv::Mat roiRgb, roiHsv;
        cv::cvtColor(colorCrop(cv::Rect(maxLoc, tplGray.size())), roiRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
        const cv::Scalar m = cv::mean(roiHsv);
        if (computeHsvColorDiff({m[0], m[1], m[2]}, tplHsv) <= effThresh) {
            out.found = true;
            out.x = roi.x + maxLoc.x;
            out.y = roi.y + maxLoc.y;
            out.score = maxVal;
            return out;
        }
    }

    cv::Mat rowRgb;
    const HsvWindowSearchResult hs = findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                const cv::Mat srcRow = colorCrop.row(y);
                cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                cv::Mat dstHsv(1, colorCrop.cols, CV_8UC3, dst);
                cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
            },
            colorCrop.cols, colorCrop.rows,
            tplGray.cols, tplGray.rows,
            res.ptr<float>(0), res.step / sizeof(float),
            res.rows, res.cols,
            tplHsv, effThresh, false, minConf);
    if (hs.found) {
        out.found = true;
        out.x = roi.x + hs.bestX;
        out.y = roi.y + hs.bestY;
        out.score = hs.bestRank;
    }
    return out;
}

// =========================================================================
// #130 Anchor + 4x Pyramid (exact logic from 632b9198f pyramid_template_search.hpp)
// =========================================================================
struct Anchor130 {
    int x = 0;
    int y = 0;
    bool valid = false;
};

static double exactNcc130(const cv::Mat& screenGray, const cv::Mat& tplGray, int x, int y) {
    cv::Mat res;
    cv::matchTemplate(screenGray(cv::Rect(x, y, tplGray.cols, tplGray.rows)), tplGray, res, cv::TM_CCOEFF_NORMED);
    return static_cast<double>(res.at<float>(0, 0));
}

static bool isColorMatch130(const cv::Mat& screenRgba, const cv::Rect& r, const std::array<double, 3>& targetHsv, int effThresh) {
    cv::Mat rgb, hsv;
    cv::cvtColor(screenRgba(r), rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(hsv);
    return computeHsvColorDiff({m[0], m[1], m[2]}, targetHsv) <= effThresh;
}

static ExactMatchResult runPr130(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const cv::Mat* fullScreenGray4x,
        const cv::Rect& fullScreenRoi,
        const cv::Mat& tplGray,
        const std::array<double, 3>& tplHsv,
        const cv::Rect& roi,
        int threshold,
        Anchor130& anchor
) {
    const int tw = tplGray.cols;
    const int th = tplGray.rows;
    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const cv::Mat grayCrop = screenGray(roi);
    const cv::Mat colorCrop = screenRgba(roi);
    ExactMatchResult out;

    // Stage 1: anchor-local fast path
    if (anchor.valid) {
        const int relX = anchor.x - roi.x;
        const int relY = anchor.y - roi.y;
        if (relX >= 0 && relY >= 0 && relX + tw <= grayCrop.cols && relY + th <= grayCrop.rows) {
            const double s = exactNcc130(grayCrop, tplGray, relX, relY);
            if (std::isfinite(s) && s > minConf && isColorMatch130(colorCrop, cv::Rect(relX, relY, tw, th), tplHsv, effThresh)) {
                out.found = true; out.x = roi.x + relX; out.y = roi.y + relY; out.score = s; out.pathUsed = 130;
                return out;
            }
            constexpr int kAnchorRadius = 8;
            const int rx = std::max(0, relX - kAnchorRadius);
            const int ry = std::max(0, relY - kAnchorRadius);
            const int rw = std::min(grayCrop.cols, relX + tw + kAnchorRadius) - rx;
            const int rh = std::min(grayCrop.rows, relY + th + kAnchorRadius) - ry;
            if (rw >= tw && rh >= th) {
                cv::Mat localRes;
                cv::matchTemplate(grayCrop(cv::Rect(rx, ry, rw, rh)), tplGray, localRes, cv::TM_CCOEFF_NORMED);
                double maxVal = 0.0; cv::Point maxLoc;
                cv::minMaxLoc(localRes, nullptr, &maxVal, nullptr, &maxLoc);
                const int fx = rx + maxLoc.x, fy = ry + maxLoc.y;
                if (std::isfinite(maxVal) && maxVal > minConf && isColorMatch130(colorCrop, cv::Rect(fx, fy, tw, th), tplHsv, effThresh)) {
                    anchor = {roi.x + fx, roi.y + fy, true};
                    out.found = true; out.x = roi.x + fx; out.y = roi.y + fy; out.score = maxVal; out.pathUsed = 130;
                    return out;
                }
            }
        }
    }

    // Stage 2: 4x coarse-to-fine pyramid (per #130: only shares fullScreenGray4x when roi == fullScreenRoi)
    if (std::min(tw, th) >= 32 && grayCrop.cols >= 128 && grayCrop.rows >= 128) {
        cv::Mat tplGray4x;
        cv::resize(tplGray, tplGray4x, cv::Size(std::max(1, tw / 4), std::max(1, th / 4)), 0, 0, cv::INTER_AREA);
        cv::Scalar mean4x, stddev4x;
        cv::meanStdDev(tplGray4x, mean4x, stddev4x);
        if (stddev4x[0] > 1.0) {
            cv::Mat localGray4x;
            const cv::Mat* g4 = (roi == fullScreenRoi && fullScreenGray4x && !fullScreenGray4x->empty())
                    ? fullScreenGray4x : nullptr;
            if (!g4) {
                cv::resize(grayCrop, localGray4x, cv::Size(std::max(1, grayCrop.cols / 4), std::max(1, grayCrop.rows / 4)), 0, 0, cv::INTER_AREA);
                g4 = &localGray4x;
            }
            if (tplGray4x.cols <= g4->cols && tplGray4x.rows <= g4->rows) {
                cv::Mat coarse;
                cv::matchTemplate(*g4, tplGray4x, coarse, cv::TM_CCOEFF_NORMED);
                const float coarseMin = static_cast<float>(std::max(0.15, minConf - 0.25));
                const int suppressW = std::max(2, tplGray4x.cols / 2);
                const int suppressH = std::max(2, tplGray4x.rows / 2);
                for (int k = 0; k < 16; ++k) {
                    double peakVal = 0.0; cv::Point peakLoc;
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
                    const int rw = std::min(grayCrop.cols, peakLoc.x * 4 + tw + kRefinePad) - rx;
                    const int rh = std::min(grayCrop.rows, peakLoc.y * 4 + th + kRefinePad) - ry;
                    if (rw < tw || rh < th) continue;
                    cv::Mat refineRes;
                    cv::matchTemplate(grayCrop(cv::Rect(rx, ry, rw, rh)), tplGray, refineRes, cv::TM_CCOEFF_NORMED);
                    double rVal = 0.0; cv::Point rLoc;
                    cv::minMaxLoc(refineRes, nullptr, &rVal, nullptr, &rLoc);
                    const int fx = rx + rLoc.x, fy = ry + rLoc.y;
                    if (std::isfinite(rVal) && rVal > minConf && isColorMatch130(colorCrop, cv::Rect(fx, fy, tw, th), tplHsv, effThresh)) {
                        anchor = {roi.x + fx, roi.y + fy, true};
                        out.found = true; out.x = roi.x + fx; out.y = roi.y + fy; out.score = rVal; out.pathUsed = 130;
                        return out;
                    }
                }
            }
        }
    }

    // Fallback to exact baseline on miss!
    out = runBaseline(screenRgba, screenGray, tplGray, tplHsv, roi, threshold);
    if (out.found) anchor = {out.x, out.y, true};
    else anchor.valid = false;
    return out;
}

// =========================================================================
// Synthetic realistic UI/game frames & varied textured templates
// =========================================================================
static cv::Mat makeUiScreen(int w, int h, uint32_t seed) {
    cv::Mat img(h, w, CV_8UC4);
    std::mt19937 rng(seed);
    // Smooth gradient background + textured UI cards + icons + random animated patches
    for (int y = 0; y < h; ++y) {
        auto* row = img.ptr<cv::Vec4b>(y);
        const int by = (y * 140) / h;
        for (int x = 0; x < w; ++x) {
            const int bx = (x * 90) / w;
            const int wave = static_cast<int>(18.0 * std::sin(x * 0.025 + seed * 0.3) * std::cos(y * 0.02 - seed * 0.2));
            const int noise = static_cast<int>(rng() % 11) - 5;
            row[x][0] = static_cast<uint8_t>(std::clamp(30 + bx + wave + noise, 0, 255));
            row[x][1] = static_cast<uint8_t>(std::clamp(45 + by + wave + noise, 0, 255));
            row[x][2] = static_cast<uint8_t>(std::clamp(80 + (bx + by) / 2 - wave + noise, 0, 255));
            row[x][3] = 255;
        }
    }
    // Draw ~60 varied UI widgets (rounded-ish cards, progress bars, icons, badges)
    for (int i = 0; i < 60; ++i) {
        const int rw = 40 + (rng() % 160);
        const int rh = 30 + (rng() % 110);
        const int rx = rng() % (w - rw);
        const int ry = rng() % (h - rh);
        const cv::Scalar col(rng() % 256, rng() % 256, rng() % 256, 255);
        cv::rectangle(img, cv::Rect(rx, ry, rw, rh), col, cv::FILLED);
        cv::rectangle(img, cv::Rect(rx + 4, ry + 4, std::max(1, rw - 8), std::max(1, rh - 8)),
                      cv::Scalar(255 - col[0], 255 - col[1], 255 - col[2], 255), 3);
        cv::circle(img, cv::Point(rx + rw / 2, ry + rh / 2), std::max(3, std::min(rw, rh) / 4),
                   cv::Scalar((int(col[0]) + 90) % 256, (int(col[1]) + 50) % 256, (int(col[2]) + 130) % 256, 255), cv::FILLED);
    }
    return img;
}

static cv::Mat makeTexturedButton(int tw, int th, uint32_t seed) {
    cv::Mat btn(th, tw, CV_8UC4);
    std::mt19937 rng(seed);
    const int r0 = rng() % 220 + 20;
    const int g0 = rng() % 220 + 20;
    const int b0 = rng() % 220 + 20;
    for (int y = 0; y < th; ++y) {
        auto* row = btn.ptr<cv::Vec4b>(y);
        for (int x = 0; x < tw; ++x) {
            const int grad = (y * 60) / th - 30;
            const int n = static_cast<int>(rng() % 9) - 4;
            row[x][0] = static_cast<uint8_t>(std::clamp(r0 + grad + n, 0, 255));
            row[x][1] = static_cast<uint8_t>(std::clamp(g0 + grad + n, 0, 255));
            row[x][2] = static_cast<uint8_t>(std::clamp(b0 + grad + n, 0, 255));
            row[x][3] = 255;
        }
    }
    cv::rectangle(btn, cv::Rect(2, 2, tw - 4, th - 4), cv::Scalar(255 - r0, 255 - g0, 255 - b0, 255), 3);
    cv::circle(btn, cv::Point(tw / 2, th / 2), std::max(4, std::min(tw, th) / 4),
               cv::Scalar((r0 + 120) % 256, (g0 + 80) % 256, (b0 + 40) % 256, 255), cv::FILLED);
    cv::line(btn, cv::Point(4, th / 3), cv::Point(tw - 5, (2 * th) / 3), cv::Scalar(250, 250, 250, 255), 2);
    return btn;
}

static cv::Mat makeHighFreqTemplate(int tw, int th, uint32_t seed) {
    cv::Mat t(th, tw, CV_8UC4);
    std::mt19937 rng(seed);
    for (int y = 0; y < th; ++y) {
        auto* row = t.ptr<cv::Vec4b>(y);
        for (int x = 0; x < tw; ++x) {
            const uint8_t v = ((x + y) & 1) ? 230 : 25;
            row[x][0] = static_cast<uint8_t>(std::clamp(int(v) + int(rng() % 21) - 10, 0, 255));
            row[x][1] = static_cast<uint8_t>(std::clamp(int(v) + int(rng() % 21) - 10, 0, 255));
            row[x][2] = static_cast<uint8_t>(std::clamp(int(v) + int(rng() % 21) - 10, 0, 255));
            row[x][3] = 255;
        }
    }
    return t;
}

struct QuerySpec {
    std::string label;
    PreparedTemplate tpl;
    cv::Rect roi;
    int threshold = 10; // minConfidence = 0.90
    bool expectedHit = false;
    Anchor130 anchor130{};
    QueryCacheState cache{};
};

static bool checkParity(
        const char* engineName,
        const std::string& label,
        const ExactMatchResult& got,
        const ExactMatchResult& ref,
        bool strictArgmax
) {
    if (got.found != ref.found) {
        std::cerr << "[PARITY FAIL] " << engineName << " on " << label
                  << ": found=" << got.found << " ref=" << ref.found
                  << " (got score=" << got.score << " at " << got.x << "," << got.y
                  << "; ref score=" << ref.score << " at " << ref.x << "," << ref.y << ")\n";
        return false;
    }
    if (got.found && strictArgmax) {
        if (got.x != ref.x || got.y != ref.y || std::abs(got.score - ref.score) > 1e-4) {
            std::cerr << "[ARGMAX DIFF] " << engineName << " on " << label
                      << ": got (" << got.x << "," << got.y << ")=" << got.score
                      << " ref (" << ref.x << "," << ref.y << ")=" << ref.score << "\n";
            return false;
        }
    }
    return true;
}

struct WorkloadSummary {
    std::string name;
    int numQueries = 0;
    int frames = 0;
    double baseMs = 0.0;
    double pr130Ms = 0.0;
    double newMs = 0.0;
    int newParityFails = 0;
    int pr130ParityFails = 0;
    int pr130ArgmaxDiffs = 0;
    std::array<int, 6> pathCounts{};
    uint64_t totalCoarseEval = 0;
    uint64_t totalCoarseSurv = 0;
    uint64_t totalStage2Surv = 0;
    uint64_t totalFineChecks = 0;
    uint64_t totalHsvChecks = 0;
    FramePerfBreakdown perfSum{};
};

static WorkloadSummary runWorkload(
        const std::string& name,
        const std::vector<cv::Mat>& framesRgba,
        std::vector<QuerySpec>& queries,
        bool verifyStrictArgmax = true
) {
    WorkloadSummary sum;
    sum.name = name;
    sum.numQueries = static_cast<int>(queries.size());
    sum.frames = static_cast<int>(framesRgba.size());

    std::vector<cv::Mat> framesGray(framesRgba.size());
    for (size_t f = 0; f < framesRgba.size(); ++f) {
        cv::cvtColor(framesRgba[f], framesGray[f], cv::COLOR_RGBA2GRAY);
    }

    // Store reference results for parity checking
    std::vector<std::vector<ExactMatchResult>> refs(framesRgba.size(), std::vector<ExactMatchResult>(queries.size()));

    // 1. Baseline
    std::vector<double> basePerFrame;
    for (size_t f = 0; f < framesRgba.size(); ++f) {
        const auto t0 = Clock::now();
        for (size_t q = 0; q < queries.size(); ++q) {
            refs[f][q] = runBaseline(
                    framesRgba[f], framesGray[f],
                    queries[q].tpl.grayU8, queries[q].tpl.hsvMean,
                    queries[q].roi, queries[q].threshold);
        }
        const auto t1 = Clock::now();
        basePerFrame.push_back(msSince(t0, t1));
    }
    sum.baseMs = median(basePerFrame);

    // 2. #130 (with lazy full-screen gray4x sharing per frame)
    for (auto& q : queries) q.anchor130 = {};
    std::vector<double> pr130PerFrame;
    for (size_t f = 0; f < framesRgba.size(); ++f) {
        const cv::Rect fullRoi(0, 0, framesGray[f].cols, framesGray[f].rows);
        cv::Mat gray4x;
        bool built4x = false;
        const auto t0 = Clock::now();
        for (size_t q = 0; q < queries.size(); ++q) {
            if (queries[q].roi == fullRoi && !built4x) {
                cv::resize(framesGray[f], gray4x,
                           cv::Size(std::max(1, framesGray[f].cols / 4), std::max(1, framesGray[f].rows / 4)),
                           0, 0, cv::INTER_AREA);
                built4x = true;
            }
            const auto res = runPr130(
                    framesRgba[f], framesGray[f], built4x ? &gray4x : nullptr, fullRoi,
                    queries[q].tpl.grayU8, queries[q].tpl.hsvMean,
                    queries[q].roi, queries[q].threshold, queries[q].anchor130);
            if (res.found != refs[f][q].found) ++sum.pr130ParityFails;
            else if (res.found && (res.x != refs[f][q].x || res.y != refs[f][q].y)) ++sum.pr130ArgmaxDiffs;
        }
        const auto t1 = Clock::now();
        pr130PerFrame.push_back(msSince(t0, t1));
    }
    sum.pr130Ms = median(pr130PerFrame);

    // 3. New Shared Textured Engine (warm up frame 0 once outside steady-state timing)
    SharedFrameContext ctx;
    SimpleTileGrid tileGrid;
    for (auto& q : queries) q.cache.invalidate();

    std::vector<double> newPerFrame;
    for (size_t f = 0; f < framesRgba.size(); ++f) {
        FramePerfBreakdown fp;
        const auto t0 = Clock::now();
        tileGrid.update(framesRgba[f], f == 0);
        const auto tGrid = Clock::now();
        fp.tileGridMs = msSince(t0, tGrid);
        ctx.beginFrame(f + 1, framesRgba[f], framesGray[f], &tileGrid, &fp);
        for (size_t q = 0; q < queries.size(); ++q) {
            const auto res = matchSharedPyramidFast(ctx, queries[q].tpl, queries[q].roi, queries[q].threshold, &queries[q].cache);
            if (!checkParity("SharedPyr", name + "/" + queries[q].label, res, refs[f][q], verifyStrictArgmax)) {
                ++sum.newParityFails;
            }
            if (res.pathUsed >= 0 && res.pathUsed < 6) ++sum.pathCounts[res.pathUsed];
            sum.totalCoarseEval += res.coarseCellsEvaluated;
            sum.totalCoarseSurv += res.coarsePeaks;
            sum.totalStage2Surv += res.stage2Survived;
            sum.totalFineChecks += res.fineCandidatesChecked;
            sum.totalHsvChecks += res.hsvChecks;
        }
        const auto t1 = Clock::now();
        newPerFrame.push_back(msSince(t0, t1));
        sum.perfSum.tileGridMs += fp.tileGridMs;
        sum.perfSum.ensure4xMs += fp.ensure4xMs;
        sum.perfSum.ensure2xMs += fp.ensure2xMs;
        sum.perfSum.coarseScanMs += fp.coarseScanMs;
        sum.perfSum.stage2Ms += fp.stage2Ms;
        sum.perfSum.refine1xMs += fp.refine1xMs;
        sum.perfSum.fallbackMs += fp.fallbackMs;
    }
    sum.newMs = median(newPerFrame);
    return sum;
}

static void printSummary(const WorkloadSummary& s) {
    const double spdNewVsBase = (s.newMs > 0.0) ? (s.baseMs / s.newMs) : 0.0;
    const double spd130VsBase = (s.pr130Ms > 0.0) ? (s.baseMs / s.pr130Ms) : 0.0;
    const double spdNewVs130 = (s.newMs > 0.0) ? (s.pr130Ms / s.newMs) : 0.0;
    const double condPerSec = (s.newMs > 0.0) ? (s.numQueries * 1000.0 / s.newMs) : 0.0;

    std::cout << std::left << std::setw(34) << s.name
              << " | Q=" << std::setw(2) << s.numQueries
              << " | Base " << std::right << std::fixed << std::setprecision(2) << std::setw(7) << s.baseMs << " ms"
              << " | #130 " << std::setw(7) << s.pr130Ms << " ms (" << std::setprecision(2) << std::setw(5) << spd130VsBase << "x)"
              << " | New " << std::setw(6) << s.newMs << " ms (" << std::setprecision(2) << std::setw(6) << spdNewVsBase << "x vs base, "
              << std::setw(5) << spdNewVs130 << "x vs #130)"
              << " | " << std::setprecision(0) << std::setw(5) << condPerSec << " cond/s"
              << " | fails=" << s.newParityFails
              << " (#130: " << s.pr130ParityFails << "f/" << s.pr130ArgmaxDiffs << "a)"
              << " | paths[8x=" << s.pathCounts[5] << ",4x=" << s.pathCounts[1] << ",2x=" << s.pathCounts[2] << ",fb=" << s.pathCounts[3] << ",c=" << s.pathCounts[4] << "]"
              << " pk=" << s.totalCoarseSurv << "->" << s.totalStage2Surv
              << " | avgMs[g=" << std::setprecision(1) << (s.perfSum.tileGridMs / s.frames)
              << ",4x=" << (s.perfSum.ensure4xMs / s.frames)
              << ",2x=" << (s.perfSum.ensure2xMs / s.frames)
              << ",sc=" << (s.perfSum.coarseScanMs / s.frames)
              << ",s2=" << (s.perfSum.stage2Ms / s.frames)
              << ",r1=" << (s.perfSum.refine1xMs / s.frames)
              << ",fb=" << (s.perfSum.fallbackMs / s.frames) << "]\n";
}

int main() {
    cv::setNumThreads(1); // Single-threaded for clean apples-to-apples comparison to modest Android CPU cores!
    constexpr int W = 1080;
    constexpr int H = 1920;
    constexpr int kFrames = 5;

    std::cout << "=== Shared Textured Template Engine Benchmark ===\n";
    std::cout << "OpenCV: " << CV_VERSION << " | Threads: " << cv::getNumThreads()
              << " | Resolution: " << W << "x" << H << " RGBA | Frames: " << kFrames << "\n\n";

    // Build overlapping ROI catalog (realistic Macrion overlapping zones)
    const std::vector<cv::Rect> overlappingRois = {
        {0, 0, W, H},                 // full screen
        {0, 0, W, H / 2},             // top half
        {0, H / 2, W, H / 2},         // bottom half
        {0, H / 4, W, H / 2},         // overlapping center half
        {0, 0, 540, 960},             // TL quadrant
        {540, 0, 540, 960},           // TR quadrant
        {270, 480, 540, 960},         // overlapping center quadrant
        {100, 200, 880, 1400},        // large inner box
        {0, 1200, W, 720},            // bottom bar / action zone
        {0, 0, W, 420},               // top HUD strip
    };
    const std::vector<int> sizes = {32, 48, 64, 96, 128};

    // ------------------------------------------------------------------
    // Workload A: All-dirty, 32 varied textured templates, overlapping ROIs, mixed hits/misses
    // ------------------------------------------------------------------
    {
        std::vector<QuerySpec> queries;
        std::vector<cv::Mat> tplImgs;
        for (int i = 0; i < 32; ++i) {
            const int s = sizes[i % sizes.size()];
            cv::Mat img = makeTexturedButton(s, s, 1000 + i * 17);
            tplImgs.push_back(img);
            cv::Mat g;
            cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
            QuerySpec qs;
            qs.label = "A_t" + std::to_string(i) + "_" + std::to_string(s);
            qs.tpl = PreparedTemplate::prepare(img, g);
            qs.roi = overlappingRois[i % overlappingRois.size()];
            qs.threshold = 10;
            qs.expectedHit = (i % 4 == 0); // 25% hits, 75% misses (realistic scenario!)
            queries.push_back(std::move(qs));
        }

        std::vector<cv::Mat> frames;
        std::mt19937 rng(42);
        for (int f = 0; f < kFrames; ++f) {
            cv::Mat scr = makeUiScreen(W, H, 5000 + f * 101);
            // Paste hit templates at different positions each frame (all-dirty moving hits!)
            for (int i = 0; i < 32; ++i) {
                if (!queries[i].expectedHit) continue;
                const auto& r = queries[i].roi;
                const int tw = tplImgs[i].cols, th = tplImgs[i].rows;
                const int px = r.x + static_cast<int>(rng() % std::max(1, r.width - tw));
                const int py = r.y + static_cast<int>(rng() % std::max(1, r.height - th));
                tplImgs[i].copyTo(scr(cv::Rect(px, py, tw, th)));
            }
            frames.push_back(std::move(scr));
        }

        auto s = runWorkload("A: AllDirty 32-Tpl Mixed ROIs", frames, queries, true);
        printSummary(s);
    }

    // ------------------------------------------------------------------
    // Workload B: All-dirty, 32 varied textured templates, 100% MISS STORM
    // ------------------------------------------------------------------
    {
        std::vector<QuerySpec> queries;
        for (int i = 0; i < 32; ++i) {
            const int s = sizes[i % sizes.size()];
            cv::Mat img = makeTexturedButton(s, s, 2000 + i * 29);
            cv::Mat g;
            cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
            QuerySpec qs;
            qs.label = "B_miss_" + std::to_string(i);
            qs.tpl = PreparedTemplate::prepare(img, g);
            qs.roi = overlappingRois[i % overlappingRois.size()];
            qs.threshold = 10;
            queries.push_back(std::move(qs));
        }
        std::vector<cv::Mat> frames;
        for (int f = 0; f < kFrames; ++f) frames.push_back(makeUiScreen(W, H, 7000 + f * 131));

        auto s = runWorkload("B: AllDirty 32-Tpl Miss Storm", frames, queries, true);
        printSummary(s);
    }

    // ------------------------------------------------------------------
    // Workload C: Same-ROI Burst (24 varied templates on exact same 540x960 ROI)
    // ------------------------------------------------------------------
    {
        const cv::Rect sameRoi(270, 480, 540, 960);
        std::vector<QuerySpec> queries;
        std::vector<cv::Mat> tplImgs;
        for (int i = 0; i < 24; ++i) {
            const int s = sizes[i % sizes.size()];
            cv::Mat img = makeTexturedButton(s, s, 3000 + i * 31);
            tplImgs.push_back(img);
            cv::Mat g;
            cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
            QuerySpec qs;
            qs.label = "C_same_" + std::to_string(i);
            qs.tpl = PreparedTemplate::prepare(img, g);
            qs.roi = sameRoi;
            qs.threshold = 10;
            qs.expectedHit = (i % 6 == 0);
            queries.push_back(std::move(qs));
        }
        std::vector<cv::Mat> frames;
        std::mt19937 rng(99);
        for (int f = 0; f < kFrames; ++f) {
            cv::Mat scr = makeUiScreen(W, H, 9000 + f * 149);
            for (int i = 0; i < 24; ++i) {
                if (!queries[i].expectedHit) continue;
                const int tw = tplImgs[i].cols, th = tplImgs[i].rows;
                const int px = sameRoi.x + static_cast<int>(rng() % (sameRoi.width - tw));
                const int py = sameRoi.y + static_cast<int>(rng() % (sameRoi.height - th));
                tplImgs[i].copyTo(scr(cv::Rect(px, py, tw, th)));
            }
            frames.push_back(std::move(scr));
        }
        auto s = runWorkload("C: AllDirty 24-Tpl Same-ROI", frames, queries, true);
        printSummary(s);
    }

    // ------------------------------------------------------------------
    // Workload D: Adversarial False Positives, High-Freq & Edge Coordinates
    // ------------------------------------------------------------------
    {
        std::vector<QuerySpec> queries;
        cv::Mat baseScr = makeUiScreen(W, H, 12345);

        // 1. Grayscale-identical decoy with wrong HSV hue (must NOT match!)
        cv::Mat target1 = makeTexturedButton(64, 64, 777);
        cv::Mat decoy1 = target1.clone();
        // Swap R and B channels (very different hue, wait: keep grayscale similar by tinting!)
        for (int y = 0; y < decoy1.rows; ++y) {
            auto* r = decoy1.ptr<cv::Vec4b>(y);
            for (int x = 0; x < decoy1.cols; ++x) {
                std::swap(r[x][0], r[x][2]); // huge HSV hue shift, strong NCC!
            }
        }
        // Paste ONLY decoy -> must be rejected
        cv::Mat scrDecoyOnly = baseScr.clone();
        decoy1.copyTo(scrDecoyOnly(cv::Rect(300, 500, 64, 64)));

        // 2. Decoy with higher NCC + real valid target slightly blended (tests fallback!)
        cv::Mat scrDecoyPlusReal = scrDecoyOnly.clone();
        cv::Mat realBlend = target1.clone();
        // Slightly darken by 2% (high NCC, valid HSV, strictly lower NCC than decoy if decoy matched gray)
        cv::addWeighted(target1, 0.96, cv::Mat(64, 64, CV_8UC4, cv::Scalar(120, 120, 120, 255)), 0.04, 0, realBlend);
        realBlend.copyTo(scrDecoyPlusReal(cv::Rect(600, 800, 64, 64)));

        // 3. Edge coordinates: exact 4 corners + ROI == tpl size
        cv::Mat scrEdges = baseScr.clone();
        cv::Mat cTL = makeTexturedButton(48, 48, 801);
        cv::Mat cTR = makeTexturedButton(48, 48, 802);
        cv::Mat cBL = makeTexturedButton(48, 48, 803);
        cv::Mat cBR = makeTexturedButton(48, 48, 804);
        cTL.copyTo(scrEdges(cv::Rect(0, 0, 48, 48)));
        cTR.copyTo(scrEdges(cv::Rect(W - 48, 0, 48, 48)));
        cBL.copyTo(scrEdges(cv::Rect(0, H - 48, 48, 48)));
        cBR.copyTo(scrEdges(cv::Rect(W - 48, H - 48, 48, 48)));

        // 4. High-frequency checkerboard (stresses coarse 4x bound!)
        cv::Mat hf = makeHighFreqTemplate(64, 64, 909);
        hf.copyTo(scrEdges(cv::Rect(500, 900, 64, 64)));

        auto addQ = [&](const std::string& label, const cv::Mat& img, const cv::Rect& roi, int thr = 8) {
            cv::Mat g; cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
            QuerySpec qs;
            qs.label = label;
            qs.tpl = PreparedTemplate::prepare(img, g);
            qs.roi = roi;
            qs.threshold = thr;
            queries.push_back(std::move(qs));
        };
        addQ("adv_target_hsv", target1, cv::Rect(0, 0, W, H), 8);
        addQ("adv_corner_TL", cTL, cv::Rect(0, 0, W, H), 10);
        addQ("adv_corner_TR", cTR, cv::Rect(0, 0, W, H), 10);
        addQ("adv_corner_BL", cBL, cv::Rect(0, 0, W, H), 10);
        addQ("adv_corner_BR", cBR, cv::Rect(0, 0, W, H), 10);
        addQ("adv_exact_roi_TL", cTL, cv::Rect(0, 0, 48, 48), 10);
        addQ("adv_exact_roi_BR", cBR, cv::Rect(W - 48, H - 48, 48, 48), 10);
        addQ("adv_highfreq", hf, cv::Rect(0, 0, W, H), 10);

        std::vector<cv::Mat> frames = {scrDecoyOnly, scrDecoyPlusReal, scrEdges};
        auto s = runWorkload("D: Adversarial + Edges + HF", frames, queries, true);
        printSummary(s);
    }

    // ------------------------------------------------------------------
    // Workload E: Full-Screen 16-Tpl Burst (tests max shared-transform gain!)
    // ------------------------------------------------------------------
    {
        const cv::Rect fullRoi(0, 0, W, H);
        std::vector<QuerySpec> queries;
        std::vector<cv::Mat> tplImgs;
        for (int i = 0; i < 16; ++i) {
            const int s = sizes[i % sizes.size()];
            cv::Mat img = makeTexturedButton(s, s, 4000 + i * 43);
            tplImgs.push_back(img);
            cv::Mat g;
            cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
            QuerySpec qs;
            qs.label = "E_full_" + std::to_string(i);
            qs.tpl = PreparedTemplate::prepare(img, g);
            qs.roi = fullRoi;
            qs.threshold = 10;
            qs.expectedHit = (i % 4 == 0);
            queries.push_back(std::move(qs));
        }
        std::vector<cv::Mat> frames;
        std::mt19937 rng(777);
        for (int f = 0; f < kFrames; ++f) {
            cv::Mat scr = makeUiScreen(W, H, 11000 + f * 173);
            for (int i = 0; i < 16; ++i) {
                if (!queries[i].expectedHit) continue;
                const int tw = tplImgs[i].cols, th = tplImgs[i].rows;
                const int px = static_cast<int>(rng() % (W - tw));
                const int py = static_cast<int>(rng() % (H - th));
                tplImgs[i].copyTo(scr(cv::Rect(px, py, tw, th)));
            }
            frames.push_back(std::move(scr));
        }
        auto s = runWorkload("E: AllDirty 16-Tpl Full-Screen", frames, queries, true);
        printSummary(s);
    }

    // ------------------------------------------------------------------
    // Workload F: Static + 8% Animated Patch (16 templates, overlapping ROIs)
    // ------------------------------------------------------------------
    {
        std::vector<QuerySpec> queries;
        std::vector<cv::Mat> tplImgs;
        for (int i = 0; i < 16; ++i) {
            const int s = sizes[i % sizes.size()];
            cv::Mat img = makeTexturedButton(s, s, 6000 + i * 53);
            tplImgs.push_back(img);
            cv::Mat g;
            cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
            QuerySpec qs;
            qs.label = "F_anim_" + std::to_string(i);
            qs.tpl = PreparedTemplate::prepare(img, g);
            qs.roi = overlappingRois[i % overlappingRois.size()];
            qs.threshold = 10;
            queries.push_back(std::move(qs));
        }
        cv::Mat baseScr = makeUiScreen(W, H, 22222);
        tplImgs[0].copyTo(baseScr(cv::Rect(120, 120, tplImgs[0].cols, tplImgs[0].rows)));
        tplImgs[4].copyTo(baseScr(cv::Rect(320, 620, tplImgs[4].cols, tplImgs[4].rows)));
        std::vector<cv::Mat> frames;
        for (int f = 0; f < kFrames; ++f) {
            cv::Mat scr = baseScr.clone();
            if (f >= 2) {
                // Animate an 8% region in bottom-right corner on frames 2..4 (frames 0..1 are static!).
                cv::rectangle(scr, cv::Rect(W - 360, H - 460, 360, 460), cv::Scalar((f * 70) % 256, 120, 200, 255), cv::FILLED);
            }
            frames.push_back(std::move(scr));
        }
        auto s = runWorkload("F: Static + 8% Anim (16-Tpl)", frames, queries, true);
        printSummary(s);
    }

    // ------------------------------------------------------------------
    // Print per-template exact shift-grouped cell-bound diagnostics
    // ------------------------------------------------------------------
    std::cout << "\n--- Template Exact Shift-Grouped Cell-Bound Diagnostics ---\n";
    for (int s : {32, 48, 64, 96, 128}) {
        cv::Mat img = makeTexturedButton(s, s, 1000 + s);
        cv::Mat g; cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
        auto pt = PreparedTemplate::prepare(img, g);
        std::cout << "UI " << std::setw(3) << s << "x" << std::setw(3) << s
                  << ": 4x[v=" << pt.cell4x.valid << " rMax/T=" << std::fixed << std::setprecision(3) << pt.cell4x.rMaxRatio
                  << " " << pt.cell4x.bw << "x" << pt.cell4x.bh << "]"
                  << " 2x[v=" << pt.cell2x.valid << " rMax/T=" << pt.cell2x.rMaxRatio
                  << " " << pt.cell2x.bw << "x" << pt.cell2x.bh << "]\n";
    }
    {
        cv::Mat img = makeHighFreqTemplate(64, 64, 909);
        cv::Mat g; cv::cvtColor(img, g, cv::COLOR_RGBA2GRAY);
        auto pt = PreparedTemplate::prepare(img, g);
        std::cout << "HF  64x 64"
                  << ": 4x[v=" << pt.cell4x.valid << " rMax/T=" << std::fixed << std::setprecision(3) << pt.cell4x.rMaxRatio << "]"
                  << " 2x[v=" << pt.cell2x.valid << " rMax/T=" << pt.cell2x.rMaxRatio << "]\n";
    }

    return 0;
}
