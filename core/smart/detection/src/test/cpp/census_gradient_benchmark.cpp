#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <numeric>
#include <random>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/template/census_gradient_matcher.hpp"

using namespace smartautoclicker;
using namespace smartautoclicker::census_detail;

namespace {

double percentile(std::vector<double> v, double p) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    const size_t idx = std::min(v.size() - 1, static_cast<size_t>(p * static_cast<double>(v.size() - 1)));
    return v[idx];
}

cv::Mat applyGamma(const cv::Mat& src, double gamma) {
    cv::Mat lut(1, 256, CV_8U);
    uint8_t* p = lut.ptr<uint8_t>();
    for (int i = 0; i < 256; ++i) {
        p[i] = static_cast<uint8_t>(std::clamp(std::pow(i / 255.0, gamma) * 255.0 + 0.5, 0.0, 255.0));
    }
    cv::Mat out;
    cv::LUT(src, lut, out);
    return out;
}

cv::Mat applyBrightness(const cv::Mat& src, double beta) {
    cv::Mat out;
    src.convertTo(out, -1, 1.0, beta);
    return out;
}

cv::Mat applyTint(const cv::Mat& src, double bScale, double gScale, double rScale) {
    cv::Mat out = src.clone();
    const int ch = out.channels();
    for (int y = 0; y < out.rows; ++y) {
        uint8_t* row = out.ptr<uint8_t>(y);
        for (int x = 0; x < out.cols; ++x) {
            uint8_t* px = row + x * ch;
            px[0] = static_cast<uint8_t>(std::clamp(px[0] * bScale, 0.0, 255.0));
            px[1] = static_cast<uint8_t>(std::clamp(px[1] * gScale, 0.0, 255.0));
            px[2] = static_cast<uint8_t>(std::clamp(px[2] * rScale, 0.0, 255.0));
        }
    }
    return out;
}

cv::Mat applyOverlay(const cv::Mat& screen, cv::Rect targetRect, double fracW, double alpha, cv::Scalar color) {
    cv::Mat out = screen.clone();
    const int ow = std::max(1, static_cast<int>(targetRect.width * fracW));
    cv::Rect ov(targetRect.x, targetRect.y, ow, targetRect.height);
    ov &= cv::Rect(0, 0, out.cols, out.rows);
    cv::Mat roi = out(ov);
    cv::Mat overlay(roi.size(), roi.type(), color);
    cv::addWeighted(overlay, alpha, roi, 1.0 - alpha, 0.0, roi);
    return out;
}

cv::Mat applyPartialBgChange(const cv::Mat& screen, cv::Rect targetRect, int borderPx) {
    cv::Mat out = screen.clone();
    cv::Rect outer(targetRect.x - borderPx, targetRect.y - borderPx,
                   targetRect.width + 2 * borderPx, targetRect.height + 2 * borderPx);
    outer &= cv::Rect(0, 0, out.cols, out.rows);
    // Invert outer ring inside targetRect edges (borderPx wide)
    for (int y = targetRect.y; y < targetRect.y + targetRect.height; ++y) {
        for (int x = targetRect.x; x < targetRect.x + targetRect.width; ++x) {
            const bool isBorder = (x - targetRect.x < borderPx) || (targetRect.x + targetRect.width - 1 - x < borderPx)
                    || (y - targetRect.y < borderPx) || (targetRect.y + targetRect.height - 1 - y < borderPx);
            if (!isBorder) continue;
            uint8_t* px = out.ptr<uint8_t>(y) + x * out.channels();
            px[0] = static_cast<uint8_t>(255 - px[0]);
            px[1] = static_cast<uint8_t>(255 - px[1]);
            px[2] = static_cast<uint8_t>(255 - px[2]);
        }
    }
    return out;
}

cv::Mat applyNoise(const cv::Mat& screen, double sigma, uint32_t seed) {
    cv::Mat out = screen.clone();
    std::mt19937 rng(seed);
    std::normal_distribution<double> dist(0.0, sigma);
    const int ch = out.channels();
    for (int y = 0; y < out.rows; ++y) {
        uint8_t* row = out.ptr<uint8_t>(y);
        for (int x = 0; x < out.cols; ++x) {
            const int n = static_cast<int>(std::round(dist(rng)));
            uint8_t* px = row + x * ch;
            for (int c = 0; c < std::min(ch, 3); ++c) {
                px[c] = static_cast<uint8_t>(std::clamp(static_cast<int>(px[c]) + n, 0, 255));
            }
        }
    }
    return out;
}

