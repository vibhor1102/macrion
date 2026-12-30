#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "detector/detector.hpp"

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

double percentile(std::vector<double> vals, double p) {
    if (vals.empty()) return 0.0;
    std::sort(vals.begin(), vals.end());
    size_t idx = std::min(vals.size() - 1, static_cast<size_t>(std::floor(p * static_cast<double>(vals.size() - 1))));
    return vals[idx];
}

void drawText(cv::Mat& rgba, const std::string& text, int x, int y, cv::Scalar rgb, double scale = 1.15) {
    cv::Mat bgr;
    cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
    cv::putText(bgr, text, cv::Point(x, y), cv::FONT_HERSHEY_SIMPLEX, scale,
                cv::Scalar(rgb[2], rgb[1], rgb[0]), 2, cv::LINE_AA);
    cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);
}

void fillRect(cv::Mat& rgba, const cv::Rect& r, uint8_t red, uint8_t green, uint8_t blue) {
    cv::Rect clipped = r & cv::Rect(0, 0, rgba.cols, rgba.rows);
    if (!clipped.empty()) rgba(clipped).setTo(cv::Scalar(red, green, blue, 255));
}

int packRgb(const std::array<double, 3>& rgb) {
    return ((static_cast<int>(rgb[0]) & 0xFF) << 16) |
           ((static_cast<int>(rgb[1]) & 0xFF) << 8) |
           (static_cast<int>(rgb[2]) & 0xFF);
}

struct E2eStats {
    std::string label;
    double avgMs = 0.0;
    double p50Ms = 0.0;
    double p95Ms = 0.0;
    uint64_t dbCalls = 0;
    uint64_t fastPropHits = 0;
    uint64_t svtrCalls = 0;
    uint64_t roiHits = 0;
    uint64_t roiMisses = 0;
    uint64_t cropHits = 0;
    uint64_t cropMisses = 0;
    size_t cropBytes = 0;
    size_t tileBytes = 0;
    size_t wave0Hits = 0;
    size_t colorEvals = 0;
    size_t imgEvals = 0;
    size_t ocrEvals = 0;
    size_t shortCircuits = 0;
    int eventMismatches = 0;
    int metaMismatches = 0;
    int decisionMismatches = 0;
};

/**
 * Executes the ACTUAL baseline ScenarioProcessor-style per-event AND/OR short-circuit loop
 * directly on the real production Detector (no MTWR, no CSE across events, no crop cache,
 * no fast proposer, preserving production per-frame TextMatcher OCR ROI cache).
 */
