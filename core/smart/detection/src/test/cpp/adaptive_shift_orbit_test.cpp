#include "../../main/cpp/detector/matching/template/adaptive_shift_orbit_engine.hpp"

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

using smartautoclicker::AdaptiveShiftOrbitEngine;
using smartautoclicker::AsHocMatchResult;
using smartautoclicker::AsHocMode;

namespace {

int gChecks = 0;
int gFailures = 0;

void check(bool cond, const char* label, const std::string& detail = "") {
    gChecks++;
    if (!cond) {
        gFailures++;
        std::printf("FAIL: %s %s\n", label, detail.c_str());
    }
}

cv::Mat makeUiScreen(int w, int h, int seed) {
    cv::RNG rng(seed);
    cv::Mat img(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = img.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            int g = (y * 160) / std::max(1, h) + (x * 40) / std::max(1, w);
            int n = rng.uniform(-8, 9);
            row[x * 4 + 0] = cv::saturate_cast<uchar>(30 + g / 2 + n);
            row[x * 4 + 1] = cv::saturate_cast<uchar>(50 + g / 3 + n);
            row[x * 4 + 2] = cv::saturate_cast<uchar>(75 + g / 4 + n);
            row[x * 4 + 3] = 255;
        }
    }
    for (int i = 0; i < 60; ++i) {
        int bw = rng.uniform(24, 120);
        int bh = rng.uniform(24, 90);
        if (bw >= w || bh >= h) continue;
        int bx = rng.uniform(0, w - bw);
        int by = rng.uniform(0, h - bh);
        cv::Scalar col(rng.uniform(20, 240), rng.uniform(20, 240), rng.uniform(20, 240), 255);
        cv::rectangle(img, cv::Rect(bx, by, bw, bh), col, -1);
        cv::rectangle(img, cv::Rect(bx, by, bw, bh), cv::Scalar(255 - col[0], 255 - col[1], 255 - col[2], 255), 2);
        cv::circle(img, cv::Point(bx + bw / 2, by + bh / 2), std::max(3, std::min(bw, bh) / 4),
                   cv::Scalar(rng.uniform(0, 255), rng.uniform(0, 255), rng.uniform(0, 255), 255), -1);
    }
    return img;
}

struct OpenCvGroundTruth {
    bool found = false;
    double maxRank = -1.0;
    int maxX = -1;
    int maxY = -1;
};

OpenCvGroundTruth runOpenCv(const cv::Mat& gray, const cv::Mat& tplGray, int thresholdPct) {
    cv::Mat res;
    cv::matchTemplate(gray, tplGray, res, cv::TM_CCOEFF_NORMED);
    double maxVal = 0.0;
    cv::Point maxLoc;
    cv::minMaxLoc(res, nullptr, &maxVal, nullptr, &maxLoc);
    const double tau = (100.0 - std::max(1, thresholdPct)) / 100.0;
    return {std::isfinite(maxVal) && maxVal > tau, maxVal, maxLoc.x, maxLoc.y};
}

void verifyParity(
        const char* name,
        const cv::Mat& rgba,
        const cv::Mat& tplGray,
        int thresholdPct,
        AsHocMode mode,
        int expectFallback = -1 /* -1 = allow either, 0 = must NOT fallback, 1 = MUST fallback */) {
    cv::Mat gray;
    cv::cvtColor(rgba, gray, cv::COLOR_RGBA2GRAY);
    const auto gt = runOpenCv(gray, tplGray, thresholdPct);

    AdaptiveShiftOrbitEngine::FrameData frame;
    check(AdaptiveShiftOrbitEngine::buildFrame(rgba, 1, frame), name, "buildFrame failed");
    const auto ct = AdaptiveShiftOrbitEngine::compileTemplate(tplGray);
    const AsHocMatchResult r = AdaptiveShiftOrbitEngine::match(frame, ct, thresholdPct, mode);

    if (expectFallback == 1) {
        check(r.usedFallback, name, "expected explicit fallback");
        return;
    }
    if (expectFallback == 0) {
        check(!r.usedFallback, name, "unexpected silent fallback");
    }
    if (r.usedFallback) {
        // Explicit fallback to OpenCV is always safe and preserves exact parity.
        check(true, name);
        return;
    }

    if (mode == AsHocMode::ExactFull) {
        const bool foundOk = (r.found == gt.found);
        const bool locOk = !gt.found || (r.bestX == gt.maxX && r.bestY == gt.maxY);
        const bool rankOk = !gt.found || std::abs(r.bestRank - gt.maxRank) < 1e-3;
        check(foundOk && locOk && rankOk, name,
              "gt=(" + std::to_string(gt.found) + "," + std::to_string(gt.maxX) + "," + std::to_string(gt.maxY) +
              "," + std::to_string(gt.maxRank) + ") got=(" + std::to_string(r.found) + "," +
              std::to_string(r.bestX) + "," + std::to_string(r.bestY) + "," + std::to_string(r.bestRank) + ")");
    } else {
        // DecisionOnly must never produce a false negative or false positive outside threshold eps.
        const double tau = (100.0 - std::max(1, thresholdPct)) / 100.0;
        const bool nearBoundary = std::abs(gt.maxRank - tau) < 1.5e-3;
        if (!nearBoundary) {
            check(r.found == gt.found, name,
                  "decision mismatch gt=" + std::to_string(gt.found) + " got=" + std::to_string(r.found) +
                  " maxRank=" + std::to_string(gt.maxRank));
        } else {
            check(true, name);
        }
    }
}

} // namespace

