#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/template/template_matcher.hpp"
#include "../../main/cpp/detector/images/condition_image.hpp"
#include "../../main/cpp/detector/images/screen_image.hpp"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <memory>
#include <string>
#include <vector>

using smartautoclicker::AdaptiveShiftOrbitEngine;
using smartautoclicker::AsHocMode;
using smartautoclicker::ConditionImage;
using smartautoclicker::PreparedConditionData;
using smartautoclicker::ScreenImage;
using smartautoclicker::TemplateMatcher;
using Clock = std::chrono::steady_clock;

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

double elapsedMs(Clock::time_point a, Clock::time_point b) {
    return std::chrono::duration<double, std::milli>(b - a).count();
}

cv::Mat makeUiScreen(int w, int h, int seed) {
    cv::RNG rng(seed);
    cv::Mat img(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = img.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            int g = (y * 180) / std::max(1, h) + (x * 40) / std::max(1, w);
            row[x * 4 + 0] = cv::saturate_cast<uchar>(30 + g / 2);
            row[x * 4 + 1] = cv::saturate_cast<uchar>(45 + g / 3);
            row[x * 4 + 2] = cv::saturate_cast<uchar>(70 + g / 4);
            row[x * 4 + 3] = 255;
        }
    }
    for (int i = 0; i < 120; ++i) {
        int bw = rng.uniform(48, 220);
        int bh = rng.uniform(48, 160);
        if (bw >= w || bh >= h) continue;
        int bx = rng.uniform(0, w - bw);
        int by = rng.uniform(0, h - bh);
        cv::Scalar col(rng.uniform(20, 240), rng.uniform(20, 240), rng.uniform(20, 240), 255);
        cv::rectangle(img, cv::Rect(bx, by, bw, bh), col, -1);
        cv::circle(img, cv::Point(bx + bw / 2, by + bh / 2), std::max(4, std::min(bw, bh) / 4),
                   cv::Scalar(255 - col[0], 255 - col[1], 255 - col[2], 255), -1);
    }
    return img;
}

cv::Mat makeCleanIconRgba(int w, int h, int seed) {
    cv::RNG rng(seed);
    cv::Mat icon(h, w, CV_8UC4, cv::Scalar(rng.uniform(20, 80), rng.uniform(30, 110), rng.uniform(80, 160), 255));
    cv::rectangle(icon, cv::Rect(0, 0, w, h / 2),
                  cv::Scalar(rng.uniform(150, 245), rng.uniform(80, 180), rng.uniform(20, 80), 255), -1);
    cv::circle(icon, cv::Point(w / 2, h / 2), std::min(w, h) / 3,
               cv::Scalar(rng.uniform(180, 255), rng.uniform(180, 255), rng.uniform(30, 100), 255), -1);
    cv::rectangle(icon, cv::Rect(w / 3, h / 3, w / 3, h / 3),
                  cv::Scalar(rng.uniform(10, 60), rng.uniform(10, 60), rng.uniform(50, 120), 255), -1);
    return icon;
}

PreparedConditionData prepareWithAsHoc(const cv::Mat& rgba, int tw, int th) {
    PreparedConditionData p = ConditionImage::prepareFromMat(rgba, tw, th);
    if (!p.flatTemplate && p.grayMat.type() == CV_8UC1) {
        p.asHocCompiled = std::make_shared<AdaptiveShiftOrbitEngine::CompiledTemplate>(
                AdaptiveShiftOrbitEngine::compileTemplate(p.grayMat));
    }
    return p;
}

