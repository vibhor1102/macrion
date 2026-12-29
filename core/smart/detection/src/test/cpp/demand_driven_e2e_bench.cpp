/*
 * Demand-Driven Integrated Detection Architecture — Real OpenCV 4.13.0 Byte-Exact Integration Tests & Benchmarks
 *
 * Host-only verification (does NOT represent Android ARM64 device latency, thermal, or energy behavior).
 * OCR note: Live ncnn PaddleOCR inference (changing rendered text) is NOT run in this standalone
 * OpenCV-only binary; OCR boundary-margin (marginPx = 2) ROI skipping and #119 fuzzy substring
 * exactness are verified here.
 *
 * Differential & correctness checks:
 * 1. Byte-exact single-pixel flip inside an active ROI (zero hash collision risk).
 * 2. Overlapping ROIs sharing a tile: dirtying the tile invalidates BOTH queries;
 *    evaluating Query A never falsely marks an uncached Query B clean.
 * 3. Margin expansion (marginPx = 2): pixel change 2px outside nominal ROI dirties the query.
 * 4. Query-key isolation: decisionOnly=true outcome cannot satisfy decisionOnly=false request.
 * 5. Revision/stride/geometry/explicit-invalidation resets.
 * 6. Strict retained-byte budget fails safe (reports dirty) without corrupting active tiles.
 * 7. OHPC (#146) ExactParity full vs decisionOnly vs OpenCV (including low-contrast & miss fixtures).
 * 8. Flat uniform RGBA SQDIFF (#121) bit-exact coordinate & miss parity.
 * 9. Exact fuzzy substring matcher (#119).
 *
 * Equal-work benchmarks (1080x1920 RGBA, 1 thread, fallback-inclusive):
 * - Mixed ROI capture (10x 100x100 HUD ROIs, 25% unrelated animation + periodic inside-ROI updates):
 *   Baseline OpenCV vs EXACT (byte-exact SelectiveRoiTracker + OHPC ExactParity decisionOnly).
 * - Dirty-area sweep: 0%, 1%, 8%, 25%, 100% dirty screen regions.
 * - 5-template all-dirty miss storm: Baseline vs OHPC ExactParity(full) vs ExactParity(decOnly) vs FastRuntime(decOnly).
 * - Flat uniform RGBA 64x64 miss (#121) vs OpenCV TM_SQDIFF.
 */

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <limits>
#include <random>
#include <string>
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

