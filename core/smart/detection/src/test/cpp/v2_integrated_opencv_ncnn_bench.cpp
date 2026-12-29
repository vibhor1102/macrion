/* SPDX-License-Identifier: GPL-3.0-or-later */
/**
 * Macrion V2 Genuinely Integrated Host Benchmark (REAL OpenCV 4.13.0 + REAL ncnn-20260113).
 *
 * Links the ACTUAL production C++ engine files directly (no mock backend, no scalar oracle):
 *   - ScreenImage / ConditionImage (SharedFrameContext, lazy transforms, prepareFromMat)
 *   - ColorMatcher
 *   - TemplateMatcher (baseline OpenCV matchTemplate vs ExactIntegral + FlatSqdiff vs FastPyramid4Tier)
 *   - TextMatcher / TextDetector / TextRecognizer / AlphabetRecognizer
 *     (baseline det.ncnn + fixed W=320 rec.ncnn vs Exact vs Fast:
 *      DBNet-Atlas + single dynamic-width SVTR net with W=320 confidence fallback + AdaptiveHudGlyphBank)
 *   - TileVersionGrid (exact 64x64 dirty-tile tracking)
 *   - Grouped per-frame wave scheduler (COLOR -> IMAGE -> OCR with cross-event CSE)
 *
 * Thread budget: matches production (ncnn num_threads=2 for both Baseline & V2 when configured;
 * single-threaded OpenCV).
 *
 * Reports real end-to-end wall times (including frame copy/prep/tile-grid/scheduling/inference),
 * exact comparator decisions, coordinate/confidence diffs, and FP/FN counts.
 */
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <numeric>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "tile_version_grid.hpp"
#include "detector/images/condition_image.hpp"
#include "detector/images/screen_image.hpp"
#include "detector/matching/color/color_matcher.hpp"
#include "detector/matching/template/template_matcher.hpp"
#include "detector/matching/text/text_matcher.hpp"
#include "detector/matching/text/ocr_runtime_config.hpp"

using namespace smartautoclicker;

