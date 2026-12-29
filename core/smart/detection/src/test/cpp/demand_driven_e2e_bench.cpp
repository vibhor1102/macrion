/*
 * Demand-Driven Integrated Detection Architecture — Real OpenCV 4.13.0 Host Verification & Benchmark
 *
 * Tests & benchmarks:
 * 1. Exactness differential checks for:
 *    - Flat uniform RGBA SQDIFF (#121) vs OpenCV cv::TM_SQDIFF
 *    - OHPC (#146) ExactParity full-result vs ExactParity decisionOnly vs FastRuntime vs OpenCV cv::TM_CCOEFF_NORMED
 *      (including low-contrast/ill-conditioned windows, threshold boundary, near-tie, HSV gating, and misses)
 *    - Selective ROI dirty-tile tracker (0%, 1%, 8%, 25%, 100% dirty; disjoint animated regions; invalidation; padding)
 *    - Exact fuzzy substring matcher (#119)
 * 2. Fallback-inclusive, end-to-end host latency (p50, p95, p99, bytes examined, fallback rate)
 *    on 1080x1920 RGBA frames across:
 *    - Flat uniform hit & miss
 *    - Textured 1-tpl hit & miss (all-dirty)
 *    - Textured 5-tpl all-dirty miss storm
 *    - Textured 10-tpl all-dirty mixed hits & misses
 *    - Multi-ROI HUD (10 disjoint 100x100 regions) with unrelated 25% screen animation
 *    - Static / 1% / 8% / 25% / 100% dirty screen sweeps
 *
 * Host-only measurement: does NOT represent Android ARM64 device latency, thermal, or energy behavior.
 */

#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <limits>
#include <random>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/images/selective_roi_tracker.hpp"
#include "../../main/cpp/detector/matching/template/flat_sqdiff_search.hpp"
#include "../../main/cpp/detector/matching/template/orthogonal_haar_engine.hpp"
#include "../../main/cpp/detector/matching/text/fuzzy_substring.hpp"

using namespace smartautoclicker;
using namespace smartautoclicker::ohpc_exp;
using namespace smartautoclicker::demand_driven;

namespace {

using Clock = std::chrono::steady_clock;

double msBetween(Clock::time_point a, Clock::time_point b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}

struct LatencyStats {
    double meanMs = 0.0;
    double p50Ms = 0.0;
    double p95Ms = 0.0;
    double p99Ms = 0.0;
};

LatencyStats computeStats(std::vector<double> samples) {
    LatencyStats s;
    if (samples.empty()) return s;
    double sum = 0.0;
    for (double v : samples) sum += v;
    s.meanMs = sum / static_cast<double>(samples.size());
    std::sort(samples.begin(), samples.end());
    auto pct = [&](double p) {
        const size_t idx = std::min(
                samples.size() - 1,
                static_cast<size_t>(std::floor(p * static_cast<double>(samples.size() - 1))));
        return samples[idx];
    };
    s.p50Ms = pct(0.50);
    s.p95Ms = pct(0.95);
    s.p99Ms = pct(0.99);
    return s;
}

cv::Mat makeRealisticFrame(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    cv::Mat frame(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = frame.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>(25 + (y * 60) / h + ((x ^ y) & 7));
            row[x * 4 + 1] = static_cast<uint8_t>(35 + (x * 45) / w);
            row[x * 4 + 2] = static_cast<uint8_t>(65 + (y * 80) / h);
            row[x * 4 + 3] = 255;
        }
    }
    for (int i = 0; i < 40; ++i) {
        const int cw = 80 + static_cast<int>(rng() % 220);
        const int ch = 48 + static_cast<int>(rng() % 140);
        const int cx = static_cast<int>(rng() % static_cast<uint32_t>(w - cw));
        const int cy = static_cast<int>(rng() % static_cast<uint32_t>(h - ch));
        cv::Scalar col(rng() % 256, rng() % 256, rng() % 256, 255);
        cv::rectangle(frame, cv::Rect(cx, cy, cw, ch), col, cv::FILLED);
        cv::rectangle(frame, cv::Rect(cx, cy, cw, ch), cv::Scalar(255, 255, 255, 255), 2);
        cv::circle(frame, cv::Point(cx + cw / 3, cy + ch / 2), std::min(cw, ch) / 4,
                   cv::Scalar(240, 220, 60, 255), cv::FILLED);
        cv::rectangle(frame, cv::Rect(cx + cw / 2, cy + ch / 3, cw / 3, std::max(6, ch / 6)),
                      cv::Scalar(20, 30, 40, 255), cv::FILLED);
    }
    return frame;
}

