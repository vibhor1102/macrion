/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <limits>
#include <random>
#include <vector>

#include "flat_sqdiff_search.hpp"
#include "hsv_window_search.hpp"

using namespace smartautoclicker;

namespace {

struct OcvResult {
    bool found = false;
    int bestX = 0;
    int bestY = 0;
    float bestRank = -std::numeric_limits<float>::infinity();
    size_t peakBytes = 0;
};

OcvResult runActualOpenCvFlatMatch(
        const cv::Mat& screenColor,
        const cv::Mat& condColor,
        const cv::Scalar& condHsvMean,
        int threshold
) {
    OcvResult out;
    const int effThreshold = std::max(threshold, 1);
    const cv::Size size = condColor.size();
    const int rankRows = screenColor.rows - condColor.rows + 1;
    const int rankCols = screenColor.cols - condColor.cols + 1;
    cv::Mat newResultsMat(rankRows, rankCols, CV_32F);
    out.peakBytes = newResultsMat.total() * newResultsMat.elemSize();

    cv::matchTemplate(screenColor, condColor, newResultsMat, cv::TM_SQDIFF);
    const double maxError = 255.0 * 255.0 * condColor.total() * condColor.channels();
    newResultsMat.convertTo(newResultsMat, CV_32F, -1.0 / maxError, 1.0);

    double highestRank = 0.0;
    cv::Point highestLoc;
    cv::minMaxLoc(newResultsMat, nullptr, &highestRank, nullptr, &highestLoc);
    if (std::isfinite(highestRank)) {
        const cv::Rect highestArea(highestLoc, size);
        cv::Mat roiRgb, roiHsv;
        cv::cvtColor(screenColor(highestArea), roiRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
        const cv::Scalar mean = cv::mean(roiHsv);
        if (computeHsvColorDiff({mean[0], mean[1], mean[2]},
                                {condHsvMean[0], condHsvMean[1], condHsvMean[2]}) <= effThreshold) {
            out.found = true;
            out.bestX = highestLoc.x;
            out.bestY = highestLoc.y;
            out.bestRank = static_cast<float>(highestRank);
            return out;
        }
    }

    cv::Mat rowRgb;
    const std::array<double, 3> condHsv = {condHsvMean[0], condHsvMean[1], condHsvMean[2]};
    const HsvWindowSearchResult search = findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                const cv::Mat srcRow = screenColor.row(y);
                cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                cv::Mat dstHsv(1, screenColor.cols, CV_8UC3, dst);
                cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
            },
            screenColor.cols,
            screenColor.rows,
            size.width,
            size.height,
            newResultsMat.ptr<float>(0),
            newResultsMat.step / sizeof(float),
            newResultsMat.rows,
            newResultsMat.cols,
            condHsv,
            effThreshold,
            true,
            (100.0 - effThreshold) / 100.0);
    out.peakBytes += search.bufferBytes;
    if (search.found) {
        out.found = true;
        out.bestX = search.bestX;
        out.bestY = search.bestY;
        out.bestRank = static_cast<float>(search.bestRank);
    }
    return out;
}

void verifyHsvBitExactAgainstOpenCv() {
    // Check 100,000+ RGB values including all gray/primary/boundary triples (full 16M takes ~0.5s with cvtColor row batching).
    constexpr int W = 4096;
    cv::Mat rgba(1, W, CV_8UC4);
    cv::Mat rgb(1, W, CV_8UC3);
    cv::Mat hsv(1, W, CV_8UC3);
    std::mt19937 rng(12345u);

    size_t mismatchH = 0, mismatchS = 0, mismatchV = 0;
    uint8_t maxDH = 0, maxDS = 0, maxDV = 0;
    int total = 0;

    for (int batch = 0; batch < 16; ++batch) {
        for (int x = 0; x < W; ++x) {
            uint8_t r, g, b;
            if (batch == 0 && x < 256) {
                r = g = b = static_cast<uint8_t>(x);
            } else if (batch == 0 && x < 512) {
                r = static_cast<uint8_t>(x - 256); g = 0; b = 255 - r;
            } else {
                r = static_cast<uint8_t>(rng() & 0xFF);
                g = static_cast<uint8_t>(rng() & 0xFF);
                b = static_cast<uint8_t>(rng() & 0xFF);
            }
            rgba.at<cv::Vec4b>(0, x) = cv::Vec4b(r, g, b, 255);
        }
        cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
        for (int x = 0; x < W; ++x) {
            const auto p = rgba.at<cv::Vec4b>(0, x);
            const auto ref = hsv.at<cv::Vec3b>(0, x);
            uint8_t h, s, v;
            rgbaPixelToHsvExact(p[0], p[1], p[2], h, s, v);
            if (h != ref[0]) { ++mismatchH; maxDH = std::max(maxDH, static_cast<uint8_t>(std::abs(int(h) - int(ref[0])))); }
            if (s != ref[1]) { ++mismatchS; maxDS = std::max(maxDS, static_cast<uint8_t>(std::abs(int(s) - int(ref[1])))); }
            if (v != ref[2]) { ++mismatchV; maxDV = std::max(maxDV, static_cast<uint8_t>(std::abs(int(v) - int(ref[2])))); }
            ++total;
        }
    }
    std::cout << "[HSV vs OpenCV " << cv::getVersionString() << "] checked=" << total
              << " mismatch(H=" << mismatchH << "/max=" << int(maxDH)
              << ", S=" << mismatchS << "/max=" << int(maxDS)
              << ", V=" << mismatchV << "/max=" << int(maxDV) << ")\n";
}