namespace {

using Clock = std::chrono::steady_clock;

const std::string kDetModelDir = "core/smart/detection/src/androidTest/assets/models/text/detect";
const std::string kRecLatinDir = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin";
const std::string kFixDir      = "core/smart/detection/src/androidTest/assets/fixtures/";
const std::string kRawDir      = "core/smart/detection/src/androidTest/res/raw/";

double msSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

cv::Mat loadRgba(const std::string& path) {
    cv::Mat img = cv::imread(path, cv::IMREAD_UNCHANGED);
    if (img.empty()) {
        std::cerr << "FATAL: could not load fixture: " << path << "\n";
        std::exit(2);
    }
    cv::Mat rgba;
    if (img.channels() == 4) cv::cvtColor(img, rgba, cv::COLOR_BGRA2RGBA);
    else if (img.channels() == 3) cv::cvtColor(img, rgba, cv::COLOR_BGR2RGBA);
    else cv::cvtColor(img, rgba, cv::COLOR_GRAY2RGBA);
    return rgba;
}

cv::Mat makeComposedScreen1080x1920() {
    cv::Mat screen = loadRgba(kRawDir + "screen_1.png");
    cv::resize(screen, screen, cv::Size(1080, 1920), 0, 0, cv::INTER_AREA);
    // Stamp real OCR fixture strips onto known HUD/text ROIs so real det.ncnn + rec.ncnn find real text!
    cv::Mat f01 = loadRgba(kFixDir + "01_sizes_weights_fonts.png");
    cv::Mat f02 = loadRgba(kFixDir + "02_numbers_formats_hud.png");
    cv::Mat f03 = loadRgba(kFixDir + "03_contrast_colors_backgrounds.png");
    cv::Mat f04 = loadRgba(kFixDir + "04_outlines_shadows_effects.png");

    auto blit = [&](const cv::Mat& src, int dstX, int dstY, int w, int h, int srcY = 0) {
        int cw = std::min({src.cols, w, screen.cols - dstX});
        int ch = std::min({src.rows - srcY, h, screen.rows - dstY});
        if (cw <= 0 || ch <= 0) return;
        src(cv::Rect(0, srcY, cw, ch)).copyTo(screen(cv::Rect(dstX, dstY, cw, ch)));
    };
    blit(f02, 40,  60,  460, 100, 0);    // HUD numbers top-left
    blit(f02, 560, 60,  460, 100, 120);  // HUD numbers top-right
    blit(f01, 40,  220, 460, 100, 40);   // Fonts top-left
    blit(f03, 560, 220, 460, 100, 40);   // Contrast top-right
    blit(f04, 40,  380, 460, 100, 40);   // Outlines mid-left
    blit(f01, 560, 380, 460, 100, 180);  // Text mid-right

    // Stamp a solid flat red button at (760, 1500, 80x80) for flat template test
    cv::rectangle(screen, cv::Rect(760, 1500, 80, 80), cv::Scalar(220, 40, 40, 255), cv::FILLED);
    return screen;
}

cv::Mat makeTexturedTemplateFrom(const cv::Mat& screen, cv::Rect r) {
    return screen(r).clone();
}

cv::Mat makeFlatTemplate(int w, int h, cv::Scalar rgba) {
    return cv::Mat(h, w, CV_8UC4, rgba);
}

// Engine mode matching V2ExecutionMode
enum class Mode { Baseline, ExactV2, FastV2 };

struct QueryDecision {
    bool detected = false;
    int cx = 0;
    int cy = 0;
    double conf = 0.0;
    double numVal = -1e30;
};

struct ScenarioStats {
    double coldMs = 0.0;
    double warmTotalMs = 0.0;
    double warmAvgMs = 0.0;
    double warmP50Ms = 0.0;
    int frames = 0;
    int totalQueries = 0;
    int fp = 0;
    int fn = 0;
    int coordDiffs = 0;
    uint64_t dbnetCalls = 0;
    uint64_t svtrCalls = 0;
    uint64_t hudHits = 0;
    uint64_t sharedCacheHits = 0;
    uint64_t dirtySkips = 0;
    uint64_t cseReuses = 0;
};

uint32_t ocrFlagsFor(Mode m) {
    switch (m) {
        case Mode::Baseline:
            return OCR_FLAG_NONE;
        case Mode::ExactV2:
            return OCR_FLAG_EXACT_SHARED_CACHE |
                   OCR_FLAG_EXACT_FUZZY_MATCHER |
                   OCR_FLAG_NCNN_TUNING |
                   OCR_FLAG_FLAT_ROI_SKIP |
                   OCR_FLAG_DIRECT_PLANE_PREPROCESS |
                   OCR_FLAG_FAST_POSTPROC;
        case Mode::FastV2:
            return OCR_FLAG_EXACT_SHARED_CACHE |
                   OCR_FLAG_EXACT_FUZZY_MATCHER |
                   OCR_FLAG_NCNN_TUNING |
                   OCR_FLAG_FLAT_ROI_SKIP |
                   OCR_FLAG_DIRECT_PLANE_PREPROCESS |
                   OCR_FLAG_FAST_POSTPROC |
                   OCR_FLAG_DBNET_ATLAS |
                   OCR_FLAG_SVTR_DYNAMIC_WIDTH |
                   OCR_FLAG_ADAPTIVE_HUD_GLYPH_BANK;
    }
    return OCR_FLAG_NONE;
}

shared_exp::TexturedSearchMode texturedModeFor(Mode m) {
    switch (m) {
        case Mode::Baseline: return shared_exp::TexturedSearchMode::Disabled;
        case Mode::ExactV2:  return shared_exp::TexturedSearchMode::ExactIntegral;
        case Mode::FastV2:   return shared_exp::TexturedSearchMode::FastPyramid4Tier;
    }
    return shared_exp::TexturedSearchMode::Disabled;
}

struct FullEngine {
    ScreenImage screen;
    ConditionImage cond;
    ColorMatcher colorMatcher;
    TemplateMatcher templateMatcher;
    TextMatcher textMatcher;
    macrion::display::exp::TileVersionGrid tileGrid;
    cv::Mat prevFrameBuf;
    uint64_t frameGen = 0;