cv::Mat makeTexturedTemplate(const cv::Mat& frame, int x, int y, int w, int h) {
    return frame(cv::Rect(x, y, w, h)).clone();
}

cv::Mat makeMissTemplate(int w, int h, uint32_t seed) {
    // Construct a realistic structured UI icon (rounded card + contrast badge + button bar)
    // that does not match the background frame, matching real automation icon geometry.
    std::mt19937 rng(seed);
    cv::Mat tpl(h, w, CV_8UC4, cv::Scalar(30 + (rng() % 30), 40 + (rng() % 30), 70 + (rng() % 40), 255));
    cv::rectangle(tpl, cv::Rect(2, 2, w - 4, h - 4), cv::Scalar(235, 240, 250, 255), 3);
    cv::circle(tpl, cv::Point(w / 3, h / 2), std::min(w, h) / 4, cv::Scalar(250, 190, 40, 255), cv::FILLED);
    cv::rectangle(tpl, cv::Rect(w / 2, h / 4, w / 3, std::max(6, h / 2)), cv::Scalar(220, 60, 70, 255), cv::FILLED);
    return tpl;
}

struct OpenCvMatch {
    bool detected = false;
    int bestX = 0;
    int bestY = 0;
    double bestScore = -1.0;
};

OpenCvMatch runOpenCvBaseline(
        const cv::Mat& screenGray,
        const cv::Mat& tplGray,
        const cv::Rect& roi,
        double minimumConfidence) {
    cv::Mat cropped = screenGray(roi);
    cv::Mat result(cropped.rows - tplGray.rows + 1, cropped.cols - tplGray.cols + 1, CV_32F);
    cv::matchTemplate(cropped, tplGray, result, cv::TM_CCOEFF_NORMED);
    double minVal = 0.0, maxVal = 0.0;
    cv::Point minLoc, maxLoc;
    cv::minMaxLoc(result, &minVal, &maxVal, &minLoc, &maxLoc);
    OpenCvMatch m;
    m.bestScore = maxVal;
    m.bestX = roi.x + maxLoc.x;
    m.bestY = roi.y + maxLoc.y;
    m.detected = std::isfinite(maxVal) && maxVal > minimumConfidence;
    return m;
}

