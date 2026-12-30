#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <random>
#include <sstream>
#include <string>
#include <vector>

#include "detector/images/condition_image.hpp"
#include "detector/images/screen_image.hpp"
#include "detector/matching/template/bounded_template_matcher.hpp"
#include "detector/matching/template/template_matcher.hpp"

using namespace smartautoclicker;

namespace {

struct ProcMemSnapshot {
    long vmHwmKb = -1;
    long vmRssKb = -1;
    long pssKb = -1;
    long privateDirtyKb = -1;
};

long parseKbField(const std::string& path, const std::string& key) {
    std::ifstream in(path);
    std::string line;
    while (std::getline(in, line)) {
        if (line.rfind(key, 0) == 0) {
            std::istringstream iss(line.substr(key.size()));
            long value = -1;
            iss >> value;
            return value;
        }
    }
    return -1;
}

ProcMemSnapshot readProcMem() {
    ProcMemSnapshot s;
    s.vmHwmKb = parseKbField("/proc/self/status", "VmHWM:");
    s.vmRssKb = parseKbField("/proc/self/status", "VmRSS:");
    s.pssKb = parseKbField("/proc/self/smaps_rollup", "Pss:");
    s.privateDirtyKb = parseKbField("/proc/self/smaps_rollup", "Private_Dirty:");
    return s;
}

cv::Mat makeTexturedScreen(int width, int height, uint32_t seed, size_t extraRowPaddingBytes = 0) {
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> dist(0, 255);
    const size_t rowBytes = static_cast<size_t>(width) * 4u;
    const size_t stride = rowBytes + extraRowPaddingBytes;
    static std::vector<uint8_t> backing;
    backing.assign(stride * static_cast<size_t>(height), 0xAB);

    for (int y = 0; y < height; ++y) {
        uint8_t* row = backing.data() + static_cast<size_t>(y) * stride;
        for (int x = 0; x < width; ++x) {
            const int gx = (x * 13 + y * 7) & 255;
            const int gy = (x * 3 + y * 19) & 255;
            row[x * 4 + 0] = static_cast<uint8_t>((gx + (dist(rng) & 31)) & 255);
            row[x * 4 + 1] = static_cast<uint8_t>((gy + (dist(rng) & 31)) & 255);
            row[x * 4 + 2] = static_cast<uint8_t>(((gx ^ gy) + (dist(rng) & 31)) & 255);
            row[x * 4 + 3] = 255;
        }
    }
    return cv::Mat(height, width, CV_8UC4, backing.data(), stride).clone();
}

cv::Mat makeStridedScreenView(int width, int height, uint32_t seed, size_t extraRowPaddingBytes, std::vector<uint8_t>& storage) {
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> dist(0, 255);
    const size_t stride = static_cast<size_t>(width) * 4u + extraRowPaddingBytes;
    storage.assign(stride * static_cast<size_t>(height), 0xCD);
    for (int y = 0; y < height; ++y) {
        uint8_t* row = storage.data() + static_cast<size_t>(y) * stride;
        for (int x = 0; x < width; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>(dist(rng));
            row[x * 4 + 1] = static_cast<uint8_t>(dist(rng));
            row[x * 4 + 2] = static_cast<uint8_t>(dist(rng));
            row[x * 4 + 3] = 255;
        }
    }
    return cv::Mat(height, width, CV_8UC4, storage.data(), stride);
}

cv::Mat makeUniformRgba(int w, int h, uint8_t r, uint8_t g, uint8_t b, uint8_t a = 255) {
    return cv::Mat(h, w, CV_8UC4, cv::Scalar(r, g, b, a));
}

cv::Mat makeSameLumaNonUniformRgba(int w, int h) {
    // Two distinct RGBA colors with identical grayscale luma under BT.601 integer rounding:
    // Verify stddev of gray == 0 while RGBA differs.
    cv::Mat m(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            if ((x + y) & 1) {
                m.at<cv::Vec4b>(y, x) = cv::Vec4b(100, 100, 100, 255);
            } else {
                // Find a distinct RGB with same gray or alpha difference (alpha doesn't affect RGBA2GRAY!).
                m.at<cv::Vec4b>(y, x) = cv::Vec4b(100, 100, 100, 128);
            }
        }
    }
    return m;
}