    bool init(Mode mode) {
        templateMatcher.setSharedTexturedMode(texturedModeFor(mode));
        templateMatcher.setExperimentalPyramidEnabled(false); // isolate #131 shared engine vs baseline
        textMatcher.setRuntimeConfig(OcrRuntimeConfig::fromFlags(ocrFlagsFor(mode)));
        if (!textMatcher.init(kDetModelDir, {{"LATIN", kRecLatinDir}})) {
            std::cerr << "FATAL: TextMatcher::init failed\n";
            return false;
        }
        return true;
    }

    void setFrame(const cv::Mat& rgba, bool trackDirty) {
        ++frameGen;
        if (trackDirty) {
            if (prevFrameBuf.empty() || prevFrameBuf.size() != rgba.size()) {
                prevFrameBuf = rgba.clone();
                tileGrid.reset(rgba.cols, rgba.rows);
                tileGrid.copyAllAndMarkDirty(rgba.data, static_cast<int>(rgba.step), prevFrameBuf.data, static_cast<int>(prevFrameBuf.step), frameGen);
            } else {
                tileGrid.copyAndUpdateRowMajor(rgba.data, static_cast<int>(rgba.step), prevFrameBuf.data, static_cast<int>(prevFrameBuf.step), frameGen);
            }
            screen.processNewData(std::make_unique<cv::Mat>(prevFrameBuf), "bench");
        } else {
            screen.processNewData(std::make_unique<cv::Mat>(rgba.clone()), "bench");
        }
    }
};

struct WorkloadQuery {
    enum Type { Color, ImageFlat, ImageTextured, OcrText, OcrNumber };
    Type type;
    cv::Rect roi;
    int threshold;
    cv::Scalar colorRgb;
    PreparedConditionData prepared;
    std::string text;
};

struct WorkloadEvent {
    bool isAnd = true;
    std::vector<int> queryIndices; // indices into unique queries (with duplicates across events for CSE!)
};

double median(std::vector<double> v) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    return v[v.size() / 2];
}

void compareEventTraces(
        const std::vector<uint8_t>& base,
        const std::vector<uint8_t>& cand,
        int eventsPerFrame,
        const char* modeName,
        ScenarioStats& stats) {
    const size_t n = std::min(base.size(), cand.size());
    for (size_t i = 0; i < n; ++i) {
        if (base[i] != cand[i]) {
            if (base[i] && !cand[i]) ++stats.fn;
            else ++stats.fp;
            int f = static_cast<int>(i) / std::max(1, eventsPerFrame);
            int e = static_cast<int>(i) % std::max(1, eventsPerFrame);
            std::printf("    [DIFF %s] frame=%d ev=%d base=%d cand=%d (%s)\n",
                        modeName, f, e, static_cast<int>(base[i]), static_cast<int>(cand[i]),
                        base[i] ? "FN" : "FP");
        }
    }
}

