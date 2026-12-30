#include "../../main/cpp/detector/matching/template/adaptive_shift_orbit_engine.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdio>
#include <vector>

using smartautoclicker::AdaptiveShiftOrbitEngine;
using smartautoclicker::AsHocMatchResult;
using smartautoclicker::AsHocMode;
using Clock = std::chrono::steady_clock;

namespace {

double elapsedMs(Clock::time_point a, Clock::time_point b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}

cv::Mat makeUiScreen(int w, int h, int seed) {
    cv::RNG rng(seed);
    cv::Mat img(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = img.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            int g = (y * 180) / h + (x * 40) / w;
            row[x * 4 + 0] = cv::saturate_cast<uchar>(30 + g / 2);
            row[x * 4 + 1] = cv::saturate_cast<uchar>(45 + g / 3);
            row[x * 4 + 2] = cv::saturate_cast<uchar>(70 + g / 4);
            row[x * 4 + 3] = 255;
        }
    }
    for (int i = 0; i < 120; ++i) {
        int bw = rng.uniform(48, 220);
        int bh = rng.uniform(48, 160);
        int bx = rng.uniform(0, w - bw);
        int by = rng.uniform(0, h - bh);
        cv::Scalar col(rng.uniform(20, 240), rng.uniform(20, 240), rng.uniform(20, 240), 255);
        cv::rectangle(img, cv::Rect(bx, by, bw, bh), col, -1);
        cv::circle(img, cv::Point(bx + bw / 2, by + bh / 2), std::min(bw, bh) / 4,
                   cv::Scalar(255 - col[0], 255 - col[1], 255 - col[2], 255), -1);
    }
    return img;
}

cv::Mat makeCleanIcon(int w, int h, int seed) {
    cv::RNG rng(seed);
    cv::Mat icon(h, w, CV_8UC4, cv::Scalar(rng.uniform(20, 80), rng.uniform(30, 110), rng.uniform(80, 160), 255));
    cv::rectangle(icon, cv::Rect(0, 0, w, h / 2),
                  cv::Scalar(rng.uniform(150, 245), rng.uniform(80, 180), rng.uniform(20, 80), 255), -1);
    cv::circle(icon, cv::Point(w / 2, h / 2), std::min(w, h) / 3,
               cv::Scalar(rng.uniform(180, 255), rng.uniform(180, 255), rng.uniform(30, 100), 255), -1);
    cv::rectangle(icon, cv::Rect(w / 3, h / 3, w / 3, h / 3),
                  cv::Scalar(rng.uniform(10, 60), rng.uniform(10, 60), rng.uniform(50, 120), 255), -1);
    cv::Mat g;
    cv::cvtColor(icon, g, cv::COLOR_RGBA2GRAY);
    return g;
}

cv::Mat makeNoisyIcon(int w, int h, int seed) {
    cv::RNG rng(seed);
    cv::Mat icon(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = icon.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            row[x * 4 + 0] = cv::saturate_cast<uchar>((x * 200) / w + rng.uniform(-12, 13));
            row[x * 4 + 1] = cv::saturate_cast<uchar>((y * 200) / h + rng.uniform(-12, 13));
            row[x * 4 + 2] = cv::saturate_cast<uchar>(180 - (x * 120) / w);
            row[x * 4 + 3] = 255;
        }
    }
    cv::circle(icon, cv::Point(w / 2, h / 2), std::min(w, h) / 3, cv::Scalar(245, 220, 40, 255), -1);
    cv::rectangle(icon, cv::Rect(4, 4, w - 8, h - 8), cv::Scalar(255, 255, 255, 255), 2);
    cv::Mat g;
    cv::cvtColor(icon, g, cv::COLOR_RGBA2GRAY);
    return g;
}