cv::Mat makeLowContrastTemplate(int w, int h, uint8_t base, uint32_t seed) {
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> d(-1, 1);
    cv::Mat m(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int v = std::clamp(static_cast<int>(base) + d(rng), 0, 255);
            m.at<cv::Vec4b>(y, x) = cv::Vec4b(static_cast<uint8_t>(v), static_cast<uint8_t>(v), static_cast<uint8_t>(v), 255);
        }
    }
    return m;
}

struct OracleCase {
    std::string name;
    cv::Mat screen;
    cv::Mat templ;
    cv::Rect roi;
    int threshold;
};

struct OracleStats {
    int total = 0;
    int detectedMismatch = 0;
    int coordMismatch = 0;
    int exactFallbackCount = 0;
    int uniformFastPathCount = 0;
    double maxRankDiff = 0.0;
    std::vector<std::string> mismatches;
};

void runOracleCase(const OracleCase& c, LowRamMatchMode mode, int stripRows, OracleStats& stats) {
    ScreenImage baseScreen;
    baseScreen.processNewData(std::make_unique<cv::Mat>(c.screen), "oracle");
    ConditionImage baseCond;
    baseCond.processNewData(std::make_unique<cv::Mat>(c.templ.clone()), c.templ.cols, c.templ.rows);

    TemplateMatcher baseMatcher;
    baseMatcher.setLowRamMatchMode(LowRamMatchMode::DISABLED);
    baseMatcher.matchTemplate(baseScreen, baseCond, c.roi, c.threshold);
    const TemplateMatchingResult* br = baseMatcher.getMatchingResults();

    ScreenImage testScreen;
    testScreen.setLowRamMode(true);
    testScreen.processNewData(std::make_unique<cv::Mat>(c.screen), "oracle");
    ConditionImage testCond;
    testCond.processNewData(std::make_unique<cv::Mat>(c.templ.clone()), c.templ.cols, c.templ.rows);

    TemplateMatcher testMatcher;
    testMatcher.setLowRamMatchMode(mode);
    testMatcher.setStripOutRows(stripRows);
    testMatcher.matchTemplate(testScreen, testCond, c.roi, c.threshold);
    const TemplateMatchingResult* tr = testMatcher.getMatchingResults();

    ++stats.total;
    if (testMatcher.getLastMatchUsedExactFallback()) ++stats.exactFallbackCount;
    if (testMatcher.getLastMatchUsedUniformFlatFastPath()) ++stats.uniformFastPathCount;

    const double diff = std::abs(br->getResultConfidence() - tr->getResultConfidence());
    if (std::isfinite(diff)) {
        stats.maxRankDiff = std::max(stats.maxRankDiff, diff);
    }
    const bool detEq = br->isDetected() == tr->isDetected();
    const bool locEq = br->getResultArea() == tr->getResultArea();
    if (!detEq) {
        ++stats.detectedMismatch;
        stats.mismatches.push_back(
                c.name + " [DET MISMATCH] base=(" + std::to_string(br->isDetected()) + "," +
                std::to_string(br->getResultArea().x) + "," + std::to_string(br->getResultArea().y) +
                "," + std::to_string(br->getResultConfidence()) + ") test=(" +
                std::to_string(tr->isDetected()) + "," + std::to_string(tr->getResultArea().x) + "," +
                std::to_string(tr->getResultArea().y) + "," + std::to_string(tr->getResultConfidence()) + ")");
    } else if (!locEq) {
        ++stats.coordMismatch;
        stats.mismatches.push_back(
                c.name + " [COORD MISMATCH] base=(" +
                std::to_string(br->getResultArea().x) + "," + std::to_string(br->getResultArea().y) +
                "," + std::to_string(br->getResultConfidence()) + ") test=(" +
                std::to_string(tr->getResultArea().x) + "," + std::to_string(tr->getResultArea().y) +
                "," + std::to_string(tr->getResultConfidence()) + ") diff=" + std::to_string(diff));
    }
}