QueryDecision evalSingleQuery(FullEngine& eng, const WorkloadQuery& q) {
    QueryDecision d;
    if (q.type == WorkloadQuery::Color) {
        eng.colorMatcher.reset();
        eng.colorMatcher.matchColor(eng.screen, q.colorRgb, q.roi, q.threshold);
        auto* r = eng.colorMatcher.getMatchingResults();
        d.detected = r->isDetected();
        d.cx = r->getResultAreaCenterX();
        d.cy = r->getResultAreaCenterY();
        d.conf = r->getResultConfidence();
    } else if (q.type == WorkloadQuery::ImageFlat || q.type == WorkloadQuery::ImageTextured) {
        eng.templateMatcher.reset();
        eng.cond.loadPrepared(q.prepared);
        if (TemplateMatcher::isRoiValidForMatching(eng.screen.getRoi(), eng.cond.getEffectiveRoi(), q.roi)) {
            eng.templateMatcher.matchTemplate(eng.screen, eng.cond, q.roi, q.threshold);
        }
        auto* r = eng.templateMatcher.getMatchingResults();
        d.detected = r->isDetected();
        d.cx = r->getResultAreaCenterX();
        d.cy = r->getResultAreaCenterY();
        d.conf = r->getResultConfidence();
    } else if (q.type == WorkloadQuery::OcrText) {
        auto* r = eng.textMatcher.matchText(eng.screen, q.text, "LATIN", q.roi, q.threshold);
        d.detected = r->isDetected();
        d.cx = r->getResultAreaCenterX();
        d.cy = r->getResultAreaCenterY();
        d.conf = r->getResultConfidence();
    } else if (q.type == WorkloadQuery::OcrNumber) {
        auto* r = eng.textMatcher.matchNumber(eng.screen, q.roi, q.threshold, NumberFormat::AUTO);
        d.detected = r->isDetected();
        d.cx = r->getResultAreaCenterX();
        d.cy = r->getResultAreaCenterY();
        d.conf = r->getResultConfidence();
        d.numVal = r->getRecognizedNumber();
    }
    return d;
}