void runCase(
        const char* label,
        const std::vector<cv::Mat>& screens,
        const std::vector<cv::Mat>& tplsGray,
        int thresholdPct,
        AsHocMode mode) {
    const int nFrames = static_cast<int>(screens.size());

    std::vector<AdaptiveShiftOrbitEngine::CompiledTemplate> compiled;
    compiled.reserve(tplsGray.size());
    for (const auto& t : tplsGray) {
        compiled.push_back(AdaptiveShiftOrbitEngine::compileTemplate(t));
    }

    // Warmup OpenCV
    {
        cv::Mat g, res;
        cv::cvtColor(screens[0], g, cv::COLOR_RGBA2GRAY);
        cv::matchTemplate(g, tplsGray[0], res, cv::TM_CCOEFF_NORMED);
        double mv;
        cv::Point ml;
        cv::minMaxLoc(res, nullptr, &mv, nullptr, &ml);
    }

    // Matched Baseline: OpenCV 4.13.0 (RGBA->GRAY once per frame + matchTemplate + minMaxLoc per tpl; reusable buffers)
    cv::Mat cvGrayBuf, cvResBuf;
    auto t0 = Clock::now();
    for (int f = 0; f < nFrames; ++f) {
        cv::cvtColor(screens[f], cvGrayBuf, cv::COLOR_RGBA2GRAY);
        for (const auto& t : tplsGray) {
            cv::matchTemplate(cvGrayBuf, t, cvResBuf, cv::TM_CCOEFF_NORMED);
            double mv;
            cv::Point ml;
            cv::minMaxLoc(cvResBuf, nullptr, &mv, nullptr, &ml);
        }
    }
    auto t1 = Clock::now();
    const double cvMs = elapsedMs(t0, t1) / nFrames;

    // Warmup ASOHC
    AdaptiveShiftOrbitEngine::FrameData frame;
    AdaptiveShiftOrbitEngine::buildFrame(screens[0], 1, frame);
    AdaptiveShiftOrbitEngine::match(frame, compiled[0], thresholdPct, mode);

    // Timed ASOHC (including fallback to OpenCV whenever usedFallback is true!)
    uint64_t totalBlocks = 0, totalMacroSurv = 0, totalS1 = 0, totalExact = 0, totalFb = 0;
    double s1E = 0.0, spE = 0.0;
    t0 = Clock::now();
    for (int f = 0; f < nFrames; ++f) {
        AdaptiveShiftOrbitEngine::buildFrame(screens[f], static_cast<uint64_t>(f + 10), frame);
        cv::Mat fallbackGray;
        for (size_t i = 0; i < compiled.size(); ++i) {
            AsHocMatchResult r = AdaptiveShiftOrbitEngine::match(frame, compiled[i], thresholdPct, mode);
            totalBlocks += r.stats.macroBlocksTotal;
            totalMacroSurv += r.stats.macroSurvived;
            totalS1 += r.stats.s1GridChecks;
            totalExact += r.stats.exactChecks;
            s1E = r.stats.s1Energy;
            spE = r.stats.s1SplitEnergy;
            if (r.usedFallback) {
                totalFb++;
                if (fallbackGray.empty()) cv::cvtColor(screens[f], fallbackGray, cv::COLOR_RGBA2GRAY);
                cv::Mat res;
                cv::matchTemplate(fallbackGray, tplsGray[i], res, cv::TM_CCOEFF_NORMED);
                double mv;
                cv::Point ml;
                cv::minMaxLoc(res, nullptr, &mv, nullptr, &ml);
            }
        }
    }
    t1 = Clock::now();
    const double asMs = elapsedMs(t0, t1) / nFrames;

    std::printf("%-28s | CV=%7.2f | AS=%6.2f | %5.2fx | E=%.2f->%.2f | surv=%5.1f%% s1=%6llu ex=%6llu fb=%llu/%zu\n",
                label, cvMs, asMs, cvMs / asMs,
                s1E, spE,
                totalBlocks ? 100.0 * totalMacroSurv / totalBlocks : 0.0,
                static_cast<unsigned long long>(totalS1 / nFrames),
                static_cast<unsigned long long>(totalExact / nFrames),
                static_cast<unsigned long long>(totalFb),
                static_cast<size_t>(nFrames) * compiled.size());
}

} // namespace