cv::Mat makeMissTemplate(int w, int h, uint32_t seed) {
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
    std::printf("=== 1. Byte-Exact Integration & Differential Checks ===\n");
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

    // 1a. Byte-exact single-bit flip inside active ROI + clean ROI during 25% outside animation
    {
        cv::Mat f1 = makeRealisticFrame(1080, 1920, 101);
        cv::Mat f2 = f1.clone();
        cv::rectangle(f2, cv::Rect(0, 1440, 1080, 480), cv::Scalar(200, 10, 50, 255), cv::FILLED);
        cv::Rect topHud(40, 40, 100, 100);
        cv::Rect botAnim(100, 1500, 100, 100);

        SelectiveRoiTracker tracker(64);
        uint64_t maxMod = 0;
        bool allRetained = false;

        tracker.beginFrame(1, f1.cols, f1.rows);
        check(!tracker.isRoiUnchanged(f1, topHud, 0, &maxMod, &allRetained), "byte-exact: cold topHud starts dirty");
        check(allRetained, "byte-exact: cold topHud retained");
        auto kTop = tracker.makeKey(1, 0, topHud, 10, true);
        tracker.storeQueryOutcome(kTop, CachedQueryOutcome{true, 0.99, 90, 90, 32, 32, NAN, 0});
        check(!tracker.isRoiUnchanged(f1, botAnim, 0, &maxMod, &allRetained), "byte-exact: cold botAnim starts dirty");
        tracker.endFrame();

        // Frame 2: huge unrelated bottom animation; topHud must stay byte-exact clean and hit cached outcome.
        tracker.beginFrame(2, f2.cols, f2.rows);
        check(tracker.isRoiUnchanged(f2, topHud, 0, &maxMod, &allRetained), "byte-exact: topHud clean during 25% outside anim");
        check(tracker.lookupCachedOutcome(kTop, allRetained, maxMod) != nullptr, "byte-exact: cached outcome hit on clean ROI");
        check(!tracker.isRoiUnchanged(f2, botAnim, 0, &maxMod, &allRetained), "byte-exact: botAnim dirty on change");
        tracker.endFrame();

        // Frame 3: flip a SINGLE LSB of a SINGLE pixel inside topHud.
        cv::Mat f3 = f2.clone();
        f3.at<cv::Vec4b>(77, 88)[0] ^= 1;
        tracker.beginFrame(3, f3.cols, f3.rows);
        check(!tracker.isRoiUnchanged(f3, topHud, 0, &maxMod, &allRetained), "byte-exact: 1-bit pixel flip detected");
        check(tracker.lookupCachedOutcome(kTop, allRetained, maxMod) == nullptr, "byte-exact: 1-bit flip invalidates cached outcome");
        tracker.endFrame();

        // Frame 4: explicit geometry change resets everything.
        cv::Mat fRot = makeRealisticFrame(1920, 1080, 102);
        tracker.beginFrame(4, fRot.cols, fRot.rows);
        check(!tracker.isRoiUnchanged(fRot, topHud, 0, &maxMod, &allRetained), "byte-exact: geometry change forces dirty");
        tracker.endFrame();
    }

    // 1b. Overlapping ROIs sharing a tile + query key isolation (decisionOnly=true cannot satisfy false)
    {
        cv::Mat f1 = makeRealisticFrame(640, 480, 202);
        cv::Rect roiA(30, 30, 80, 80);   // [30..109] -> tiles (0,0), (1,0), (0,1), (1,1)
        cv::Rect roiB(50, 50, 70, 70);   // [50..119] -> strictly same tiles (0..1, 0..1)
        cv::Rect roiSpill(50, 50, 80, 80); // [50..129] -> spills 2px into tile 2 (must start dirty!)
        SelectiveRoiTracker tracker(64);
        uint64_t maxMod = 0;
        bool allRetained = false;

        tracker.beginFrame(1, f1.cols, f1.rows);
        tracker.isRoiUnchanged(f1, roiA, 0, &maxMod, &allRetained);
        auto kADec = tracker.makeKey(1, 0, roiA, 10, true);
        auto kAFull = tracker.makeKey(1, 0, roiA, 10, false);
        auto kB = tracker.makeKey(1, 1, roiB, 10, false);
        tracker.storeQueryOutcome(kADec, CachedQueryOutcome{true, 0.91, 60, 60, 20, 20, NAN, 0});
        tracker.endFrame();

        tracker.beginFrame(2, f1.cols, f1.rows);
        check(tracker.isRoiUnchanged(f1, roiA, 0, &maxMod, &allRetained), "overlap: roiA clean on frame 2");
        check(tracker.lookupCachedOutcome(kADec, allRetained, maxMod) != nullptr, "key-isolation: decisionOnly=true hits");
        check(tracker.lookupCachedOutcome(kAFull, allRetained, maxMod) == nullptr, "key-isolation: decisionOnly=false MUST miss");
        check(tracker.isRoiUnchanged(f1, roiB, 0, &maxMod, &allRetained), "overlap: roiB tiles byte-exact clean");
        check(tracker.lookupCachedOutcome(kB, allRetained, maxMod) == nullptr, "overlap: uncached query B MUST miss");
        tracker.storeQueryOutcome(kB, CachedQueryOutcome{false, 0.12, 0, 0, 0, 0, NAN, 0});
        check(!tracker.isRoiUnchanged(f1, roiSpill, 0, &maxMod, &allRetained), "overlap: 2px spill into cold tile 2 MUST be dirty");
        tracker.endFrame();

        // Dirty shared tile (0,0) -> BOTH A and B must invalidate
        cv::Mat f3 = f1.clone();
        f3.at<cv::Vec4b>(55, 55)[2] ^= 0xFF;
        tracker.beginFrame(3, f3.cols, f3.rows);
        check(!tracker.isRoiUnchanged(f3, roiA, 0, &maxMod, &allRetained), "overlap: shared tile dirty invalidates A");
        check(tracker.lookupCachedOutcome(kADec, allRetained, maxMod) == nullptr, "overlap: A outcome invalidated");
        check(!tracker.isRoiUnchanged(f3, roiB, 0, &maxMod, &allRetained), "overlap: shared tile dirty invalidates B");
        check(tracker.lookupCachedOutcome(kB, allRetained, maxMod) == nullptr, "overlap: B outcome invalidated");
        tracker.endFrame();
    }

    // 1c. Preprocessing margin expansion (marginPx = 2 for OCR) + revision invalidation + budget fail-safe
    {
        cv::Mat f1 = makeRealisticFrame(320, 240, 303);
        cv::Rect ocrRoi(100, 100, 60, 40);
        SelectiveRoiTracker tracker(64);
        uint64_t maxMod = 0;
        bool allRetained = false;

        tracker.beginFrame(1, f1.cols, f1.rows);
        tracker.isRoiUnchanged(f1, ocrRoi, 2, &maxMod, &allRetained);
        auto kOcr = tracker.makeKey(4, 0, ocrRoi, 20, false);
        tracker.storeQueryOutcome(kOcr, CachedQueryOutcome{true, 0.95, 130, 120, 40, 20, 42.0, 0});
        tracker.endFrame();

        // Modify a pixel 2px left of ocrRoi (inside marginPx=2)
        cv::Mat f2 = f1.clone();
        f2.at<cv::Vec4b>(110, 98)[1] ^= 1;
        tracker.beginFrame(2, f2.cols, f2.rows);
        check(!tracker.isRoiUnchanged(f2, ocrRoi, 2, &maxMod, &allRetained), "margin: 2px outside OCR ROI dirties query");
        tracker.endFrame();

        // Query revision bump invalidates outcome without dropping retained bytes
        tracker.invalidateQueryOutcomes();
        auto kOcrNew = tracker.makeKey(4, 0, ocrRoi, 20, false);
        tracker.beginFrame(3, f2.cols, f2.rows);
        check(tracker.isRoiUnchanged(f2, ocrRoi, 2, &maxMod, &allRetained), "revision: retained bytes stay clean");
        check(tracker.lookupCachedOutcome(kOcrNew, allRetained, maxMod) == nullptr, "revision: outcome invalidated on bump");
        tracker.endFrame();

        // Tiny budget (1 byte) fails safe dirty
        SelectiveRoiTracker tiny(64, 1);
        tiny.beginFrame(1, f1.cols, f1.rows);
        check(!tiny.isRoiUnchanged(f1, ocrRoi, 0, &maxMod, &allRetained), "budget: over-budget fails safe dirty");
        check(!allRetained && tiny.stats().budgetRejections > 0, "budget: records budget rejection");
        tiny.endFrame();
    }

    // 1d. Low-contrast OHPC ExactParity vs OpenCV
    {
        cv::Mat frame(256, 256, CV_8UC4, cv::Scalar(120, 120, 120, 255));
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
        bool exactFullOk = (exactFull.outcome == OhpcOutcome::FallbackRequired) ||
                           ((exactFull.outcome == OhpcOutcome::Detected) == ref.detected &&
                            (!ref.detected || (exactFull.bestX == ref.bestX && exactFull.bestY == ref.bestY)));
        bool exactDecOk = (exactDec.outcome == OhpcOutcome::FallbackRequired) ||
                          ((exactDec.outcome == OhpcOutcome::Detected) == ref.detected);
        check(exactFullOk, "ohpc low-contrast: ExactParity full safe or exact");
        check(exactDecOk, "ohpc low-contrast: ExactParity decisionOnly safe or exact");
    }

    // 1e. Flat uniform RGBA SQDIFF (#121) + fuzzy substring (#119)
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

        FuzzySubstringScratch fscratch;
        check(exactBestSubstringSimilarity("hello world", "helo", 0.70f, fscratch) >= 0.70f, "fuzzy_substring: 1-edit match");
        check(exactBestSubstringSimilarity("hello world", "zzzz", 0.70f, fscratch) < 0.50f, "fuzzy_substring: unrelated low");
    }

    std::printf("Differential checks: %d passed, %d failed\n\n", passed, failed);
    return failed == 0;
}