std::vector<WaveEventState> runBaselineShortCircuit(
        Detector& det,
        const std::vector<WaveQueryDescriptor>& queries,
        const std::vector<WaveEventDescriptor>& events,
        std::vector<WaveOutcomeRecord>& outResults,
        size_t& colorEvals,
        size_t& imgEvals,
        size_t& ocrEvals,
        size_t& shortCircuits
) {
    outResults.assign(queries.size(), WaveOutcomeRecord{});
    std::vector<WaveEventState> evStates(events.size(), WaveEventState::Undecided);
    for (size_t e = 0; e < events.size(); ++e) {
        const auto& ev = events[e];
        bool decided = false;
        for (size_t cIdx = 0; cIdx < ev.conditions.size(); ++cIdx) {
            const auto& ref = ev.conditions[cIdx];
            const auto& q = queries[static_cast<size_t>(ref.queryIndex)];
            const cv::Rect roi(q.roi.x, q.roi.y, q.roi.width, q.roi.height);
            WaveOutcomeRecord rec{};
            if (q.type == WaveQueryType::Color) {
                ++colorEvals;
                ColorMatchingResult* res = det.detectColor(packRgb(q.targetRgb), roi, q.threshold);
                rec.valid = true;
                rec.detected = res->isDetected();
                rec.confidence = res->getResultConfidence();
                rec.diff = 1.0 - res->getResultConfidence();
                rec.centerX = res->getResultAreaCenterX();
                rec.centerY = res->getResultAreaCenterY();
                rec.width = res->getResultAreaWidth();
                rec.height = res->getResultAreaHeight();
            } else if (q.type == WaveQueryType::Image) {
                ++imgEvals;
                TemplateMatchingResult* res = det.detectPreparedImage(q.targetKey, q.targetWidth, q.targetHeight, roi, q.threshold);
                CHECK(res != nullptr);
                if (res) {
                    rec.valid = true;
                    rec.detected = res->isDetected();
                    rec.confidence = res->getResultConfidence();
                    rec.centerX = res->getResultAreaCenterX();
                    rec.centerY = res->getResultAreaCenterY();
                    rec.width = res->getResultAreaWidth();
                    rec.height = res->getResultAreaHeight();
                }
            } else if (q.type == WaveQueryType::Text) {
                ++ocrEvals;
                const size_t sep = q.targetKey.find('\n');
                const std::string modelId = q.targetKey.substr(0, sep);
                const std::string text = q.targetKey.substr(sep + 1);
                TextMatchingResult* res = det.detectText(text.c_str(), modelId.c_str(), roi, q.threshold);
                rec.valid = true;
                rec.detected = res->isDetected();
                rec.confidence = res->getResultConfidence();
                rec.centerX = res->getResultAreaCenterX();
                rec.centerY = res->getResultAreaCenterY();
                rec.width = res->getResultAreaWidth();
                rec.height = res->getResultAreaHeight();
            } else {
                ++ocrEvals;
                TextMatchingResult* res = det.detectNumber(roi, q.threshold, static_cast<NumberFormat>(q.targetWidth));
                rec.valid = true;
                rec.detected = res->isDetected();
                rec.confidence = res->getResultConfidence();
                rec.centerX = res->getResultAreaCenterX();
                rec.centerY = res->getResultAreaCenterY();
                rec.width = res->getResultAreaWidth();
                rec.height = res->getResultAreaHeight();
                rec.parsedNumber = res->getRecognizedNumber();
                rec.hasParsedNumber = res->isDetected();
            }
            outResults[static_cast<size_t>(ref.queryIndex)] = rec;

            const bool ok = ref.negated ? !rec.detected : rec.detected;
            if (ev.op == WaveEventOperator::And && !ok) {
                evStates[e] = WaveEventState::Rejected;
                if (!ev.requireAllConditions) {
                    if (cIdx + 1 < ev.conditions.size()) ++shortCircuits;
                    decided = true;
                    break;
                }
            } else if (ev.op == WaveEventOperator::Or && ok) {
                evStates[e] = WaveEventState::Matched;
                if (!ev.requireAllConditions) {
                    if (cIdx + 1 < ev.conditions.size()) ++shortCircuits;
                    decided = true;
                    break;
                }
            }
        }
        if (!decided) {
            evStates[e] = (ev.op == WaveEventOperator::And) ? WaveEventState::Matched : WaveEventState::Rejected;
        }
    }
    return evStates;
}

bool prepareTemplate(Detector& det, const std::string& key, const cv::Mat& mat) {
    cv::Rect dummyRoi(0, 0, mat.cols, mat.rows);
    det.setScreenImage(std::make_unique<cv::Mat>(mat.clone()), "prep");
    auto* r = det.prepareAndDetectImage(key, std::make_unique<cv::Mat>(mat.clone()), mat.cols, mat.rows, dummyRoi, 10);
    return r != nullptr;
}

} // namespace

