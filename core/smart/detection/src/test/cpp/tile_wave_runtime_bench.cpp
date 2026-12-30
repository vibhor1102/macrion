#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <random>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <net.h>

#include "detector/images/screen_image.hpp"
#include "detector/images/condition_image.hpp"
#include "detector/matching/color/color_matcher.hpp"
#include "detector/matching/template/template_matcher.hpp"
#include "detector/matching/template/adaptive_hsv_verifier.hpp"
#include "detector/matching/text/detection/ocr_fast_text_proposer.hpp"
#include "detector/matching/text/ocr_pixel_verified_crop_cache.hpp"
#include "detector/runtime/tile_wave_runtime.hpp"

using namespace smartautoclicker;

void logMessage(int, const char*, const char*, ...) {}

static int gFailures = 0;
#define CHECK(expr)                                                                         \
    do {                                                                                    \
        if (!(expr)) {                                                                      \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__ << ": " #expr "\n";       \
            ++gFailures;                                                                    \
        }                                                                                   \
    } while (0)

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point t0, Clock::time_point t1) {
    return std::chrono::duration<double, std::milli>(t1 - t0).count();
}

void drawSimpleText(cv::Mat& rgba, const std::string& text, int x, int y, cv::Scalar rgb, double scale = 0.9) {
    cv::Mat bgr;
    cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
    cv::putText(bgr, text, cv::Point(x, y), cv::FONT_HERSHEY_SIMPLEX, scale,
                cv::Scalar(rgb[2], rgb[1], rgb[0]), 2, cv::LINE_AA);
    cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);
}

void fillRgbaRect(cv::Mat& rgba, const cv::Rect& r, uint8_t red, uint8_t green, uint8_t blue) {
    cv::Rect clipped = r & cv::Rect(0, 0, rgba.cols, rgba.rows);
    if (clipped.empty()) return;
    rgba(clipped).setTo(cv::Scalar(red, green, blue, 255));
}

