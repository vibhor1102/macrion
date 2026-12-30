#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <random>
#include <vector>

#include "../../main/cpp/detector/matching/template/pyramid_template_search.hpp"
#include "../../../../../common/display/src/main/cpp/tile_version_grid.hpp"

using macrion::display::exp::TileVersionGrid;
using namespace smartautoclicker::exp;

namespace {

enum class CondKind { IMAGE, COLOR };

struct CondSpec {
    const char* name;
    CondKind kind;
    cv::Rect roi;
    double minConfidence;
    int colorThreshold;
    bool shouldBeDetected;
    cv::Scalar targetColor;
    PyramidTemplateData tpl;
};

struct CondState {
    LastMatchAnchor anchor;
    bool hasCache = false;
    bool cachedDetected = false;
    uint64_t cachedAtGen = 0;
};

cv::Mat makeTexturedBackground(int w, int h, uint32_t seed) {
    cv::Mat bg(h, w, CV_8UC4);
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> dist(20, 120);
    for (int y = 0; y < h; ++y) {
        auto* row = bg.ptr<cv::Vec4b>(y);
        for (int x = 0; x < w; ++x) {
            const uint8_t n = static_cast<uint8_t>((dist(rng) + (x / 16) * 3 + (y / 32) * 2) & 0xFF);
            row[x] = cv::Vec4b(n, static_cast<uint8_t>(n / 2), static_cast<uint8_t>(80 + (n / 3)), 255);
        }
    }
    return bg;
}

cv::Mat makeIcon(int w, int h, cv::Scalar primaryColor, bool thinOnly = false, bool crossShape = false) {
    cv::Mat icon(h, w, CV_8UC4, cv::Scalar(30, 30, 35, 255));
    if (thinOnly) {
        cv::rectangle(icon, cv::Rect(1, 1, w - 2, h - 2), primaryColor, 1);
        cv::line(icon, cv::Point(1, h / 2), cv::Point(w - 2, h / 2), cv::Scalar(255, 255, 255, 255), 1);
        return icon;
    }
    if (crossShape) {
        cv::rectangle(icon, cv::Rect(w / 2 - w / 8, w / 8, w / 4, h - w / 4), primaryColor, cv::FILLED);
        cv::rectangle(icon, cv::Rect(w / 8, h / 2 - h / 8, w - w / 4, h / 4), primaryColor, cv::FILLED);
        return icon;
    }
    cv::circle(icon, cv::Point(w / 2, h / 2), w / 3, primaryColor, cv::FILLED);
    cv::rectangle(icon, cv::Rect(w / 6, h / 6, w / 3, h / 4), cv::Scalar(240, 240, 245, 255), cv::FILLED);
    cv::line(icon, cv::Point(0, 0), cv::Point(w - 1, h - 1), cv::Scalar(20, 20, 20, 255), 4);
    cv::circle(icon, cv::Point(w / 2, h / 2), w / 6, cv::Scalar(25, 25, 30, 255), 3);
    return icon;
}

bool evalColor(const cv::Mat& rgba, const cv::Rect& roi, const cv::Scalar& target, int threshold) {
    const cv::Scalar m = cv::mean(rgba(roi));
    const double diff = ((std::abs(m[0] - target[0]) +
                          std::abs(m[1] - target[1]) +
                          std::abs(m[2] - target[2])) / (3.0 * 255.0)) * 100.0;
    return diff <= static_cast<double>(threshold);
}

double percentile(std::vector<double> v, double p) {
    std::sort(v.begin(), v.end());
    const size_t idx = std::min(v.size() - 1, static_cast<size_t>(v.size() * p));
    return v[idx];
}

}  // namespace