int main() {
    std::cout << "=== MTWR REAL END-TO-END DETECTOR BENCHMARK (OpenCV " << CV_VERSION << " + ncnn) ===\n";

    const std::string detDir = "core/smart/detection-models/src/main/assets/models/text/detect";
    const std::string latinDir = "core/smart/detection-models/src/main/assets/models/text/recognize/latin";
    const std::map<std::string, std::string> recModels = {{"LATIN", latinDir}};
    const int kThreads = 1; // Strictly applied pre-load to BOTH DBNet and SVTR across ALL modes.

    Detector baseDet;
    baseDet.setOcrNumThreads(kThreads);
    CHECK(baseDet.loadModels(detDir, recModels));
    baseDet.setTemplateCacheMaxBytes(16 * 1024 * 1024);
    baseDet.setTileWaveMode(TileWaveMode::Baseline);

    // Build reusable textures
    cv::Mat tplBadge(64, 64, CV_8UC4, cv::Scalar(40, 110, 210, 255));
    fillRect(tplBadge, {12, 12, 40, 40}, 220, 230, 240);
    fillRect(tplBadge, {24, 24, 16, 16}, 40, 110, 210);

    cv::Mat tplBtn(64, 64, CV_8UC4, cv::Scalar(200, 60, 60, 255));
    fillRect(tplBtn, {16, 16, 32, 32}, 250, 220, 90);

    CHECK(prepareTemplate(baseDet, "tpl_badge", tplBadge));
    CHECK(prepareTemplate(baseDet, "tpl_btn", tplBtn));

    const int W = 1080, H = 1920;
    const int kFrames = 10;

    auto buildFrames = [&](bool fullDirtyBg, bool lowContrastText) {
        std::vector<cv::Mat> frames(kFrames);
        for (int f = 0; f < kFrames; ++f) {
            cv::Mat img(H, W, CV_8UC4, cv::Scalar(24 + (fullDirtyBg ? (f * 5) % 45 : 0), 28, 36, 255));
            // Animated moving patch (~10% of screen)
            int ax = (f * 79) % (W - 440);
            int ay = 420 + (f * 43) % 360;
            fillRect(img, {ax, ay, 420, 420}, 80 + f * 6, 130, 190 - f * 5);

            // Color ROIs
            fillRect(img, {40, 40, 180, 120}, (f % 5 == 0) ? 230 : 30, 45, 55);   // alert gate
            fillRect(img, {260, 40, 180, 120}, 30, 200, 90);                       // green bar (always ON)
            fillRect(img, {480, 40, 180, 120}, 60, 70, 90);                        // neutral panel

            // Templates (badge static, btn blinks every 3rd frame)
            tplBadge.copyTo(img(cv::Rect(80, 240, 64, 64)));
            if (f % 3 == 0) {
                tplBtn.copyTo(img(cv::Rect(800, 240, 64, 64)));
            }

            // Real HUD OCR ROI (2 unchanged lines + 1 changing counter line every frame!)
            fillRect(img, {40, 1400, 520, 240}, 18, 22, 28);
            const cv::Scalar textCol = lowContrastText ? cv::Scalar(58, 62, 68) : cv::Scalar(245, 245, 245);
            drawText(img, "READY", 70, 1465, textCol, 1.25);
            drawText(img, "HP 100", 70, 1535, lowContrastText ? cv::Scalar(55, 70, 60) : cv::Scalar(120, 250, 140), 1.25);
            drawText(img, "TICK " + std::to_string(f), 70, 1605, cv::Scalar(255, 210, 90), 1.25);

            frames[f] = img;
        }
        return frames;
    };

    // Mixed workload: 10 real queries (with shared OCR ROI, shared CSE color/text, number parsing, and FULL_METADATA)
    const std::vector<WaveQueryDescriptor> queries = {
        {WaveQueryType::Color,  0xE62D37, "c_alert",   {230, 45, 55},  {40, 40, 180, 120},   10, 0,  0,  true,  0},
        {WaveQueryType::Color,  0xE62D37, "c_alert",   {230, 45, 55},  {40, 40, 180, 120},   10, 0,  0,  true,  0},
        {WaveQueryType::Color,  0x1EC85A, "c_green",   {30, 200, 90},  {260, 40, 180, 120},  10, 0,  0,  true,  0},
        {WaveQueryType::Color,  0x3C465A, "c_neutral", {60, 70, 90},   {480, 40, 180, 120},  10, 0,  0,  false, 0},
        {WaveQueryType::Image,  1001,     "tpl_badge", {0, 0, 0},      {40, 200, 200, 160},  10, 64, 64, false, 0},
        {WaveQueryType::Image,  1002,     "tpl_btn",   {0, 0, 0},      {740, 200, 200, 160}, 10, 64, 64, false, 0},
        {WaveQueryType::Text,   2001,     "LATIN\nREADY",  {0, 0, 0},  {40, 1400, 520, 240}, 80, 0,  0,  false, 2},
        {WaveQueryType::Text,   2002,     "LATIN\nHP 100", {0, 0, 0},  {40, 1400, 520, 240}, 80, 0,  0,  false, 2},
        {WaveQueryType::Text,   2001,     "LATIN\nREADY",  {0, 0, 0},  {40, 1400, 520, 240}, 80, 0,  0,  false, 2},
        {WaveQueryType::Number, 3001,     "num",           {0, 0, 0},  {40, 1400, 520, 240}, 80, static_cast<int>(NumberFormat::AUTO), 0, false, 2},
    };

    const std::vector<WaveEventDescriptor> events = {
        {WaveEventOperator::And, {{0, false}, {6, false}}, false},            // Alert color gates READY OCR
        {WaveEventOperator::And, {{5, false}, {7, false}}, false},            // Btn template gates HP 100 OCR
        {WaveEventOperator::And, {{1, false}, {8, false}}, false},            // Dup alert color gates dup READY
        {WaveEventOperator::And, {{2, false}, {4, false}, {9, false}}, false},// Active HUD Number OCR
        {WaveEventOperator::Or,  {{3, false}, {5, false}}, false},            // Neutral color OR satisfies early
    };

    // --- 1. Production TextMatcher/Detector adversarial & invalidation checks ---
    std::cout << "\n=== 1. Production TextMatcher/Detector Correctness & Adversarial Suite ===\n";
    {
        auto frames = buildFrames(false, false);
        Detector d;
        d.setOcrNumThreads(kThreads);
        CHECK(d.loadModels(detDir, recModels));
        d.setTemplateCacheMaxBytes(16 * 1024 * 1024);
        CHECK(prepareTemplate(d, "tpl_badge", tplBadge));
        CHECK(prepareTemplate(d, "tpl_btn", tplBtn));

        // 1a. Verify Baseline vs ExactFull exact metadata (box, center, confidence, text, number)
        d.setTileWaveMode(TileWaveMode::Baseline);
        d.setScreenImage(std::make_unique<cv::Mat>(frames[0].clone()), "p0");
        auto* bTxt = d.detectText("READY", "LATIN", cv::Rect(40, 1400, 520, 240), 80);
        const bool bDet = bTxt->isDetected();
        const cv::Rect bArea = bTxt->getResultArea();
        const double bConf = bTxt->getResultConfidence();
        const std::string bStr = bTxt->getRecognizedText();

        d.setTileWaveMode(TileWaveMode::ExactFull);
        d.resetOcrTelemetry();
        d.setScreenImage(std::make_unique<cv::Mat>(frames[0].clone()), "p0_e");
        auto* eTxt1 = d.detectText("READY", "LATIN", cv::Rect(40, 1400, 520, 240), 80);
        CHECK(eTxt1->isDetected() == bDet);
        CHECK(eTxt1->getResultArea() == bArea);
        CHECK(std::abs(eTxt1->getResultConfidence() - bConf) < 1e-6);
        CHECK(eTxt1->getRecognizedText() == bStr);
        auto* eTxt2 = d.detectText("HP 100", "LATIN", cv::Rect(40, 1400, 520, 240), 80);
        CHECK(eTxt2->isDetected());
        // Cross-slot OCR ROI fusion MUST hit on the second query on the same frame!
        CHECK(d.getTextMatcher()->getOcrRoiCacheHits() == 1);
        CHECK(d.getTextMatcher()->getDbNetCalls() == 1);
        std::cout << "  [PASS] Production TextMatcher metadata parity + ROI fusion (text=\"" << bStr
                  << "\", box=" << bArea.x << "," << bArea.y << "," << bArea.width << "x" << bArea.height
                  << ", conf=" << bConf << ", roiHits=" << d.getTextMatcher()->getOcrRoiCacheHits() << ")\n";

        // 1b. Next frame with changing ticker line -> unchanged lines HIT pixel-verified crop cache!
        d.setScreenImage(std::make_unique<cv::Mat>(frames[1].clone()), "p1_e");
        auto* eTxtF1 = d.detectText("READY", "LATIN", cv::Rect(40, 1400, 520, 240), 80);
        CHECK(eTxtF1->isDetected() == bDet);
        CHECK(eTxtF1->getResultArea() == bArea);
        CHECK(d.getTextMatcher()->getOcrCropCacheHits() >= 1);
        std::cout << "  [PASS] Pixel-verified crop cache hits on dirty frame (cropHits="
                  << d.getTextMatcher()->getOcrCropCacheHits() << ", cropMisses="
                  << d.getTextMatcher()->getOcrCropCacheMisses() << ", bytes="
                  << d.getTextMatcher()->getOcrCropCacheBytes() << ")\n";

        // 1c. Tiny memory budget fail-safe
        d.setOcrCropCacheBudget(2, 16384, 16384);
        d.setScreenImage(std::make_unique<cv::Mat>(frames[2].clone()), "p2_e");
        auto* eTxtTiny = d.detectText("READY", "LATIN", cv::Rect(40, 1400, 520, 240), 80);
        CHECK(eTxtTiny->isDetected() == bDet);
        CHECK(d.getTextMatcher()->getOcrCropCacheBytes() <= 16384);
        std::cout << "  [PASS] OCR crop cache tiny budget fail-safe (bytes="
                  << d.getTextMatcher()->getOcrCropCacheBytes() << ")\n";

        // 1d. Config / mode switch invalidation + releaseScreenImage clears raw pointers
        d.clearTileWaveCache();
        CHECK(d.getTextMatcher()->getOcrCropCacheBytes() == 0);
        d.releaseScreenImage();
        CHECK(d.getTileWaveRetainedBytes() == 0);
        std::cout << "  [PASS] clearTileWaveCache + releaseScreenImage safe invalidation\n";

        // 1e. Cooperative cancellation fails closed
        d.cancelTileWave();
        std::vector<WaveOutcomeRecord> outRes;
        std::vector<WaveEventState> outEv;
        TileWaveMetrics m;
        CHECK(!d.evaluateTileWaveBatch(queries, events, outRes, outEv, m));
        CHECK(m.cancelled);
        d.resetTileWaveCancel();
        std::cout << "  [PASS] Cooperative cancellation fails closed\n";
    }

    // --- 2. Fair End-to-End Comparison: ACTUAL baseline short-circuit vs MTWR ---
    auto runWorkload = [&](const std::string& name, bool fullDirtyBg, bool lowContrastText) {
        auto frames = buildFrames(fullDirtyBg, lowContrastText);
        std::cout << "\n=== 2. Workload: " << name << " (" << kFrames << " frames, threads=" << kThreads << ") ===\n";

        // Reference: actual Baseline Detector WITH per-event AND/OR short-circuit!
        std::vector<std::vector<WaveOutcomeRecord>> refResults(kFrames);
        std::vector<std::vector<WaveEventState>> refEvents(kFrames);
        E2eStats baseStats{};
        baseStats.label = "Baseline (short-circuit)";
        baseDet.setTileWaveMode(TileWaveMode::Baseline);
        baseDet.resetOcrTelemetry();
        std::vector<double> baseMs;
        for (int f = 0; f < kFrames; ++f) {
            auto t0 = Clock::now();
            baseDet.setScreenImage(std::make_unique<cv::Mat>(frames[f].clone()), "base");
            refEvents[f] = runBaselineShortCircuit(
                    baseDet, queries, events, refResults[f],
                    baseStats.colorEvals, baseStats.imgEvals, baseStats.ocrEvals, baseStats.shortCircuits);
            baseDet.releaseScreenImage();
            auto t1 = Clock::now();
            baseMs.push_back(msSince(t0, t1));
        }
        double bSum = 0; for (double v : baseMs) bSum += v;
        baseStats.avgMs = bSum / kFrames;
        baseStats.p50Ms = percentile(baseMs, 0.50);
        baseStats.p95Ms = percentile(baseMs, 0.95);
        baseStats.dbCalls = baseDet.getTextMatcher()->getDbNetCalls();
        baseStats.fastPropHits = baseDet.getTextMatcher()->getFastProposerHits();
        baseStats.svtrCalls = baseDet.getTextMatcher()->getSvtrCalls();
        baseStats.roiHits = baseDet.getTextMatcher()->getOcrRoiCacheHits();
        baseStats.roiMisses = baseDet.getTextMatcher()->getOcrRoiCacheMisses();
        baseStats.cropHits = baseDet.getTextMatcher()->getOcrCropCacheHits();
        baseStats.cropMisses = baseDet.getTextMatcher()->getOcrCropCacheMisses();
        baseStats.cropBytes = baseDet.getTextMatcher()->getOcrCropCacheBytes();

        auto runMtwr = [&](const std::string& label, TileWaveMode mode) {
            Detector d;
            d.setOcrNumThreads(kThreads);
            CHECK(d.loadModels(detDir, recModels));
            d.setTemplateCacheMaxBytes(16 * 1024 * 1024);
            CHECK(prepareTemplate(d, "tpl_badge", tplBadge));
            CHECK(prepareTemplate(d, "tpl_btn", tplBtn));
            d.setTileWaveMode(mode);
            d.resetOcrTelemetry();

            E2eStats s{};
            s.label = label;
            std::vector<double> ms;
            for (int f = 0; f < kFrames; ++f) {
                std::vector<WaveOutcomeRecord> outRes;
                std::vector<WaveEventState> outEv;
                TileWaveMetrics m;
                auto t0 = Clock::now();
                d.setScreenImage(std::make_unique<cv::Mat>(frames[f].clone()), "mtwr");
                CHECK(d.evaluateTileWaveBatch(queries, events, outRes, outEv, m));
                d.releaseScreenImage();
                auto t1 = Clock::now();
                ms.push_back(msSince(t0, t1));

                s.wave0Hits += m.wave0CacheHits;
                s.colorEvals += m.wave1ColorEval;
                s.imgEvals += m.wave2ImageEval;
                s.ocrEvals += m.wave3OcrEval;
                s.shortCircuits += m.shortCircuitedEvents;

                for (size_t e = 0; e < events.size(); ++e) {
                    if (outEv[e] != refEvents[f][e]) ++s.eventMismatches;
                }
                for (size_t q = 0; q < queries.size(); ++q) {
                    if (refResults[f][q].valid && outRes[q].valid) {
                        if (outRes[q].detected != refResults[f][q].detected) ++s.decisionMismatches;
                        if (mode == TileWaveMode::ExactFull) {
                            if (outRes[q].centerX != refResults[f][q].centerX ||
                                outRes[q].centerY != refResults[f][q].centerY ||
                                outRes[q].width != refResults[f][q].width ||
                                outRes[q].height != refResults[f][q].height ||
                                std::abs(outRes[q].confidence - refResults[f][q].confidence) > 1e-5 ||
                                std::abs(outRes[q].diff - refResults[f][q].diff) > 1e-6 ||
                                (outRes[q].hasParsedNumber != refResults[f][q].hasParsedNumber) ||
                                (outRes[q].hasParsedNumber && std::abs(outRes[q].parsedNumber - refResults[f][q].parsedNumber) > 1e-9)) {
                                if (s.metaMismatches < 3) {
                                    std::cerr << "  [META DIFF] f=" << f << " q=" << q
                                              << " ref=(c=" << refResults[f][q].confidence << ",d=" << refResults[f][q].diff
                                              << ",xy=" << refResults[f][q].centerX << "," << refResults[f][q].centerY << ")"
                                              << " got=(c=" << outRes[q].confidence << ",d=" << outRes[q].diff
                                              << ",xy=" << outRes[q].centerX << "," << outRes[q].centerY << ")\n";
                                }
                                ++s.metaMismatches;
                            }
                        }
                    }
                }
            }
            double sum = 0; for (double v : ms) sum += v;
            s.avgMs = sum / kFrames;
            s.p50Ms = percentile(ms, 0.50);
            s.p95Ms = percentile(ms, 0.95);
            s.dbCalls = d.getTextMatcher()->getDbNetCalls();
            s.fastPropHits = d.getTextMatcher()->getFastProposerHits();
            s.svtrCalls = d.getTextMatcher()->getSvtrCalls();
            s.roiHits = d.getTextMatcher()->getOcrRoiCacheHits();
            s.roiMisses = d.getTextMatcher()->getOcrRoiCacheMisses();
            s.cropHits = d.getTextMatcher()->getOcrCropCacheHits();
            s.cropMisses = d.getTextMatcher()->getOcrCropCacheMisses();
            s.cropBytes = d.getTextMatcher()->getOcrCropCacheBytes();
            s.tileBytes = d.getTileWaveRetainedBytes();
            return s;
        };

        auto print = [&](const E2eStats& s) {
            double sp = baseStats.avgMs / std::max(0.001, s.avgMs);
            std::cout << "  " << std::left << std::setw(26) << s.label
                      << " avg=" << std::fixed << std::setprecision(2) << std::setw(7) << s.avgMs << " ms"
                      << " (" << std::setw(5) << sp << "x)"
                      << " p50=" << std::setw(7) << s.p50Ms
                      << " p95=" << std::setw(7) << s.p95Ms
                      << " | DB=" << s.dbCalls << " FP=" << s.fastPropHits << " SVTR=" << s.svtrCalls
                      << " roiH=" << s.roiHits << " cropH=" << s.cropHits << "/" << (s.cropHits + s.cropMisses)
                      << " w0=" << s.wave0Hits
                      << " mem=" << (s.cropBytes + s.tileBytes) / 1024 << "KB"
                      << " evDiff=" << s.eventMismatches
                      << " decDiff=" << s.decisionMismatches
                      << " metaDiff=" << s.metaMismatches
                      << "\n";
        };

        auto sExact = runMtwr("MTWR EXACT_FULL", TileWaveMode::ExactFull);
        auto sDec = runMtwr("MTWR DECISION_ONLY", TileWaveMode::DecisionOnly);
        auto sFast = runMtwr("MTWR APPROX_FAST_VISION", TileWaveMode::ApproxFastVision);

        print(baseStats);
        print(sExact);
        print(sDec);
        print(sFast);

        CHECK(sExact.eventMismatches == 0);
        CHECK(sExact.decisionMismatches == 0);
        CHECK(sExact.metaMismatches == 0);
        CHECK(sDec.eventMismatches == 0);
        CHECK(sDec.decisionMismatches == 0);
    };

    runWorkload("A. 10% Moving HUD + Changing Ticker", false, false);
    runWorkload("B. 100% Full-Dirty Bg + Changing Ticker", true, false);
    runWorkload("C. Low-Contrast Text + 100% Full-Dirty", true, true);

    std::cout << "\nSummary: " << (gFailures == 0 ? "ALL END-TO-END CHECKS PASSED" : ("FAILED: " + std::to_string(gFailures))) << "\n";
    return gFailures == 0 ? 0 : 1;
}