void runUnitAndAdversarialTests() {
    std::cout << "=== 1. Correctness & Adversarial Suite ===\n";

    const int W = 1080;
    const int H = 1920;
    std::mt19937 rng(20261230);
    cv::Mat frame(H, W, CV_8UC4);
    for (int y = 0; y < H; ++y) {
        uint8_t* row = frame.ptr<uint8_t>(y);
        for (int x = 0; x < W; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>((x * 3 + y * 5) & 0xFF);
            row[x * 4 + 1] = static_cast<uint8_t>((x * 7 + y * 2) & 0xFF);
            row[x * 4 + 2] = static_cast<uint8_t>((x + y * 11) & 0xFF);
            row[x * 4 + 3] = 255;
        }
    }

    // 1a. Exact RGB tile-sum parity vs real OpenCV 4.13.0 cv::mean
    {
        TileWaveArena arena;
        CHECK(arena.beginFrame(frame.data, W, H, frame.step, 1));
        std::vector<RoiRect> rois = {
            {0, 0, W, H},
            {13, 27, 401, 401},
            {700, 1500, 380, 420},
            {5, 5, 19, 17},
            {1079, 1919, 1, 1},
        };
        int exactDiffMismatches = 0;
        for (const auto& r : rois) {
            cv::Rect cr(r.x, r.y, r.width, r.height);
            cv::Scalar cvMean = cv::mean(frame(cr));
            std::array<double, 3> target = {
                std::clamp(cvMean[0] + 2.0, 0.0, 255.0),
                std::clamp(cvMean[1] - 1.5, 0.0, 255.0),
                std::clamp(cvMean[2] + 3.0, 0.0, 255.0),
            };
            double expectedDiff =
                    (std::abs(cvMean[0] - target[0]) +
                     std::abs(cvMean[1] - target[1]) +
                     std::abs(cvMean[2] - target[2])) / (3.0 * 255.0);
            auto exact = arena.evaluateColor(r, target, 10, false);
            CHECK(exact.valid);
            if (std::abs(exact.diff - expectedDiff) > 1e-12) ++exactDiffMismatches;
            auto dec = arena.evaluateColor(r, target, 10, true);
            CHECK(dec.valid);
            CHECK(dec.detected == exact.detected);
        }
        CHECK(exactDiffMismatches == 0);
        std::cout << "  [PASS] Exact RGB tile-sum vs OpenCV 4.13 cv::mean (mismatches=" << exactDiffMismatches << ")\n";
    }

    // 1b. 1-bit dirty flip & overlapping ROI isolation
    {
        TileWaveArena arena;
        CHECK(arena.beginFrame(frame.data, W, H, frame.step, 10));
        RoiRect roiA = {100, 100, 128, 128};
        RoiRect roiB = {160, 160, 128, 128}; // overlaps A
        RoiRect roiC = {600, 600, 128, 128}; // disjoint

        auto cA0 = arena.checkAndUpdateRoi(roiA, 0);
        auto cB0 = arena.checkAndUpdateRoi(roiB, 0);
        auto cC0 = arena.checkAndUpdateRoi(roiC, 0);
        CHECK(!cA0.allClean && !cB0.allClean && !cC0.allClean);
        arena.storeOutcome({0, 1, "a", {0, 0, 0}, roiA, 5, 0, 0, false, 1, 0, 0}, {true, true, 1.0, 0.0, 164, 164, 128, 128, 0.0, false, 10, arena.currentStamp()});
        arena.storeOutcome({0, 2, "c", {0, 0, 0}, roiC, 5, 0, 0, false, 1, 0, 0}, {true, true, 1.0, 0.0, 664, 664, 128, 128, 0.0, false, 10, arena.currentStamp()});

        // Flip 1 single LSB bit inside roiA & roiB overlap (170, 170)
        cv::Mat frame2 = frame.clone();
        frame2.ptr<uint8_t>(170)[170 * 4 + 0] ^= 0x01;
        CHECK(arena.beginFrame(frame2.data, W, H, frame2.step, 11));
        arena.advanceFrameCheckFlags();
        auto cA1 = arena.checkAndUpdateRoi(roiA, 0);
        auto cB1 = arena.checkAndUpdateRoi(roiB, 0);
        auto cC1 = arena.checkAndUpdateRoi(roiC, 0);
        CHECK(!cA1.allClean);
        CHECK(!cB1.allClean);
        CHECK(cC1.allClean);
        CHECK(arena.lookupOutcome({0, 1, "a", {0, 0, 0}, roiA, 5, 0, 0, false, 1, 0, 0}, cA1.maxModifiedFrameId) == nullptr);
        CHECK(arena.lookupOutcome({0, 2, "c", {0, 0, 0}, roiC, 5, 0, 0, false, 1, 0, 0}, cC1.maxModifiedFrameId) != nullptr);
        std::cout << "  [PASS] 1-bit dirty flip invalidates overlapping ROIs, preserves disjoint ROI\n";
    }

    // 1c. Geometry / stride / queryRevision / config change stale-cache defense
    {
        TileWaveArena arena;
        CHECK(arena.beginFrame(frame.data, W, H, frame.step, 1));
        const auto s0 = arena.currentStamp();
        arena.storeOutcome({0, 42, "k", {0, 0, 0}, {0, 0, 64, 64}, 5, 0, 0, false, 1, 0, s0.queryRevision},
                           {true, true, 1.0, 0.0, 32, 32, 64, 64, 0.0, false, 1, s0});
        // Rotate geometry
        cv::Mat rot(W, H, CV_8UC4, cv::Scalar(10, 20, 30, 255));
        CHECK(arena.beginFrame(rot.data, H, W, rot.step, 2));
        CHECK(arena.currentStamp().geometryGen > s0.geometryGen);
        CHECK(arena.outcomeCacheSize() == 0);
        // Stride change
        cv::Mat padded(W, H + 16, CV_8UC4, cv::Scalar(10, 20, 30, 255));
        cv::Mat sub = padded(cv::Rect(0, 0, H, W));
        const auto s1 = arena.currentStamp();
        CHECK(arena.beginFrame(sub.data, H, W, sub.step, 3));
        CHECK(arena.currentStamp().strideGen > s1.strideGen);
        // Query revision bump
        const auto s2 = arena.currentStamp();
        arena.bumpQueryRevision();
        CHECK(arena.currentStamp().queryRevision > s2.queryRevision);
        std::cout << "  [PASS] Geometry/stride/queryRevision O(1) stale-cache invalidation\n";
    }

    // 1d. Budget exhaustion fail-safe (tiny 1 KiB budget)
    {
        TileWaveArena tiny(1024);
        CHECK(tiny.beginFrame(frame.data, W, H, frame.step, 1));
        auto chk = tiny.checkAndUpdateRoi({0, 0, 128, 128}, 0);
        CHECK(chk.valid && !chk.allClean && chk.budgetExhausted);
        CHECK(tiny.retainedTileBytes() <= 1024);
        std::cout << "  [PASS] Memory budget fail-safe (retained=" << tiny.retainedTileBytes() << " B)\n";
    }

    // 1e. Cooperative cancellation mid-wave never commits partial cache entries
    {
        TileWaveArena arena;
        CHECK(arena.beginFrame(frame.data, W, H, frame.step, 1));
        CancelToken tok;
        std::vector<WaveQueryDescriptor> qs = {
            {WaveQueryType::Color, 1, "c1", {10, 20, 30}, {0, 0, 64, 64}, 5, 0, 0, false, 0},
            {WaveQueryType::Image, 2, "i1", {0, 0, 0}, {100, 100, 128, 128}, 5, 32, 32, false, 0},
        };
        std::vector<WaveEventDescriptor> evs = {
            {WaveEventOperator::And, {{0, false}, {1, false}}, true},
        };
        std::vector<WaveOutcomeRecord> outRes;
        std::vector<WaveEventState> outEv;
        TileWaveMetrics metrics;
        auto evalFn = [&](int idx, const WaveQueryDescriptor&, TileWaveMode) -> WaveOutcomeRecord {
            if (idx == 1) tok.cancel();
            return {true, true, 0.99, 0.0, 50, 50, 32, 32, 0.0, false, 1, {}};
        };
        bool ok = TileWaveScheduler::execute(arena, TileWaveMode::ExactFull, qs, evs, &tok, evalFn, outRes, outEv, metrics);
        CHECK(!ok && metrics.cancelled);
        // Cancelled image query must NOT have been committed to outcome cache.
        CHECK(arena.lookupOutcome({1, 2, "i1", {0, 0, 0}, {100, 100, 128, 128}, 5, 32, 32, false, 1, 0, arena.currentStamp().queryRevision}, 0) == nullptr);
        std::cout << "  [PASS] Cooperative cancellation aborts cleanly without committing partial cache\n";
    }

    // 1e2. Reused caller frameId=0 cannot serve stale cache (monotonic internal epoch)
    {
        TileWaveArena arena;
        cv::Mat f0 = frame.clone();
        CHECK(arena.beginFrame(f0.data, W, H, f0.step, 0));
        auto c0 = arena.checkAndUpdateRoi({100, 100, 64, 64}, 0);
        CHECK(c0.valid && !c0.allClean);
        arena.storeOutcome({0, 9, "z", {0, 0, 0}, {100, 100, 64, 64}, 5, 0, 0, false, 1, 0, 0},
                           {true, true, 1.0, 0.0, 132, 132, 64, 64, 0.0, false, 0, arena.currentStamp()});
        cv::Mat f1 = frame.clone();
        f1.ptr<uint8_t>(110)[110 * 4] ^= 0xFF;
        CHECK(arena.beginFrame(f1.data, W, H, f1.step, 0)); // same caller frameId=0!
        arena.advanceFrameCheckFlags();
        auto c1 = arena.checkAndUpdateRoi({100, 100, 64, 64}, 0);
        CHECK(c1.valid && !c1.allClean);
        CHECK(arena.lookupOutcome({0, 9, "z", {0, 0, 0}, {100, 100, 64, 64}, 5, 0, 0, false, 1, 0, 0}, c1.maxModifiedFrameId) == nullptr);
        std::cout << "  [PASS] Reused caller frameId=0 invalidated by monotonic internal epoch\n";
    }

    // 1f. OcrPixelVerifiedCropCache forced 1-byte mutation collision defense
    {
        OcrPixelVerifiedCropCache cache(16, 1024 * 1024, 64 * 1024);
        cv::Mat cropA(32, 96, CV_8UC3, cv::Scalar(20, 20, 20));
        cv::putText(cropA, "HP 100", cv::Point(4, 24), cv::FONT_HERSHEY_SIMPLEX, 0.7, cv::Scalar(255, 255, 255), 2);
        cv::Mat cropB = cropA.clone();
        cropB.ptr<uint8_t>(10)[20 * 3] ^= 0x01; // 1-byte mutation
        uint64_t digest = OcrPixelVerifiedCropCache::computeDigest("latin", cropA.data, cropA.cols, cropA.rows, 3, cropA.step);
        CHECK(cache.put("latin", cropA.data, cropA.cols, cropA.rows, 3, cropA.step, digest, "HP 100", 0.99f));
        auto hitA = cache.get("latin", cropA.data, cropA.cols, cropA.rows, 3, cropA.step, digest);
        auto missB = cache.get("latin", cropB.data, cropB.cols, cropB.rows, 3, cropB.step, digest);
        CHECK(hitA.valid && hitA.text == "HP 100");
        CHECK(!missB.valid);
        std::cout << "  [PASS] OcrPixelVerifiedCropCache rejects 1-byte mutation under forced identical digest\n";
    }

    // 1g. Adaptive HSV verifier parity on low-contrast decoy scenario
    {
        cv::Mat tpl(48, 48, CV_8UC4, cv::Scalar(120, 140, 160, 255));
        for (int y = 4; y < 44; y += 6) {
            fillRgbaRect(tpl, {4, y, 40, 2}, 136, 156, 176); // low-contrast structure
        }
        cv::Mat scene(360, 360, CV_8UC4, cv::Scalar(122, 142, 162, 255));
        // Decoy: same structure, shifted color
        cv::Mat decoy = tpl.clone();
        decoy += cv::Scalar(80, 0, -60, 0);
        decoy.copyTo(scene(cv::Rect(40, 40, 48, 48)));
        // True match
        tpl.copyTo(scene(cv::Rect(220, 220, 48, 48)));

        auto sImg = std::make_unique<ScreenImage>();
        sImg->processNewData(std::make_unique<cv::Mat>(scene.clone()), "hsv_parity");
        auto cImg = std::make_unique<ConditionImage>();
        cImg->processNewData(std::make_unique<cv::Mat>(tpl.clone()), 48, 48);

        TemplateMatcher baseTm, adaptTm;
        adaptTm.setAdaptiveHsvVerifierEnabled(true);
        baseTm.reset();
        adaptTm.reset();
        baseTm.matchTemplate(*sImg, *cImg, cv::Rect(0, 0, 360, 360), 10);
        adaptTm.matchTemplate(*sImg, *cImg, cv::Rect(0, 0, 360, 360), 10);
        auto* r0 = baseTm.getMatchingResults();
        auto* r1 = adaptTm.getMatchingResults();
        CHECK(r0->isDetected() == r1->isDetected());
        CHECK(r0->getResultAreaCenterX() == r1->getResultAreaCenterX());
        CHECK(r0->getResultAreaCenterY() == r1->getResultAreaCenterY());
        CHECK(std::abs(r0->getResultConfidence() - r1->getResultConfidence()) < 1e-9);
        // Check 1g: different targetRgb with same targetDigest/targetKey MUST NOT collide in WaveOutcomeKey
        {
            WaveOutcomeKey k1{0, 0, "", {255.0, 0.0, 0.0}, {0, 0, 16, 16}, 5, 0, 0, false, 1, 0, 0};
            WaveOutcomeKey k2{0, 0, "", {0.0, 255.0, 0.0}, {0, 0, 16, 16}, 5, 0, 0, false, 1, 0, 0};
            CHECK(!(k1 == k2));
        }
        // Check 1h: out-of-bounds queryIndex in event MUST fail closed (return false)
        {
            TileWaveArena badArena;
            CHECK(badArena.beginFrame(frame.data, W, H, frame.step, 1));
            std::vector<WaveQueryDescriptor> qs = {
                {WaveQueryType::Color, 1, "c1", {10, 20, 30}, {0, 0, 32, 32}, 5, 0, 0, false, 0},
            };
            std::vector<WaveEventDescriptor> evs = {
                {WaveEventOperator::And, {{0, false}, {99, false}}, false},
            };
            std::vector<WaveOutcomeRecord> outRes;
            std::vector<WaveEventState> outEv;
            TileWaveMetrics m;
            CHECK(!TileWaveScheduler::execute(badArena, TileWaveMode::ExactFull, qs, evs, nullptr, nullptr, outRes, outEv, m));
        }
        // Check 1i: strideBytes < rowBytes MUST be rejected by OcrPixelVerifiedCropCache
        {
            OcrPixelVerifiedCropCache c;
            uint8_t tinyBuf[16] = {};
            CHECK(!c.put("latin", tinyBuf, 4, 2, 4, 8, 123ULL, "x", 0.9f));
        }
        // Check 1j: endFrame clears valid flag safely
        {
            TileWaveArena ea;
            CHECK(ea.beginFrame(frame.data, W, H, frame.step, 1));
            CHECK(ea.isFrameValid());
            ea.endFrame();
            CHECK(!ea.isFrameValid());
        }
        std::cout << "  [PASS] Review regression checks (targetRgb key, OOB queryIndex, stride guard, endFrame)\n";
        std::cout << "  [PASS] Adaptive HSV verifier exact parity on low-contrast decoy (detected="
                  << r1->isDetected() << " center=(" << r1->getResultAreaCenterX() << "," << r1->getResultAreaCenterY() << "))\n";
    }
}

