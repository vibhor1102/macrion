#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "../../main/cpp/detector/matching/template/orthogonal_haar_engine.hpp"

using namespace smartautoclicker::ohpc_exp;

namespace {

int gChecks = 0;
int gFailures = 0;

void check(bool cond, const char* label, const std::string& detail = {}) {
    ++gChecks;
    if (!cond) {
        ++gFailures;
        std::printf("FAIL: %s%s%s\n", label, detail.empty() ? "" : " | ", detail.c_str());
    }
}

cv::Mat makeUiFrame(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    cv::Mat frame(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = frame.ptr<uint8_t>(y);
        for (int x = 0; x < w; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>(20 + (y * 65) / h + ((x ^ y) & 7));
            row[x * 4 + 1] = static_cast<uint8_t>(30 + (x * 55) / w);
            row[x * 4 + 2] = static_cast<uint8_t>(60 + (y * 85) / h);
            row[x * 4 + 3] = 255;
        }
    }
    for (int i = 0; i < 36; ++i) {
        const int cw = std::min(w - 1, 60 + static_cast<int>(rng() % 180));
        const int ch = std::min(h - 1, 40 + static_cast<int>(rng() % 120));
        const int cx = static_cast<int>(rng() % static_cast<uint32_t>(w - cw));
        const int cy = static_cast<int>(rng() % static_cast<uint32_t>(h - ch));
        cv::Scalar col(rng() % 256, rng() % 256, rng() % 256, 255);
        cv::rectangle(frame, cv::Rect(cx, cy, cw, ch), col, cv::FILLED);
        cv::rectangle(frame, cv::Rect(cx, cy, cw, ch), cv::Scalar(250, 250, 250, 255), 2);
        cv::circle(frame, cv::Point(cx + cw / 3, cy + ch / 2), std::max(2, std::min(cw, ch) / 4),
                   cv::Scalar(240, 210, 50, 255), cv::FILLED);
        cv::rectangle(frame, cv::Rect(cx + cw / 2, cy + ch / 3, std::max(2, cw / 3), std::max(4, ch / 6)),
                      cv::Scalar(20, 20, 35, 255), cv::FILLED);
    }
    return frame;
}

cv::Mat makeUiTemplate(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    const cv::Scalar bg(30 + (rng() % 80), 80 + (rng() % 100), 170 + (rng() % 80), 255);
    cv::Mat tpl(h, w, CV_8UC4, bg);
    const int border = std::max(1, std::min(w, h) / 16);
    cv::rectangle(tpl, cv::Rect(0, 0, w, h), cv::Scalar(250, 250, 255, 255), border);
    if (w >= 8 && h >= 8) {
        cv::circle(tpl, cv::Point(w / 2, h / 2), std::max(2, std::min(w, h) / 3),
                   cv::Scalar(255, 210, 40, 255), cv::FILLED);
        cv::circle(tpl, cv::Point(w / 2, h / 2), std::max(1, std::min(w, h) / 6),
                   cv::Scalar(40, 40, 70, 255), cv::FILLED);
        cv::rectangle(tpl, cv::Rect(w / 6, h / 6, std::max(1, w / 3), std::max(1, h / 10)),
                      cv::Scalar(255, 255, 255, 255), cv::FILLED);
    } else {
        cv::rectangle(tpl, cv::Rect(0, 0, w / 2, h / 2), cv::Scalar(255, 220, 40, 255), cv::FILLED);
    }
    return tpl;
}

struct RefMatch {
    double maxVal = -1.0;
    cv::Point maxLoc;
};

RefMatch runOpenCvRef(const cv::Mat& rgbaFrame, const cv::Mat& tplGray, const cv::Rect& roi) {
    cv::Mat gray, res;
    cv::cvtColor(rgbaFrame(roi), gray, cv::COLOR_RGBA2GRAY);
    cv::matchTemplate(gray, tplGray, res, cv::TM_CCOEFF_NORMED);
    RefMatch out;
    cv::minMaxLoc(res, nullptr, &out.maxVal, nullptr, &out.maxLoc);
    out.maxLoc += roi.tl();
    return out;
}

void testBitExactGray() {
    cv::Mat randomFrame(480, 640, CV_8UC4);
    cv::randu(randomFrame, cv::Scalar(0, 0, 0, 0), cv::Scalar(255, 255, 255, 255));
    cv::Mat cvGray;
    cv::cvtColor(randomFrame, cvGray, cv::COLOR_RGBA2GRAY);

    int mismatches = 0;
    for (int y = 0; y < randomFrame.rows; ++y) {
        const uint8_t* src = randomFrame.ptr<uint8_t>(y);
        const uint8_t* ref = cvGray.ptr<uint8_t>(y);
        for (int x = 0; x < randomFrame.cols; ++x) {
            if (rgbaToGrayOpenCV(src[x * 4], src[x * 4 + 1], src[x * 4 + 2]) != ref[x]) {
                ++mismatches;
            }
        }
    }
    check(mismatches == 0, "rgbaToGrayOpenCV bit-exact on 480x640 random RGBA",
          "mismatches=" + std::to_string(mismatches));
}

void testVariedSizesAndCorners() {
    constexpr int W = 640, H = 480;
    const std::array<cv::Size, 10> sizes = {{
        {4, 4}, {7, 13}, {15, 9}, {32, 32}, {48, 48},
        {64, 64}, {80, 56}, {96, 96}, {128, 64}, {160, 90}
    }};

    FrameIntegrals fi;
    uint64_t frameId = 1;
    for (size_t i = 0; i < sizes.size(); ++i) {
        cv::Mat frame = makeUiFrame(W, H, 1000u + static_cast<uint32_t>(i));
        const cv::Size sz = sizes[i];
        cv::Mat tplRgba = makeUiTemplate(sz.width, sz.height, 2000u + static_cast<uint32_t>(i));
        cv::Mat tplGray;
        cv::cvtColor(tplRgba, tplGray, cv::COLOR_RGBA2GRAY);

        // Place template at corners, edges, and interior.
        cv::Point place;
        switch (i % 5) {
            case 0: place = {0, 0}; break;
            case 1: place = {W - sz.width, 0}; break;
            case 2: place = {0, H - sz.height}; break;
            case 3: place = {W - sz.width, H - sz.height}; break;
            default: place = {173, 211}; break;
        }
        tplRgba.copyTo(frame(cv::Rect(place.x, place.y, sz.width, sz.height)));

        const auto prepared = PreparedOhpcTemplate::build(tplGray);
        const cv::Rect roi(0, 0, W, H);
        const auto ref = runOpenCvRef(frame, tplGray, roi);
        check(fi.ensureForRoi(++frameId, frame, roi), "ensureForRoi full frame");

        const auto rFast = searchTemplateOhpc(fi, *prepared, roi, 0.80, OhpcSearchMode::FastRuntime);
        const auto rParity = searchTemplateOhpc(fi, *prepared, roi, 0.80, OhpcSearchMode::ExactParity);

        if (prepared->usable) {
            const bool safeFallback = rFast.outcome == OhpcOutcome::FallbackRequired &&
                                      rFast.stats.fallbackReason &&
                                      std::string(rFast.stats.fallbackReason) == "ill_conditioned_window";
            const bool okFast = safeFallback ||
                                (rFast.outcome == OhpcOutcome::Detected &&
                                 rFast.bestX == ref.maxLoc.x &&
                                 rFast.bestY == ref.maxLoc.y &&
                                 std::abs(rFast.bestScore - ref.maxVal) <= 1e-4);
            const bool safeFallbackP = rParity.outcome == OhpcOutcome::FallbackRequired &&
                                       rParity.stats.fallbackReason &&
                                       std::string(rParity.stats.fallbackReason) == "ill_conditioned_window";
            const bool okParity = safeFallbackP ||
                                  (rParity.outcome == OhpcOutcome::Detected &&
                                   rParity.bestX == ref.maxLoc.x &&
                                   rParity.bestY == ref.maxLoc.y &&
                                   std::abs(rParity.bestScore - ref.maxVal) <= 1e-4);
            const std::string detail = std::to_string(sz.width) + "x" + std::to_string(sz.height) +
                                       " got=(" + std::to_string(rFast.bestX) + "," + std::to_string(rFast.bestY) +
                                       " " + std::to_string(rFast.bestScore) + ") ref=(" +
                                       std::to_string(ref.maxLoc.x) + "," + std::to_string(ref.maxLoc.y) +
                                       " " + std::to_string(ref.maxVal) + ")";
            check(okFast, "varied size HIT FastRuntime", detail);
            check(okParity, "varied size HIT ExactParity", detail);
        } else {
            check(rFast.outcome == OhpcOutcome::FallbackRequired, "unusable template falls back");
        }
    }
}

void testMissAndExactParityFallback() {
    cv::Mat frame = makeUiFrame(640, 480, 7777);
    cv::Mat tplRgba = makeUiTemplate(64, 64, 8888);
    cv::Mat tplGray;
    cv::cvtColor(tplRgba, tplGray, cv::COLOR_RGBA2GRAY);
    const auto prepared = PreparedOhpcTemplate::build(tplGray);
    check(prepared->usable, "miss template is usable");

    FrameIntegrals fi;
    const cv::Rect roi(0, 0, 640, 480);
    check(fi.ensureForRoi(100, frame, roi), "ensureForRoi miss frame");

    const auto ref = runOpenCvRef(frame, tplGray, roi);
    check(ref.maxVal < 0.80, "reference confirms miss below 0.80", "maxVal=" + std::to_string(ref.maxVal));

    const auto rFast = searchTemplateOhpc(fi, *prepared, roi, 0.80, OhpcSearchMode::FastRuntime);
    check(rFast.outcome == OhpcOutcome::Miss, "FastRuntime returns Miss");

    const auto rParity = searchTemplateOhpc(fi, *prepared, roi, 0.80, OhpcSearchMode::ExactParity);
    check(rParity.outcome == OhpcOutcome::FallbackRequired, "ExactParity falls back on miss for exact metadata");
}

void testLazyRoiPromotion() {
    cv::Mat frame = makeUiFrame(640, 480, 3333);
    cv::Mat tplRgba = makeUiTemplate(48, 48, 4444);
    cv::Mat tplGray;
    cv::cvtColor(tplRgba, tplGray, cv::COLOR_RGBA2GRAY);
    tplRgba.copyTo(frame(cv::Rect(100, 120, 48, 48)));
    tplRgba.copyTo(frame(cv::Rect(500, 340, 48, 48)));
    const auto prepared = PreparedOhpcTemplate::build(tplGray);

    FrameIntegrals fi;
    OhpcSearchStats stats1;
    const cv::Rect smallRoi1(60, 80, 160, 160);
    check(fi.ensureForRoi(200, frame, smallRoi1, &stats1), "lazy ROI build 1");
    check(stats1.builtIntegral && stats1.usedRoiIntegral, "first small ROI uses ROI-only integral");
    const auto r1 = searchTemplateOhpc(fi, *prepared, smallRoi1, 0.80, OhpcSearchMode::FastRuntime);
    check(r1.outcome == OhpcOutcome::Detected && r1.bestX == 100 && r1.bestY == 120,
          "lazy ROI 1 HIT at frame-relative (100,120)");

    // Inside existing ROI -> must reuse without rebuild
    OhpcSearchStats stats2;
    const cv::Rect innerRoi(80, 100, 100, 100);
    check(fi.ensureForRoi(200, frame, innerRoi, &stats2), "lazy ROI reuse");
    check(!stats2.builtIntegral, "sub-ROI reuses cached integral");

    // Outside existing ROI -> must promote to full frame
    OhpcSearchStats stats3;
    const cv::Rect smallRoi2(460, 300, 160, 160);
    check(fi.ensureForRoi(200, frame, smallRoi2, &stats3), "lazy ROI promote to full frame");
    check(stats3.builtIntegral && !stats3.usedRoiIntegral, "out-of-bounds second ROI promotes to full frame");
    const auto r3 = searchTemplateOhpc(fi, *prepared, smallRoi2, 0.80, OhpcSearchMode::FastRuntime);
    check(r3.outcome == OhpcOutcome::Detected && r3.bestX == 500 && r3.bestY == 340,
          "promoted ROI 2 HIT at frame-relative (500,340)");
}

void testHighBrightnessCancellationAndNearTieAndSafeguards() {
    FrameIntegrals fi;

    // 1. S1 regression: balanced 10x10 template with 5 pixels flipped each way has exact corr=0.8.
    // At threshold=20 (minimumConfidence=0.80), OHPC must fall back for OpenCV's boundary decision.
    {
        cv::Mat bFrame(64, 64, CV_8UC4, cv::Scalar(100, 100, 100, 255));
        cv::Mat bTpl(10, 10, CV_8UC4, cv::Scalar(0, 0, 0, 255));
        for (int y = 0; y < 5; ++y) {
            for (int x = 0; x < 10; ++x) {
                bTpl.at<cv::Vec4b>(y, x) = cv::Vec4b(100, 100, 100, 255);
            }
        }
        cv::Mat patch = bTpl.clone();
        for (int i = 0; i < 5; ++i) {
            patch.at<cv::Vec4b>(0, i) = cv::Vec4b(0, 0, 0, 255);
            patch.at<cv::Vec4b>(5, i) = cv::Vec4b(100, 100, 100, 255);
        }
        patch.copyTo(bFrame(cv::Rect(20, 20, 10, 10)));
        cv::Mat bTplGray;
        cv::cvtColor(bTpl, bTplGray, cv::COLOR_RGBA2GRAY);
        const auto bPrep = PreparedOhpcTemplate::build(bTplGray);
        const cv::Rect full(0, 0, 64, 64);
        fi.ensureForRoi(299, bFrame, full);
        const auto ref = runOpenCvRef(bFrame, bTplGray, full);
        const auto rBound = searchTemplateOhpc(fi, *bPrep, full, 0.80, OhpcSearchMode::FastRuntime);
        check(bPrep->usable && rBound.outcome == OhpcOutcome::FallbackRequired,
              "S1 threshold boundary falls back to OpenCV",
              "ref=" + std::to_string(ref.maxVal) +
              " outcome=" + std::to_string(static_cast<int>(rBound.outcome)) +
              " bestScore=" + std::to_string(rBound.bestScore));
    }

    // 2. S2 regression: 64x64 gray 240 with 8x5 rect at 241 is severely ill-conditioned for
    // OpenCV's uncentered float32 correlation. PreparedOhpcTemplate must mark it unusable (fallback).
    {
        cv::Mat lowC(64, 64, CV_8UC1, cv::Scalar(240));
        cv::rectangle(lowC, cv::Rect(10, 10, 8, 5), cv::Scalar(241), cv::FILLED);
        const auto lowCPrep = PreparedOhpcTemplate::build(lowC);
        check(!lowCPrep->usable && lowCPrep->centeredF.empty(),
              "S2 ill-conditioned low-contrast template falls back and frees centeredF");
    }

    // 2b. S2 window regression: usable high-contrast template searched over a frame containing
    // a bright low-contrast window (gray 240 with an 8x5 rect at 241). Must fall back BEFORE pruning.
    {
        cv::Mat winFrame(128, 128, CV_8UC4, cv::Scalar(240, 240, 240, 255));
        cv::rectangle(winFrame, cv::Rect(40, 40, 8, 5), cv::Scalar(241, 241, 241, 255), cv::FILLED);
        cv::Mat usableTpl = makeUiTemplate(64, 64, 7373);
        cv::Mat usableGray;
        cv::cvtColor(usableTpl, usableGray, cv::COLOR_RGBA2GRAY);
        const auto usablePrep = PreparedOhpcTemplate::build(usableGray);
        const cv::Rect winRoi(0, 0, 128, 128);
        fi.ensureForRoi(300, winFrame, winRoi);
        const auto rWin = searchTemplateOhpc(fi, *usablePrep, winRoi, 0.80, OhpcSearchMode::ExactParity);
        check(usablePrep->usable && rWin.outcome == OhpcOutcome::FallbackRequired &&
              rWin.stats.fallbackReason &&
              std::string(rWin.stats.fallbackReason) == "ill_conditioned_window",
              "S2 usable template with low-contrast window falls back before pruning (ExactParity)",
              "outcome=" + std::to_string(static_cast<int>(rWin.outcome)));
    }

    // 3. Duplicate near-tie templates -> must return FallbackRequired for exact tie-breaking.
    cv::Mat tieFrame = makeUiFrame(480, 320, 5555);
    cv::Mat tieTpl = makeUiTemplate(48, 48, 6666);
    tieTpl.copyTo(tieFrame(cv::Rect(40, 40, 48, 48)));
    tieTpl.copyTo(tieFrame(cv::Rect(300, 200, 48, 48)));
    cv::Mat tieGray;
    cv::cvtColor(tieTpl, tieGray, cv::COLOR_RGBA2GRAY);
    const auto tiePrep = PreparedOhpcTemplate::build(tieGray);
    fi.ensureForRoi(301, tieFrame, cv::Rect(0, 0, 480, 320));
    const auto rTie = searchTemplateOhpc(fi, *tiePrep, cv::Rect(0, 0, 480, 320), 0.80, OhpcSearchMode::FastRuntime);
    check(rTie.outcome == OhpcOutcome::FallbackRequired, "duplicate near-tie falls back to OpenCV");

    // 4. Flat template -> usable == false and centeredF freed.
    cv::Mat flat(32, 32, CV_8UC1, cv::Scalar(120));
    const auto flatPrep = PreparedOhpcTemplate::build(flat);
    check(!flatPrep->usable && flatPrep->centeredF.empty(), "flat template marked unusable and frees centeredF");

    // 5. S3 regression: white-noise template -> low energy fraction -> usable == false and centeredF freed.
    cv::Mat noise(64, 64, CV_8UC1);
    cv::randu(noise, cv::Scalar(0), cv::Scalar(255));
    const auto noisePrep = PreparedOhpcTemplate::build(noise);
    check(!noisePrep->usable && noisePrep->centeredF.empty(),
          "S3 white-noise template falls back and frees centeredF",
          "energyFrac=" + std::to_string(noisePrep->gridEnergyFraction));

    // 6. Very low threshold -> FallbackRequired.
    const auto rLow = searchTemplateOhpc(fi, *tiePrep, cv::Rect(0, 0, 480, 320), 0.02, OhpcSearchMode::FastRuntime);
    check(rLow.outcome == OhpcOutcome::FallbackRequired, "very low threshold falls back");

    // 7. Non-contiguous sub-matrix view.
    cv::Mat big = makeUiFrame(800, 600, 9999);
    cv::Mat view = big(cv::Rect(100, 80, 400, 320));
    cv::Mat viewTpl = makeUiTemplate(48, 48, 1212);
    viewTpl.copyTo(view(cv::Rect(150, 120, 48, 48)));
    cv::Mat viewTplGray;
    cv::cvtColor(viewTpl, viewTplGray, cv::COLOR_RGBA2GRAY);
    const auto viewPrep = PreparedOhpcTemplate::build(viewTplGray);
    fi.ensureForRoi(302, view, cv::Rect(0, 0, 400, 320));
    const auto rView = searchTemplateOhpc(fi, *viewPrep, cv::Rect(0, 0, 400, 320), 0.80, OhpcSearchMode::FastRuntime);
    const bool viewFallback = rView.outcome == OhpcOutcome::FallbackRequired &&
                              rView.stats.fallbackReason &&
                              std::string(rView.stats.fallbackReason) == "ill_conditioned_window";
    check(viewFallback || (rView.outcome == OhpcOutcome::Detected && rView.bestX == 150 && rView.bestY == 120),
          "non-contiguous cv::Mat view HIT preserved");

    // 8. Mode sanitizer defaults unknown values to Disabled.
    check(sanitizeOhpcSearchMode(-1) == OhpcSearchMode::Disabled, "sanitize negative -> Disabled");
    check(sanitizeOhpcSearchMode(99) == OhpcSearchMode::Disabled, "sanitize unknown -> Disabled");
    check(sanitizeOhpcSearchMode(1) == OhpcSearchMode::ExactParity, "sanitize 1 -> ExactParity");
    check(sanitizeOhpcSearchMode(2) == OhpcSearchMode::FastRuntime, "sanitize 2 -> FastRuntime");
}

} // namespace

int main() {
    cv::setNumThreads(1);
#if MACRION_OHPC_HAS_AVX2
    std::printf("OHPC Differential Suite [backend: AVX2]\n");
#elif MACRION_OHPC_HAS_NEON
    std::printf("OHPC Differential Suite [backend: NEON]\n");
#else
    std::printf("OHPC Differential Suite [backend: Scalar]\n");
#endif
    testBitExactGray();
    testVariedSizesAndCorners();
    testMissAndExactParityFallback();
    testLazyRoiPromotion();
    testHighBrightnessCancellationAndNearTieAndSafeguards();

    std::printf("Checks: %d, Failures: %d\n", gChecks, gFailures);
    return gFailures == 0 ? 0 : 1;
}