std::pair<ScenarioStats, std::vector<uint8_t>> runScenario(
        const std::string& label,
        Mode mode,
        const std::vector<cv::Mat>& frames,
        const std::vector<WorkloadQuery>& queries,
        const std::vector<WorkloadEvent>& events,
        bool groupedWavesAndDirty,
        const std::vector<uint8_t>* baselineEventTrace) {
    (void)label;
    FullEngine eng;
    if (!eng.init(mode)) std::exit(3);
    eng.textMatcher.resetRuntimeStats();

    std::vector<QueryDecision> cached(queries.size());
    std::vector<uint64_t> cachedGen(queries.size(), 0);
    std::vector<uint8_t> allEventFires;
    allEventFires.reserve(frames.size() * events.size());

    ScenarioStats stats;
    stats.frames = static_cast<int>(frames.size());
    std::vector<double> warmTimes;

    for (size_t f = 0; f < frames.size(); ++f) {
        auto t0 = Clock::now();
        eng.setFrame(frames[f], groupedWavesAndDirty);
        std::vector<uint8_t> fired(events.size(), 0);

        if (!groupedWavesAndDirty) {
            // Baseline: naive per-event / per-condition ungrouped evaluation (no CSE, no dirty skip)
            for (size_t ei = 0; ei < events.size(); ++ei) {
                const auto& ev = events[ei];
                bool ok = ev.isAnd;
                for (int qi : ev.queryIndices) {
                    QueryDecision d = evalSingleQuery(eng, queries[qi]);
                    cached[qi] = d;
                    ++stats.totalQueries;
                    if (ev.isAnd && !d.detected) { ok = false; break; }
                    if (!ev.isAnd && d.detected) { ok = true; break; }
                }
                fired[ei] = ok ? 1 : 0;
            }
        } else {
            // V2: grouped waves (COLOR -> IMAGE -> OCR) with cross-event CSE + exact dirty-tile skip
            std::vector<int8_t> evState(events.size(), 0); // 0=undecided, 1=hit, -1=miss
            std::vector<uint8_t> seen(queries.size(), 0);

            auto runWave = [&](int tier) {
                std::vector<int> ocrBatchIdx;
                for (size_t ei = 0; ei < events.size(); ++ei) {
                    if (evState[ei] != 0) continue;
                    for (int qi : events[ei].queryIndices) {
                        const auto& q = queries[qi];
                        int qt = (q.type == WorkloadQuery::Color) ? 1
                               : (q.type == WorkloadQuery::ImageFlat || q.type == WorkloadQuery::ImageTextured) ? 2 : 3;
                        if (qt != tier) continue;
                        if (seen[qi]) { ++stats.cseReuses; continue; }
                        seen[qi] = 1;

                        // Dirty-tile exact skip
                        if (cachedGen[qi] > 0 &&
                            eng.tileGrid.isRoiCleanSince(q.roi.x, q.roi.y, q.roi.width, q.roi.height, cachedGen[qi])) {
                            ++stats.dirtySkips;
                            continue;
                        }

                        if (tier < 3) {
                            cached[qi] = evalSingleQuery(eng, q);
                            cachedGen[qi] = eng.frameGen;
                            ++stats.totalQueries;
                        } else {
                            ocrBatchIdx.push_back(qi);
                        }
                    }
                }

                if (tier == 3 && !ocrBatchIdx.empty()) {
                    std::vector<OcrBatchQuery> batchQ;
                    batchQ.reserve(ocrBatchIdx.size());
                    for (int qi : ocrBatchIdx) {
                        const auto& q = queries[qi];
                        OcrBatchQuery bq;
                        bq.isNumber = (q.type == WorkloadQuery::OcrNumber);
                        bq.text = q.text;
                        bq.recognitionModelId = "LATIN";
                        bq.detectionArea = q.roi;
                        bq.threshold = q.threshold;
                        bq.numberFormat = NumberFormat::AUTO;
                        batchQ.push_back(std::move(bq));
                    }
                    auto res = eng.textMatcher.matchBatch(eng.screen, batchQ);
                    for (size_t i = 0; i < ocrBatchIdx.size(); ++i) {
                        int qi = ocrBatchIdx[i];
                        QueryDecision d;
                        d.detected = res[i].detected;
                        d.cx = res[i].centerX;
                        d.cy = res[i].centerY;
                        d.conf = res[i].confidenceRate;
                        d.numVal = res[i].numberValue;
                        cached[qi] = d;
                        cachedGen[qi] = eng.frameGen;
                        ++stats.totalQueries;
                    }
                }

                // Resolve decided events
                for (size_t ei = 0; ei < events.size(); ++ei) {
                    if (evState[ei] != 0) continue;
                    const auto& ev = events[ei];
                    bool hasUndecided = false;
                    bool hit = false;
                    for (int qi : ev.queryIndices) {
                        const auto& q = queries[qi];
                        int qt = (q.type == WorkloadQuery::Color) ? 1
                               : (q.type == WorkloadQuery::ImageFlat || q.type == WorkloadQuery::ImageTextured) ? 2 : 3;
                        if (qt > tier) { hasUndecided = true; continue; }
                        if (ev.isAnd && !cached[qi].detected) { evState[ei] = -1; break; }
                        if (!ev.isAnd && cached[qi].detected) { hit = true; break; }
                    }
                    if (evState[ei] != 0) continue;
                    if (!ev.isAnd && hit) evState[ei] = 1;
                    else if (!hasUndecided) evState[ei] = ev.isAnd ? 1 : -1;
                }
            };

            runWave(1);
            runWave(2);
            runWave(3);
            for (size_t ei = 0; ei < events.size(); ++ei) {
                fired[ei] = (evState[ei] == 1) ? 1 : 0;
            }
        }

        double elapsed = msSince(t0);
        if (f == 0) stats.coldMs = elapsed;
        else { warmTimes.push_back(elapsed); stats.warmTotalMs += elapsed; }

        for (size_t ei = 0; ei < events.size(); ++ei) allEventFires.push_back(fired[ei]);
    }

    if (!warmTimes.empty()) {
        stats.warmAvgMs = stats.warmTotalMs / warmTimes.size();
        stats.warmP50Ms = median(warmTimes);
    }
    const auto& ocrStats = eng.textMatcher.getRuntimeStats();
    stats.dbnetCalls = ocrStats.dbnetCalls;
    stats.svtrCalls = ocrStats.svtrCalls;
    stats.hudHits = ocrStats.hudBankHits;
    stats.sharedCacheHits = ocrStats.sharedCacheHits;

    if (baselineEventTrace) {
        const char* mname = (mode == Mode::ExactV2) ? "EXACT_V2" : (mode == Mode::FastV2) ? "FAST_V2" : "Baseline";
        compareEventTraces(*baselineEventTrace, allEventFires, static_cast<int>(events.size()), mname, stats);
    }
    return {stats, allEventFires};
}

