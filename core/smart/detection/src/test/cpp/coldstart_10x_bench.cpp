#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <future>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include "../../../../../common/display/src/main/cpp/tile_version_grid.hpp"
#include "../../main/cpp/detector/matching/template/hsv_window_search.hpp"
#include "../../main/cpp/detector/matching/template/pyramid_template_search.hpp"
#include "../../main/cpp/detector/matching/template/spatial_halo_cache.hpp"

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

cv::Mat makeIcon(int w, int h, cv::Scalar bg, cv::Scalar fg, int ringThickness = 6) {
    cv::Mat m(h, w, CV_8UC4, bg);
    cv::rectangle(m, cv::Rect(4, 4, w - 8, h - 8), fg, ringThickness);
    cv::circle(m, cv::Point(w / 2, h / 2), std::min(w, h) / 4, fg, -1);
    return m;
}

cv::Mat makeSyntheticScreen(int w, int h, cv::Scalar base = cv::Scalar(28, 32, 42, 255)) {
    cv::Mat screen(h, w, CV_8UC4, base);
    const cv::Scalar lineCol(base[0] + 10, base[1] + 10, base[2] + 12, 255);
    for (int y = 0; y < h; y += 96) {
        cv::line(screen, cv::Point(0, y), cv::Point(w, y), lineCol, 1);
    }
    for (int x = 0; x < w; x += 96) {
        cv::line(screen, cv::Point(x, 0), cv::Point(x, h), lineCol, 1);
    }
    return screen;
}

void blit(cv::Mat& dst, const cv::Mat& src, int x, int y) {
    if (x < 0 || y < 0 || x + src.cols > dst.cols || y + src.rows > dst.rows) return;
    src.copyTo(dst(cv::Rect(x, y, src.cols, src.rows)));
}

std::array<double, 3> computeHsvMean(const cv::Mat& rgba) {
    cv::Mat rgb, hsv;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(hsv);
    return {m[0], m[1], m[2]};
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

ConditionSpec makeCond(const std::string& id, const cv::Mat& rgba, int threshold, cv::Rect roi, bool isFlat = false) {
    ConditionSpec c;
    c.id = id;
    c.rgba = rgba;
    cv::cvtColor(rgba, c.gray, cv::COLOR_RGBA2GRAY);
    c.hsvMean = computeHsvMean(rgba);
    c.threshold = threshold;
    c.roi = roi;
    c.isFlat = isFlat;
    return c;
}

// Fast exact single-condition evaluation on a precomputed screenHsv + screenGray.
// Uses shared-HSV Color-First pre-pass + 2x1 vertical strip tiling on full-res matchTemplate.
ExactMatch runExactSingleWithSharedHsv(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const cv::Mat& screenHsv,
        const ConditionSpec& cond,
        bool useStripTiling,
        bool* outColorSkipped = nullptr
) {
    ExactMatch out;
    const int tw = cond.gray.cols;
    const int th = cond.gray.rows;
    const int effectiveThreshold = std::max(cond.threshold, 1);
    const double minimumConfidence = (100.0 - effectiveThreshold) / 100.0;

    // 1. Exact Color-First HSV pre-pass over shared screenHsv (zero duplicate RGBA->HSV!).
    const bool anyColor = smartautoclicker::hasAnyColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                const uint8_t* src = screenHsv.ptr<uint8_t>(y);
                std::memcpy(dst, src, static_cast<size_t>(screenHsv.cols) * 3u);
            },
            screenHsv.cols, screenHsv.rows, tw, th, cond.hsvMean, effectiveThreshold, 1e-6);
    if (!anyColor) {
        if (outColorSkipped) *outColorSkipped = true;
        return out;
    }

    auto evalSubRect = [&](const cv::Rect& outRange) -> ExactMatch {
        ExactMatch sub;
        const cv::Rect inRect(outRange.x, outRange.y, outRange.width + tw - 1, outRange.height + th - 1);
        const cv::Mat colorCrop = screenRgba(inRect);
        const cv::Mat grayCrop = screenGray(inRect);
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
        double mx = 0.0;
        cv::Point loc;
        cv::minMaxLoc(res, nullptr, &mx, nullptr, &loc);
        if (!std::isfinite(mx) || (!cond.isFlat && mx <= minimumConfidence)) return sub;
        if (smartautoclicker::exp::isColorMatch(
                colorCrop, cv::Rect(loc, cond.gray.size()), cond.hsvMean, effectiveThreshold)) {
            sub.found = true;
            sub.x = outRange.x + loc.x;
            sub.y = outRange.y + loc.y;
            sub.score = cond.isFlat ? 1.0 : mx;
            return sub;
        }
        const cv::Mat hsvCrop = screenHsv(inRect);
        const auto search = smartautoclicker::findBestColorValidCandidate(
                hsvCrop.ptr<uint8_t>(0), hsvCrop.step, hsvCrop.cols, hsvCrop.rows,
                tw, th, res.ptr<float>(0), res.step / sizeof(float), res.rows, res.cols,
                cond.hsvMean, effectiveThreshold, cond.isFlat, minimumConfidence);
        if (search.found) {
            sub.found = true;
            sub.x = outRange.x + search.bestX;
            sub.y = outRange.y + search.bestY;
            sub.score = cond.isFlat ? 1.0 : search.bestRank;
        }
        return sub;
    };

    const int outW = screenRgba.cols - tw + 1;
    const int outH = screenRgba.rows - th + 1;
    if (!useStripTiling || outH < 256) {
        return evalSubRect(cv::Rect(0, 0, outW, outH));
    }

    // 2x1 vertical strip tiling for better L2/L3 cache locality.
    const int mid = outH / 2;
    const ExactMatch top = evalSubRect(cv::Rect(0, 0, outW, mid));
    const ExactMatch bot = evalSubRect(cv::Rect(0, mid, outW, outH - mid));
    if (!top.found) return bot;
    if (!bot.found) return top;
    if (bot.score > top.score) return bot;
    return top;
}

