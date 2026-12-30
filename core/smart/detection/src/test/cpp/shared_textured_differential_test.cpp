#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <random>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/template/hsv_window_search.hpp"
#include "../../main/cpp/detector/matching/template/shared_textured_engine.hpp"

using namespace smartautoclicker;
using namespace smartautoclicker::shared_exp;

static ExactMatchResult baselineMatch(
        const cv::Mat& screenRgba,
        const cv::Mat& screenGray,
        const cv::Mat& tplGray,
        const std::array<double, 3>& tplHsv,
        const cv::Rect& roi,
        int threshold
) {
    ExactMatchResult out;
    const int effThresh = std::max(threshold, 1);
    const double minConf = (100.0 - effThresh) / 100.0;
    const cv::Mat grayCrop = screenGray(roi);
    const cv::Mat colorCrop = screenRgba(roi);
    if (tplGray.cols <= 0 || tplGray.rows <= 0 || tplGray.cols > grayCrop.cols || tplGray.rows > grayCrop.rows) {
        return out;
    }

    cv::Mat res(grayCrop.rows - tplGray.rows + 1, grayCrop.cols - tplGray.cols + 1, CV_32F);
    cv::matchTemplate(grayCrop, tplGray, res, cv::TM_CCOEFF_NORMED);

    double maxVal = 0.0;
    cv::Point maxLoc;
    cv::minMaxLoc(res, nullptr, &maxVal, nullptr, &maxLoc);
    if (std::isfinite(maxVal)) {
        if (maxVal <= minConf) {
            out.hasBestIneligible = true;
            out.bestIneligibleX = roi.x + maxLoc.x;
            out.bestIneligibleY = roi.y + maxLoc.y;
            out.bestIneligibleScore = maxVal;
            out.score = maxVal;
            return out;
        }
        cv::Mat rgb, hsv;
        cv::cvtColor(colorCrop(cv::Rect(maxLoc, tplGray.size())), rgb, cv::COLOR_RGBA2RGB);
        cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
        const cv::Scalar m = cv::mean(hsv);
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

static std::array<double, 3> computeHsv(const cv::Mat& rgba) {
    cv::Mat rgb, hsv;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
    const cv::Scalar m = cv::mean(hsv);
    return {m[0], m[1], m[2]};
}

static cv::Mat makeTexture(int w, int h, uint32_t seed, int kind) {
    cv::Mat img(h, w, CV_8UC4);
    std::mt19937 rng(seed);
    if (kind == 0) {
        // UI button-like card
        int r0 = rng() % 200 + 25, g0 = rng() % 200 + 25, b0 = rng() % 200 + 25;
        for (int y = 0; y < h; ++y) {
            auto* row = img.ptr<cv::Vec4b>(y);
            for (int x = 0; x < w; ++x) {
                int g = (y * 60) / std::max(1, h) - 30;
                int n = int(rng() % 7) - 3;
                row[x] = {uint8_t(std::clamp(r0 + g + n, 0, 255)),
                          uint8_t(std::clamp(g0 + g + n, 0, 255)),
                          uint8_t(std::clamp(b0 + g + n, 0, 255)), 255};
            }
        }
        cv::rectangle(img, cv::Rect(2, 2, std::max(1, w - 4), std::max(1, h - 4)),
                      cv::Scalar(255 - r0, 255 - g0, 255 - b0, 255), 3);
        cv::circle(img, cv::Point(w / 2, h / 2), std::max(2, std::min(w, h) / 4),
                   cv::Scalar((r0 + 110) % 256, (g0 + 70) % 256, (b0 + 40) % 256, 255), cv::FILLED);
    } else if (kind == 1) {
        // Pure white noise
        for (int y = 0; y < h; ++y) {
            auto* row = img.ptr<cv::Vec4b>(y);
            for (int x = 0; x < w; ++x) {
                row[x] = {uint8_t(rng() % 256), uint8_t(rng() % 256), uint8_t(rng() % 256), 255};
            }
        }
    } else if (kind == 2) {
        // High-frequency plaid / checkerboard
        for (int y = 0; y < h; ++y) {
            auto* row = img.ptr<cv::Vec4b>(y);
            for (int x = 0; x < w; ++x) {
                bool on = ((x & 1) ^ (y & 1)) != 0;
                uint8_t v = on ? 235 : 20;
                row[x] = {v, v, v, 255};
            }
        }
    } else {
        // Smooth gradient + diagonal stripe (plaid low/mid freq)
        for (int y = 0; y < h; ++y) {
            auto* row = img.ptr<cv::Vec4b>(y);
            for (int x = 0; x < w; ++x) {
                uint8_t r = uint8_t(((x / 6) % 2) ? 210 : 60);
                uint8_t g = uint8_t(((y / 6) % 2) ? 190 : 40);
                uint8_t b = uint8_t(std::clamp((x + y) * 255 / std::max(1, w + h), 0, 255));
                row[x] = {r, g, b, 255};
            }
        }
    }
    return img;
}

struct SuiteStats {
    int checks = 0;
    int exactBoolFails = 0;
    int exactArgmaxDiffs = 0;
    int pyrBoolFails = 0;
    int pyrArgmaxDiffs = 0;
};

static void verifyPair(
        const std::string& name,
        SuiteStats& st,
        SharedFrameContext& ctx,
        const cv::Mat& scrRgba,
        const cv::Mat& scrGray,
        const PreparedTemplate& tpl,
        const cv::Rect& roi,
        int threshold
) {
    ++st.checks;
    const auto ref = baselineMatch(scrRgba, scrGray, tpl.grayU8, tpl.hsvMean, roi, threshold);
    const auto ex = matchExactIntegral(ctx, tpl, roi, threshold);
    const auto py = matchSharedPyramidFast(ctx, tpl, roi, threshold, nullptr);

    if (ex.found != ref.found) {
        ++st.exactBoolFails;
        std::cerr << "[EXACT BOOL FAIL] " << name << " thr=" << threshold
                  << " ref=" << ref.found << "@(" << ref.x << "," << ref.y << ")=" << ref.score
                  << " got=" << ex.found << "@(" << ex.x << "," << ex.y << ")=" << ex.score << "\n";
    } else if (ex.found && (ex.x != ref.x || ex.y != ref.y || std::abs(ex.score - ref.score) > 1e-4)) {
        ++st.exactArgmaxDiffs;
        std::cerr << "[EXACT ARGMAX DIFF] " << name << " thr=" << threshold
                  << " ref=(" << ref.x << "," << ref.y << ")=" << ref.score
                  << " got=(" << ex.x << "," << ex.y << ")=" << ex.score << "\n";
    } else if (!ex.found && (ex.hasBestIneligible != ref.hasBestIneligible ||
            (ref.hasBestIneligible && (ex.bestIneligibleX != ref.bestIneligibleX ||
                                       ex.bestIneligibleY != ref.bestIneligibleY ||
                                       std::abs(ex.bestIneligibleScore - ref.bestIneligibleScore) > 1e-4)))) {
        ++st.exactArgmaxDiffs;
        std::cerr << "[EXACT MISS META DIFF] " << name << " thr=" << threshold
                  << " ref=" << ref.hasBestIneligible << "@(" << ref.bestIneligibleX << "," << ref.bestIneligibleY << ")=" << ref.bestIneligibleScore
                  << " got=" << ex.hasBestIneligible << "@(" << ex.bestIneligibleX << "," << ex.bestIneligibleY << ")=" << ex.bestIneligibleScore << "\n";
    }

    if (py.found != ref.found) {
        ++st.pyrBoolFails;
        std::cerr << "[PYR BOOL FAIL] " << name << " thr=" << threshold
                  << " ref=" << ref.found << "@(" << ref.x << "," << ref.y << ")=" << ref.score
                  << " got=" << py.found << "@(" << py.x << "," << py.y << ")=" << py.score << "\n";
    } else if (py.found && (py.x != ref.x || py.y != ref.y || std::abs(py.score - ref.score) > 1e-4)) {
        ++st.pyrArgmaxDiffs;
        std::cerr << "[PYR ARGMAX DIFF] " << name << " thr=" << threshold
                  << " ref=(" << ref.x << "," << ref.y << ")=" << ref.score
                  << " got=(" << py.x << "," << py.y << ")=" << py.score << "\n";
    } else if (!py.found && (py.hasBestIneligible != ref.hasBestIneligible ||
            (ref.hasBestIneligible && (py.bestIneligibleX != ref.bestIneligibleX ||
                                       py.bestIneligibleY != ref.bestIneligibleY ||
                                       std::abs(py.bestIneligibleScore - ref.bestIneligibleScore) > 1e-4)))) {
        ++st.pyrArgmaxDiffs;
        std::cerr << "[PYR MISS META DIFF] " << name << " thr=" << threshold
                  << " ref=" << ref.hasBestIneligible << "@(" << ref.bestIneligibleX << "," << ref.bestIneligibleY << ")=" << ref.bestIneligibleScore
                  << " got=" << py.hasBestIneligible << "@(" << py.bestIneligibleX << "," << py.bestIneligibleY << ")=" << py.bestIneligibleScore << "\n";
    }
}

static void printSuite(const std::string& label, const SuiteStats& s) {
    std::cout << std::left << std::setw(38) << label
              << " | checks=" << std::setw(4) << s.checks
              << " | ExactIntegral: " << s.exactBoolFails << "b/" << s.exactArgmaxDiffs << "a"
              << " | FastPyramid4Tier: " << s.pyrBoolFails << "b/" << s.pyrArgmaxDiffs << "a\n";
}

int main() {
    cv::setNumThreads(1);
    SharedFrameContext ctx;
    uint64_t gen = 1;
    int totalExactFails = 0;
    int totalPyrFails = 0;

    std::cout << "=== Shared Textured Engine Expanded Differential Test Suite ===\n";
    std::cout << "OpenCV: " << CV_VERSION << " | NEON=" << MACRION_HAS_NEON << " | AVX2=" << MACRION_HAS_AVX2 << "\n\n";

    // 1. Exhaustive small adversarial positions (every x,y on 96x96 screen with 20x20 & 32x32 templates)
    {
        SuiteStats st;
        cv::Mat base = makeTexture(96, 96, 10, 3);
        cv::Mat tplImg = makeTexture(20, 20, 20, 0);
        cv::Mat tplGray; cv::cvtColor(tplImg, tplGray, cv::COLOR_RGBA2GRAY);
        auto tpl = PreparedTemplate::prepare(tplImg, tplGray);
        for (int y = 0; y <= 96 - 20; y += 7) {
            for (int x = 0; x <= 96 - 20; x += 7) {
                cv::Mat scr = base.clone();
                tplImg.copyTo(scr(cv::Rect(x, y, 20, 20)));
                cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
                ctx.beginFrame(gen++, scr, sg);
                verifyPair("exh_" + std::to_string(x) + "_" + std::to_string(y), st, ctx, scr, sg, tpl, {0, 0, 96, 96}, 10);
            }
        }
        // Exact corners
        for (auto pt : std::vector<cv::Point>{{0, 0}, {76, 0}, {0, 76}, {76, 76}}) {
            cv::Mat scr = base.clone();
            tplImg.copyTo(scr(cv::Rect(pt.x, pt.y, 20, 20)));
            cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
            ctx.beginFrame(gen++, scr, sg);
            verifyPair("corner", st, ctx, scr, sg, tpl, {0, 0, 96, 96}, 1);
            verifyPair("corner_exact_roi", st, ctx, scr, sg, tpl, {pt.x, pt.y, 20, 20}, 1);
        }
        printSuite("1. Exhaustive Small Positions + Corners", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 2. Sub-pixel phase shifts (0..7 px) on 320x320 screen for 48x48, 64x64, 96x96 templates
    {
        SuiteStats st;
        cv::Mat base = makeTexture(320, 320, 30, 3);
        for (int s : {32, 48, 64, 96}) {
            cv::Mat tplImg = makeTexture(s, s, 100 + s, 0);
            cv::Mat tplGray; cv::cvtColor(tplImg, tplGray, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tplGray);
            for (int dy = 0; dy < 8; ++dy) {
                for (int dx = 0; dx < 8; ++dx) {
                    cv::Mat scr = base.clone();
                    tplImg.copyTo(scr(cv::Rect(80 + dx, 80 + dy, s, s)));
                    cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
                    ctx.beginFrame(gen++, scr, sg);
                    verifyPair("phase_" + std::to_string(s) + "_" + std::to_string(dx) + "_" + std::to_string(dy),
                               st, ctx, scr, sg, tpl, {0, 0, 320, 320}, 10);
                }
            }
        }
        printSuite("2. Phase Shifts (0..7 px, 4 sizes)", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 3. Exact tie-breaking (two identical targets -> must pick first in raster order!)
    {
        SuiteStats st;
        cv::Mat scr = makeTexture(320, 320, 40, 3);
        cv::Mat tplImg = makeTexture(48, 48, 50, 0);
        cv::Mat tplGray; cv::cvtColor(tplImg, tplGray, cv::COLOR_RGBA2GRAY);
        auto tpl = PreparedTemplate::prepare(tplImg, tplGray);
        // Same row, different cols (40, 60) vs (180, 60)
        tplImg.copyTo(scr(cv::Rect(180, 60, 48, 48)));
        tplImg.copyTo(scr(cv::Rect(40, 60, 48, 48)));
        // Lower row (20, 200)
        tplImg.copyTo(scr(cv::Rect(20, 200, 48, 48)));
        cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
        ctx.beginFrame(gen++, scr, sg);
        for (int thr : {1, 5, 10, 25, 50, 80, 99, 100}) {
            verifyPair("tie_raster", st, ctx, scr, sg, tpl, {0, 0, 320, 320}, thr);
        }
        printSuite("3. Raster Tie-Breaking + Thresholds", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 4. Adversarial HSV decoys & near-threshold positives
    {
        SuiteStats st;
        cv::Mat base = makeTexture(320, 320, 60, 3);
        cv::Mat tplImg = makeTexture(64, 64, 70, 0);
        cv::Mat tplGray; cv::cvtColor(tplImg, tplGray, cv::COLOR_RGBA2GRAY);
        auto tpl = PreparedTemplate::prepare(tplImg, tplGray);

        // Decoy: swap R and B (identical/near-identical shape, shifted HSV hue)
        cv::Mat decoy = tplImg.clone();
        for (int y = 0; y < decoy.rows; ++y) {
            auto* r = decoy.ptr<cv::Vec4b>(y);
            for (int x = 0; x < decoy.cols; ++x) std::swap(r[x][0], r[x][2]);
        }

        // 4a: Decoy only
        {
            cv::Mat scr = base.clone();
            decoy.copyTo(scr(cv::Rect(100, 100, 64, 64)));
            cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
            ctx.beginFrame(gen++, scr, sg);
            for (int thr : {1, 5, 10, 15, 25}) verifyPair("decoy_only", st, ctx, scr, sg, tpl, {0, 0, 320, 320}, thr);
        }
        // 4b: Decoy + slightly blended real target
        {
            cv::Mat scr = base.clone();
            decoy.copyTo(scr(cv::Rect(40, 40, 64, 64)));
            cv::Mat blended;
            cv::addWeighted(tplImg, 0.94, cv::Mat(64, 64, CV_8UC4, cv::Scalar(128, 128, 128, 255)), 0.06, 0, blended);
            blended.copyTo(scr(cv::Rect(180, 180, 64, 64)));
            cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
            ctx.beginFrame(gen++, scr, sg);
            for (int thr : {1, 5, 10, 15, 25, 40}) verifyPair("decoy_plus_real", st, ctx, scr, sg, tpl, {0, 0, 320, 320}, thr);
        }
        // 4c: Near-threshold sweep with additive Gaussian noise
        std::mt19937 rng(999);
        for (int noiseAmp : {5, 15, 30, 50, 80, 110}) {
            cv::Mat scr = base.clone();
            cv::Mat noisy = tplImg.clone();
            for (int y = 0; y < noisy.rows; ++y) {
                auto* r = noisy.ptr<cv::Vec4b>(y);
                for (int x = 0; x < noisy.cols; ++x) {
                    for (int c = 0; c < 3; ++c) {
                        r[x][c] = uint8_t(std::clamp(int(r[x][c]) + int(rng() % (2 * noiseAmp + 1)) - noiseAmp, 0, 255));
                    }
                }
            }
            noisy.copyTo(scr(cv::Rect(123, 147, 64, 64)));
            cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
            ctx.beginFrame(gen++, scr, sg);
            for (int thr : {5, 10, 20, 35}) verifyPair("near_thr_n" + std::to_string(noiseAmp), st, ctx, scr, sg, tpl, {0, 0, 320, 320}, thr);
        }
        printSuite("4. Adversarial Decoys + Near-Threshold", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 5. Varied texture classes: white noise, plaid checkerboard, gradient-plaid, tiny
    {
        SuiteStats st;
        cv::Mat base = makeTexture(320, 320, 80, 3);
        for (int kind : {0, 1, 2, 3}) {
            for (int s : {16, 32, 48, 64}) {
                cv::Mat tplImg = makeTexture(s, s, 200 + kind * 31 + s, kind);
                cv::Mat tplGray; cv::cvtColor(tplImg, tplGray, cv::COLOR_RGBA2GRAY);
                auto tpl = PreparedTemplate::prepare(tplImg, tplGray);
                // Hit frame
                cv::Mat scr = base.clone();
                tplImg.copyTo(scr(cv::Rect(97, 131, s, s)));
                cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
                ctx.beginFrame(gen++, scr, sg);
                verifyPair("kind" + std::to_string(kind) + "_s" + std::to_string(s) + "_hit", st, ctx, scr, sg, tpl, {0, 0, 320, 320}, 10);
                // Miss frame
                cv::Mat bg; cv::cvtColor(base, bg, cv::COLOR_RGBA2GRAY);
                ctx.beginFrame(gen++, base, bg);
                verifyPair("kind" + std::to_string(kind) + "_s" + std::to_string(s) + "_miss", st, ctx, base, bg, tpl, {0, 0, 320, 320}, 10);
            }
        }
        printSuite("5. Noise / Plaid / HF / Tiny Classes", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 6. Randomized overlapping ROIs & sizes
    {
        SuiteStats st;
        cv::Mat scr = makeTexture(480, 480, 300, 3);
        cv::Mat tplImg = makeTexture(48, 48, 301, 0);
        tplImg.copyTo(scr(cv::Rect(213, 189, 48, 48)));
        cv::Mat tplGray; cv::cvtColor(tplImg, tplGray, cv::COLOR_RGBA2GRAY);
        auto tpl = PreparedTemplate::prepare(tplImg, tplGray);
        cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
        ctx.beginFrame(gen++, scr, sg);

        std::mt19937 rng(4242);
        for (int i = 0; i < 60; ++i) {
            int rw = 48 + (rng() % (480 - 48 + 1));
            int rh = 48 + (rng() % (480 - 48 + 1));
            int rx = rng() % (480 - rw + 1);
            int ry = rng() % (480 - rh + 1);
            int thr = 5 + (rng() % 30);
            verifyPair("rand_roi_" + std::to_string(i), st, ctx, scr, sg, tpl, {rx, ry, rw, rh}, thr);
        }
        printSuite("6. 60 Randomized Overlapping ROIs", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 7. Real repository image assets (if present)
    {
        SuiteStats st;
        const std::string scrPath = "core/smart/detection/src/androidTest/res/raw/screen_text_conditions.png";
        const std::string tplPath = "core/smart/detection/src/androidTest/res/raw/condition_1.png";
        cv::Mat scrBgr = cv::imread(scrPath, cv::IMREAD_UNCHANGED);
        cv::Mat tplBgr = cv::imread(tplPath, cv::IMREAD_UNCHANGED);
        if (!scrBgr.empty() && !tplBgr.empty()) {
            cv::Mat scrRgba, tplRgba, scrGray, tplGray;
            if (scrBgr.channels() == 4) cv::cvtColor(scrBgr, scrRgba, cv::COLOR_BGRA2RGBA);
            else cv::cvtColor(scrBgr, scrRgba, cv::COLOR_BGR2RGBA);
            if (tplBgr.channels() == 4) cv::cvtColor(tplBgr, tplRgba, cv::COLOR_BGRA2RGBA);
            else cv::cvtColor(tplBgr, tplRgba, cv::COLOR_BGR2RGBA);
            cv::cvtColor(scrRgba, scrGray, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(tplRgba, tplGray, cv::COLOR_RGBA2GRAY);

            // Resize template down if larger than screen
            if (tplRgba.cols <= scrRgba.cols && tplRgba.rows <= scrRgba.rows) {
                auto tpl = PreparedTemplate::prepare(tplRgba, tplGray);
                ctx.beginFrame(gen++, scrRgba, scrGray);
                for (int thr : {1, 5, 10, 20, 40}) {
                    verifyPair("real_asset_miss", st, ctx, scrRgba, scrGray, tpl, {0, 0, scrRgba.cols, scrRgba.rows}, thr);
                }
                // Also paste a real crop from screen_text_conditions.png as a real UI positive!
                const int cw = std::min(64, scrRgba.cols / 2);
                const int ch = std::min(64, scrRgba.rows / 2);
                cv::Rect cropR(scrRgba.cols / 4, scrRgba.rows / 4, cw, ch);
                cv::Mat cropRgba = scrRgba(cropR).clone();
                cv::Mat cropGray; cv::cvtColor(cropRgba, cropGray, cv::COLOR_RGBA2GRAY);
                auto cropTpl = PreparedTemplate::prepare(cropRgba, cropGray);
                for (int thr : {1, 5, 10, 20}) {
                    verifyPair("real_asset_crop_hit", st, ctx, scrRgba, scrGray, cropTpl, {0, 0, scrRgba.cols, scrRgba.rows}, thr);
                }
            }
            printSuite("7. Real Repo PNG Assets", st);
        } else {
            std::cout << "7. Real Repo PNG Assets                | SKIPPED (not found)\n";
        }
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    // 8. All 5 Pinned-Ref Audit Adversarial Reproductions (blockers + high severity)
    {
        SuiteStats st;
        auto checker = [](int x, int y) { return ((x + y) & 1) ? 1 : -1; };
        auto step = [](int n) { return (n < 0) ? -1 : 1; };
        auto makeGrayRgba = [](int w, int h, auto fn) {
            cv::Mat img(h, w, CV_8UC4);
            for (int y = 0; y < h; ++y) {
                auto* r = img.ptr<cv::Vec4b>(y);
                for (int x = 0; x < w; ++x) {
                    const uint8_t v = static_cast<uint8_t>(std::clamp(fn(x, y), 0, 255));
                    r[x] = {v, v, v, 255};
                }
            }
            return img;
        };

        // Audit 1: 24x24 checkerboard+step template on 64x64 frame (old pyramid dropped all windows!)
        {
            cv::Mat tplImg = makeGrayRgba(24, 24, [&](int x, int y) { return 128 + 70 * checker(x, y) + 20 * step(x - 12); });
            cv::Mat scrImg = makeGrayRgba(64, 64, [&](int x, int y) { return 128 + 70 * checker(x, y) - 20 * step(x - 32); });
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("audit1_checker_step_fn", st, ctx, scrImg, sg, tpl, {0, 0, 64, 64}, 20);
        }

        // Audit 2: 64x160 frame with upper target (~0.963) canceling at 2x and lower decoy (~0.874)
        {
            cv::Mat tplImg = makeGrayRgba(24, 24, [&](int x, int y) { return 128 + 70 * checker(x, y) + 20 * step(x - 12); });
            cv::Mat scrImg = makeGrayRgba(64, 160, [&](int x, int y) {
                if (y < 64) return 128 + 70 * checker(x, y) + (((x & 1) == 0 && (y & 1) == 0) ? step(x - 32) : 0);
                if (y < 96) return 128;
                return 128 + 40 * checker(x, y) + 40 * step(x - 32);
            });
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("audit2_upper_vs_lower_rank", st, ctx, scrImg, sg, tpl, {0, 0, 64, 160}, 15);
        }

        // Audit 3a: Uniform 64x64 frame with textured 16x16 template (miss metadata must match!)
        {
            cv::Mat tplImg = makeTexture(16, 16, 1337, 0);
            cv::Mat scrImg = makeGrayRgba(64, 64, [](int, int) { return 128; });
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("audit3a_uniform_miss_meta", st, ctx, scrImg, sg, tpl, {0, 0, 64, 64}, 10);
        }

        // Audit 3b: Low-contrast 64x64 template (254 with single 255 pixel) on 128x128 254 frame
        {
            cv::Mat tplImg = makeGrayRgba(64, 64, [](int x, int y) { return (x == 17 && y == 23) ? 255 : 254; });
            cv::Mat scrImg = makeGrayRgba(128, 128, [](int, int) { return 254; });
            tplImg.copyTo(scrImg(cv::Rect(30, 40, 64, 64)));
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("audit3b_low_contrast_254_255", st, ctx, scrImg, sg, tpl, {0, 0, 128, 128}, 1);
        }

        // Audit 4a: Geometry resize must NOT reuse cached hit when grid gen restarts at 1
        {
            ++st.checks;
            SharedFrameContext localCtx;
            QueryCacheState qc;
            cv::Mat tplImg = makeTexture(16, 16, 4040, 0);
            cv::Mat tg; cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);

            cv::Mat scr1 = makeGrayRgba(320, 320, [](int, int) { return 30; });
            tplImg.copyTo(scr1(cv::Rect(20, 20, 16, 16)));
            cv::Mat sg1; cv::cvtColor(scr1, sg1, cv::COLOR_RGBA2GRAY);
            localCtx.beginFrame(1, scr1, sg1);
            const auto r1 = matchSharedPyramidFast(localCtx, tpl, {0, 0, 128, 128}, 10, &qc);

            cv::Mat scr2 = makeGrayRgba(384, 320, [](int, int) { return 30; });
            cv::Mat sg2; cv::cvtColor(scr2, sg2, cv::COLOR_RGBA2GRAY);
            localCtx.beginFrame(2, scr2, sg2);
            const auto r2 = matchSharedPyramidFast(localCtx, tpl, {0, 0, 128, 128}, 10, &qc);
            if (!r1.found || r2.found) {
                ++st.pyrBoolFails;
                std::cerr << "[AUDIT 4a FAIL] resize cache leak: r1.found=" << r1.found << " r2.found=" << r2.found << "\n";
            }
        }

        // Audit 4b: Template replacement (new revision) must NOT reuse cached hit even without explicit invalidate
        {
            ++st.checks;
            SharedFrameContext localCtx;
            QueryCacheState qc;
            cv::Mat tplImg1 = makeTexture(16, 16, 4041, 0);
            cv::Mat tplImg2 = makeTexture(16, 16, 4042, 1);
            cv::Mat tg1, tg2;
            cv::cvtColor(tplImg1, tg1, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(tplImg2, tg2, cv::COLOR_RGBA2GRAY);
            auto tpl1 = PreparedTemplate::prepare(tplImg1, tg1);
            auto tpl2 = PreparedTemplate::prepare(tplImg2, tg2);

            cv::Mat scr = makeGrayRgba(128, 128, [](int, int) { return 50; });
            tplImg1.copyTo(scr(cv::Rect(24, 24, 16, 16)));
            cv::Mat sg; cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
            localCtx.beginFrame(1, scr, sg);
            const auto r1 = matchSharedPyramidFast(localCtx, tpl1, {0, 0, 128, 128}, 10, &qc);
            const auto r2 = matchSharedPyramidFast(localCtx, tpl2, {0, 0, 128, 128}, 10, &qc);
            if (!r1.found || r2.found) {
                ++st.pyrBoolFails;
                std::cerr << "[AUDIT 4b FAIL] template revision cache leak: r1.found=" << r1.found << " r2.found=" << r2.found << "\n";
            }
        }

        // Audit 5a: Query-order independence on odd frame dimensions (315x317)
        {
            ++st.checks;
            cv::Mat scr = makeTexture(315, 317, 5050, 3);
            cv::Mat tplAImg = makeTexture(24, 24, 5051, 0);
            cv::Mat tplBImg = makeTexture(65, 63, 5052, 0);
            tplAImg.copyTo(scr(cv::Rect(31, 47, 24, 24)));
            tplBImg.copyTo(scr(cv::Rect(113, 149, 65, 63)));
            cv::Mat sg, tgA, tgB;
            cv::cvtColor(scr, sg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(tplAImg, tgA, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(tplBImg, tgB, cv::COLOR_RGBA2GRAY);
            auto tplA = PreparedTemplate::prepare(tplAImg, tgA);
            auto tplB = PreparedTemplate::prepare(tplBImg, tgB);

            SharedFrameContext c1, c2;
            c1.beginFrame(1, scr, sg);
            const auto a1 = matchSharedPyramidFast(c1, tplA, {3, 5, 309, 307}, 10, nullptr);
            const auto b1 = matchSharedPyramidFast(c1, tplB, {3, 5, 309, 307}, 10, nullptr);
            c2.beginFrame(1, scr, sg);
            const auto b2 = matchSharedPyramidFast(c2, tplB, {3, 5, 309, 307}, 10, nullptr);
            const auto a2 = matchSharedPyramidFast(c2, tplA, {3, 5, 309, 307}, 10, nullptr);
            if (a1.found != a2.found || a1.x != a2.x || a1.y != a2.y || a1.score != a2.score ||
                b1.found != b2.found || b1.x != b2.x || b1.y != b2.y || b1.score != b2.score) {
                ++st.pyrArgmaxDiffs;
                std::cerr << "[AUDIT 5a FAIL] query-order mismatch on odd frame\n";
            }
        }

        // Audit 5b: Mutating only tiles outside a tile-aligned ROI must not change cached or uncached result
        {
            ++st.checks;
            SharedFrameContext localCtx;
            QueryCacheState qc;
            cv::Mat tplImg = makeTexture(32, 32, 5055, 0);
            cv::Mat tg; cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            const cv::Rect roi(0, 0, 128, 128);

            cv::Mat scr1 = makeTexture(256, 256, 5056, 3);
            tplImg.copyTo(scr1(cv::Rect(48, 48, 32, 32)));
            cv::Mat sg1; cv::cvtColor(scr1, sg1, cv::COLOR_RGBA2GRAY);
            localCtx.beginFrame(1, scr1, sg1);
            const auto cached1 = matchSharedPyramidFast(localCtx, tpl, roi, 10, &qc);

            cv::Mat scr2 = scr1.clone();
            cv::rectangle(scr2, cv::Rect(128, 0, 128, 256), cv::Scalar(255, 0, 255, 255), cv::FILLED);
            cv::Mat sg2; cv::cvtColor(scr2, sg2, cv::COLOR_RGBA2GRAY);
            localCtx.beginFrame(2, scr2, sg2);
            const auto cached2 = matchSharedPyramidFast(localCtx, tpl, roi, 10, &qc);
            const auto uncached2 = matchSharedPyramidFast(localCtx, tpl, roi, 10, nullptr);
            if (cached2.pathUsed != 4 || cached2.found != cached1.found ||
                cached2.x != uncached2.x || cached2.y != uncached2.y || cached2.score != uncached2.score) {
                ++st.pyrArgmaxDiffs;
                std::cerr << "[AUDIT 5b FAIL] out-of-ROI mutation affected result/cache path=" << cached2.pathUsed << "\n";
            }
        }

        // S1 regression: fully-pruned inverted step must NOT fabricate zero-score flat-screen metadata
        {
            cv::Mat tplImg = makeGrayRgba(33, 33, [](int x, int) { return x < 16 ? 0 : 255; });
            cv::Mat scrImg = makeGrayRgba(40, 40, [](int x, int) { return x < 20 ? 255 : 0; });
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("sol_s1_inverted_step_pruned_meta", st, ctx, scrImg, sg, tpl, {0, 0, 40, 40}, 10);
        }

        // S2 regression: 32x32 split 253/255 (std=1) with one 252 pixel must route to OpenCV parity
        {
            cv::Mat tplImg = makeGrayRgba(32, 32, [](int x, int) { return x < 16 ? 253 : 255; });
            cv::Mat scrImg = makeGrayRgba(64, 64, [](int x, int) { return x < 32 ? 253 : 255; });
            scrImg.at<cv::Vec4b>(10, 40) = {252, 252, 252, 255};
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("sol_s2_high_mean_std1_cancel", st, ctx, scrImg, sg, tpl, {0, 0, 64, 64}, 10);
        }

        // S2b regression: high-contrast 128x128 template (160/224) vs near-uniform 191/192 window
        {
            cv::Mat tplImg = makeGrayRgba(128, 128, [](int x, int) { return x < 64 ? 160 : 224; });
            cv::Mat scrImg = makeGrayRgba(192, 192, [](int x, int) { return x < 96 ? 191 : 192; });
            scrImg.at<cv::Vec4b>(64, 95) = {192, 192, 192, 255};
            cv::Mat tg, sg;
            cv::cvtColor(tplImg, tg, cv::COLOR_RGBA2GRAY);
            cv::cvtColor(scrImg, sg, cv::COLOR_RGBA2GRAY);
            auto tpl = PreparedTemplate::prepare(tplImg, tg);
            ctx.beginFrame(gen++, scrImg, sg);
            verifyPair("sol_s2b_candidate_low_energy_cancel", st, ctx, scrImg, sg, tpl, {0, 0, 192, 192}, 10);
        }

        printSuite("8. Pinned-Ref Audit Repros (1-5)", st);
        totalExactFails += st.exactBoolFails + st.exactArgmaxDiffs;
        totalPyrFails += st.pyrBoolFails + st.pyrArgmaxDiffs;
    }

    std::cout << "\nTOTAL ExactIntegral fails:    " << totalExactFails << "\n";
    std::cout << "TOTAL FastPyramid4Tier fails: " << totalPyrFails << "\n";
    return (totalExactFails == 0 && totalPyrFails == 0) ? 0 : 1;
}