int runDifferentialOracle() {
    cv::setNumThreads(1);
    std::vector<OracleCase> cases;

    // 1. Uniform flat templates (exact match, shifted color, HSV reject, hue wrap 0/180, multi-tie).
    {
        cv::Mat s = makeTexturedScreen(320, 480, 101);
        cv::Rect spot1(40, 62, 32, 32);
        cv::Rect spot2(180, 66, 32, 32);
        s(spot1).setTo(cv::Scalar(200, 50, 50, 255));
        s(spot2).setTo(cv::Scalar(200, 50, 50, 255));
        cases.push_back({"uniform_flat_exact_tie_across_strip", s.clone(), makeUniformRgba(32, 32, 200, 50, 50), {0, 0, 320, 480}, 5});
        cases.push_back({"uniform_flat_hsv_reject", s.clone(), makeUniformRgba(32, 32, 10, 240, 240), {0, 0, 320, 480}, 3});
        cases.push_back({"uniform_flat_hue_wrap_red", s.clone(), makeUniformRgba(32, 32, 205, 48, 52), {0, 0, 320, 480}, 10});
    }

    // 2. Same-luma non-uniform RGBA flat template (must NOT use uniform fast path).
    {
        cv::Mat s = makeTexturedScreen(240, 360, 202);
        cv::Mat tmpl = makeSameLumaNonUniformRgba(24, 24);
        tmpl.copyTo(s(cv::Rect(100, 63, 24, 24)));
        cases.push_back({"same_luma_nonuniform_rgba_match", s.clone(), tmpl.clone(), {0, 0, 240, 360}, 5});
        cases.push_back({"same_luma_nonuniform_rgba_nomatch", makeTexturedScreen(240, 360, 203), tmpl.clone(), {0, 0, 240, 360}, 2});
    }

    // 3. Adversarial shapes & strip boundary placements.
    const std::vector<cv::Size> shapes = {
        {1, 1}, {1, 17}, {17, 1}, {3, 5}, {16, 16}, {31, 33}, {64, 64}, {97, 113}, {320, 12}, {12, 480},
    };
    {
        cv::Mat s = makeTexturedScreen(320, 480, 303);
        for (size_t i = 0; i < shapes.size(); ++i) {
            const cv::Size sz = shapes[i];
            const int px = std::min(std::max(0, 17 * static_cast<int>(i + 1)), s.cols - sz.width);
            // Deliberately place near strip boundaries (y=63, 64, 65, 127, 128, last row).
            const int pyTargets[] = {0, 63, 64, 65, 127, 128, s.rows - sz.height};
            const int py = std::clamp(pyTargets[i % 7], 0, s.rows - sz.height);
            cv::Mat tmpl = s(cv::Rect(px, py, sz.width, sz.height)).clone();
            cases.push_back({
                "shape_" + std::to_string(sz.width) + "x" + std::to_string(sz.height),
                s.clone(), tmpl, {0, 0, s.cols, s.rows}, 5
            });
        }
    }

    // 4. Exact size match (tw == roi.width, th == roi.height).
    {
        cv::Mat s = makeTexturedScreen(200, 200, 404);
        cases.push_back({"exact_size_match", s.clone(), s.clone(), {0, 0, 200, 200}, 1});
    }

    // 5. Low-contrast template & near-tie regions.
    {
        cv::Mat s = makeTexturedScreen(300, 400, 505);
        cv::Mat lc = makeLowContrastTemplate(48, 48, 120, 506);
        lc.copyTo(s(cv::Rect(50, 62, 48, 48)));
        lc.copyTo(s(cv::Rect(180, 190, 48, 48)));
        cases.push_back({"low_contrast_exact_dup", s.clone(), lc.clone(), {0, 0, 300, 400}, 10});

        cv::Mat lcNoisy = lc.clone();
        lcNoisy.at<cv::Vec4b>(10, 10)[0] = std::min(255, lcNoisy.at<cv::Vec4b>(10, 10)[0] + 1);
        cases.push_back({"low_contrast_plus1_pixel", s.clone(), lcNoisy, {0, 0, 300, 400}, 10});

        cv::Mat sNear = s.clone();
        sNear(cv::Rect(180, 190, 48, 48)).at<cv::Vec4b>(0, 0)[0] += 2;
        cases.push_back({"low_contrast_near_tie_border", sNear, lc.clone(), {0, 0, 300, 400}, 15});
    }

    // 5b. Same-strip near-tie (normal contrast, two identical copies inside strip 0: y=4 and y=12).
    {
        cv::Mat s = makeTexturedScreen(320, 320, 520);
        cv::Mat tmpl = s(cv::Rect(40, 200, 40, 40)).clone();
        tmpl.copyTo(s(cv::Rect(20, 4, 40, 40)));
        tmpl.copyTo(s(cv::Rect(140, 12, 40, 40)));
        cases.push_back({"same_strip_normal_contrast_tie", s, tmpl, {0, 0, 320, 320}, 5});
    }

    // 5c. Strip-A has higher HSV-invalid peak + valid candidate; Strip-B has valid tie.
    {
        cv::Mat s = makeTexturedScreen(320, 320, 530);
        cv::Mat tmpl = s(cv::Rect(60, 220, 36, 36)).clone();
        // Put HSV-invalid gray-identical tinted copy at y=10 (strip 0) and exact valid copy at y=10 (strip 0) & y=140 (strip 2).
        tmpl.copyTo(s(cv::Rect(12, 10, 36, 36)));
        tmpl.copyTo(s(cv::Rect(200, 140, 36, 36)));
        cv::Mat tinted = s(cv::Rect(12, 10, 36, 36));
        for (int y = 0; y < tinted.rows; ++y) {
            for (int x = 0; x < tinted.cols; ++x) {
                auto& p = tinted.at<cv::Vec4b>(y, x);
                p[0] = std::min(255, p[0] + 90);
            }
        }
        cases.push_back({"cross_strip_hsv_invalid_peak_with_valid_tie", s, tmpl, {0, 0, 320, 320}, 10});
    }

    // 6. Threshold sweep with textured template where top match is tinted (HSV reject -> fallback scan).
    {
        cv::Mat s = makeTexturedScreen(320, 480, 606);
        cv::Mat tmpl = s(cv::Rect(80, 150, 48, 48)).clone();
        // Copy luminance-matching tinted copy at another strip that has higher correlation? Here put exact copy at y=300 too, tint y=150.
        tmpl.copyTo(s(cv::Rect(80, 300, 48, 48)));
        cv::Mat tinted = s(cv::Rect(80, 150, 48, 48));
        for (int y = 0; y < tinted.rows; ++y) {
            for (int x = 0; x < tinted.cols; ++x) {
                auto& p = tinted.at<cv::Vec4b>(y, x);
                p[0] = std::min(255, p[0] + 80);
            }
        }
        for (int th : {1, 5, 10, 20, 50, 99}) {
            cases.push_back({"hsv_fallback_th_" + std::to_string(th), s.clone(), tmpl.clone(), {0, 0, 320, 480}, th});
        }
    }

    // 7. Non-zero ROI & non-contiguous rowStride (extra 256 bytes per row).
    {
        std::vector<uint8_t> storage;
        cv::Mat strided = makeStridedScreenView(320, 480, 707, 256, storage);
        cv::Rect subRoi(37, 51, 220, 340);
        cv::Mat tmpl = strided(cv::Rect(90, 180, 40, 40)).clone();
        cases.push_back({"strided_nonzero_roi", strided.clone(), tmpl, subRoi, 5});

        cv::Mat flatStrided = makeStridedScreenView(320, 480, 708, 256, storage);
        flatStrided(cv::Rect(90, 180, 40, 40)).setTo(cv::Scalar(30, 180, 90, 255));
        cases.push_back({"strided_nonzero_roi_flat", flatStrided.clone(), makeUniformRgba(40, 40, 30, 180, 90), subRoi, 5});
    }

    // 8. 1080x2400 full-resolution sanity cases.
    {
        cv::Mat big = makeTexturedScreen(1080, 2400, 808);
        cv::Mat t64 = big(cv::Rect(512, 1270, 64, 64)).clone();
        cases.push_back({"full_1080x2400_textured_64x64", big, t64, {0, 0, 1080, 2400}, 5});

        cv::Mat bigFlat = makeTexturedScreen(1080, 2400, 809);
        bigFlat(cv::Rect(700, 2100, 64, 64)).setTo(cv::Scalar(12, 220, 180, 255));
        cases.push_back({"full_1080x2400_flat_64x64", bigFlat, makeUniformRgba(64, 64, 12, 220, 180), {0, 0, 1080, 2400}, 5});
    }

    // Run oracle across strip sizes and modes.
    int failures = 0;
    const std::vector<std::pair<LowRamMatchMode, int>> configs = {
        {LowRamMatchMode::BOUNDED_STRIP, 32},
        {LowRamMatchMode::BOUNDED_STRIP, 64},
        {LowRamMatchMode::BOUNDED_STRIP, 128},
        {LowRamMatchMode::BOUNDED_STRIP, 256},
        {LowRamMatchMode::BOUNDED_STRIP_EXACT_FALLBACK, 64},
    };

    for (const auto& [mode, strip] : configs) {
        OracleStats stats;
        for (const auto& c : cases) {
            runOracleCase(c, mode, strip, stats);
        }
        const char* modeName = mode == LowRamMatchMode::BOUNDED_STRIP_EXACT_FALLBACK ? "EXACT_FALLBACK" : "BOUNDED_STRIP";
        std::printf("[ORACLE] mode=%s strip=%d cases=%d det_mismatch=%d coord_mismatch=%d max_rank_diff=%.9g uniform_fast=%d exact_fb=%d\n",
                    modeName, strip, stats.total, stats.detectedMismatch, stats.coordMismatch,
                    stats.maxRankDiff, stats.uniformFastPathCount, stats.exactFallbackCount);
        for (const auto& m : stats.mismatches) {
            std::printf("  ! %s\n", m.c_str());
        }
        if (stats.detectedMismatch > 0 || stats.coordMismatch > 0) {
            ++failures;
        }
    }
    return failures;
}