ExactMatch runExactProdBaseline(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const ConditionSpec& cond
) {
    ExactMatch out;
    const int tw = cond.gray.cols;
    const int th = cond.gray.rows;
    const int effectiveThreshold = std::max(cond.threshold, 1);
    const double minimumConfidence = (100.0 - effectiveThreshold) / 100.0;
    cv::Mat res;
    cv::matchTemplate(
            cond.isFlat ? screenRgba : screenGray,
            cond.isFlat ? cond.rgba : cond.gray,
            res,
            cond.isFlat ? cv::TM_SQDIFF : cv::TM_CCOEFF_NORMED);
    if (cond.isFlat) {
        const double maxError = 255.0 * 255.0 * cond.rgba.total() * cond.rgba.channels();
        res.convertTo(res, CV_32F, -1.0 / maxError, 1.0);
    }
    double mx = 0.0;
    cv::Point loc;
    cv::minMaxLoc(res, nullptr, &mx, nullptr, &loc);
    if (!std::isfinite(mx) || (!cond.isFlat && mx <= minimumConfidence)) return out;
    if (smartautoclicker::exp::isColorMatch(
            screenRgba, cv::Rect(loc, cond.gray.size()), cond.hsvMean, effectiveThreshold)) {
        out.found = true;
        out.x = loc.x;
        out.y = loc.y;
        out.score = cond.isFlat ? 1.0 : mx;
        return out;
    }
    cv::Mat rowRgb;
    const auto search = smartautoclicker::findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                cv::cvtColor(screenRgba.row(y), rowRgb, cv::COLOR_RGBA2RGB);
                cv::Mat dstHsv(1, screenRgba.cols, CV_8UC3, dst);
                cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
            },
            screenRgba.cols, screenRgba.rows, tw, th,
            res.ptr<float>(0), res.step / sizeof(float), res.rows, res.cols,
            cond.hsvMean, effectiveThreshold, cond.isFlat, minimumConfidence);
    if (search.found) {
        out.found = true;
        out.x = search.bestX;
        out.y = search.bestY;
        out.score = cond.isFlat ? 1.0 : search.bestRank;
    }
    return out;
}