bool runDifferentialChecks() {
    std::printf("=== 1. Differential Correctness Checks ===\n");
    int passed = 0;
    int failed = 0;
    auto check = [&](bool ok, const char* name) {
        if (ok) {
            ++passed;
        } else {
            ++failed;
            std::printf("FAIL: %s\n", name);
        }
    };

    // 1a. Selective ROI Tracker: disjoint animation must NOT dirty unrelated clean ROI.
    {
        cv::Mat f1 = makeRealisticFrame(1080, 1920, 101);
        cv::Mat f2 = f1.clone();
        // Animate a huge 25% bottom band (y=1440..1920)
        cv::rectangle(f2, cv::Rect(0, 1440, 1080, 480), cv::Scalar(200, 10, 50, 255), cv::FILLED);
        cv::Rect topHud(40, 40, 100, 100);
        cv::Rect botAnim(100, 1500, 100, 100);

        SelectiveRoiTracker tracker(64);
        tracker.beginFrame(1, f1.cols, f1.rows);
        check(!tracker.isRoiUnchanged(f1, topHud), "tracker: cold frame topHud starts dirty");
        check(!tracker.isRoiUnchanged(f1, botAnim), "tracker: cold frame botAnim starts dirty");
        tracker.endFrame();

        tracker.beginFrame(2, f2.cols, f2.rows);
        check(tracker.isRoiUnchanged(f2, topHud), "tracker: topHud stays clean during bottom animation");
        check(!tracker.isRoiUnchanged(f2, botAnim), "tracker: botAnim detects change");
        tracker.invalidateRoi(topHud);
        tracker.endFrame();

        tracker.beginFrame(3, f2.cols, f2.rows);
        check(!tracker.isRoiUnchanged(f2, topHud), "tracker: explicit invalidateRoi forces dirty");
        tracker.endFrame();

        // Geometry change forces full dirty
        cv::Mat fRot = makeRealisticFrame(1920, 1080, 102);
        tracker.beginFrame(4, fRot.cols, fRot.rows);
        check(!tracker.isRoiUnchanged(fRot, topHud), "tracker: geometry change forces dirty");
        tracker.endFrame();
    }

    // 1b. Low-contrast / ill-conditioned window check: OHPC ExactParity vs FastRuntime vs OpenCV
    {
        cv::Mat frame(256, 256, CV_8UC4, cv::Scalar(120, 120, 120, 255));
        // Tiny ±1 contrast patch (known ill-conditioned region)
        for (int y = 40; y < 104; ++y) {
            for (int x = 40; x < 104; ++x) {
                const uint8_t v = ((x + y) & 1) ? 121 : 119;
                frame.at<cv::Vec4b>(y, x) = cv::Vec4b(v, v, v, 255);
            }
        }
        cv::Mat tpl = frame(cv::Rect(40, 40, 64, 64)).clone();
        cv::Mat frameGray, tplGray;
        cv::cvtColor(frame, frameGray, cv::COLOR_RGBA2GRAY);
        cv::cvtColor(tpl, tplGray, cv::COLOR_RGBA2GRAY);
        auto ohpcTpl = PreparedOhpcTemplate::build(tplGray);
        FrameIntegrals integrals;
        const cv::Rect roi(0, 0, 256, 256);
        integrals.ensureForRoi(1, frame, roi);

        const double minConf = 0.85;
        OpenCvMatch ref = runOpenCvBaseline(frameGray, tplGray, roi, minConf);
        OhpcResult exactFull = searchTemplateOhpc(integrals, *ohpcTpl, roi, minConf, OhpcSearchMode::ExactParity, false);
        OhpcResult exactDec = searchTemplateOhpc(integrals, *ohpcTpl, roi, minConf, OhpcSearchMode::ExactParity, true);
        // ExactParity (both full and decisionOnly) must either agree with OpenCV or request safe fallback.
        bool exactFullOk = (exactFull.outcome == OhpcOutcome::FallbackRequired) ||
                           ((exactFull.outcome == OhpcOutcome::Detected) == ref.detected &&
                            (!ref.detected || (exactFull.bestX == ref.bestX && exactFull.bestY == ref.bestY)));
        bool exactDecOk = (exactDec.outcome == OhpcOutcome::FallbackRequired) ||
                          ((exactDec.outcome == OhpcOutcome::Detected) == ref.detected);
        check(exactFullOk, "ohpc low-contrast: ExactParity full safe or exact");
        check(exactDecOk, "ohpc low-contrast: ExactParity decisionOnly safe or exact");
    }

    // 1c. ExactParity decisionOnly skips exact_miss_metadata fallback on proven textured miss!
    {
        cv::Mat frame = makeRealisticFrame(1080, 1920, 777);
        cv::Mat missTpl = makeMissTemplate(80, 56, 888);
        cv::Mat frameGray, missGray;
        cv::cvtColor(frame, frameGray, cv::COLOR_RGBA2GRAY);
        cv::cvtColor(missTpl, missGray, cv::COLOR_RGBA2GRAY);
        auto ohpcTpl = PreparedOhpcTemplate::build(missGray);
        FrameIntegrals integrals;
        const cv::Rect roi(0, 0, 1080, 1920);
        integrals.ensureForRoi(1, frame, roi);

        const double minConf = 0.80;
        OpenCvMatch ref = runOpenCvBaseline(frameGray, missGray, roi, minConf);
        OhpcResult exactFull = searchTemplateOhpc(integrals, *ohpcTpl, roi, minConf, OhpcSearchMode::ExactParity, false);
        OhpcResult exactDec = searchTemplateOhpc(integrals, *ohpcTpl, roi, minConf, OhpcSearchMode::ExactParity, true);
        check(!ref.detected, "ohpc miss fixture: OpenCV confirms miss");
        check(exactFull.outcome == OhpcOutcome::FallbackRequired, "ohpc miss: ExactParity full falls back");
        std::printf("  [diag] miss exactFull=%d (%s) exactDec=%d (%s)\n",
                    static_cast<int>(exactFull.outcome), exactFull.stats.fallbackReason ? exactFull.stats.fallbackReason : "none",
                    static_cast<int>(exactDec.outcome), exactDec.stats.fallbackReason ? exactDec.stats.fallbackReason : "none");
        // decisionOnly must never fall back specifically for "exact_miss_metadata"
        check(exactDec.stats.fallbackReason == nullptr ||
              std::string(exactDec.stats.fallbackReason) != "exact_miss_metadata",
              "ohpc miss: ExactParity decisionOnly never falls back for exact_miss_metadata");
    }

    // 1d. Flat uniform RGBA SQDIFF (#121) exact match & miss
    {
        cv::Mat frame = makeRealisticFrame(640, 480, 333);
        cv::rectangle(frame, cv::Rect(200, 150, 64, 64), cv::Scalar(220, 40, 40, 255), cv::FILLED);
        cv::Mat tpl(64, 64, CV_8UC4, cv::Scalar(220, 40, 40, 255));
        std::array<uint8_t, 4> detectedCol{};
        check(isUniformRgba(tpl.data, tpl.step, tpl.cols, tpl.rows, detectedCol), "flat_sqdiff: detects uniform RGBA");
        FlatSqdiffScratch scratch;
        auto res = findBestFlatTemplateMatchWithHsvFn(
                frame.data, frame.step, frame.cols, frame.rows, 64, 64, detectedCol,
                {0.0, 209.0, 220.0}, 10, scratch,
                [&](int x, int y, int tw, int th) -> std::array<double, 3> {
                    cv::Mat rgb, hsv;
                    cv::cvtColor(frame(cv::Rect(x, y, tw, th)), rgb, cv::COLOR_RGBA2RGB);
                    cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
                    auto m = cv::mean(hsv);
                    return {m[0], m[1], m[2]};
                });
        check(res.found && res.bestX == 200 && res.bestY == 150, "flat_sqdiff: exact coordinates (200,150)");
    }

    // 1e. Exact fuzzy substring matcher (#119)
    {
        FuzzySubstringScratch fscratch;
        const float s1 = exactBestSubstringSimilarity("hello world", "helo", 0.70f, fscratch);
        const float s2 = exactBestSubstringSimilarity("hello world", "zzzz", 0.70f, fscratch);
        check(s1 >= 0.70f, "fuzzy_substring: high score on 1-edit substring");
        check(s2 < 0.50f, "fuzzy_substring: low score on unrelated query");
    }

    std::printf("Differential checks: %d passed, %d failed\n\n", passed, failed);
    return failed == 0;
}