cv::Mat makeMovedScene(const cv::Mat& bg, const cv::Mat& patch, int dstX, int dstY) {
    cv::Mat out = bg.clone();
    cv::Rect r(dstX, dstY, patch.cols, patch.rows);
    if ((r & cv::Rect(0, 0, out.cols, out.rows)) == r) {
        patch.copyTo(out(r));
    }
    return out;
}

struct OpenCvOut {
    bool matched = false;
    int x = 0, y = 0;
    double score = 0.0;
    double ms = 0.0;
};

OpenCvOut runOpenCv(const cv::Mat& screen, const cv::Mat& tmpl, int threshold, int numThreads) {
    cv::setNumThreads(numThreads);
    const auto t0 = std::chrono::steady_clock::now();
    cv::Mat sg, tg, res;
    if (screen.channels() == 4) cv::cvtColor(screen, sg, cv::COLOR_BGRA2GRAY);
    else if (screen.channels() == 3) cv::cvtColor(screen, sg, cv::COLOR_BGR2GRAY);
    else sg = screen;
    if (tmpl.channels() == 4) cv::cvtColor(tmpl, tg, cv::COLOR_BGRA2GRAY);
    else if (tmpl.channels() == 3) cv::cvtColor(tmpl, tg, cv::COLOR_BGR2GRAY);
    else tg = tmpl;
    cv::matchTemplate(sg, tg, res, cv::TM_CCOEFF_NORMED);
    double maxVal = 0.0;
    cv::Point maxLoc;
    cv::minMaxLoc(res, nullptr, &maxVal, nullptr, &maxLoc);
    const auto t1 = std::chrono::steady_clock::now();
    OpenCvOut out;
    out.matched = std::isfinite(maxVal) && maxVal > (100.0 - std::max(threshold, 1)) / 100.0;
    out.x = maxLoc.x;
    out.y = maxLoc.y;
    out.score = maxVal;
    out.ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
    return out;
}

void printScenario(
        const std::string& name,
        const cv::Mat& screen,
        const cv::Mat& tmpl,
        bool expectPresent,
        int expectX,
        int expectY,
        int threshold,
        const CensusConfig& cfg) {
    const OpenCvOut ocv = runOpenCv(screen, tmpl, threshold, 1);
    ScreenCensusPyramid pyr;
    pyr.build(1, screen.data, screen.cols, screen.rows, screen.step, screen.channels(), true, cfg.maxScreenCacheBytes);
    const PreparedCensusTemplate pt = prepareTemplate(tmpl.data, tmpl.cols, tmpl.rows, tmpl.step, tmpl.channels(), true, cfg);
    const CensusMatchResult cr = match(pyr, pt, screen.data, screen.step, screen.channels(), true,
                                       0, 0, screen.cols, screen.rows, threshold, cfg);

    const int ocvErr = expectPresent ? std::max(std::abs(ocv.x - expectX), std::abs(ocv.y - expectY)) : 0;
    const int cenErr = expectPresent && cr.matched ? std::max(std::abs(cr.x - expectX), std::abs(cr.y - expectY)) : -1;

    std::cout << std::left << std::setw(34) << name
              << " | OCV:" << (ocv.matched ? "HIT " : "MISS") << " " << std::fixed << std::setprecision(3) << ocv.score
              << " err=" << std::setw(3) << ocvErr
              << " | CEN:" << (cr.fellBack ? "FB(" + std::string(censusFallbackReasonName(cr.fallbackReason)) + ")"
                                           : (cr.matched ? "HIT " : "MISS"))
              << " " << std::setprecision(3) << cr.confidence
              << " (" << cr.x << "," << cr.y << ") err=" << std::setw(3) << cenErr
              << " c=" << cr.coarsePositionsChecked << "->" << cr.coarseCandidatesPassed
              << " m=" << cr.midPositionsChecked
              << " f=" << cr.finePositionsChecked
              << "\n";
}

} // namespace