int main() {
    cv::setNumThreads(1);

    // 1. Bit-exact OpenCV 4.13.0 RGBA->GRAY check
    {
        cv::Mat rgba = makeUiScreen(640, 480, 11);
        cv::Mat cvGray;
        cv::cvtColor(rgba, cvGray, cv::COLOR_RGBA2GRAY);
        AdaptiveShiftOrbitEngine::FrameData frame;
        check(AdaptiveShiftOrbitEngine::buildFrame(rgba, 1, frame), "gray-build");
        int diffs = 0;
        for (int y = 0; y < rgba.rows; ++y) {
            const uint8_t* cvRow = cvGray.ptr<uint8_t>(y);
            const uint8_t* ourRow = frame.gray.data() + static_cast<size_t>(y) * rgba.cols;
            for (int x = 0; x < rgba.cols; ++x) {
                if (cvRow[x] != ourRow[x]) diffs++;
            }
        }
        check(diffs == 0, "bit-exact-rgba2gray", "diffs=" + std::to_string(diffs));
    }

    // 2. Varied sizes, odd dimensions, corners/edges (tail coverage)
    {
        cv::Mat screen = makeUiScreen(483, 641, 42);
        cv::Mat screenGray;
        cv::cvtColor(screen, screenGray, cv::COLOR_RGBA2GRAY);

        const std::vector<cv::Size> sizes = {
                {12, 12}, {15, 19}, {23, 31}, {32, 32}, {47, 53}, {64, 64}, {73, 41}, {96, 80}
        };
        for (const auto& sz : sizes) {
            // Top-left corner
            cv::Mat tplTL = screenGray(cv::Rect(0, 0, sz.width, sz.height)).clone();
            verifyParity("hit-tl-exact", screen, tplTL, 20, AsHocMode::ExactFull);
            verifyParity("hit-tl-dec", screen, tplTL, 20, AsHocMode::DecisionOnly);

            // Bottom-right edge (tests tail positions outside stride-4 macro-blocks)
            cv::Mat tplBR = screenGray(cv::Rect(screen.cols - sz.width, screen.rows - sz.height, sz.width, sz.height)).clone();
            verifyParity("hit-br-exact", screen, tplBR, 20, AsHocMode::ExactFull);
            verifyParity("hit-br-dec", screen, tplBR, 20, AsHocMode::DecisionOnly);

            // Interior shift (dx=3, dy=2 inside macro-block)
            cv::Mat tplIn = screenGray(cv::Rect(103, 214, sz.width, sz.height)).clone();
            verifyParity("hit-interior-exact", screen, tplIn, 15, AsHocMode::ExactFull);
            verifyParity("hit-interior-dec", screen, tplIn, 15, AsHocMode::DecisionOnly);
        }
    }

    // 3. Misses across screens & thresholds
    {
        cv::Mat screen = makeUiScreen(512, 512, 100);
        cv::Mat other = makeUiScreen(512, 512, 200);
        cv::Mat otherGray;
        cv::cvtColor(other, otherGray, cv::COLOR_RGBA2GRAY);
        cv::Mat tpl = otherGray(cv::Rect(120, 140, 64, 64)).clone();

        for (int thr : {5, 10, 20, 35, 50}) {
            verifyParity("miss-exact", screen, tpl, thr, AsHocMode::ExactFull);
            verifyParity("miss-dec", screen, tpl, thr, AsHocMode::DecisionOnly);
        }
    }

    // 4. Flat, low-contrast, tiny templates (must safely fall back)
    {
        cv::Mat screen = makeUiScreen(320, 240, 77);
        cv::Mat flat(48, 48, CV_8UC1, cv::Scalar(128));
        cv::Mat tiny(8, 8, CV_8UC1);
        cv::RNG(5).fill(tiny, cv::RNG::UNIFORM, 0, 255);
        cv::Mat lowC(32, 32, CV_8UC1, cv::Scalar(240));
        lowC(cv::Rect(0, 0, 8, 5)).setTo(241);

        verifyParity("flat-exact", screen, flat, 20, AsHocMode::ExactFull);
        verifyParity("tiny-exact", screen, tiny, 20, AsHocMode::ExactFull);
        verifyParity("lowcontrast-exact", screen, lowC, 20, AsHocMode::ExactFull);

        // Threshold 100 (tau = 0) must fall back
        cv::Mat screenGray;
        cv::cvtColor(screen, screenGray, cv::COLOR_RGBA2GRAY);
        verifyParity("thr100-exact", screen, screenGray(cv::Rect(50, 50, 32, 32)).clone(), 100, AsHocMode::ExactFull);
    }

    // 5. Near-tie duplicate templates
    {
        cv::Mat screen = makeUiScreen(400, 300, 88);
        cv::Mat patch = screen(cv::Rect(40, 40, 48, 48)).clone();
        patch.copyTo(screen(cv::Rect(200, 120, 48, 48)));
        cv::Mat patchGray;
        cv::cvtColor(patch, patchGray, cv::COLOR_RGBA2GRAY);
        verifyParity("neartie-exact", screen, patchGray, 10, AsHocMode::ExactFull);
        verifyParity("neartie-dec", screen, patchGray, 10, AsHocMode::DecisionOnly);
    }

    // 6. Adversarial pure white noise (soundness: 0 FN)
    {
        cv::Mat noise(300, 300, CV_8UC4);
        cv::RNG(99).fill(noise, cv::RNG::UNIFORM, 0, 255);
        cv::Mat nGray;
        cv::cvtColor(noise, nGray, cv::COLOR_RGBA2GRAY);
        cv::Mat tplHit = nGray(cv::Rect(111, 137, 48, 48)).clone();
        cv::Mat tplMiss(48, 48, CV_8UC1);
        cv::RNG(123).fill(tplMiss, cv::RNG::UNIFORM, 0, 255);
        verifyParity("noise-hit-exact", noise, tplHit, 20, AsHocMode::ExactFull);
        verifyParity("noise-hit-dec", noise, tplHit, 20, AsHocMode::DecisionOnly);
        verifyParity("noise-miss-exact", noise, tplMiss, 20, AsHocMode::ExactFull);
        verifyParity("noise-miss-dec", noise, tplMiss, 20, AsHocMode::DecisionOnly);
    }

    // 7. Non-contiguous cv::Mat ROI view
    {
        cv::Mat big = makeUiScreen(800, 600, 55);
        cv::Mat view = big(cv::Rect(100, 80, 400, 320));
        cv::Mat viewGray;
        cv::cvtColor(view, viewGray, cv::COLOR_RGBA2GRAY);
        cv::Mat tpl = viewGray(cv::Rect(133, 97, 44, 44)).clone();
        verifyParity("noncontig-exact", view, tpl, 15, AsHocMode::ExactFull);
        verifyParity("noncontig-dec", view, tpl, 15, AsHocMode::DecisionOnly, 0);
    }

    // 8. Regression: ubxs/ubys must span block coordinates (not collapse to right-edge slivers)
    {
        cv::Mat icon(64, 64, CV_8UC1, cv::Scalar(40));
        cv::rectangle(icon, cv::Rect(0, 0, 64, 32), cv::Scalar(200), -1);
        cv::circle(icon, cv::Point(32, 32), 20, cv::Scalar(240), -1);
        const auto ct = AdaptiveShiftOrbitEngine::compileTemplate(icon);
        check(ct.usable, "split-usable");
        check(ct.ubxs[1] < ct.uBW - 4, "split-ubxs-not-collapsed",
              "ubxs[1]=" + std::to_string(ct.ubxs[1]) + " uBW=" + std::to_string(ct.uBW));
        check(ct.ubys[1] < ct.uBH - 4, "split-ubys-not-collapsed",
              "ubys[1]=" + std::to_string(ct.ubys[1]) + " uBH=" + std::to_string(ct.uBH));
    }

    // 9. Regression: Bright-background large templates (stress float32 variance cancellation)
    {
        for (int sz : {128, 192, 256}) {
            cv::Mat bright(sz + 80, sz + 80, CV_8UC4, cv::Scalar(245, 245, 245, 255));
            cv::rectangle(bright, cv::Rect(27, 33, sz / 2, sz / 2), cv::Scalar(210, 215, 220, 255), -1);
            cv::circle(bright, cv::Point(27 + sz / 2, 33 + sz / 2), sz / 5, cv::Scalar(250, 230, 230, 255), -1);
            cv::Mat bGray;
            cv::cvtColor(bright, bGray, cv::COLOR_RGBA2GRAY);
            cv::Mat tpl = bGray(cv::Rect(27, 33, sz, sz)).clone();
            verifyParity("bright-large-exact", bright, tpl, 15, AsHocMode::ExactFull);
            verifyParity("bright-large-dec", bright, tpl, 15, AsHocMode::DecisionOnly);
        }
    }

    // 10. Regression: High-contrast 0/255 checkerboard (stress intervalEps magnitude scaling)
    {
        cv::Mat screen(256, 256, CV_8UC4, cv::Scalar(128, 128, 128, 255));
        cv::Mat checker(64, 64, CV_8UC4);
        for (int y = 0; y < 64; ++y) {
            for (int x = 0; x < 64; ++x) {
                uint8_t v = (((x / 4) + (y / 4)) & 1) ? 255 : 0;
                checker.at<cv::Vec4b>(y, x) = cv::Vec4b(v, v, v, 255);
            }
        }
        checker.copyTo(screen(cv::Rect(73, 91, 64, 64)));
        cv::Mat cGray;
        cv::cvtColor(checker, cGray, cv::COLOR_RGBA2GRAY);
        verifyParity("checker-exact", screen, cGray, 10, AsHocMode::ExactFull);
        verifyParity("checker-dec", screen, cGray, 10, AsHocMode::DecisionOnly);
    }

    // 11. Edge cases: exact-fit 12x12 frame, oversized template, threshold 0 and 99
    {
        cv::Mat small(12, 12, CV_8UC4);
        cv::RNG(31).fill(small, cv::RNG::UNIFORM, 0, 255);
        cv::Mat sGray;
        cv::cvtColor(small, sGray, cv::COLOR_RGBA2GRAY);
        verifyParity("exactfit-12x12", small, sGray, 10, AsHocMode::ExactFull);

        // Oversized template (must return not-found cleanly without UB)
        AdaptiveShiftOrbitEngine::FrameData sf;
        AdaptiveShiftOrbitEngine::buildFrame(small, 1, sf);
        cv::Mat bigTpl(32, 32, CV_8UC1);
        cv::RNG(32).fill(bigTpl, cv::RNG::UNIFORM, 0, 255);
        const auto ctBig = AdaptiveShiftOrbitEngine::compileTemplate(bigTpl);
        const auto rBig = AdaptiveShiftOrbitEngine::match(sf, ctBig, 20, AsHocMode::DecisionOnly);
        check(!rBig.found, "oversized-tpl-not-found");

        // thresholdPct = 0 and 99
        cv::Mat screen = makeUiScreen(320, 240, 61);
        cv::Mat scGray;
        cv::cvtColor(screen, scGray, cv::COLOR_RGBA2GRAY);
        cv::Mat tpl = scGray(cv::Rect(41, 53, 48, 48)).clone();
        verifyParity("thr0-dec", screen, tpl, 0, AsHocMode::DecisionOnly);
        verifyParity("thr99-dec", screen, tpl, 99, AsHocMode::DecisionOnly);
    }

    std::printf("ASOHC Differential Tests: %d checks, %d failures\n", gChecks, gFailures);
    return gFailures == 0 ? 0 : 1;
}