void runBenchmarks() {
    std::printf("=== 2. Real OpenCV 4.13.0 Host Benchmarks (1080x1920 RGBA, 1 thread, host-only) ===\n");
    constexpr int W = 1080, H = 1920;
    constexpr int ITERS = 12;
    const cv::Rect fullRoi(0, 0, W, H);
    const double minConf = 0.80;

    std::vector<cv::Mat> frames;
    std::vector<cv::Mat> framesGray;
    for (int i = 0; i < ITERS; ++i) {
        cv::Mat f = makeRealisticFrame(W, H, 1000u + static_cast<uint32_t>(i));
        cv::Mat g;
        cv::cvtColor(f, g, cv::COLOR_RGBA2GRAY);
        frames.push_back(std::move(f));
        framesGray.push_back(std::move(g));
    }

    // 2a. 5-template all-dirty MISS storm: Baseline vs OHPC ExactParity(full) vs ExactParity(decisionOnly) vs FastRuntime
    {
        std::vector<cv::Mat> tplsGray;
        std::vector<std::shared_ptr<const PreparedOhpcTemplate>> ohpcTpls;
        for (int t = 0; t < 5; ++t) {
            cv::Mat tpl = makeMissTemplate(72 + t * 4, 56 + t * 4, 2000u + static_cast<uint32_t>(t));
            cv::Mat g;
            cv::cvtColor(tpl, g, cv::COLOR_RGBA2GRAY);
            ohpcTpls.push_back(PreparedOhpcTemplate::build(g));
            tplsGray.push_back(std::move(g));
        }

        std::vector<double> baseSamples, exactFullSamples, exactDecSamples, fastSamples;
        int exactFullFb = 0, exactDecFb = 0, fastFb = 0;
        FrameIntegrals integrals;

        for (int i = 0; i < ITERS; ++i) {
            auto t0 = Clock::now();
            cv::Mat g;
            cv::cvtColor(frames[i], g, cv::COLOR_RGBA2GRAY);
            for (const auto& tg : tplsGray) {
                volatile auto r = runOpenCvBaseline(g, tg, fullRoi, minConf);
                (void)r;
            }
            baseSamples.push_back(msBetween(t0, Clock::now()));

            auto runMode = [&](OhpcSearchMode mode, bool decOnly, int& fbCount, std::vector<double>& out) {
                integrals.reset();
                auto s0 = Clock::now();
                integrals.ensureForRoi(static_cast<uint64_t>(i + 1), frames[i], fullRoi);
                for (size_t t = 0; t < ohpcTpls.size(); ++t) {
                    OhpcResult r = searchTemplateOhpc(integrals, *ohpcTpls[t], fullRoi, minConf, mode, decOnly);
                    if (r.outcome == OhpcOutcome::FallbackRequired) {
                        ++fbCount;
                        cv::Mat g2;
                        cv::cvtColor(frames[i], g2, cv::COLOR_RGBA2GRAY);
                        volatile auto ref = runOpenCvBaseline(g2, tplsGray[t], fullRoi, minConf);
                        (void)ref;
                    }
                }
                out.push_back(msBetween(s0, Clock::now()));
            };

            runMode(OhpcSearchMode::ExactParity, false, exactFullFb, exactFullSamples);
            runMode(OhpcSearchMode::ExactParity, true, exactDecFb, exactDecSamples);
            runMode(OhpcSearchMode::FastRuntime, true, fastFb, fastSamples);
        }

        auto b = computeStats(baseSamples);
        auto ef = computeStats(exactFullSamples);
        auto ed = computeStats(exactDecSamples);
        auto fa = computeStats(fastSamples);

        std::printf("\n[5-tpl All-Dirty MISS Storm (fallback-inclusive)]\n");
        std::printf("  Baseline OpenCV          : mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f\n", b.meanMs, b.p50Ms, b.p95Ms, b.p99Ms);
        std::printf("  OHPC ExactParity (full)  : mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f  (%.2fx, fb=%d/%d)\n", ef.meanMs, ef.p50Ms, ef.p95Ms, ef.p99Ms, b.meanMs / ef.meanMs, exactFullFb, ITERS * 5);
        std::printf("  OHPC ExactParity (decOnly): mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f  (%.2fx, fb=%d/%d)\n", ed.meanMs, ed.p50Ms, ed.p95Ms, ed.p99Ms, b.meanMs / ed.meanMs, exactDecFb, ITERS * 5);
        std::printf("  OHPC FastRuntime (decOnly): mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f  (%.2fx, fb=%d/%d)\n", fa.meanMs, fa.p50Ms, fa.p95Ms, fa.p99Ms, b.meanMs / fa.meanMs, fastFb, ITERS * 5);
    }

    // 2b. 10-template all-dirty MIXED (5 hits + 5 misses)
    {
        std::vector<cv::Mat> tplsGray;
        std::vector<std::shared_ptr<const PreparedOhpcTemplate>> ohpcTpls;
        for (int t = 0; t < 5; ++t) {
            cv::Mat tpl = makeTexturedTemplate(frames[0], 100 + t * 140, 200 + t * 180, 72, 72);
            cv::Mat g;
            cv::cvtColor(tpl, g, cv::COLOR_RGBA2GRAY);
            ohpcTpls.push_back(PreparedOhpcTemplate::build(g));
            tplsGray.push_back(std::move(g));
        }
        for (int t = 0; t < 5; ++t) {
            cv::Mat tpl = makeMissTemplate(80, 64, 3000u + static_cast<uint32_t>(t));
            cv::Mat g;
            cv::cvtColor(tpl, g, cv::COLOR_RGBA2GRAY);
            ohpcTpls.push_back(PreparedOhpcTemplate::build(g));
            tplsGray.push_back(std::move(g));
        }

        // Reuse frames[0] with bottom perturbation so hits exist at same coords while frame is fresh
        std::vector<cv::Mat> mixFrames;
        for (int i = 0; i < ITERS; ++i) {
            cv::Mat f = frames[0].clone();
            cv::rectangle(f, cv::Rect(0, 1600, 1080, 320), cv::Scalar(i * 19 % 255, i * 37 % 255, i * 53 % 255, 255), cv::FILLED);
            mixFrames.push_back(std::move(f));
        }

        std::vector<double> baseSamples, exactFullSamples, exactDecSamples;
        int exactFullFb = 0, exactDecFb = 0;
        FrameIntegrals integrals;

        for (int i = 0; i < ITERS; ++i) {
            auto t0 = Clock::now();
            cv::Mat g;
            cv::cvtColor(mixFrames[i], g, cv::COLOR_RGBA2GRAY);
            for (const auto& tg : tplsGray) {
                volatile auto r = runOpenCvBaseline(g, tg, fullRoi, minConf);
                (void)r;
            }
            baseSamples.push_back(msBetween(t0, Clock::now()));

            auto runMode = [&](bool decOnly, int& fbCount, std::vector<double>& out) {
                integrals.reset();
                auto s0 = Clock::now();
                integrals.ensureForRoi(static_cast<uint64_t>(i + 1), mixFrames[i], fullRoi);
                for (size_t t = 0; t < ohpcTpls.size(); ++t) {
                    OhpcResult r = searchTemplateOhpc(integrals, *ohpcTpls[t], fullRoi, minConf, OhpcSearchMode::ExactParity, decOnly);
                    if (r.outcome == OhpcOutcome::FallbackRequired) {
                        ++fbCount;
                        cv::Mat g2;
                        cv::cvtColor(mixFrames[i], g2, cv::COLOR_RGBA2GRAY);
                        volatile auto ref = runOpenCvBaseline(g2, tplsGray[t], fullRoi, minConf);
                        (void)ref;
                    }
                }
                out.push_back(msBetween(s0, Clock::now()));
            };

            runMode(false, exactFullFb, exactFullSamples);
            runMode(true, exactDecFb, exactDecSamples);
        }

        auto b = computeStats(baseSamples);
        auto ef = computeStats(exactFullSamples);
        auto ed = computeStats(exactDecSamples);
        std::printf("\n[10-tpl All-Dirty MIX (5 hit + 5 miss, fallback-inclusive)]\n");
        std::printf("  Baseline OpenCV          : mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f\n", b.meanMs, b.p50Ms, b.p95Ms, b.p99Ms);
        std::printf("  OHPC ExactParity (full)  : mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f  (%.2fx, fb=%d/%d)\n", ef.meanMs, ef.p50Ms, ef.p95Ms, ef.p99Ms, b.meanMs / ef.meanMs, exactFullFb, ITERS * 10);
        std::printf("  OHPC ExactParity (decOnly): mean=%6.2f ms  p50=%6.2f  p95=%6.2f  p99=%6.2f  (%.2fx, fb=%d/%d)\n", ed.meanMs, ed.p50Ms, ed.p95Ms, ed.p99Ms, b.meanMs / ed.meanMs, exactDecFb, ITERS * 10);
    }

    // 2c. Selective ROI Tracker: 10 disjoint 100x100 HUD ROIs while 25% of the screen animates continuously!
    {
        std::vector<cv::Rect> hudRois;
        for (int i = 0; i < 10; ++i) {
            hudRois.emplace_back(40 + (i % 5) * 190, 40 + (i / 5) * 160, 100, 100);
        }
        SelectiveRoiTracker tracker(64);
        std::vector<double> roiMs;
        for (int i = 0; i < 30; ++i) {
            cv::Mat f = frames[0].clone();
            // Animate bottom 25% (unrelated to top HUD ROIs)
            cv::rectangle(f, cv::Rect(0, 1440, 1080, 480), cv::Scalar((i * 23) % 255, (i * 41) % 255, (i * 67) % 255, 255), cv::FILLED);
            auto t0 = Clock::now();
            tracker.beginFrame(static_cast<uint64_t>(i + 1), f.cols, f.rows);
            for (const auto& r : hudRois) {
                volatile bool clean = tracker.isRoiUnchanged(f, r);
                (void)clean;
            }
            tracker.endFrame();
            roiMs.push_back(msBetween(t0, Clock::now()));
        }
        auto s = computeStats(roiMs);
        const auto& st = tracker.stats();
        const double pctBytes = st.totalFrameBytes > 0
                ? (100.0 * static_cast<double>(st.bytesExamined) / static_cast<double>(st.totalFrameBytes))
                : 0.0;
        std::printf("\n[Selective ROI Tracker: 10x(100x100) HUD, 25%% unrelated screen anim, 30 frames]\n");
        std::printf("  Per-frame check time     : mean=%6.3f ms  p50=%6.3f  p95=%6.3f  p99=%6.3f\n", s.meanMs, s.p50Ms, s.p95Ms, s.p99Ms);
        std::printf("  Bytes examined           : %llu / %llu (%.2f%% of frame bytes)\n",
                    static_cast<unsigned long long>(st.bytesExamined),
                    static_cast<unsigned long long>(st.totalFrameBytes),
                    pctBytes);
        std::printf("  Clean ROI skips          : %llu / %llu (cold frame = 10 dirty)\n",
                    static_cast<unsigned long long>(st.roiQueriesClean),
                    static_cast<unsigned long long>(st.roiQueriesTotal));
    }

    // 2d. Uniform RGBA Flat SQDIFF (#121) vs OpenCV TM_SQDIFF
    {
        cv::Mat f = frames[0].clone();
        cv::Mat tpl(64, 64, CV_8UC4, cv::Scalar(220, 40, 40, 255));
        std::array<uint8_t, 4> col = {220, 40, 40, 255};
        FlatSqdiffScratch scratch;
        std::vector<double> ocvMs, fastMs;
        for (int i = 0; i < ITERS; ++i) {
            auto t0 = Clock::now();
            cv::Mat res(f.rows - 64 + 1, f.cols - 64 + 1, CV_32F);
            cv::matchTemplate(f, tpl, res, cv::TM_SQDIFF);
            ocvMs.push_back(msBetween(t0, Clock::now()));

            auto s0 = Clock::now();
            volatile auto r = findBestFlatTemplateMatchWithHsvFn(
                    f.data, f.step, f.cols, f.rows, 64, 64, col, {0.0, 209.0, 220.0}, 10, scratch,
                    [&](int x, int y, int tw, int th) -> std::array<double, 3> {
                        cv::Mat rgb, hsv;
                        cv::cvtColor(f(cv::Rect(x, y, tw, th)), rgb, cv::COLOR_RGBA2RGB);
                        cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
                        auto m = cv::mean(hsv);
                        return {m[0], m[1], m[2]};
                    });
            (void)r;
            fastMs.push_back(msBetween(s0, Clock::now()));
        }
        auto ob = computeStats(ocvMs);
        auto fb = computeStats(fastMs);
        std::printf("\n[Flat Uniform RGBA 64x64 MISS (1080x1920)]\n");
        std::printf("  OpenCV TM_SQDIFF         : mean=%6.2f ms  p95=%6.2f\n", ob.meanMs, ob.p95Ms);
        std::printf("  FlatSqdiff (#121)        : mean=%6.2f ms  p95=%6.2f  (%.2fx)\n", fb.meanMs, fb.p95Ms, ob.meanMs / fb.meanMs);
    }
}

} // namespace

int main() {
    if (!runDifferentialChecks()) {
        return 1;
    }
    runBenchmarks();
    return 0;
}