int main() {
    cv::setNumThreads(1);
    std::printf("=== ASOHC Benchmark vs OpenCV %s (1080x1920 RGBA, 100%%-dirty, nt=1) ===\n", CV_VERSION);

    const int W = 1080, H = 1920;
    std::vector<cv::Mat> frames;
    for (int i = 0; i < 3; ++i) frames.push_back(makeUiScreen(W, H, 100 + i));

    // Clean UI icons (representative app/game icons)
    std::vector<cv::Mat> clean1 = {makeCleanIcon(64, 64, 501)};
    std::vector<cv::Mat> clean5, clean10, clean20;
    for (int i = 0; i < 5; ++i) clean5.push_back(makeCleanIcon(64 + (i % 3) * 16, 64 + (i % 2) * 16, 600 + i));
    for (int i = 0; i < 10; ++i) clean10.push_back(makeCleanIcon(56 + (i % 4) * 12, 56 + (i % 3) * 12, 700 + i));
    for (int i = 0; i < 20; ++i) clean20.push_back(makeCleanIcon(48 + (i % 5) * 12, 48 + (i % 4) * 12, 800 + i));

    // Moving HIT frames
    std::vector<cv::Mat> hitFrames;
    cv::Mat hitIcon = makeCleanIcon(64, 64, 901);
    cv::Mat hitIconRgba;
    cv::cvtColor(hitIcon, hitIconRgba, cv::COLOR_GRAY2RGBA);
    for (int i = 0; i < 3; ++i) {
        cv::Mat f = frames[i].clone();
        hitIconRgba.copyTo(f(cv::Rect(300 + i * 70, 900 + i * 90, 64, 64)));
        hitFrames.push_back(f);
    }

    // Noisy UI icon (harder case)
    std::vector<cv::Mat> noisy1 = {makeNoisyIcon(64, 64, 555)};

    // Pure white noise (adversarial worst case)
    std::vector<cv::Mat> noiseFrames;
    for (int i = 0; i < 2; ++i) {
        cv::Mat n(H, W, CV_8UC4);
        cv::RNG(9000 + i).fill(n, cv::RNG::UNIFORM, 0, 255);
        noiseFrames.push_back(n);
    }
    cv::Mat noiseTpl(64, 64, CV_8UC1);
    cv::RNG(9999).fill(noiseTpl, cv::RNG::UNIFORM, 0, 255);

    std::printf("\n--- ExactFull Mode (strict OpenCV 4.13.0 parity + miss-metadata fallback) ---\n");
    runCase("1-tpl 64x64 HIT (Exact)", hitFrames, {hitIcon}, 20, AsHocMode::ExactFull);
    runCase("1-tpl 64x64 MISS (Exact)", frames, clean1, 20, AsHocMode::ExactFull);
    runCase("5-tpl MISS (Exact)", frames, clean5, 20, AsHocMode::ExactFull);

    std::printf("\n--- DecisionOnly Mode (early-exit on hit, no miss-argmax fallback) ---\n");
    runCase("1-tpl 64x64 HIT (Dec)", hitFrames, {hitIcon}, 20, AsHocMode::DecisionOnly);
    runCase("1-tpl 64x64 MISS (Dec)", frames, clean1, 20, AsHocMode::DecisionOnly);
    runCase("5-tpl MISS (Dec)", frames, clean5, 20, AsHocMode::DecisionOnly);
    runCase("10-tpl MISS (Dec)", frames, clean10, 20, AsHocMode::DecisionOnly);
    runCase("20-tpl MISS (Dec)", frames, clean20, 20, AsHocMode::DecisionOnly);

    std::printf("\n--- Realistic Failure / Harder Cases ---\n");
    runCase("Noisy icon 64x64 (Dec)", frames, noisy1, 20, AsHocMode::DecisionOnly);
    runCase("Clean 1-tpl thr=50 (Dec)", frames, clean1, 50, AsHocMode::DecisionOnly);
    runCase("Pure noise 64x64 (Dec)", noiseFrames, {noiseTpl}, 20, AsHocMode::DecisionOnly);

    return 0;
}