int main() {
    CensusConfig cfg;
    cfg.enabled = true;

    const cv::Mat screen1 = cv::imread("core/smart/detection/src/androidTest/res/raw/screen_1.png", cv::IMREAD_UNCHANGED);
    const cv::Mat cond1 = cv::imread("core/smart/detection/src/androidTest/res/raw/condition_1.png", cv::IMREAD_UNCHANGED);
    const cv::Mat cond1Gray = cv::imread("core/smart/detection/src/androidTest/res/raw/condition_1_grayscale.png", cv::IMREAD_UNCHANGED);
    const cv::Mat hud = cv::imread("core/smart/detection/src/androidTest/assets/fixtures/02_numbers_formats_hud.png", cv::IMREAD_COLOR);
    const cv::Mat fonts = cv::imread("core/smart/detection/src/androidTest/assets/fixtures/01_sizes_weights_fonts.png", cv::IMREAD_COLOR);
    const cv::Mat contrast = cv::imread("core/smart/detection/src/androidTest/assets/fixtures/03_contrast_colors_backgrounds.png", cv::IMREAD_COLOR);
    const cv::Mat effects = cv::imread("core/smart/detection/src/androidTest/assets/fixtures/04_outlines_shadows_effects.png", cv::IMREAD_COLOR);

    if (screen1.empty() || cond1.empty() || cond1Gray.empty() || hud.empty() ||
        fonts.empty() || contrast.empty() || effects.empty()) {
        std::cerr << "Failed to load repo fixtures.\n";
        return 1;
    }

    const cv::Rect trueLoc1(573, 1600, cond1.cols, cond1.rows);
    const cv::Rect hudCropRect(180, 380, 128, 96);
    const cv::Mat hudCrop = hud(hudCropRect).clone();

    std::cout << "=== ACCURACY & ROBUSTNESS SUITE (threshold=20) ===\n";
    printScenario("repo: screen_1 / condition_1", screen1, cond1, true, 573, 1600, 20, cfg);
    printScenario("repo: screen_1 / cond_1_gray*", screen1, cond1Gray, false, 0, 0, 20, cfg);
    printScenario("repo: hud / 128x96 crop", hud, hudCrop, true, 180, 380, 20, cfg);

    // Held-out transforms on screen_1
    printScenario("xfm: brightness +50", applyBrightness(screen1, 50), cond1, true, 573, 1600, 20, cfg);
    printScenario("xfm: brightness -50", applyBrightness(screen1, -50), cond1, true, 573, 1600, 20, cfg);
    printScenario("xfm: gamma 0.5 (bright)", applyGamma(screen1, 0.5), cond1, true, 573, 1600, 20, cfg);
    printScenario("xfm: gamma 2.2 (dark)", applyGamma(screen1, 2.2), cond1, true, 573, 1600, 20, cfg);
    printScenario("xfm: warm tint (night light)", applyTint(screen1, 0.55, 0.85, 1.0), cond1, true, 573, 1600, 20, cfg);
    printScenario("xfm: cool tint (blue wash)", applyTint(screen1, 1.0, 0.85, 0.55), cond1, true, 573, 1600, 20, cfg);
    printScenario("xfm: overlay 20%w @ 50%a", applyOverlay(screen1, trueLoc1, 0.20, 0.5, cv::Scalar(255, 255, 255, 255)), cond1, true, 573, 1600, 25, cfg);
    printScenario("xfm: overlay 35%w @ 60%a", applyOverlay(screen1, trueLoc1, 0.35, 0.6, cv::Scalar(255, 200, 100, 255)), cond1, true, 573, 1600, 30, cfg);
    printScenario("xfm: partial bg border 10px", applyPartialBgChange(screen1, trueLoc1, 10), cond1, true, 573, 1600, 25, cfg);
    printScenario("xfm: sensor noise sigma=12", applyNoise(screen1, 12.0, 42), cond1, true, 573, 1600, 25, cfg);

    // Moving scene (all sub-4px phase offsets!)
    std::cout << "\n=== MOVING SCENE / PHASE ALIGNMENT ===\n";
    for (int dx = 0; dx < 4; ++dx) {
        for (int dy = 0; dy < 4; ++dy) {
            const int tx = 200 + dx;
            const int ty = 800 + dy;
            cv::Mat moved = makeMovedScene(fonts, hudCrop, tx, ty);
            // Convert to 3ch matching hudCrop
            printScenario("move dx=" + std::to_string(dx) + " dy=" + std::to_string(dy),
                          moved, hudCrop, true, tx, ty, 20, cfg);
        }
    }

    // Hard distractors & fallbacks
    std::cout << "\n=== DISTRACTORS & FALLBACKS ===\n";
    cv::Mat wrongCrop = hud(cv::Rect(600, 1200, 128, 96)).clone();
    printScenario("dist: wrong crop on screen_1", screen1, wrongCrop, false, 0, 0, 20, cfg);
    cv::Mat invertedCond;
    cv::bitwise_not(cond1, invertedCond);
    printScenario("dist: inverted contrast cond_1", screen1, invertedCond, false, 0, 0, 20, cfg);
    cv::Mat flat(64, 64, CV_8UC4, cv::Scalar(120, 120, 120, 255));
    printScenario("fb: flat solid template", screen1, flat, false, 0, 0, 20, cfg);
    cv::Mat tiny(12, 12, CV_8UC4, cv::Scalar(0, 0, 0, 255));
    cv::randu(tiny, 0, 255);
    printScenario("fb: tiny 12x12 template", screen1, tiny, false, 0, 0, 20, cfg);
    cv::Mat dupScene = makeMovedScene(makeMovedScene(fonts, hudCrop, 100, 300), hudCrop, 600, 1500);
    printScenario("dist: duplicated exact target", dupScene, hudCrop, true, 100, 300, 20, cfg);

    // Performance benchmark against OpenCV 4.13
    std::cout << "\n=== PERFORMANCE BENCHMARK (15 iterations, p50 / p95 ms; Census excludes cached prepareTemplate) ===\n";
    auto benchPair = [&](const std::string& label, const cv::Mat& scr, const cv::Mat& t) {
        std::vector<double> ocv1, ocv1Warm, ocv8, cenCold, cenWarm;
        ScreenCensusPyramid pyr;
        const PreparedCensusTemplate pt = prepareTemplate(t.data, t.cols, t.rows, t.step, t.channels(), true, cfg);
        cv::Mat scrGray, tGray, res;
        cv::cvtColor(scr, scrGray, scr.channels() == 4 ? cv::COLOR_BGRA2GRAY : cv::COLOR_BGR2GRAY);
        cv::cvtColor(t, tGray, t.channels() == 4 ? cv::COLOR_BGRA2GRAY : cv::COLOR_BGR2GRAY);
        // Warmup
        runOpenCv(scr, t, 20, 1);
        pyr.build(999, scr.data, scr.cols, scr.rows, scr.step, scr.channels(), true, cfg.maxScreenCacheBytes, cfg.minScreenGrad);
        match(pyr, pt, scr.data, scr.step, scr.channels(), true, 0, 0, scr.cols, scr.rows, 20, cfg);

        for (int i = 0; i < 15; ++i) {
            ocv1.push_back(runOpenCv(scr, t, 20, 1).ms);
            ocv8.push_back(runOpenCv(scr, t, 20, 8).ms);

            cv::setNumThreads(1);
            const auto tgw0 = std::chrono::steady_clock::now();
            cv::matchTemplate(scrGray, tGray, res, cv::TM_CCOEFF_NORMED);
            double maxVal; cv::Point maxLoc;
            cv::minMaxLoc(res, nullptr, &maxVal, nullptr, &maxLoc);
            const auto tgw1 = std::chrono::steady_clock::now();
            ocv1Warm.push_back(std::chrono::duration<double, std::milli>(tgw1 - tgw0).count());

            const auto tc0 = std::chrono::steady_clock::now();
            pyr.build(static_cast<uint64_t>(i + 1), scr.data, scr.cols, scr.rows, scr.step, scr.channels(), true, cfg.maxScreenCacheBytes, cfg.minScreenGrad);
            match(pyr, pt, scr.data, scr.step, scr.channels(), true, 0, 0, scr.cols, scr.rows, 20, cfg);
            const auto tc1 = std::chrono::steady_clock::now();
            cenCold.push_back(std::chrono::duration<double, std::milli>(tc1 - tc0).count());

            const auto tw0 = std::chrono::steady_clock::now();
            match(pyr, pt, scr.data, scr.step, scr.channels(), true, 0, 0, scr.cols, scr.rows, 20, cfg);
            const auto tw1 = std::chrono::steady_clock::now();
            cenWarm.push_back(std::chrono::duration<double, std::milli>(tw1 - tw0).count());
        }
        const double p50_1 = percentile(ocv1, 0.5), p95_1 = percentile(ocv1, 0.95);
        const double p50_1w = percentile(ocv1Warm, 0.5), p95_1w = percentile(ocv1Warm, 0.95);
        const double p50_8 = percentile(ocv8, 0.5), p95_8 = percentile(ocv8, 0.95);
        const double p50_c = percentile(cenCold, 0.5), p95_c = percentile(cenCold, 0.95);
        const double p50_w = percentile(cenWarm, 0.5), p95_w = percentile(cenWarm, 0.95);

        std::cout << label << "\n"
                  << "  OpenCV 4.13 (1 thr cold): p50=" << p50_1 << " ms  p95=" << p95_1 << " ms\n"
                  << "  OpenCV 4.13 (1 thr warm): p50=" << p50_1w << " ms  p95=" << p95_1w << " ms\n"
                  << "  OpenCV 4.13 (8 thr cold): p50=" << p50_8 << " ms  p95=" << p95_8 << " ms\n"
                  << "  Census cold (pyr+m):      p50=" << p50_c << " ms  p95=" << p95_c << " ms  (" << std::setprecision(1) << (p50_1 / p50_c) << "x vs 1t, " << (p50_8 / p50_c) << "x vs 8t)\n"
                  << "  Census warm (match):      p50=" << std::setprecision(3) << p50_w << " ms  p95=" << p95_w << " ms  (" << std::setprecision(1) << (p50_1w / p50_w) << "x vs 1t-warm)\n"
                  << "  Memory: pyramid=" << (pyr.byteSize / 1024) << " KiB, tmplDesc=" << pt.byteSize << " B\n";
    };

    benchPair("screen_1 (1344x2992) vs condition_1 (198x192)", screen1, cond1);
    benchPair("hud (1080x2400) vs 128x96 crop", hud, hudCrop);
    benchPair("contrast (1080x2400) vs 160x120 crop", contrast, contrast(cv::Rect(300, 900, 160, 120)).clone());
    benchPair("effects (1080x2400) vs 96x64 crop", effects, effects(cv::Rect(400, 600, 96, 64)).clone());

    // Multi-template amortized frame benchmark (8 templates per 1080x2400 frame)
    std::cout << "\n=== MULTI-TEMPLATE AMORTIZED FRAME (8 templates on hud 1080x2400) ===\n";
    const std::vector<cv::Rect> crops = {
        {100, 200, 128, 96}, {300, 400, 128, 96}, {500, 600, 128, 96}, {700, 800, 128, 96},
        {150, 1100, 128, 96}, {450, 1300, 128, 96}, {250, 1600, 128, 96}, {650, 1900, 128, 96},
    };
    std::vector<cv::Mat> tmpls;
    std::vector<PreparedCensusTemplate> ptmpls;
    for (const auto& r : crops) {
        cv::Mat t = hud(r).clone();
        ptmpls.push_back(prepareTemplate(t.data, t.cols, t.rows, t.step, t.channels(), true, cfg));
        tmpls.push_back(std::move(t));
    }
    std::vector<double> multiOcv1, multiOcv8, multiCen;
    ScreenCensusPyramid mpyr;
    // Warmup both OpenCV and Census
    mpyr.build(99, hud.data, hud.cols, hud.rows, hud.step, hud.channels(), true, cfg.maxScreenCacheBytes, cfg.minScreenGrad);
    match(mpyr, ptmpls[0], hud.data, hud.step, hud.channels(), true, 0, 0, hud.cols, hud.rows, 20, cfg);
    runOpenCv(hud, tmpls[0], 20, 1);

    for (int iter = 0; iter < 5; ++iter) {
        const auto runMultiOcv = [&](int threads) {
            const auto t0 = std::chrono::steady_clock::now();
            cv::setNumThreads(threads);
            cv::Mat sg;
            cv::cvtColor(hud, sg, cv::COLOR_BGR2GRAY);
            for (const auto& t : tmpls) {
                cv::Mat tg, res;
                cv::cvtColor(t, tg, cv::COLOR_BGR2GRAY);
                cv::matchTemplate(sg, tg, res, cv::TM_CCOEFF_NORMED);
                double maxVal; cv::Point maxLoc;
                cv::minMaxLoc(res, nullptr, &maxVal, nullptr, &maxLoc);
            }
            const auto t1 = std::chrono::steady_clock::now();
            return std::chrono::duration<double, std::milli>(t1 - t0).count();
        };
        multiOcv1.push_back(runMultiOcv(1));
        multiOcv8.push_back(runMultiOcv(8));

        const auto tc0 = std::chrono::steady_clock::now();
        mpyr.build(static_cast<uint64_t>(iter + 100), hud.data, hud.cols, hud.rows, hud.step, hud.channels(), true, cfg.maxScreenCacheBytes, cfg.minScreenGrad);
        for (const auto& pt : ptmpls) {
            match(mpyr, pt, hud.data, hud.step, hud.channels(), true, 0, 0, hud.cols, hud.rows, 20, cfg);
        }
        const auto tc1 = std::chrono::steady_clock::now();
        multiCen.push_back(std::chrono::duration<double, std::milli>(tc1 - tc0).count());
    }
    const double mo1 = percentile(multiOcv1, 0.5);
    const double mo8 = percentile(multiOcv8, 0.5);
    const double mc = percentile(multiCen, 0.5);
    std::cout << "  OpenCV 4.13 (1 thr, 8 tmpls): p50=" << mo1 << " ms\n"
              << "  OpenCV 4.13 (8 thr, 8 tmpls): p50=" << mo8 << " ms\n"
              << "  Census (1 pyr + 8 matches):   p50=" << mc << " ms  (" << std::setprecision(1) << (mo1 / mc) << "x vs 1t, " << (mo8 / mc) << "x vs 8t)\n";

    return 0;
}