void runBenchmarks() {
    std::printf("=== 2. Equal-Work Real OpenCV 4.13.0 Host Benchmarks (1080x1920 RGBA, 1 thread, host-only) ===\n");
    std::printf("NOTE: Live ncnn OCR text-recognition inference is NOT included in this standalone binary.\n\n");
    constexpr int W = 1080, H = 1920;
    const cv::Rect fullRoi(0, 0, W, H);
    const double minConf = 0.80;

    cv::Mat baseFrame = makeRealisticFrame(W, H, 1000u);

    // 2a. Mixed ROI capture: 10 disjoint 100x100 HUD ROIs, 25% unrelated animation + ROI #0 changes every 5th frame!
    {
        constexpr int FRAMES = 20;
        std::vector<cv::Rect> hudRois;
        std::vector<cv::Mat> tplsGray;
        for (int i = 0; i < 10; ++i) {
            hudRois.emplace_back(40 + (i % 5) * 190, 40 + (i / 5) * 160, 100, 100);
            cv::Mat tpl = makeMissTemplate(64, 48, 4000u + static_cast<uint32_t>(i));
            cv::Mat g;
            cv::cvtColor(tpl, g, cv::COLOR_RGBA2GRAY);
            tplsGray.push_back(std::move(g));
        }

        SelectiveRoiTracker tracker(64);
        std::vector<double> baseMs, exactRoiMs;
        int roiSkips = 0, roiEvals = 0;

        for (int i = 0; i < FRAMES; ++i) {
            cv::Mat f = baseFrame.clone();
            // Continuous 25% bottom animation outside all HUD ROIs
            cv::rectangle(f, cv::Rect(0, 1440, 1080, 480),
                          cv::Scalar((i * 23) % 255, (i * 41) % 255, (i * 67) % 255, 255), cv::FILLED);
            // Every 5th frame, mutate pixels inside HUD ROI #0
            if (i > 0 && (i % 5) == 0) {
                cv::rectangle(f, cv::Rect(60, 60, 24, 24),
                              cv::Scalar((i * 53) % 255, 10, 200, 255), cv::FILLED);
            }

            // Equal-work Baseline: evaluate all 10 HUD ROI queries with OpenCV
            auto b0 = Clock::now();
            for (size_t q = 0; q < hudRois.size(); ++q) {
                cv::Mat grayRoi;
                cv::cvtColor(f(hudRois[q]), grayRoi, cv::COLOR_RGBA2GRAY);
                volatile auto r = runOpenCvBaseline(grayRoi, tplsGray[q], cv::Rect(0, 0, hudRois[q].width, hudRois[q].height), minConf);
                (void)r;
            }
            baseMs.push_back(msBetween(b0, Clock::now()));

            // EXACT Integrated: byte-exact SelectiveRoiTracker + outcome reuse
            auto e0 = Clock::now();
            tracker.beginFrame(static_cast<uint64_t>(i + 1), f.cols, f.rows);
            for (size_t q = 0; q < hudRois.size(); ++q) {
                uint64_t maxMod = 0;
                bool allRetained = false;
                const bool clean = tracker.isRoiUnchanged(f, hudRois[q], 0, &maxMod, &allRetained);
                auto key = tracker.makeKey(1, static_cast<int>(q), hudRois[q], 20, true);
                if (clean && tracker.lookupCachedOutcome(key, allRetained, maxMod)) {
                    ++roiSkips;
                    continue;
                }
                ++roiEvals;
                cv::Mat grayRoi;
                cv::cvtColor(f(hudRois[q]), grayRoi, cv::COLOR_RGBA2GRAY);
                OpenCvMatch r = runOpenCvBaseline(grayRoi, tplsGray[q], cv::Rect(0, 0, hudRois[q].width, hudRois[q].height), minConf);
                tracker.storeQueryOutcome(key, CachedQueryOutcome{r.detected, r.bestScore, r.bestX, r.bestY, 64, 48, NAN, 0});
            }
            tracker.endFrame();
            exactRoiMs.push_back(msBetween(e0, Clock::now()));
        }

        auto bs = computeStats(baseMs);
        auto es = computeStats(exactRoiMs);
        const auto& st = tracker.stats();
        const double pctBytes = st.totalFrameBytes > 0
                ? (100.0 * static_cast<double>(st.bytesExamined) / static_cast<double>(st.totalFrameBytes))
                : 0.0;
        std::printf("[Mixed 10x(100x100) HUD ROIs: 25%% unrelated anim + ROI#0 changes every 5th frame]\n");
        std::printf("  Baseline OpenCV          : mean=%6.3f ms  p50=%6.3f  p95=%6.3f  p99=%6.3f\n", bs.meanMs, bs.p50Ms, bs.p95Ms, bs.p99Ms);
        std::printf("  EXACT Byte-Exact ROI     : mean=%6.3f ms  p50=%6.3f  p95=%6.3f  p99=%6.3f  (%.2fx)\n", es.meanMs, es.p50Ms, es.p95Ms, es.p99Ms, bs.meanMs / es.meanMs);
        std::printf("  Skipped / Evaluated      : %d skipped, %d evaluated (10 cold + 3 ROI#0 updates = 13 expected)\n", roiSkips, roiEvals);
        std::printf("  Bytes examined           : %llu / %llu (%.2f%% of frame bytes), retained=%llu bytes\n\n",
                    static_cast<unsigned long long>(st.bytesExamined),
                    static_cast<unsigned long long>(st.totalFrameBytes),
                    pctBytes,
                    static_cast<unsigned long long>(st.retainedBytes));
    }

    // 2b. Dirty-area sweep (0%, 1%, 8%, 25%, 100%) on byte-exact SelectiveRoiTracker watching 10 HUD ROIs
    {
        std::vector<cv::Rect> hudRois;
        for (int i = 0; i < 10; ++i) hudRois.emplace_back(40 + (i % 5) * 190, 40 + (i / 5) * 160, 100, 100);
        const std::array<int, 5> dirtyPcts = {0, 1, 8, 25, 100};
        std::printf("[Dirty-Area Sweep (10x 100x100 HUD ROIs, byte-exact memcmp)]\n");
        for (int pct : dirtyPcts) {
            SelectiveRoiTracker tracker(64);
            tracker.beginFrame(1, W, H);
            for (const auto& r : hudRois) tracker.isRoiUnchanged(baseFrame, r);
            tracker.endFrame();

            cv::Mat next = baseFrame.clone();
            if (pct > 0) {
                const int dirtyH = std::max(1, (H * pct) / 100);
                cv::rectangle(next, cv::Rect(0, 0, W, dirtyH), cv::Scalar(12, 234, 56, 255), cv::FILLED);
            }
            auto t0 = Clock::now();
            tracker.beginFrame(2, W, H);
            int cleanCount = 0;
            for (const auto& r : hudRois) {
                if (tracker.isRoiUnchanged(next, r)) ++cleanCount;
            }
            tracker.endFrame();
            const double ms = msBetween(t0, Clock::now());
            std::printf("  %3d%% top-band dirty      : %.3f ms  clean=%2d/10  dirty=%2d/10\n",
                        pct, ms, cleanCount, 10 - cleanCount);
        }
        std::printf("\n");
    }

    // 2c. 5-template all-dirty MISS storm (OHPC ExactParity full vs decisionOnly vs FastRuntime)
    {
        constexpr int ITERS = 8;
        std::vector<cv::Mat> frames;
        for (int i = 0; i < ITERS; ++i) frames.push_back(makeRealisticFrame(W, H, 5000u + static_cast<uint32_t>(i)));
        std::vector<cv::Mat> tplsGray;
        std::vector<std::shared_ptr<const PreparedOhpcTemplate>> ohpcTpls;
        for (int t = 0; t < 5; ++t) {
            cv::Mat tpl = makeMissTemplate(72 + t * 4, 56 + t * 4, 6000u + static_cast<uint32_t>(t));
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

        std::printf("[5-tpl All-Dirty MISS Storm (fallback-inclusive)]\n");
        std::printf("  Baseline OpenCV          : mean=%6.2f ms  p50=%6.2f  p95=%6.2f\n", b.meanMs, b.p50Ms, b.p95Ms);
        std::printf("  OHPC ExactParity (full)  : mean=%6.2f ms  p50=%6.2f  p95=%6.2f  (%.2fx, fb=%d/%d)\n", ef.meanMs, ef.p50Ms, ef.p95Ms, b.meanMs / ef.meanMs, exactFullFb, ITERS * 5);
        std::printf("  OHPC ExactParity (decOnly): mean=%6.2f ms  p50=%6.2f  p95=%6.2f  (%.2fx, fb=%d/%d)\n", ed.meanMs, ed.p50Ms, ed.p95Ms, b.meanMs / ed.meanMs, exactDecFb, ITERS * 5);
        std::printf("  OHPC FastRuntime (decOnly): mean=%6.2f ms  p50=%6.2f  p95=%6.2f  (%.2fx, fb=%d/%d)\n\n", fa.meanMs, fa.p50Ms, fa.p95Ms, b.meanMs / fa.meanMs, fastFb, ITERS * 5);
    }

    // 2d. Uniform RGBA Flat SQDIFF (#121)
    {
        constexpr int ITERS = 8;
        cv::Mat tpl(64, 64, CV_8UC4, cv::Scalar(220, 40, 40, 255));
        std::array<uint8_t, 4> col = {220, 40, 40, 255};
        FlatSqdiffScratch scratch;
        std::vector<double> ocvMs, fastMs;
        for (int i = 0; i < ITERS; ++i) {
            auto t0 = Clock::now();
            cv::Mat res(baseFrame.rows - 64 + 1, baseFrame.cols - 64 + 1, CV_32F);
            cv::matchTemplate(baseFrame, tpl, res, cv::TM_SQDIFF);
            ocvMs.push_back(msBetween(t0, Clock::now()));

            auto s0 = Clock::now();
            volatile auto r = findBestFlatTemplateMatchWithHsvFn(
                    baseFrame.data, baseFrame.step, baseFrame.cols, baseFrame.rows, 64, 64, col, {0.0, 209.0, 220.0}, 10, scratch,
                    [&](int x, int y, int tw, int th) -> std::array<double, 3> {
                        cv::Mat rgb, hsv;
                        cv::cvtColor(baseFrame(cv::Rect(x, y, tw, th)), rgb, cv::COLOR_RGBA2RGB);
                        cv::cvtColor(rgb, hsv, cv::COLOR_RGB2HSV);
                        auto m = cv::mean(hsv);
                        return {m[0], m[1], m[2]};
                    });
            (void)r;
            fastMs.push_back(msBetween(s0, Clock::now()));
        }
        auto ob = computeStats(ocvMs);
        auto fb = computeStats(fastMs);
        std::printf("[Flat Uniform RGBA 64x64 MISS (1080x1920)]\n");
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