void compareProduction(
        const char* label,
        const cv::Mat& screenRgba,
        const PreparedConditionData& prepared,
        const cv::Rect& roi,
        int threshold,
        AsHocMode mode) {
    ScreenImage screen;
    constexpr const char* kTestMetricsTag = "io.github.vibhor1102.macrion.test";
    screen.processNewData(std::make_unique<cv::Mat>(screenRgba.clone()), kTestMetricsTag);

    ConditionImage cond;
    cond.loadPrepared(prepared);

    TemplateMatcher baseMatcher;
    baseMatcher.setAsHocMode(AsHocMode::Disabled);
    baseMatcher.reset();
    baseMatcher.matchTemplate(screen, cond, roi, threshold);
    const auto* baseRes = baseMatcher.getMatchingResults();

    TemplateMatcher fastMatcher;
    fastMatcher.setAsHocMode(mode);
    fastMatcher.reset();
    fastMatcher.matchTemplate(screen, cond, roi, threshold);
    const auto* fastRes = fastMatcher.getMatchingResults();

    const bool detOk = (baseRes->isDetected() == fastRes->isDetected());
    if (mode == AsHocMode::ExactFull || mode == AsHocMode::ExactTop1) {
        const bool areaOk = !baseRes->isDetected() || (baseRes->getResultArea() == fastRes->getResultArea());
        const bool confOk = !baseRes->isDetected() ||
                            std::abs(baseRes->getResultConfidence() - fastRes->getResultConfidence()) < 1e-3;
        check(detOk && areaOk && confOk, label,
              "base=(" + std::to_string(baseRes->isDetected()) + "," +
              std::to_string(baseRes->getResultArea().x) + "," + std::to_string(baseRes->getResultArea().y) +
              "," + std::to_string(baseRes->getResultConfidence()) + ") fast=(" +
              std::to_string(fastRes->isDetected()) + "," +
              std::to_string(fastRes->getResultArea().x) + "," + std::to_string(fastRes->getResultArea().y) +
              "," + std::to_string(fastRes->getResultConfidence()) + ")");
    } else {
        check(detOk, label,
              "baseDet=" + std::to_string(baseRes->isDetected()) +
              " fastDet=" + std::to_string(fastRes->isDetected()) +
              " baseConf=" + std::to_string(baseRes->getResultConfidence()));
    }
}