int runBench(const std::string& mode, const std::string& scenario, int threads) {
    cv::setNumThreads(threads);
    const int W = 1080;
    const int H = 2400;

    const bool isLowRam = mode.rfind("lowram", 0) == 0;
    const bool simulateBaselineBitmap = (mode == "baseline" || mode == "baseline_no_fallback");
    const bool simulateFallbackIntArray = (mode == "baseline");
    const int stripRows = (mode == "lowram_strip128") ? 128 : (mode == "lowram_strip32") ? 32 : 64;
    const LowRamMatchMode matchMode = (mode == "lowram_exact_fallback64")
            ? LowRamMatchMode::BOUNDED_STRIP_EXACT_FALLBACK
            : isLowRam ? LowRamMatchMode::BOUNDED_STRIP : LowRamMatchMode::DISABLED;

    // Source gralloc-like backing buffer (present in both baseline and low-RAM capture).
    const size_t frameBytes = static_cast<size_t>(W) * static_cast<size_t>(H) * 4u;
    std::vector<uint8_t> grallocBuffer(frameBytes, 0x33);
    for (int y = 0; y < H; ++y) {
        uint8_t* row = grallocBuffer.data() + static_cast<size_t>(y) * W * 4u;
        for (int x = 0; x < W; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>((x * 13 + y * 7) & 255);
            row[x * 4 + 1] = static_cast<uint8_t>((x * 5 + y * 17) & 255);
            row[x * 4 + 2] = static_cast<uint8_t>((x * 11 ^ y * 23) & 255);
            row[x * 4 + 3] = 255;
        }
    }

    // Host proxy for retained Bitmap copy (10.37 MB) & fallbackArgbPixels IntArray (10.37 MB).
    std::vector<uint8_t> retainedBitmapProxy;
    std::vector<int32_t> retainedFallbackIntArrayProxy;
    if (simulateBaselineBitmap) {
        retainedBitmapProxy.assign(grallocBuffer.begin(), grallocBuffer.end());
    }
    if (simulateFallbackIntArray) {
        retainedFallbackIntArrayProxy.assign(static_cast<size_t>(W) * H, 0x12345678);
    }

    cv::Mat screenView(H, W, CV_8UC4,
            simulateBaselineBitmap ? retainedBitmapProxy.data() : grallocBuffer.data(),
            static_cast<size_t>(W) * 4u);

    cv::Mat templ64 = screenView(cv::Rect(500, 1200, 64, 64)).clone();
    cv::Mat templ128 = screenView(cv::Rect(400, 1600, 128, 128)).clone();
    cv::Mat flat64 = makeUniformRgba(64, 64, 15, 210, 175);
    cv::Mat flat128 = makeUniformRgba(128, 128, 15, 210, 175);
    cv::Mat sameLumaFlat64 = makeSameLumaNonUniformRgba(64, 64);

    // Draw flat / same-luma targets directly onto the source gralloc buffer so baseline's
    // per-frame memcpy copy preserves the exact same target pixels as low-RAM borrow.
    cv::Mat grallocView(H, W, CV_8UC4, grallocBuffer.data(), static_cast<size_t>(W) * 4u);
    if (scenario == "flat_64x64_full") {
        grallocView(cv::Rect(700, 2000, 64, 64)).setTo(cv::Scalar(15, 210, 175, 255));
    } else if (scenario == "flat_128x128_full") {
        grallocView(cv::Rect(700, 1900, 128, 128)).setTo(cv::Scalar(15, 210, 175, 255));
    } else if (scenario == "same_luma_flat_64x64_full") {
        sameLumaFlat64.copyTo(grallocView(cv::Rect(700, 2000, 64, 64)));
    }
    if (simulateBaselineBitmap) {
        std::memcpy(retainedBitmapProxy.data(), grallocBuffer.data(), frameBytes);
    }

    ScreenImage screenImage;
    screenImage.setLowRamMode(isLowRam);
    TemplateMatcher matcher;
    matcher.setLowRamMatchMode(matchMode);
    matcher.setStripOutRows(stripRows);

    ConditionImage cond;
    cv::Rect roi(0, 0, W, H);
    const bool isSuite = (scenario == "full_dirty_suite" || scenario == "mixed_roi_suite");
    const int iterations = isSuite ? 15 : 10;

    if (scenario == "realistic_64x64_full") {
        cond.processNewData(std::make_unique<cv::Mat>(templ64), 64, 64);
    } else if (scenario == "realistic_128x128_full") {
        cond.processNewData(std::make_unique<cv::Mat>(templ128), 128, 128);
    } else if (scenario == "flat_64x64_full") {
        cond.processNewData(std::make_unique<cv::Mat>(flat64), 64, 64);
    } else if (scenario == "flat_128x128_full") {
        cond.processNewData(std::make_unique<cv::Mat>(flat128), 128, 128);
    } else if (scenario == "same_luma_flat_64x64_full") {
        cond.processNewData(std::make_unique<cv::Mat>(sameLumaFlat64), 64, 64);
    }

    const ProcMemSnapshot before = readProcMem();
    auto t0 = std::chrono::steady_clock::now();

    int detectedCount = 0;
    size_t maxScratchBytes = 0;
    size_t maxRetainedDerivedBytes = 0;

    for (int i = 0; i < iterations; ++i) {
        if (simulateBaselineBitmap) {
            // Simulate per-frame capture copy into retained Bitmap.
            std::memcpy(retainedBitmapProxy.data(), grallocBuffer.data(), frameBytes);
        }
        screenImage.processNewData(
                std::make_unique<cv::Mat>(H, W, CV_8UC4,
                        simulateBaselineBitmap ? retainedBitmapProxy.data() : grallocBuffer.data(),
                        static_cast<size_t>(W) * 4u),
                "bench");

        if (scenario == "mixed_roi_suite") {
            const cv::Rect rois[] = {
                {400, 1100, 260, 260},
                {0, 0, W, H},
                {300, 1500, 320, 320},
            };
            cond.processNewData(std::make_unique<cv::Mat>((i % 3 == 2) ? flat64 : templ64), 64, 64);
            matcher.reset();
            matcher.matchTemplate(screenImage, cond, rois[i % 3], 5);
        } else if (scenario == "full_dirty_suite") {
            cond.processNewData(std::make_unique<cv::Mat>((i % 2 == 0) ? templ64 : flat64), 64, 64);
            matcher.reset();
            matcher.matchTemplate(screenImage, cond, roi, 5);
        } else {
            matcher.reset();
            matcher.matchTemplate(screenImage, cond, roi, 5);
        }

        if (matcher.getMatchingResults()->isDetected()) ++detectedCount;
        maxScratchBytes = std::max(maxScratchBytes, matcher.getLastMatchPeakScratchBytes());
        maxRetainedDerivedBytes = std::max(maxRetainedDerivedBytes, screenImage.retainedDerivedBytes());

        if (isLowRam) {
            screenImage.clear();
        }
    }

    auto t1 = std::chrono::steady_clock::now();
    const ProcMemSnapshot after = readProcMem();
    const double avgMs = std::chrono::duration<double, std::milli>(t1 - t0).count() / iterations;

    std::printf("{\"mode\":\"%s\",\"scenario\":\"%s\",\"threads\":%d,\"iters\":%d,"
                "\"avg_ms\":%.3f,\"detected\":%d,"
                "\"vmhwm_kb\":%ld,\"vmrss_kb\":%ld,\"pss_kb\":%ld,\"priv_dirty_kb\":%ld,"
                "\"before_rss_kb\":%ld,\"before_pss_kb\":%ld,"
                "\"retained_derived_bytes\":%zu,\"last_scratch_bytes\":%zu,"
                "\"retained_capture_bytes\":%zu}\n",
                mode.c_str(), scenario.c_str(), threads, iterations,
                avgMs, detectedCount,
                after.vmHwmKb, after.vmRssKb, after.pssKb, after.privateDirtyKb,
                before.vmRssKb, before.pssKb,
                maxRetainedDerivedBytes, maxScratchBytes,
                retainedBitmapProxy.size() + retainedFallbackIntArrayProxy.size() * sizeof(int32_t));
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    if (argc >= 2 && std::string(argv[1]) == "--oracle") {
        return runDifferentialOracle();
    }
    if (argc >= 5 && std::string(argv[1]) == "--bench") {
        return runBench(argv[2], argv[3], std::atoi(argv[4]));
    }
    std::fprintf(stderr, "Usage:\n  %s --oracle\n  %s --bench <mode> <scenario> <threads>\n", argv[0], argv[0]);
    return 2;
}