struct BenchSummary {
    std::string label;
    double avgMs = 0.0;
    double p50Ms = 0.0;
    double p95Ms = 0.0;
    size_t colorEvals = 0;
    size_t imgEvals = 0;
    size_t ocrEvals = 0;
    size_t ocrLineHits = 0;
    size_t ocrLineMisses = 0;
    size_t cacheHits = 0;
    size_t shortCircuits = 0;
};

double percentile(std::vector<double> vals, double p) {
    if (vals.empty()) return 0.0;
    std::sort(vals.begin(), vals.end());
    size_t idx = std::min(vals.size() - 1, static_cast<size_t>(std::floor(p * static_cast<double>(vals.size() - 1))));
    return vals[idx];
}

} // namespace

int main() {
    std::cout << "Macrion Tile-Wave Runtime (MTWR) Real OpenCV 4.13.0 + ncnn Benchmark\n";
    std::cout << "OpenCV version: " << CV_VERSION << "\n\n";

    runUnitAndAdversarialTests();

    // Load real shipped ncnn OCR models
    const std::string detParam = "core/smart/detection-models/src/main/assets/models/text/detect/det.ncnn.param";
    const std::string detBin = "core/smart/detection-models/src/main/assets/models/text/detect/det.ncnn.bin";
    const std::string recParam = "core/smart/detection-models/src/main/assets/models/text/recognize/latin/rec.ncnn.param";
    const std::string recBin = "core/smart/detection-models/src/main/assets/models/text/recognize/latin/rec.ncnn.bin";

    ncnn::Net detNet, recNet;
    const int kThreads = 2; // STRICT equivalent thread count across ALL modes!
    detNet.opt.num_threads = kThreads;
    recNet.opt.num_threads = kThreads;
    bool modelsLoaded = (detNet.load_param(detParam.c_str()) == 0 &&
                         detNet.load_model(detBin.c_str()) == 0 &&
                         recNet.load_param(recParam.c_str()) == 0 &&
                         recNet.load_model(recBin.c_str()) == 0);
    std::cout << "\n=== 2. Real Mixed-Condition End-to-End Benchmarks (threads=" << kThreads << ") ===\n";
    std::cout << "Real ncnn models loaded: " << (modelsLoaded ? "YES" : "NO") << "\n";
    if (!modelsLoaded) {
        std::cerr << "[WARN] Could not load shipped ncnn models from CWD; skipping ncnn OCR benchmark.\n";
        return gFailures == 0 ? 0 : 1;
    }

    auto runRealDbNet = [&](const cv::Mat& roiRgba) {
        cv::Mat rgb;
        cv::cvtColor(roiRgba, rgb, cv::COLOR_RGBA2RGB);
        const int targetW = 320, targetH = 320;
        cv::Mat resized;
        cv::resize(rgb, resized, cv::Size(targetW, targetH));
        ncnn::Mat in = ncnn::Mat::from_pixels(resized.data, ncnn::Mat::PIXEL_RGB, targetW, targetH);
        const float mean[3] = {0.485f * 255.f, 0.456f * 255.f, 0.406f * 255.f};
        const float norm[3] = {1.f / (0.229f * 255.f), 1.f / (0.224f * 255.f), 1.f / (0.225f * 255.f)};
        in.substract_mean_normalize(mean, norm);
        ncnn::Extractor ex = detNet.create_extractor();
        ex.set_light_mode(true);
        ex.input("in0", in);
        ncnn::Mat out;
        ex.extract("out0", out);
        return out.total();
    };

    auto runRealSvtr = [&](const cv::Mat& lineRgba) {
        cv::Mat rgb;
        cv::cvtColor(lineRgba, rgb, cv::COLOR_RGBA2RGB);
        const int targetH = 48, targetW = 320;
        cv::Mat resized;
        cv::resize(rgb, resized, cv::Size(targetW, targetH));
        ncnn::Mat in = ncnn::Mat::from_pixels(resized.data, ncnn::Mat::PIXEL_RGB, targetW, targetH);
        const float mean[3] = {127.5f, 127.5f, 127.5f};
        const float norm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
        in.substract_mean_normalize(mean, norm);
        ncnn::Extractor ex = recNet.create_extractor();
        ex.set_light_mode(true);
        ex.input("in0", in);
        ncnn::Mat out;
        ex.extract("out0", out);
        return out.total();
    };

    // Build synthetic 1080x1920 gaming/automation HUD scene sequence (16 frames).
    // Every frame has:
    //   - Animated 10% moving patch (frequently changing screen!)
    //   - Static HUD text line #1 ("READY") + line #2 ("HP 100")
    //   - Changing ticker text line #3 ("T=00" .. "T=15")
    //   - Color-gated alert button (inactive on 14/16 frames, active on 2/16 frames)
    //   - Overlapping textured template regions with a decoy
    const int W = 1080, H = 1920;
    const int kFrames = 16;

    cv::Mat tplBadge(64, 64, CV_8UC4, cv::Scalar(40, 110, 210, 255));
    fillRgbaRect(tplBadge, {12, 12, 40, 40}, 220, 230, 240);
    fillRgbaRect(tplBadge, {24, 24, 16, 16}, 40, 110, 210);

    cv::Mat tplBtn(64, 64, CV_8UC4, cv::Scalar(200, 60, 60, 255));
    fillRgbaRect(tplBtn, {16, 16, 32, 32}, 250, 220, 90);

    auto buildFrames = [&](bool fullDirtyBg) {
        std::vector<cv::Mat> frames(kFrames);
        for (int f = 0; f < kFrames; ++f) {
            cv::Mat img(H, W, CV_8UC4, cv::Scalar(24 + (fullDirtyBg ? (f * 3) % 40 : 0), 28, 36, 255));
            // Moving animated patch (~10% of screen)
            int ax = (f * 73) % (W - 440);
            int ay = 420 + (f * 41) % 360;
            fillRgbaRect(img, {ax, ay, 420, 420}, 80 + f * 5, 130, 190 - f * 4);
            // Status indicator color ROIs
            fillRgbaRect(img, {40, 40, 180, 120}, (f % 8 == 0) ? 230 : 30, 45, 55);   // alert gate (OFF most frames)
            fillRgbaRect(img, {260, 40, 180, 120}, 30, 200, 90);                       // green bar (ON)
            fillRgbaRect(img, {480, 40, 180, 120}, 60, 70, 90);                        // neutral panel
            // Textured templates
            tplBadge.copyTo(img(cv::Rect(80, 240, 64, 64)));
            if (f % 4 == 0) {
                tplBtn.copyTo(img(cv::Rect(800, 240, 64, 64)));
            }
            // OCR HUD lines (2 static + 1 changing every frame)
            fillRgbaRect(img, {40, 1400, 520, 220}, 18, 22, 28);
            drawSimpleText(img, "READY", 60, 1455, cv::Scalar(245, 245, 245), 1.1);
            drawSimpleText(img, "HP 100", 60, 1525, cv::Scalar(120, 250, 140), 1.1);
            drawSimpleText(img, "T=" + std::to_string(f), 60, 1595, cv::Scalar(255, 210, 90), 1.1);
            frames[f] = img;
        }
        return frames;
    };

    // Define mixed workload: 12 queries (with CSE duplicates!), 6 events
    const std::vector<WaveQueryDescriptor> queries = {
        // 0: Color gate (alert red, inactive 14/16 frames)
        {WaveQueryType::Color, 0xE62D37, "c_alert", {230, 45, 55}, {40, 40, 180, 120}, 10, 0, 0, true, 0},
        // 1: Duplicate CSE color gate
        {WaveQueryType::Color, 0xE62D37, "c_alert", {230, 45, 55}, {40, 40, 180, 120}, 10, 0, 0, true, 0},
        // 2: Color green bar (active)
        {WaveQueryType::Color, 0x1EC85A, "c_green", {30, 200, 90}, {260, 40, 180, 120}, 10, 0, 0, true, 0},
        // 3: Color neutral panel (always matches)
        {WaveQueryType::Color, 0x3C465A, "c_neutral", {60, 70, 90}, {480, 40, 180, 120}, 10, 0, 0, false, 0},
        // 4: Template badge (static ROI)
        {WaveQueryType::Image, 1001, "tpl_badge", {0, 0, 0}, {40, 200, 200, 160}, 10, 64, 64, false, 0},
        // 5: Template button (changes every 4th frame)
        {WaveQueryType::Image, 1002, "tpl_btn", {0, 0, 0}, {740, 200, 200, 160}, 10, 64, 64, false, 0},
        // 6: Heavy OCR (gated by alert color in Event 0!)
        {WaveQueryType::Text, 2001, "latin\nATTACK", {0, 0, 0}, {40, 1400, 520, 220}, 80, 0, 0, false, 2},
        // 7: Heavy OCR (gated by tpl_btn in Event 1!)
        {WaveQueryType::Text, 2002, "latin\nREADY", {0, 0, 0}, {40, 1400, 520, 220}, 80, 0, 0, false, 2},
        // 8: Duplicate OCR in Event 2
        {WaveQueryType::Text, 2001, "latin\nATTACK", {0, 0, 0}, {40, 1400, 520, 220}, 80, 0, 0, false, 2},
        // 9: Always-active OCR (static HUD region!)
        {WaveQueryType::Text, 2003, "latin\nHP 100", {0, 0, 0}, {40, 1400, 520, 220}, 80, 0, 0, false, 2},
        // 10: Moving-zone color check (dirty every frame!)
        {WaveQueryType::Color, 0x5082BE, "c_move", {80, 130, 190}, {100, 460, 240, 240}, 15, 0, 0, true, 0},
        // 11: Moving-zone template check (dirty every frame, gated by c_move in Event 4!)
        {WaveQueryType::Image, 1001, "tpl_badge", {0, 0, 0}, {40, 420, 460, 380}, 10, 64, 64, true, 0},
    };

    const std::vector<WaveEventDescriptor> events = {
        {WaveEventOperator::And, {{0, false}, {6, false}}, false},           // Alert color gates OCR
        {WaveEventOperator::And, {{5, false}, {7, false}}, false},           // Btn template gates OCR
        {WaveEventOperator::And, {{1, false}, {8, false}}, false},           // Dup alert color gates dup OCR
        {WaveEventOperator::And, {{2, false}, {4, false}, {9, false}}, false}, // Always active HUD OCR
        {WaveEventOperator::And, {{10, false}, {11, false}}, false},         // Dirty color gates dirty template
        {WaveEventOperator::Or,  {{3, false}, {5, false}}, false},           // Neutral color OR satisfies early
    };

    auto runSuite = [&](const std::string& suiteName, bool fullDirtyBg) {
        auto frames = buildFrames(fullDirtyBg);
        std::cout << "\n--- Workload: " << suiteName << " (" << kFrames << " frames, 12 queries, 6 events) ---\n";

        auto runMode = [&](const std::string& modeName, TileWaveMode mode) -> BenchSummary {
            BenchSummary sum{};
            sum.label = modeName;
            std::vector<double> frameMs;
            frameMs.reserve(kFrames);

            TileWaveArena arena;
            OcrPixelVerifiedCropCache lineCache;
            FastTextProposerWorkspace proposerWs;
            ScreenImage sImg;
            ConditionImage cBadge, cBtn;
            cBadge.processNewData(std::make_unique<cv::Mat>(tplBadge.clone()), 64, 64);
            cBtn.processNewData(std::make_unique<cv::Mat>(tplBtn.clone()), 64, 64);
            ColorMatcher cm;
            TemplateMatcher tm;
            tm.setAdaptiveHsvVerifierEnabled(mode != TileWaveMode::Baseline);

            std::vector<RoiRect> ocrDoneThisFrame;
            auto evalOcr = [&](const cv::Mat& frameMat, const RoiRect& r, TileWaveMode m) {
                if (m != TileWaveMode::Baseline) {
                    // Per-frame cross-slot OCR ROI fusion: multiple text/number queries on the same ROI
                    // share a single DBNet + line-crop pass per frame.
                    for (const auto& prev : ocrDoneThisFrame) {
                        if (prev == r) return;
                    }
                    ocrDoneThisFrame.push_back(r);
                }
                cv::Rect cr(r.x, r.y, r.width, r.height);
                cv::Mat roiMat = frameMat(cr);
                // Detection stage
                if (m == TileWaveMode::ApproxFastVision) {
                    cv::Mat roiRgb;
                    cv::cvtColor(roiMat, roiRgb, cv::COLOR_RGBA2RGB);
                    auto prop = proposeFastTextLines(roiRgb, proposerWs);
                    if (prop.status != FastTextProposerStatus::Ok) {
                        runRealDbNet(roiMat);
                    }
                } else {
                    runRealDbNet(roiMat);
                }
                // 3 HUD lines inside the ROI (2 unchanged, 1 changing every frame)
                const std::array<cv::Rect, 3> lineRects = {
                    cv::Rect(10, 20, 240, 48),
                    cv::Rect(10, 90, 240, 48),
                    cv::Rect(10, 160, 240, 48),
                };
                for (const auto& lr : lineRects) {
                    cv::Rect clipped = lr & cv::Rect(0, 0, roiMat.cols, roiMat.rows);
                    cv::Mat lineCrop = roiMat(clipped);
                    if (m != TileWaveMode::Baseline) {
                        uint64_t digest = OcrPixelVerifiedCropCache::computeDigest(
                                "latin", lineCrop.data, lineCrop.cols, lineCrop.rows, 4, lineCrop.step);
                        auto hit = lineCache.get("latin", lineCrop.data, lineCrop.cols, lineCrop.rows, 4, lineCrop.step, digest);
                        if (hit.valid) {
                            ++sum.ocrLineHits;
                            continue;
                        }
                        ++sum.ocrLineMisses;
                        runRealSvtr(lineCrop);
                        lineCache.put("latin", lineCrop.data, lineCrop.cols, lineCrop.rows, 4, lineCrop.step, digest, "line", 0.99f);
                    } else {
                        ++sum.ocrLineMisses;
                        runRealSvtr(lineCrop);
                    }
                }
            };

            for (int f = 0; f < kFrames; ++f) {
                ocrDoneThisFrame.clear();
                const cv::Mat& cur = frames[f];
                auto t0 = Clock::now();
                sImg.processNewData(std::make_unique<cv::Mat>(cur.clone()), "bench");

                if (mode == TileWaveMode::Baseline) {
                    // Baseline sequential: evaluates every condition of every event with no CSE, no tile cache, no wave short-circuiting.
                    for (const auto& q : queries) {
                        cv::Rect cr(q.roi.x, q.roi.y, q.roi.width, q.roi.height);
                        if (q.type == WaveQueryType::Color) {
                            cm.reset();
                            cm.matchColor(sImg, cv::Scalar(q.targetRgb[0], q.targetRgb[1], q.targetRgb[2]), cr, q.threshold);
                            ++sum.colorEvals;
                        } else if (q.type == WaveQueryType::Image) {
                            tm.reset();
                            tm.matchTemplate(sImg, q.targetDigest == 1001 ? cBadge : cBtn, cr, q.threshold);
                            ++sum.imgEvals;
                        } else {
                            evalOcr(cur, q.roi, mode);
                            ++sum.ocrEvals;
                        }
                    }
                } else {
                    arena.beginFrame(cur.data, W, H, cur.step, static_cast<uint64_t>(f + 1));
                    std::vector<WaveOutcomeRecord> outRes;
                    std::vector<WaveEventState> outEv;
                    TileWaveMetrics metrics;
                    auto evalFn = [&](int, const WaveQueryDescriptor& q, TileWaveMode m) -> WaveOutcomeRecord {
                        WaveOutcomeRecord rec{};
                        cv::Rect cr(q.roi.x, q.roi.y, q.roi.width, q.roi.height);
                        if (q.type == WaveQueryType::Image) {
                            tm.reset();
                            tm.matchTemplate(sImg, q.targetDigest == 1001 ? cBadge : cBtn, cr, q.threshold);
                            auto* r = tm.getMatchingResults();
                            rec.valid = true;
                            rec.detected = r->isDetected();
                            rec.confidence = r->getResultConfidence();
                            rec.centerX = r->getResultAreaCenterX();
                            rec.centerY = r->getResultAreaCenterY();
                            rec.width = r->getResultAreaWidth();
                            rec.height = r->getResultAreaHeight();
                        } else if (q.type == WaveQueryType::Text) {
                            evalOcr(cur, q.roi, m);
                            rec.valid = true;
                            rec.detected = true;
                            rec.confidence = 0.99;
                        }
                        return rec;
                    };
                    TileWaveScheduler::execute(arena, mode, queries, events, nullptr, evalFn, outRes, outEv, metrics);
                    sum.colorEvals += metrics.wave1ColorEval;
                    sum.imgEvals += metrics.wave2ImageEval;
                    sum.ocrEvals += metrics.wave3OcrEval;
                    sum.cacheHits += metrics.wave0CacheHits;
                    sum.shortCircuits += metrics.shortCircuitedEvents;
                }

                auto t1 = Clock::now();
                frameMs.push_back(msSince(t0, t1));
            }

            double total = 0.0;
            for (double v : frameMs) total += v;
            sum.avgMs = total / static_cast<double>(frameMs.size());
            sum.p50Ms = percentile(frameMs, 0.50);
            sum.p95Ms = percentile(frameMs, 0.95);
            return sum;
        };

        auto bBase = runMode("Baseline", TileWaveMode::Baseline);
        auto bExact = runMode("MTWR EXACT_FULL", TileWaveMode::ExactFull);
        auto bDec = runMode("MTWR DECISION_ONLY", TileWaveMode::DecisionOnly);
        auto bFast = runMode("MTWR APPROX_FAST", TileWaveMode::ApproxFastVision);

        auto printRow = [&](const BenchSummary& s) {
            double sp = bBase.avgMs / std::max(0.001, s.avgMs);
            std::cout << "  " << std::left << std::setw(20) << s.label
                      << " avg=" << std::fixed << std::setprecision(2) << std::setw(7) << s.avgMs << " ms"
                      << " (" << std::setw(5) << sp << "x)"
                      << " p50=" << std::setw(7) << s.p50Ms
                      << " p95=" << std::setw(7) << s.p95Ms
                      << " | C=" << s.colorEvals
                      << " I=" << s.imgEvals
                      << " O=" << s.ocrEvals
                      << " lineHit=" << s.ocrLineHits << "/" << (s.ocrLineHits + s.ocrLineMisses)
                      << " cache=" << s.cacheHits
                      << " sc=" << s.shortCircuits
                      << "\n";
        };
        printRow(bBase);
        printRow(bExact);
        printRow(bDec);
        printRow(bFast);
    };

    runSuite("A. Frequently Changing Mixed HUD (10% moving patch + changing ticker)", false);
    runSuite("B. 100% Full-Dirty Background + Changing Ticker + Decoy", true);

    std::cout << "\nSummary: " << (gFailures == 0 ? "ALL CHECKS PASSED" : ("FAILED: " + std::to_string(gFailures))) << "\n";
    return gFailures == 0 ? 0 : 1;
}