int main() {
    constexpr int W = 1080, H = 2400, STRIDE = W * 4;
    constexpr int kFrames = 50;

    cv::Mat baseBg = makeTexturedBackground(W, H, 123);
    cv::Mat altBg = makeTexturedBackground(W, H, 456);
    cv::Mat iconC0 = makeIcon(96, 96, cv::Scalar(220, 60, 40, 255), false, /*crossShape=*/true);
    cv::Mat iconC1 = makeIcon(80, 80, cv::Scalar(60, 180, 220, 255));
    cv::Mat iconC2 = makeIcon(96, 96, cv::Scalar(240, 200, 40, 255));
    cv::Mat iconC3 = makeIcon(96, 96, cv::Scalar(220, 40, 180, 255));
    cv::Mat decoyC3 = makeIcon(96, 96, cv::Scalar(40, 220, 180, 255));
    cv::Mat iconC5 = makeIcon(24, 24, cv::Scalar(255, 120, 40, 255), true);

    std::vector<CondSpec> conds = {
        {"C0 stationary HUD", CondKind::IMAGE, cv::Rect(0, 0, W, H), 0.85, 12, true, {}, preparePyramidTemplate(iconC0)},
        {"C1 drifting target", CondKind::IMAGE, cv::Rect(40, 900, 400, 600), 0.85, 12, true, {}, preparePyramidTemplate(iconC1)},
        {"C2 negative popup", CondKind::IMAGE, cv::Rect(0, 0, W, H), 0.85, 12, false, {}, preparePyramidTemplate(iconC2)},
        {"C3 color decoy", CondKind::IMAGE, cv::Rect(0, 0, W, H), 0.85, 10, true, {}, preparePyramidTemplate(iconC3)},
        {"C4 status color", CondKind::COLOR, cv::Rect(800, 40, 120, 120), 0.0, 10, true, cv::Scalar(40, 180, 80), {}},
        {"C5 tiny 24x24", CondKind::IMAGE, cv::Rect(600, 1500, 300, 300), 0.85, 12, true, {}, preparePyramidTemplate(iconC5)},
    };

    // Build 50-frame realistic scripted stream
    std::vector<cv::Mat> frames;
    frames.reserve(kFrames);
    for (int f = 0; f < kFrames; ++f) {
        cv::Mat frame = (f >= 45) ? altBg.clone() : baseBg.clone();
        // Unrelated clock/HUD tick in top-left every frame
        cv::rectangle(frame, cv::Rect(16, 16, 64, 48), cv::Scalar(f * 5 % 255, 40, 40, 255), cv::FILLED);
        // C0 stationary except frames 15..24 (hidden to trigger AND short-circuit gap!)
        if (!(f >= 15 && f <= 24)) iconC0.copyTo(frame(cv::Rect(100, 200, 96, 96)));
        // C1 drifts slightly on frames 25..34
        const int jitter = (f >= 25 && f <= 34) ? ((f - 25) % 4) * 3 : 0;
        iconC1.copyTo(frame(cv::Rect(140 + jitter, 1100 + jitter, 80, 80)));
        // C2 negative popup appears on frames 35..44
        if (f >= 35 && f <= 44) iconC2.copyTo(frame(cv::Rect(500, 800, 96, 96)));
        // C3 real icon + 3 wrong-color decoys
        iconC3.copyTo(frame(cv::Rect(760, 1900, 96, 96)));
        decoyC3.copyTo(frame(cv::Rect(120, 1900, 96, 96)));
        decoyC3.copyTo(frame(cv::Rect(360, 1900, 96, 96)));
        decoyC3.copyTo(frame(cv::Rect(560, 1900, 96, 96)));
        // C4 status color flips red only during AND short-circuit gap (frame 18..26) to prove skipped-frame correctness!
        const cv::Scalar c4Color = (f >= 18 && f <= 26) ? cv::Scalar(200, 40, 40, 255) : cv::Scalar(40, 180, 80, 255);
        cv::rectangle(frame, conds[4].roi, c4Color, cv::FILLED);
        // C5 tiny 24x24 stationary icon
        iconC5.copyTo(frame(cv::Rect(700, 1600, 24, 24)));
        frames.push_back(std::move(frame));
    }

    // --- Baseline: unconditional memcpy + full-res TemplateMatcher/ColorMatcher ---
    cv::Mat baseDst(H, W, CV_8UC4);
    std::vector<double> baseFrameMs;
    std::vector<std::vector<bool>> baseDecisions(kFrames, std::vector<bool>(conds.size(), false));
    size_t basePeakBytes = 0;

    for (int f = 0; f < kFrames; ++f) {
        const auto t0 = std::chrono::steady_clock::now();
        std::memcpy(baseDst.data, frames[f].data, static_cast<size_t>(STRIDE) * H);
        cv::Mat gray;
        cv::cvtColor(baseDst, gray, cv::COLOR_RGBA2GRAY);
        for (size_t i = 0; i < conds.size(); ++i) {
            const auto& c = conds[i];
            bool det = false;
            if (c.kind == CondKind::COLOR) {
                det = evalColor(baseDst, c.roi, c.targetColor, c.colorThreshold);
            } else {
                auto r = matchFullResBaseline(baseDst(c.roi), gray(c.roi), c.tpl, c.minConfidence, c.colorThreshold);
                det = r.found;
                basePeakBytes = std::max(basePeakBytes, r.resultMatrixBytes);
            }
            baseDecisions[f][i] = (det == c.shouldBeDetected);
        }
        baseFrameMs.push_back(std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - t0).count());
    }

    // --- Integrated Scheduler: TileVersionGrid + lazy gray/4x + anchor+pyramid ---
    cv::Mat intDst(H, W, CV_8UC4, cv::Scalar(0, 0, 0, 0));
    TileVersionGrid grid;
    grid.reset(W, H);
    std::vector<CondState> states(conds.size());
    std::vector<double> intFrameMs;
    size_t intPeakBytes = 0;
    int skippedClean = 0, s1a = 0, s1b = 0, s2 = 0, s3 = 0, colorRuns = 0, agreed = 0, totalChecks = 0;

    for (int f = 0; f < kFrames; ++f) {
        const uint64_t gen = static_cast<uint64_t>(f + 1);
        const auto t0 = std::chrono::steady_clock::now();
        grid.copyAndUpdateRowMajor(frames[f].data, STRIDE, intDst.data, STRIDE, gen);

        cv::Mat lazyGray, lazyGray4x;
        bool hasGray = false, hasGray4x = false;

        for (size_t i = 0; i < conds.size(); ++i) {
            const auto& c = conds[i];
            auto& st = states[i];
            bool det = false;
            int r_dbg_x = -1, r_dbg_y = -1, r_dbg_stage = 0;
            double r_dbg_score = 0.0;

            if (st.hasCache && grid.isRoiCleanSince(c.roi.x, c.roi.y, c.roi.width, c.roi.height, st.cachedAtGen)) {
                det = st.cachedDetected;
                ++skippedClean;
            } else if (c.kind == CondKind::COLOR) {
                det = evalColor(intDst, c.roi, c.targetColor, c.colorThreshold);
                st.cachedDetected = det;
                st.cachedAtGen = gen;
                st.hasCache = true;
                ++colorRuns;
            } else {
                if (!hasGray) {
                    cv::cvtColor(intDst, lazyGray, cv::COLOR_RGBA2GRAY);
                    hasGray = true;
                }
                if (!hasGray4x && c.tpl.has4x) {
                    cv::resize(lazyGray, lazyGray4x, cv::Size(lazyGray.cols / 4, lazyGray.rows / 4), 0.0, 0.0, cv::INTER_AREA);
                    hasGray4x = true;
                }
                cv::Mat roi4x;
                if (c.tpl.has4x && hasGray4x) {
                    const int x4 = c.roi.x / 4, y4 = c.roi.y / 4;
                    const int w4 = std::min(lazyGray4x.cols - x4, std::max(1, c.roi.width / 4));
                    const int h4 = std::min(lazyGray4x.rows - y4, std::max(1, c.roi.height / 4));
                    roi4x = lazyGray4x(cv::Rect(x4, y4, w4, h4));
                }
                auto r = matchAnchorAndPyramid(
                        intDst(c.roi), lazyGray(c.roi), roi4x, c.tpl, st.anchor,
                        c.minConfidence, c.colorThreshold, 16, 0.25, 8);
                det = r.found;
                r_dbg_x = r.x; r_dbg_y = r.y; r_dbg_stage = r.stageUsed; r_dbg_score = r.score;
                if (!det && !c.shouldBeDetected) st.anchor.valid = false;
                st.cachedDetected = det;
                st.cachedAtGen = gen;
                st.hasCache = true;
                intPeakBytes = std::max(intPeakBytes, r.resultMatrixBytes);
                if (r.stageUsed == 1) ++s1a;
                else if (r.stageUsed == 2) ++s1b;
                else if (r.stageUsed == 3) ++s2;
                else ++s3;
            }

            const bool fulfilled = (det == c.shouldBeDetected);
            ++totalChecks;
            if (fulfilled == baseDecisions[f][i]) {
                ++agreed;
            } else {
                std::printf("MISMATCH frame=%d cond=%s base=%d int=%d (intPos=%d,%d stage=%d score=%.3f)\n",
                        f, c.name, baseDecisions[f][i] ? 1 : 0, fulfilled ? 1 : 0,
                        r_dbg_x, r_dbg_y, r_dbg_stage, r_dbg_score);
            }
        }
        intFrameMs.push_back(std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - t0).count());
    }

    const double baseMed = percentile(baseFrameMs, 0.50);
    const double baseP95 = percentile(baseFrameMs, 0.95);
    const double intMed = percentile(intFrameMs, 0.50);
    const double intP95 = percentile(intFrameMs, 0.95);

    std::printf("Integrated Dirty-Tile + Anchor/Pyramid (1080x2400, 6 mixed conditions, %d frames):\n", kFrames);
    std::printf("  Decision parity: %d/%d (100%% required)\n", agreed, totalChecks);
    std::printf("  Baseline:   median=%7.3f ms | p95=%7.3f ms | peakMat=%zu KiB\n", baseMed, baseP95, basePeakBytes / 1024);
    std::printf("  Integrated: median=%7.3f ms | p95=%7.3f ms | peakMat=%zu KiB\n", intMed, intP95, intPeakBytes / 1024);
    std::printf("  Speedup:    median=%.1fx | p95=%.1fx | peakMat=%.1fx smaller\n",
                baseMed / intMed, baseP95 / intP95,
                intPeakBytes > 0 ? static_cast<double>(basePeakBytes) / intPeakBytes : 0.0);
    std::printf("  Stages: skippedClean=%d, s1aExact=%d, s1bLocal=%d, s2Pyramid=%d, s3FullRes=%d, color=%d\n",
                skippedClean, s1a, s1b, s2, s3, colorRuns);
    assert(agreed == totalChecks);
    return 0;
}