void runProductionBenchmark() {
    cv::setNumThreads(1);
    std::printf("\n=== Production TemplateMatcher End-to-End Benchmark (1080x1920 RGBA, 100%%-dirty, nt=1) ===\n");

    const int W = 1080, H = 1920;
    const cv::Rect fullRoi(0, 0, W, H);
    std::vector<cv::Mat> frames;
    for (int i = 0; i < 3; ++i) frames.push_back(makeUiScreen(W, H, 200 + i));

    // 10 diverse textured templates
    std::vector<PreparedConditionData> tpls10;
    for (int i = 0; i < 10; ++i) {
        cv::Mat icon = makeCleanIconRgba(56 + (i % 4) * 12, 56 + (i % 3) * 12, 800 + i);
        tpls10.push_back(prepareWithAsHoc(icon, icon.cols, icon.rows));
    }

    // Moving HIT frames with icon[0] stamped at a different position each frame
    std::vector<cv::Mat> hitFrames;
    cv::Mat hitIcon = makeCleanIconRgba(64, 64, 950);
    PreparedConditionData hitPrepared = prepareWithAsHoc(hitIcon, 64, 64);
    for (int i = 0; i < 3; ++i) {
        cv::Mat f = frames[i].clone();
        hitIcon.copyTo(f(cv::Rect(250 + i * 90, 700 + i * 110, 64, 64)));
        hitFrames.push_back(f);
    }

    // Mixed workload: 1 flat template + 4 textured MISS + 1 textured HIT + 1 small ROI
    cv::Mat flatIcon(48, 48, CV_8UC4, cv::Scalar(40, 120, 200, 255));
    PreparedConditionData flatPrepared = prepareWithAsHoc(flatIcon, 48, 48);

    auto bench = [&](const char* label, const std::vector<cv::Mat>& fList,
                     const std::vector<std::pair<const PreparedConditionData*, cv::Rect>>& queries, int thr) {
        auto runMode = [&](AsHocMode mode) -> double {
            TemplateMatcher matcher;
            matcher.setAsHocMode(mode);
            ScreenImage screen;
            ConditionImage cond;
            constexpr const char* kTag = "io.github.vibhor1102.macrion.test";
            // warmup
            screen.processNewData(std::make_unique<cv::Mat>(fList[0].clone()), kTag);
            cond.loadPrepared(*queries[0].first);
            matcher.reset();
            matcher.matchTemplate(screen, cond, queries[0].second, thr);

            auto t0 = Clock::now();
            for (size_t fi = 0; fi < fList.size(); ++fi) {
                screen.processNewData(std::make_unique<cv::Mat>(fList[fi].clone()), kTag);
                for (const auto& q : queries) {
                    cond.loadPrepared(*q.first);
                    matcher.reset();
                    matcher.matchTemplate(screen, cond, q.second, thr);
                }
            }
            auto t1 = Clock::now();
            return elapsedMs(t0, t1) / static_cast<double>(fList.size());
        };

        const double baseMs = runMode(AsHocMode::Disabled);
        const double top1Ms = runMode(AsHocMode::ExactTop1);
        const double decMs = runMode(AsHocMode::DecisionOnly);
        std::printf("%-28s | Base=%7.2f | Top1=%6.2f (%5.2fx) | Dec=%6.2f (%5.2fx)\n",
                    label, baseMs, top1Ms, baseMs / top1Ms, decMs, baseMs / decMs);
    };

    bench("Prod 1-tpl 64x64 HIT", hitFrames, {{&hitPrepared, fullRoi}}, 20);
    bench("Prod 1-tpl 56x56 MISS", frames, {{&tpls10[0], fullRoi}}, 20);

    std::vector<std::pair<const PreparedConditionData*, cv::Rect>> q5, q10, qMixTextured, qMixAll;
    for (int i = 0; i < 5; ++i) q5.push_back({&tpls10[i], fullRoi});
    for (int i = 0; i < 10; ++i) q10.push_back({&tpls10[i], fullRoi});
    qMixTextured.push_back({&hitPrepared, fullRoi});
    for (int i = 0; i < 4; ++i) qMixTextured.push_back({&tpls10[i], fullRoi});
    qMixTextured.push_back({&tpls10[5], cv::Rect(100, 200, 400, 400)});
    qMixAll.push_back({&flatPrepared, fullRoi});
    for (const auto& q : qMixTextured) qMixAll.push_back(q);

    bench("Prod 5-tpl MISS", frames, q5, 20);
    bench("Prod 10-tpl MISS", frames, q10, 20);
    bench("Prod Mixed(textured+hit+roi)", hitFrames, qMixTextured, 20);
    bench("Prod Mixed(+flat TM_SQDIFF)", hitFrames, qMixAll, 20);

    // Mixed true Boolean-only + ExactTop1 metadata consumption on the SAME frame (10 templates: 5 bool + 5 meta)
    {
        auto runMixedConsumers = [&](bool useAsHoc) -> double {
            TemplateMatcher matcher;
            ScreenImage screen;
            ConditionImage cond;
            constexpr const char* kTag = "io.github.vibhor1102.macrion.test";
            screen.processNewData(std::make_unique<cv::Mat>(hitFrames[0].clone()), kTag);
            cond.loadPrepared(hitPrepared);
            matcher.setAsHocMode(useAsHoc ? AsHocMode::ExactTop1 : AsHocMode::Disabled);
            matcher.reset();
            matcher.matchTemplate(screen, cond, fullRoi, 20);

            auto t0 = Clock::now();
            for (size_t fi = 0; fi < hitFrames.size(); ++fi) {
                screen.processNewData(std::make_unique<cv::Mat>(hitFrames[fi].clone()), kTag);
                // 5 metadata consumers (ExactTop1: exact click-on-match coordinates/rank/confidence)
                matcher.setAsHocMode(useAsHoc ? AsHocMode::ExactTop1 : AsHocMode::Disabled);
                for (int i = 0; i < 5; ++i) {
                    const auto& tpl = (i == 0) ? hitPrepared : tpls10[i];
                    cond.loadPrepared(tpl);
                    matcher.reset();
                    matcher.matchTemplate(screen, cond, fullRoi, 20);
                }
                // 5 true Boolean-only consumers (DecisionOnly)
                matcher.setAsHocMode(useAsHoc ? AsHocMode::DecisionOnly : AsHocMode::Disabled);
                for (int i = 5; i < 10; ++i) {
                    cond.loadPrepared(tpls10[i]);
                    matcher.reset();
                    matcher.matchTemplate(screen, cond, fullRoi, 20);
                }
            }
            auto t1 = Clock::now();
            return elapsedMs(t0, t1) / static_cast<double>(hitFrames.size());
        };
        const double bMs = runMixedConsumers(false);
        const double mMs = runMixedConsumers(true);
        std::printf("%-28s | Base=%7.2f | Mix(5 Top1 + 5 Dec)=%6.2f (%5.2fx)\n",
                    "Prod 10-tpl (5 meta+5 bool)", bMs, mMs, bMs / mMs);
    }
}

} // namespace