void verifyPairedParityAgainstOpenCv() {
    FlatSqdiffScratch scratch;
    std::mt19937 rng(20261229u);
    int exactMatches = 0;
    int coordOrFoundMismatches = 0;
    int rankFloatMismatches = 0;
    float maxRankDiff = 0.0f;

    const std::array<int, 5> thresholds = {0, 1, 5, 20, 60};
    for (int trial = 0; trial < 200; ++trial) {
        const int W = 8 + static_cast<int>(rng() % 80);
        const int H = 8 + static_cast<int>(rng() % 64);
        const int tw = 1 + static_cast<int>(rng() % std::min(W, 40));
        const int th = 1 + static_cast<int>(rng() % std::min(H, 40));

        cv::Mat screen(H, W, CV_8UC4);
        cv::randu(screen, cv::Scalar::all(0), cv::Scalar::all(256));
        const cv::Scalar c(rng() & 0xFF, rng() & 0xFF, rng() & 0xFF, rng() & 0xFF);
        const std::array<uint8_t, 4> cArr = {
            static_cast<uint8_t>(c[0]), static_cast<uint8_t>(c[1]),
            static_cast<uint8_t>(c[2]), static_cast<uint8_t>(c[3])};
        if ((rng() % 3) == 0) {
            const int ix = static_cast<int>(rng() % (W - tw + 1));
            const int iy = static_cast<int>(rng() % (H - th + 1));
            screen(cv::Rect(ix, iy, tw, th)).setTo(c);
        }
        cv::Mat cond(th, tw, CV_8UC4, c);
        cv::Mat condRgb, condHsv;
        cv::cvtColor(cond, condRgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(condRgb, condHsv, cv::COLOR_RGB2HSV);
        cv::Scalar hsvMean = cv::mean(condHsv);
        if ((rng() % 5) == 0) {
            // Force Phase-1 HSV reject -> Phase-2 exercise.
            hsvMean = cv::Scalar((int(hsvMean[0]) + 90) % 180, 255, 255);
        }
        const int thr = thresholds[rng() % thresholds.size()];

        const OcvResult ref = runActualOpenCvFlatMatch(screen, cond, hsvMean, thr);
        const FlatSqdiffSearchResult got = findBestFlatTemplateMatchWithHsvFn(
                screen.data,
                screen.step,
                screen.cols,
                screen.rows,
                tw,
                th,
                cArr,
                {hsvMean[0], hsvMean[1], hsvMean[2]},
                thr,
                scratch,
                [&](int x, int y, int w, int h) -> std::array<double, 3> {
                    cv::Mat roiRgb, roiHsv;
                    cv::cvtColor(screen(cv::Rect(x, y, w, h)), roiRgb, cv::COLOR_RGBA2RGB);
                    cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
                    const cv::Scalar m = cv::mean(roiHsv);
                    return {m[0], m[1], m[2]};
                });

        if (got.found != ref.found || (ref.found && (got.bestX != ref.bestX || got.bestY != ref.bestY))) {
            ++coordOrFoundMismatches;
            std::cerr << "MISMATCH trial=" << trial << " ref=(" << ref.found << "," << ref.bestX << "," << ref.bestY << "," << ref.bestRank
                      << ") got=(" << got.found << "," << got.bestX << "," << got.bestY << "," << got.bestRank << ")\n";
        } else if (ref.found && got.bestRank != ref.bestRank) {
            ++rankFloatMismatches;
            maxRankDiff = std::max(maxRankDiff, std::abs(got.bestRank - ref.bestRank));
        } else {
            ++exactMatches;
        }
    }
    std::cout << "[PARITY vs OpenCV " << cv::getVersionString() << "] 200 random trials: exact=" << exactMatches
              << " coord/found_mismatch=" << coordOrFoundMismatches
              << " rank_ulps_diff=" << rankFloatMismatches << " max_rank_diff=" << maxRankDiff << "\n";
}

double percentile(std::vector<double>& v, double p) {
    std::sort(v.begin(), v.end());
    return v[std::min(v.size() - 1, static_cast<size_t>(std::floor(p * (v.size() - 1))))];
}

void runPairedBenchmarks() {
    constexpr int W = 1080;
    constexpr int H = 2400;
    cv::Mat baseScreen(H, W, CV_8UC4);
    cv::randu(baseScreen, cv::Scalar::all(0), cv::Scalar::all(256));
    const cv::Scalar c(46, 175, 80, 255);
    const std::array<uint8_t, 4> cArr = {46, 175, 80, 255};
    cv::Mat cond1(1, 1, CV_8UC4, c), condRgb, condHsv;
    cv::cvtColor(cond1, condRgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(condRgb, condHsv, cv::COLOR_RGB2HSV);
    const cv::Scalar hsvMean = cv::mean(condHsv);

    FlatSqdiffScratch scratch;

    struct Case {
        const char* name;
        int tw;
        int th;
        int mode; // 0 = hit@90%, 1 = full miss, 2 = phase2 reject->hit
        int iters;
    };
    const std::vector<Case> cases = {
        {"8x8_hit90", 8, 8, 0, 10},
        {"32x32_hit90", 32, 32, 0, 10},
        {"64x64_hit90", 64, 64, 0, 10},
        {"200x200_hit90", 200, 200, 0, 10},
        {"64x64_miss", 64, 64, 1, 8},
        {"64x64_phase2", 64, 64, 2, 8},
    };

    std::cout << "\n=== 1080x2400 Paired Benchmark vs ACTUAL OpenCV " << cv::getVersionString() << " (All-Dirty) ===\n";
    std::cout << std::left << std::setw(16) << "Case"
              << std::right << std::setw(11) << "OCV p50"
              << std::setw(11) << "OCV p95"
              << std::setw(11) << "New p50"
              << std::setw(11) << "New p95"
              << std::setw(10) << "Speedup"
              << std::setw(10) << "New KB"
              << std::setw(10) << "OCV MB"
              << "  Match\n";

    for (const auto& tc : cases) {
        cv::Mat frame = baseScreen.clone();
        cv::Mat cond(tc.th, tc.tw, CV_8UC4, c);
        cv::Scalar targetHsv = hsvMean;
        if (tc.mode == 0) {
            frame(cv::Rect(W / 2 - tc.tw / 2, static_cast<int>(H * 0.9) - tc.th, tc.tw, tc.th)).setTo(c);
        } else if (tc.mode == 2) {
            frame(cv::Rect(0, 0, tc.tw, tc.th)).setTo(c);
            const cv::Scalar red(255, 0, 0, 255);
            cv::Mat r1(1, 1, CV_8UC4, red), rRgb, rHsv;
            cv::cvtColor(r1, rRgb, cv::COLOR_RGBA2RGB);
            cv::cvtColor(rRgb, rHsv, cv::COLOR_RGB2HSV);
            targetHsv = cv::mean(rHsv);
            frame(cv::Rect(W / 2 - tc.tw / 2, static_cast<int>(H * 0.9) - tc.th, tc.tw, tc.th)).setTo(red);
        }

        // Warmup
        (void)runActualOpenCvFlatMatch(frame, cond, targetHsv, 5);
        (void)findBestFlatTemplateMatch(frame.data, frame.step, W, H, tc.tw, tc.th, cArr,
                                        {targetHsv[0], targetHsv[1], targetHsv[2]}, 5, scratch);

        std::vector<double> ocvMs, newMs;
        OcvResult lastRef;
        FlatSqdiffSearchResult lastGot;
        for (int i = 0; i < tc.iters; ++i) {
            frame.at<cv::Vec4b>(H - 1, W - 1)[0] ^= 1;
            const auto t0 = std::chrono::steady_clock::now();
            lastRef = runActualOpenCvFlatMatch(frame, cond, targetHsv, 5);
            const auto t1 = std::chrono::steady_clock::now();
            ocvMs.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());

            const auto t2 = std::chrono::steady_clock::now();
            lastGot = findBestFlatTemplateMatch(frame.data, frame.step, W, H, tc.tw, tc.th, cArr,
                                                {targetHsv[0], targetHsv[1], targetHsv[2]}, 5, scratch);
            const auto t3 = std::chrono::steady_clock::now();
            newMs.push_back(std::chrono::duration<double, std::milli>(t3 - t2).count());
        }

        const bool parityOk = (lastGot.found == lastRef.found) &&
                              (!lastRef.found || (lastGot.bestX == lastRef.bestX && lastGot.bestY == lastRef.bestY));
        const double ocvP50 = percentile(ocvMs, 0.50);
        const double ocvP95 = percentile(ocvMs, 0.95);
        const double newP50 = percentile(newMs, 0.50);
        const double newP95 = percentile(newMs, 0.95);
        std::cout << std::left << std::setw(16) << tc.name
                  << std::right << std::fixed << std::setprecision(2)
                  << std::setw(11) << ocvP50
                  << std::setw(11) << ocvP95
                  << std::setw(11) << newP50
                  << std::setw(11) << newP95
                  << std::setw(9) << (ocvP50 / newP50) << "x"
                  << std::setw(10) << (static_cast<double>(lastGot.scratchBytes) / 1024.0)
                  << std::setw(10) << (static_cast<double>(lastRef.peakBytes) / (1024.0 * 1024.0))
                  << "  " << (parityOk ? "EXACT" : "DIFF") << "\n";
    }
}

} // namespace

int main() {
    verifyHsvBitExactAgainstOpenCv();
    verifyPairedParityAgainstOpenCv();
    runPairedBenchmarks();
    return 0;
}