bool sameMatch(const ExactMatch& a, const ExactMatch& b) {
    return a.found == b.found && (!a.found || (a.x == b.x && a.y == b.y));
}

}  // namespace

int main() {
    constexpr int kW = 1080;
    constexpr int kH = 2400;
    const cv::Rect fullScreen(0, 0, kW, kH);

    // Suite B 100%-dirty scroll frame (f=10) verbatim from hard_exact_parity_bench.cpp
    const cv::Mat greenIcon = makeIcon(96, 96, cv::Scalar(40, 200, 80, 255), cv::Scalar(240, 255, 240, 255));
    const cv::Mat orangeDecoy = makeIcon(96, 96, cv::Scalar(220, 120, 40, 255), cv::Scalar(240, 255, 240, 255));
    const cv::Mat grayNeg = makeIcon(96, 96, cv::Scalar(120, 120, 125, 255), cv::Scalar(240, 255, 240, 255));
    const cv::Mat moving = makeIcon(80, 80, cv::Scalar(40, 120, 220, 255), cv::Scalar(255, 230, 80, 255));
    const cv::Mat tiny16 = makeIcon(16, 16, cv::Scalar(220, 200, 40, 255), cv::Scalar(20, 20, 20, 255), 1);
    const cv::Mat flatSolid(48, 48, CV_8UC4, cv::Scalar(220, 60, 180, 255));
    const cv::Mat absentRed = makeIcon(88, 88, cv::Scalar(200, 40, 60, 255), cv::Scalar(255, 255, 255, 255));

    const std::vector<ConditionSpec> conds = {
            makeCond("H0_green_vs_12_decoys", greenIcon, 10, fullScreen),
            makeCond("H1_gray_wrong_hue", grayNeg, 10, fullScreen),
            makeCond("H2_threshold_edge_1", greenIcon, 1, fullScreen),
            makeCond("H3_tiny_16x16", tiny16, 10, fullScreen),
            makeCond("H4_flat_solid_sqdiff", flatSolid, 10, fullScreen, /*isFlat=*/true),
            makeCond("H5_absent_distinct", absentRed, 10, fullScreen),
            makeCond("H6_moving_target", moving, 10, fullScreen),
    };

    cv::Mat screen = makeSyntheticScreen(kW, kH, cv::Scalar(48, 52, 66, 255));
    for (int r = 0; r < 4; ++r) {
        for (int c = 0; c < 3; ++c) {
            blit(screen, orangeDecoy, 80 + c * 340, 180 + r * 520);
        }
    }
    blit(screen, tiny16, 980, 60);
    blit(screen, flatSolid, 60, 2260);
    blit(screen, moving, 200 + (10 * 13) % 400, 700 + (10 * 11) % 300);

    cv::Mat screenGray;
    cv::cvtColor(screen, screenGray, cv::COLOR_RGBA2GRAY);

    // 1. Exact production baseline (sequential, 1 thread)
    std::vector<ExactMatch> baseRes(conds.size());
    const auto t0 = Clock::now();
    for (size_t i = 0; i < conds.size(); ++i) {
        baseRes[i] = runExactProdBaseline(screen, screenGray, conds[i]);
    }
    const double baseMs = msSince(t0);

    // 2. Shared screenHsv + exact Color-First pre-pass (sequential)
    int skips2 = 0;
    std::vector<ExactMatch> res2(conds.size());
    const auto t1 = Clock::now();
    cv::Mat rgbTmp, screenHsv;
    cv::cvtColor(screen, rgbTmp, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgbTmp, screenHsv, cv::COLOR_RGB2HSV);
    for (size_t i = 0; i < conds.size(); ++i) {
        bool sk = false;
        res2[i] = runExactSingleWithSharedHsv(screen, screenGray, screenHsv, conds[i], false, &sk);
        if (sk) ++skips2;
    }
    const double sharedHsvSeqMs = msSince(t1);

    // 3. Shared screenHsv + 2x1 strip tiling + parallel conditions (std::async)
    std::vector<ExactMatch> res3(conds.size());
    std::vector<int> skips3(conds.size(), 0);
    const auto t2 = Clock::now();
    cv::Mat rgbTmp3, screenHsv3;
    cv::cvtColor(screen, rgbTmp3, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgbTmp3, screenHsv3, cv::COLOR_RGB2HSV);
    {
        std::vector<std::future<ExactMatch>> futs;
        futs.reserve(conds.size());
        for (size_t i = 0; i < conds.size(); ++i) {
            futs.push_back(std::async(std::launch::async, [&, i]() {
                bool sk = false;
                const ExactMatch m = runExactSingleWithSharedHsv(
                        screen, screenGray, screenHsv3, conds[i], /*useStripTiling=*/true, &sk);
                skips3[i] = sk ? 1 : 0;
                return m;
            }));
        }
        for (size_t i = 0; i < conds.size(); ++i) res3[i] = futs[i].get();
    }
    const double parallelMs = msSince(t2);

    // 4. Bounded-budget precomputed CCS DFT spectra (shared screen DFT + integral2)
    // Precompute spectra once (measures memory budget + warm 100%-dirty frame time)
    size_t spectrumBytes = 0;
    std::vector<cv::Mat> tplSpectra(conds.size());
    for (size_t i = 0; i < conds.size(); ++i) {
        if (conds[i].isFlat) continue;
        cv::Mat padded = cv::Mat::zeros(kH, kW, CV_32F);
        cv::Mat tplF;
        conds[i].gray.convertTo(tplF, CV_32F);
        tplF -= cv::mean(tplF)[0];
        tplF.copyTo(padded(cv::Rect(0, 0, conds[i].gray.cols, conds[i].gray.rows)));
        cv::dft(padded, tplSpectra[i], 0);
        spectrumBytes += tplSpectra[i].total() * tplSpectra[i].elemSize();
    }
    const auto t3 = Clock::now();
    cv::Mat screenF, screenDft, sumI, sumSqI;
    screenGray.convertTo(screenF, CV_32F);
    cv::dft(screenF, screenDft, 0);
    cv::integral(screenGray, sumI, sumSqI, CV_32S, CV_64F);
    for (size_t i = 0; i < conds.size(); ++i) {
        if (conds[i].isFlat) continue;
        cv::Mat prod, inv;
        cv::mulSpectrums(screenDft, tplSpectra[i], prod, 0, /*conjB=*/true);
        cv::dft(prod, inv, cv::DFT_INVERSE | cv::DFT_REAL_OUTPUT | cv::DFT_SCALE);
    }
    const double precompDftMs = msSince(t3);

    int mis2 = 0, mis3 = 0;
    for (size_t i = 0; i < conds.size(); ++i) {
        if (!sameMatch(baseRes[i], res2[i])) ++mis2;
        if (!sameMatch(baseRes[i], res3[i])) ++mis3;
    }

    int totalSkips3 = 0;
    for (int v : skips3) totalSkips3 += v;

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "=== 100%-Dirty Scroll Frame (Suite B f=10, OpenCV 4.13.0, 1080x2400, 7 conds) ===\n";
    std::cout << "Exact prod baseline (seq):             " << baseMs << " ms (1.00x)\n";
    std::cout << "Shared-HSV + Color-First (seq):        " << sharedHsvSeqMs << " ms ("
              << (baseMs / std::max(sharedHsvSeqMs, 0.001)) << "x, parity=" << (conds.size() - mis2)
              << "/" << conds.size() << ", skips=" << skips2 << "/7)\n";
    std::cout << "Shared-HSV + 2x1 strip + parallel:     " << parallelMs << " ms ("
              << (baseMs / std::max(parallelMs, 0.001)) << "x, parity=" << (conds.size() - mis3)
              << "/" << conds.size() << ", skips=" << totalSkips3 << "/7)\n";
    std::cout << "Precomp CCS DFT (6 non-flat, warm):    " << precompDftMs << " ms ("
              << (baseMs / std::max(precompDftMs, 0.001)) << "x, spectrumBudget="
              << (spectrumBytes / (1024.0 * 1024.0)) << " MiB)\n";
    return (mis2 == 0 && mis3 == 0) ? 0 : 1;
}