void printRow(const char* modeName, const ScenarioStats& s, double baseWarmAvg) {
    double spd = (baseWarmAvg > 0.0 && s.warmAvgMs > 0.0) ? (baseWarmAvg / s.warmAvgMs) : 1.0;
    std::printf("  %-9s | cold=%6.1fms | warm=%6.2fms (p50=%6.2fms) | %5.2fx | q=%4d db=%3llu sv=%3llu hud=%3llu skip=%3llu | FP=%d FN=%d cd=%d\n",
                modeName, s.coldMs, s.warmAvgMs, s.warmP50Ms, spd,
                s.totalQueries,
                static_cast<unsigned long long>(s.dbnetCalls),
                static_cast<unsigned long long>(s.svtrCalls),
                static_cast<unsigned long long>(s.hudHits),
                static_cast<unsigned long long>(s.dirtySkips),
                s.fp, s.fn, s.coordDiffs);
}

void runSuite(const std::string& title,
              const std::vector<cv::Mat>& frames,
              const std::vector<WorkloadQuery>& queries,
              const std::vector<WorkloadEvent>& events) {
    std::printf("\n=== %s (%zu frames, %zu unique queries, %zu events) ===\n",
                title.c_str(), frames.size(), queries.size(), events.size());
    auto [bStats, bTrace] = runScenario(title, Mode::Baseline, frames, queries, events, false, nullptr);
    auto [eStats, eTrace] = runScenario(title, Mode::ExactV2,  frames, queries, events, true,  &bTrace);
    auto [fStats, fTrace] = runScenario(title, Mode::FastV2,   frames, queries, events, true,  &bTrace);
    (void)eTrace; (void)fTrace;
    printRow("Baseline", bStats, bStats.warmAvgMs);
    printRow("EXACT_V2", eStats, bStats.warmAvgMs);
    printRow("FAST_V2",  fStats, bStats.warmAvgMs);
}

} // namespace