int main() {
    cv::setNumThreads(1);

    // 1. Default mode must be Disabled
    {
        TemplateMatcher m;
        check(m.getAsHocMode() == AsHocMode::Disabled, "default-mode-disabled");
    }

    // 2. Full-screen & sub-ROI parity (odd offsets, edges, small ROI)
    {
        cv::Mat screen = makeUiScreen(640, 480, 42);
        cv::Mat icon = makeCleanIconRgba(64, 64, 101);
        icon.copyTo(screen(cv::Rect(303, 219, 64, 64)));
        PreparedConditionData prep = prepareWithAsHoc(icon, 64, 64);

        const std::vector<cv::Rect> rois = {
                {0, 0, 640, 480},
                {280, 190, 120, 120}, // tight ROI around hit
                {297, 213, 81, 83},   // odd offset ROI
                {0, 0, 200, 200},     // ROI missing the hit
                {303, 219, 64, 64},   // exact template-sized ROI
        };
        for (const auto& roi : rois) {
            compareProduction("roi-exact", screen, prep, roi, 20, AsHocMode::ExactFull);
            compareProduction("roi-top1", screen, prep, roi, 20, AsHocMode::ExactTop1);
            compareProduction("roi-dec", screen, prep, roi, 20, AsHocMode::DecisionOnly);
        }
    }

    // 3. HSV decoy test: bright-blue decoy matches grayscale slightly better/equal,
    //    only the true red icon passes HSV tolerance!
    {
        cv::Mat screen(400, 500, CV_8UC4, cv::Scalar(20, 20, 20, 255));
        cv::Mat trueIcon(48, 48, CV_8UC4, cv::Scalar(220, 30, 30, 255));
        cv::circle(trueIcon, cv::Point(24, 24), 14, cv::Scalar(255, 220, 40, 255), -1);
        cv::rectangle(trueIcon, cv::Rect(16, 16, 16, 16), cv::Scalar(80, 10, 10, 255), -1);

        // Create a hue-shifted decoy (swap R and B channels; high correlation, fails HSV!)
        cv::Mat decoyIcon = trueIcon.clone();
        cv::cvtColor(decoyIcon, decoyIcon, cv::COLOR_RGBA2BGRA);

        // Place decoy first (earlier in scan order!) and true icon second
        decoyIcon.copyTo(screen(cv::Rect(40, 40, 48, 48)));
        trueIcon.copyTo(screen(cv::Rect(300, 220, 48, 48)));

        PreparedConditionData prep = prepareWithAsHoc(trueIcon, 48, 48);
        compareProduction("hsv-decoy-exact", screen, prep, cv::Rect(0, 0, 500, 400), 10, AsHocMode::ExactFull);
        compareProduction("hsv-decoy-top1", screen, prep, cv::Rect(0, 0, 500, 400), 10, AsHocMode::ExactTop1);
        compareProduction("hsv-decoy-dec", screen, prep, cv::Rect(0, 0, 500, 400), 10, AsHocMode::DecisionOnly);
        // Verify DecisionOnly and ExactTop1 skip the earlier hue-shifted decoy and locate the true red icon.
        ScreenImage hsvScreen;
        hsvScreen.processNewData(std::make_unique<cv::Mat>(screen.clone()), "io.github.vibhor1102.macrion.test");
        ConditionImage hsvCond;
        hsvCond.loadPrepared(prep);
        TemplateMatcher hsvMatcher;
        hsvMatcher.setAsHocMode(AsHocMode::ExactTop1);
        hsvMatcher.reset();
        hsvMatcher.matchTemplate(hsvScreen, hsvCond, cv::Rect(0, 0, 500, 400), 10);
        check(hsvMatcher.getMatchingResults()->isDetected() &&
              hsvMatcher.getMatchingResults()->getResultArea().tl() == cv::Point(300, 220),
              "hsv-decoy-top1-skips-decoy");
        check(hsvMatcher.getLastAsHocStats().hsvChecks >= 2, "hsv-decoy-top1-checked-both");
        hsvMatcher.setAsHocMode(AsHocMode::DecisionOnly);
        hsvMatcher.reset();
        hsvMatcher.matchTemplate(hsvScreen, hsvCond, cv::Rect(0, 0, 500, 400), 10);
        check(hsvMatcher.getMatchingResults()->isDetected() &&
              hsvMatcher.getMatchingResults()->getResultArea().tl() == cv::Point(300, 220),
              "hsv-decoy-dec-skips-decoy");
    }

    // 3b. Adversarial two valid peaks: weaker HSV-valid peak FIRST, exact strongest peak LATER.
    //     ExactTop1 & ExactFull MUST return the later stronger peak (exact click-on-match coordinates!).
    {
        cv::Mat screen(480, 640, CV_8UC4, cv::Scalar(35, 35, 45, 255));
        cv::Mat icon = makeCleanIconRgba(64, 64, 654);

        // Weaker valid peak (same icon with slight local occlusion/dimming) placed FIRST at (60, 80)
        cv::Mat weaker = icon.clone();
        cv::rectangle(weaker, cv::Rect(0, 0, 14, 64), cv::Scalar(90, 90, 100, 255), -1);
        weaker.copyTo(screen(cv::Rect(60, 80, 64, 64)));

        // Strongest valid peak (exact match, corr = 1.0) placed LATER at (380, 320)
        icon.copyTo(screen(cv::Rect(380, 320, 64, 64)));

        PreparedConditionData prep = prepareWithAsHoc(icon, 64, 64);

        // Precondition: weaker peak alone MUST pass threshold+HSV so activeTau tightening is exercised!
        {
            ScreenImage sw;
            sw.processNewData(std::make_unique<cv::Mat>(screen.clone()), "io.github.vibhor1102.macrion.test");
            ConditionImage cw;
            cw.loadPrepared(prep);
            TemplateMatcher mw;
            mw.setAsHocMode(AsHocMode::ExactTop1);
            mw.reset();
            mw.matchTemplate(sw, cw, cv::Rect(40, 60, 104, 104), 25);
            check(mw.getMatchingResults()->isDetected() &&
                  mw.getMatchingResults()->getResultArea().tl() == cv::Point(60, 80) &&
                  mw.getMatchingResults()->getResultConfidence() < 0.99,
                  "two-peaks-weaker-precondition");
        }
        compareProduction("two-peaks-exactfull", screen, prep, cv::Rect(0, 0, 640, 480), 25, AsHocMode::ExactFull);
        compareProduction("two-peaks-exacttop1", screen, prep, cv::Rect(0, 0, 640, 480), 25, AsHocMode::ExactTop1);

        // Explicitly assert exact global-best coordinates for ExactTop1 (action click-on-match target!)
        ScreenImage s;
        s.processNewData(std::make_unique<cv::Mat>(screen.clone()), "io.github.vibhor1102.macrion.test");
        ConditionImage c;
        c.loadPrepared(prep);
        TemplateMatcher m;
        m.setAsHocMode(AsHocMode::ExactTop1);
        m.reset();
        m.matchTemplate(s, c, cv::Rect(0, 0, 640, 480), 25);
        check(m.getMatchingResults()->isDetected() &&
              m.getMatchingResults()->getResultArea().tl() == cv::Point(380, 320) &&
              m.getMatchingResults()->getResultConfidence() > 0.999,
              "two-peaks-top1-returns-strongest-later-peak",
              "got=(" + std::to_string(m.getMatchingResults()->getResultArea().x) + "," +
              std::to_string(m.getMatchingResults()->getResultArea().y) + "," +
              std::to_string(m.getMatchingResults()->getResultConfidence()) + ")");
    }

    // 4. Flat template (must stay on TM_SQDIFF and match exactly)
    {
        cv::Mat screen = makeUiScreen(320, 240, 77);
        cv::Mat flat(48, 48, CV_8UC4, cv::Scalar(100, 150, 200, 255));
        flat.copyTo(screen(cv::Rect(80, 60, 48, 48)));
        PreparedConditionData prep = prepareWithAsHoc(flat, 48, 48);
        check(prep.flatTemplate, "flat-detected");
        compareProduction("flat-exact", screen, prep, cv::Rect(0, 0, 320, 240), 10, AsHocMode::ExactFull);
        compareProduction("flat-dec", screen, prep, cv::Rect(0, 0, 320, 240), 10, AsHocMode::DecisionOnly);
    }

    // 5. Resized/scaled condition + threshold boundaries (0, 1, 20, 50, 99, 100)
    {
        cv::Mat screen = makeUiScreen(512, 512, 33);
        cv::Mat bigIcon = makeCleanIconRgba(96, 96, 55);
        cv::Mat scaledIcon;
        cv::resize(bigIcon, scaledIcon, cv::Size(48, 48), 0, 0, cv::INTER_AREA);
        scaledIcon.copyTo(screen(cv::Rect(211, 173, 48, 48)));
        PreparedConditionData prep = prepareWithAsHoc(bigIcon, 48, 48);

        for (int thr : {0, 1, 20, 50, 99, 100}) {
            compareProduction("thr-exact", screen, prep, cv::Rect(0, 0, 512, 512), thr, AsHocMode::ExactFull);
            compareProduction("thr-top1", screen, prep, cv::Rect(0, 0, 512, 512), thr, AsHocMode::ExactTop1);
            compareProduction("thr-dec", screen, prep, cv::Rect(0, 0, 512, 512), thr, AsHocMode::DecisionOnly);
        }
    }

    // 6. Multi-frame changing content + shared cache invalidation + mixed modes
    {
        TemplateMatcher matcher;
        ScreenImage screen;
        ConditionImage cond;
        cv::Mat icon = makeCleanIconRgba(64, 64, 321);
        PreparedConditionData prep = prepareWithAsHoc(icon, 64, 64);
        cond.loadPrepared(prep);
        const cv::Rect full(0, 0, 640, 480);

        // Frame 1: ExactTop1 MUST return the exact stamped icon coordinates (100, 120)!
        constexpr const char* kTag = "io.github.vibhor1102.macrion.test";
        cv::Mat f1 = makeUiScreen(640, 480, 1);
        icon.copyTo(f1(cv::Rect(100, 120, 64, 64)));
        screen.processNewData(std::make_unique<cv::Mat>(f1), kTag);
        matcher.setAsHocMode(AsHocMode::ExactTop1);
        matcher.reset();
        matcher.matchTemplate(screen, cond, full, 20);
        check(matcher.getMatchingResults()->isDetected(), "multiframe-f1-hit");
        check(matcher.getMatchingResults()->getResultArea().tl() == cv::Point(100, 120), "multiframe-f1-exacttop1-loc");

        // Frame 2: MISS (same TemplateMatcher instance, must NOT reuse Frame 1 cache!)
        cv::Mat f2 = makeUiScreen(640, 480, 2);
        screen.processNewData(std::make_unique<cv::Mat>(f2), kTag);
        matcher.reset();
        matcher.matchTemplate(screen, cond, full, 20);
        check(!matcher.getMatchingResults()->isDetected(), "multiframe-f2-miss");

        // Switch modes on Frame 3: ExactFull -> Disabled -> DecisionOnly
        cv::Mat f3 = makeUiScreen(640, 480, 3);
        icon.copyTo(f3(cv::Rect(400, 300, 64, 64)));
        screen.processNewData(std::make_unique<cv::Mat>(f3), kTag);
        matcher.setAsHocMode(AsHocMode::ExactFull);
        matcher.reset();
        matcher.matchTemplate(screen, cond, full, 20);
        check(matcher.getMatchingResults()->isDetected() &&
              matcher.getMatchingResults()->getResultArea().tl() == cv::Point(400, 300), "multiframe-f3-exact");

        matcher.setAsHocMode(AsHocMode::Disabled);
        matcher.reset();
        matcher.matchTemplate(screen, cond, full, 20);
        check(matcher.getMatchingResults()->isDetected() &&
              matcher.getMatchingResults()->getResultArea().tl() == cv::Point(400, 300), "multiframe-f3-disabled");
    }

    // 7. Adversarial pure white noise (must fall back safely and match baseline)
    {
        cv::Mat noise(480, 640, CV_8UC4);
        cv::RNG(777).fill(noise, cv::RNG::UNIFORM, 0, 255);
        cv::Mat tpl(64, 64, CV_8UC4);
        cv::RNG(888).fill(tpl, cv::RNG::UNIFORM, 0, 255);
        PreparedConditionData prep = prepareWithAsHoc(tpl, 64, 64);
        compareProduction("noise-exact", noise, prep, cv::Rect(0, 0, 640, 480), 20, AsHocMode::ExactFull);
        compareProduction("noise-top1", noise, prep, cv::Rect(0, 0, 640, 480), 20, AsHocMode::ExactTop1);
        compareProduction("noise-dec", noise, prep, cv::Rect(0, 0, 640, 480), 20, AsHocMode::DecisionOnly);
    }

    std::printf("ASOHC Production Integration Tests: %d checks, %d failures\n", gChecks, gFailures);
    if (gFailures == 0) {
        runProductionBenchmark();
    }
    return gFailures == 0 ? 0 : 1;
}