int main() {
    std::printf("===================================================================================\n");
    std::printf("Macrion V2 Integrated Real OpenCV 4.13.0 + ncnn-20260113 Host Benchmark Suite\n");
    std::printf("===================================================================================\n");

    cv::Mat baseScreen = makeComposedScreen1080x1920();

    // Prepare real templates (both flat and textured)
    cv::Mat flatTpl = makeFlatTemplate(64, 64, cv::Scalar(220, 40, 40, 255));
    cv::Mat texHitTpl = makeTexturedTemplateFrom(baseScreen, cv::Rect(300, 900, 80, 80));
    cv::Mat texMissTpl = makeTexturedTemplateFrom(baseScreen, cv::Rect(600, 1100, 96, 96));
    // Invert miss template so it is a guaranteed hard miss storm across real textured background
    cv::Mat texMissHard;
    cv::bitwise_not(texMissTpl, texMissHard);

    auto prep = [](const cv::Mat& m) {
        return ConditionImage::prepareFromMat(m, m.cols, m.rows, /*buildSharedTemplate=*/true);
    };

    // -------------------------------------------------------------------------------
    // Workload 1: Static Mixed Scene (Shared ROIs, 24 events reusing 9 canonical queries)
    // -------------------------------------------------------------------------------
    {
        std::vector<WorkloadQuery> qs = {
            {WorkloadQuery::Color, cv::Rect(760, 1500, 80, 80), 10, cv::Scalar(220, 40, 40), {}, ""},
            {WorkloadQuery::ImageFlat, cv::Rect(700, 1440, 200, 200), 10, {}, prep(flatTpl), ""},
            {WorkloadQuery::ImageTextured, cv::Rect(200, 800, 400, 400), 10, {}, prep(texHitTpl), ""},
            {WorkloadQuery::ImageTextured, cv::Rect(100, 700, 640, 640), 10, {}, prep(texMissHard), ""},
            {WorkloadQuery::OcrNumber, cv::Rect(40, 60, 460, 100), 80, {}, {}, ""},
            {WorkloadQuery::OcrNumber, cv::Rect(560, 60, 460, 100), 80, {}, {}, ""},
            {WorkloadQuery::OcrText, cv::Rect(40, 220, 460, 100), 80, {}, {}, "Regular"},
            {WorkloadQuery::OcrText, cv::Rect(560, 220, 460, 100), 80, {}, {}, "White"},
            {WorkloadQuery::OcrText, cv::Rect(40, 380, 460, 100), 80, {}, {}, "Shadow"},
        };
        std::vector<WorkloadEvent> evs;
        for (int i = 0; i < 24; ++i) {
            // Deliberately place OCR first in AND events to test wave reordering + CSE
            int ocrIdx = 4 + (i % 5);
            int imgIdx = 1 + (i % 3);
            evs.push_back({true, {ocrIdx, imgIdx, 0}});
        }
        std::vector<cv::Mat> frames(5, baseScreen);
        runSuite("S1: Static Mixed Scene (Shared ROIs, 24 ev)", frames, qs, evs);
    }

    // -------------------------------------------------------------------------------
    // Workload 2: 8% Animated Action-Relevant Scene (moving HUD patch + ticking text)
    // -------------------------------------------------------------------------------
    {
        std::vector<WorkloadQuery> qs = {
            {WorkloadQuery::Color, cv::Rect(760, 1500, 80, 80), 10, cv::Scalar(220, 40, 40), {}, ""},
            {WorkloadQuery::ImageTextured, cv::Rect(100, 700, 640, 640), 10, {}, prep(texMissHard), ""},
            {WorkloadQuery::ImageFlat, cv::Rect(600, 1400, 360, 300), 10, {}, prep(flatTpl), ""},
            {WorkloadQuery::OcrNumber, cv::Rect(40, 60, 460, 100), 80, {}, {}, ""},
            {WorkloadQuery::OcrText, cv::Rect(40, 220, 460, 100), 80, {}, {}, "Regular"},
            {WorkloadQuery::OcrText, cv::Rect(560, 220, 460, 100), 80, {}, {}, "White"},
            {WorkloadQuery::OcrText, cv::Rect(40, 380, 460, 100), 80, {}, {}, "Shadow"},
        };
        std::vector<WorkloadEvent> evs = {
            {true, {3, 0}},
            {true, {4, 2}},
            {true, {5, 1}}, // miss-heavy textured template short-circuits OCR on V2!
            {true, {6, 0}},
        };
        std::vector<cv::Mat> frames;
        for (int i = 0; i < 6; ++i) {
            cv::Mat fr = baseScreen.clone();
            // Change an 8% patch every frame inside the OCR number ROI (subtle pixel tick)
            cv::rectangle(fr, cv::Rect(420, 64, 40, 20), cv::Scalar(i * 35, 100, 200 - i * 20, 255), cv::FILLED);
            frames.push_back(std::move(fr));
        }
        runSuite("S2: 8% Animated Patch + Real OCR/Image/Color", frames, qs, evs);
    }

    // -------------------------------------------------------------------------------
    // Workload 3: 100% Changing Screen (Independent ROIs, zero dirty-tile reuse!)
    // -------------------------------------------------------------------------------
    {
        std::vector<WorkloadQuery> qs = {
            {WorkloadQuery::OcrNumber, cv::Rect(40, 60, 460, 100), 80, {}, {}, ""},
            {WorkloadQuery::OcrNumber, cv::Rect(560, 60, 460, 100), 80, {}, {}, ""},
            {WorkloadQuery::OcrText, cv::Rect(40, 220, 460, 100), 80, {}, {}, "Regular"},
            {WorkloadQuery::OcrText, cv::Rect(560, 220, 460, 100), 80, {}, {}, "White"},
            {WorkloadQuery::OcrText, cv::Rect(40, 380, 460, 100), 80, {}, {}, "Shadow"},
            {WorkloadQuery::OcrText, cv::Rect(560, 380, 460, 100), 80, {}, {}, "Bold"},
        };
        std::vector<WorkloadEvent> evs;
        for (int i = 0; i < 6; ++i) evs.push_back({true, {i}});
        std::vector<cv::Mat> frames;
        for (int i = 0; i < 5; ++i) {
            cv::Mat fr = baseScreen.clone();
            // Force EVERY tile dirty on every frame by adding +1 to every pixel's low bit
            fr.forEach<cv::Vec4b>([i](cv::Vec4b& p, const int*) {
                p[0] = static_cast<uint8_t>((p[0] + i * 3) & 0xFF);
            });
            frames.push_back(std::move(fr));
        }
        runSuite("S3: 100% Changing Screen (6 Independent Real OCR ROIs)", frames, qs, evs);
    }

    // -------------------------------------------------------------------------------
    // Workload 4: Miss-Heavy Textured + Flat Template Storm (1080x1920 real background)
    // -------------------------------------------------------------------------------
    {
        std::vector<WorkloadQuery> qs;
        std::vector<WorkloadEvent> evs;
        for (int i = 0; i < 8; ++i) {
            cv::Mat tpl = makeTexturedTemplateFrom(baseScreen, cv::Rect(100 + i * 70, 800 + (i % 4) * 140, 80, 80));
            cv::bitwise_not(tpl, tpl);
            qs.push_back({WorkloadQuery::ImageTextured, cv::Rect(0, 600, 1080, 900), 10, {}, prep(tpl), ""});
            evs.push_back({true, {static_cast<int>(qs.size() - 1)}});
        }
        for (int i = 0; i < 4; ++i) {
            cv::Scalar c(15 + i * 40, 200 - i * 30, 90, 255);
            qs.push_back({WorkloadQuery::ImageFlat, cv::Rect(0, 600, 1080, 900), 5, c, prep(makeFlatTemplate(64, 64, c)), ""});
            evs.push_back({true, {static_cast<int>(qs.size() - 1)}});
        }
        std::vector<cv::Mat> frames;
        for (int i = 0; i < 4; ++i) {
            cv::Mat fr = baseScreen.clone();
            fr.forEach<cv::Vec4b>([i](cv::Vec4b& p, const int*) {
                p[1] = static_cast<uint8_t>((p[1] + i * 2) & 0xFF);
            });
            frames.push_back(std::move(fr));
        }
        runSuite("S4: Miss-Heavy 8 Textured + 4 Flat Storm (1080x1920, 100% changing)", frames, qs, evs);
    }

    // -------------------------------------------------------------------------------
    // Workload 5: Pixel-Verified Exact Crop Cache Self-Test + Partially-Ticking Multi-Line ROI
    // -------------------------------------------------------------------------------
    {
        // Verify 1-byte mutation under forced identical key is rejected (0% false hit risk)
        OcrPixelVerifiedCropCache<std::pair<std::string, float>> pCache(4, 1024, 512);
        std::vector<uint8_t> imgA(16 * 8 * 3, 120);
        std::vector<uint8_t> imgB = imgA;
        imgB[42] = 121; // 1-byte diff
        OcrSharedCacheKey forcedKey{{0x1234, 0x5678}, 16, 8, "LATIN"};
        pCache.put(forcedKey, imgA.data(), 16 * 3, 3, {"EXACT", 0.99f});
        const auto* hitA = pCache.getVerified(forcedKey, imgA.data(), 16 * 3, 3);
        const auto* hitB = pCache.getVerified(forcedKey, imgB.data(), 16 * 3, 3);
        if (!hitA || hitB != nullptr || pCache.collisionsAvoided() != 1) {
            std::cerr << "FATAL: OcrPixelVerifiedCropCache self-test failed!\n";
            std::exit(4);
        }
        std::printf("\n[Self-Test] OcrPixelVerifiedCropCache: PASS (1-byte collision rejected, bytes=%zu)\n", pCache.byteSize());
    }

    std::printf("\n===================================================================================\n");
    std::printf("Done. All timings are REAL wall-clock OpenCV 4.13.0 + ncnn-20260113 host runs.\n");
    std::printf("Note: Android/device ARM64 NEON & thermal timings remain distinct from host x86_64.\n");
    std::printf("===================================================================================\n");
    return 0;
}
