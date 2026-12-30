/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <limits>
#include <stdexcept>
#include <vector>

#include <net.h>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "ocr_fast_text_proposer.hpp"
#include "paddle_db_fast_path.hpp"

using namespace smartautoclicker;

// Always-on check macro (never stripped by -DNDEBUG).
#define CHECK(cond)                                                                         \
    do {                                                                                    \
        if (!(cond)) {                                                                      \
            std::fprintf(stderr, "CHECK FAILED at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            std::abort();                                                                   \
        }                                                                                   \
    } while (0)

static void testInvalidAndBlank() {
    FastTextProposerWorkspace ws;
    cv::Mat empty;
    CHECK(proposeFastTextLines(empty, ws).status == FastTextProposerStatus::EmptyFallback);

    cv::Mat tiny(3, 10, CV_8UC3, cv::Scalar(0, 0, 0));
    CHECK(proposeFastTextLines(tiny, ws).status == FastTextProposerStatus::EmptyFallback);

    cv::Mat wrongType(64, 128, CV_8UC4, cv::Scalar(0, 0, 0, 255));
    CHECK(proposeFastTextLines(wrongType, ws).status == FastTextProposerStatus::EmptyFallback);

    cv::Mat blank(540, 960, CV_8UC3, cv::Scalar(34, 38, 48));
    auto out = proposeFastTextLines(blank, ws);
    CHECK(out.status == FastTextProposerStatus::EmptyFallback);
    CHECK(out.boxes.empty());

    // Zero maxWorkingSide must clamp safely without division by zero.
    FastTextProposerConfig badCfg;
    badCfg.maxWorkingSide = 0;
    CHECK(proposeFastTextLines(blank, ws, badCfg).status == FastTextProposerStatus::EmptyFallback);
}

static void testUiClutterNoFalsePositives() {
    FastTextProposerWorkspace ws;
    cv::Mat clutter(1080, 1920, CV_8UC3, cv::Scalar(28, 32, 42));
    for (int x = 100; x < 1920; x += 220) cv::line(clutter, {x, 0}, {x, 1080}, {90, 95, 110}, 2);
    for (int y = 80; y < 1080; y += 160) cv::line(clutter, {0, y}, {1920, y}, {90, 95, 110}, 2);
    cv::rectangle(clutter, {200, 200, 500, 260}, {60, 70, 90}, 2);
    auto out = proposeFastTextLines(clutter, ws);
    CHECK(out.status == FastTextProposerStatus::EmptyFallback);
    CHECK(out.boxes.empty());
}

static void testDarkAndLightTextRecall() {
    FastTextProposerWorkspace ws;
    for (int mode = 0; mode < 2; ++mode) {
        const bool light = (mode == 1);
        cv::Mat img(540, 960, CV_8UC3, light ? cv::Scalar(244, 246, 250) : cv::Scalar(24, 28, 38));
        cv::Scalar fg = light ? cv::Scalar(20, 24, 34) : cv::Scalar(240, 242, 248);
        cv::putText(img, "HP 1240/1800  MP 430/500", {80, 120}, cv::FONT_HERSHEY_SIMPLEX, 1.0, fg, 2, cv::LINE_AA);
        cv::putText(img, "Round 14 / 20 - Score 84,210", {80, 260}, cv::FONT_HERSHEY_SIMPLEX, 1.0, fg, 2, cv::LINE_AA);
        cv::putText(img, "Press Continue to resume", {80, 400}, cv::FONT_HERSHEY_SIMPLEX, 1.0, fg, 2, cv::LINE_AA);
        auto out = proposeFastTextLines(img, ws);
        CHECK(out.status == FastTextProposerStatus::Ok);
        CHECK(out.boxes.size() == 3);
    }
}

static void testStrideTwo1080pRecall() {
    FastTextProposerWorkspace ws;
    cv::Mat img(1080, 1920, CV_8UC3, cv::Scalar(24, 28, 38));
    cv::Scalar fg(240, 242, 248);
    cv::putText(img, "HP 1240/1800  MP 430/500", {120, 200}, cv::FONT_HERSHEY_SIMPLEX, 1.1, fg, 2, cv::LINE_AA);
    cv::putText(img, "Gold 3,912  Energy 47/60", {120, 420}, cv::FONT_HERSHEY_SIMPLEX, 1.1, fg, 2, cv::LINE_AA);
    cv::putText(img, "Press Continue to resume", {120, 640}, cv::FONT_HERSHEY_SIMPLEX, 1.1, fg, 2, cv::LINE_AA);
    cv::putText(img, "Claim 250 Gems - Daily", {120, 860}, cv::FONT_HERSHEY_SIMPLEX, 1.1, fg, 2, cv::LINE_AA);
    auto out = proposeFastTextLines(img, ws);
    CHECK(out.status == FastTextProposerStatus::Ok);
    CHECK(out.boxes.size() == 4);
}

static void testMultiLineSplit() {
    FastTextProposerWorkspace ws;
    cv::Mat img(220, 420, CV_8UC3, cv::Scalar(20, 24, 32));
    cv::Scalar fg(235, 240, 245);
    cv::putText(img, "Line One Text", {24, 52}, cv::FONT_HERSHEY_SIMPLEX, 0.85, fg, 2, cv::LINE_AA);
    cv::putText(img, "Line Two Text", {24, 112}, cv::FONT_HERSHEY_SIMPLEX, 0.85, fg, 2, cv::LINE_AA);
    cv::putText(img, "Line Three Text", {24, 172}, cv::FONT_HERSHEY_SIMPLEX, 0.85, fg, 2, cv::LINE_AA);
    auto out = proposeFastTextLines(img, ws);
    CHECK(out.status == FastTextProposerStatus::Ok);
    CHECK(out.boxes.size() == 3);
}

static void testNoisyPhotoAndOversizedBlobTriggerClutteredFallback() {
    FastTextProposerWorkspace ws;
    cv::Mat noisy(720, 1280, CV_8UC3);
    cv::RNG rng(42);
    rng.fill(noisy, cv::RNG::UNIFORM, 0, 220);
    cv::GaussianBlur(noisy, noisy, cv::Size(3, 3), 0.8);
    auto out = proposeFastTextLines(noisy, ws);
    CHECK(out.status == FastTextProposerStatus::ClutteredFallback);
    CHECK(out.boxes.empty());

    // Even if a clean text line appears outside a noisy region (>10% area),
    // hadOversizedBlob must still trigger ClutteredFallback instead of returning Ok.
    cv::Mat mixed(720, 1280, CV_8UC3, cv::Scalar(20, 24, 32));
    noisy(cv::Rect(0, 0, 700, 400)).copyTo(mixed(cv::Rect(0, 0, 700, 400)));
    cv::putText(mixed, "Clean Line", {820, 620}, cv::FONT_HERSHEY_SIMPLEX, 1.0, cv::Scalar(240, 240, 240), 2, cv::LINE_AA);
    auto mixedOut = proposeFastTextLines(mixed, ws);
    CHECK(mixedOut.status == FastTextProposerStatus::ClutteredFallback);
}

static void testMaxCandidatesFallback() {
    FastTextProposerWorkspace ws;
    cv::Mat img(540, 960, CV_8UC3, cv::Scalar(20, 24, 32));
    cv::Scalar fg(240, 242, 248);
    cv::putText(img, "Line One", {40, 100}, cv::FONT_HERSHEY_SIMPLEX, 0.9, fg, 2, cv::LINE_AA);
    cv::putText(img, "Line Two", {40, 220}, cv::FONT_HERSHEY_SIMPLEX, 0.9, fg, 2, cv::LINE_AA);
    cv::putText(img, "Line Three", {40, 340}, cv::FONT_HERSHEY_SIMPLEX, 0.9, fg, 2, cv::LINE_AA);
    FastTextProposerConfig cfg;
    cfg.maxCandidatesBeforeFallback = 2;
    CHECK(proposeFastTextLines(img, ws, cfg).status == FastTextProposerStatus::ClutteredFallback);
}

static void testExactNormalizedInputParity() {
    // Test both non-continuous ROI submatrix (already <= 960, skip-resize branch) and full resized input.
    cv::Mat canvas(400, 600, CV_8UC3);
    cv::RNG rng(7);
    rng.fill(canvas, cv::RNG::UNIFORM, 0, 256);
    cv::Mat nonContigRoi = canvas(cv::Rect(37, 29, 210, 120));
    CHECK(!nonContigRoi.isContinuous());

    cv::Mat large(1080, 1920, CV_8UC3);
    rng.fill(large, cv::RNG::UNIFORM, 0, 256);

    const cv::Mat inputs[] = {nonContigRoi, large};
    PaddleDbFastWorkspace ws;
    for (const auto& img : inputs) {
        const auto layout = paddleDbCenteredInputLayout(img.cols, img.rows);
        ncnn::Mat fast = paddleDbBuildNormalizedInput(img, layout, ws);

        cv::Mat resized;
        cv::resize(img, resized, cv::Size(layout.resizedWidth, layout.resizedHeight));
        const auto edgeColors = paddleDbEstimateEdgeBackgroundColors(
                resized.cols, resized.rows,
                [&](int x, int y) -> RgbSample {
                    const cv::Vec3b& px = resized.at<cv::Vec3b>(y, x);
                    return {px[0], px[1], px[2]};
                });
        auto toScalar = [](const RgbSample& s) { return cv::Scalar(s.r, s.g, s.b); };
        cv::Mat padded(layout.paddedHeight, layout.paddedWidth, CV_8UC3, toScalar(edgeColors.fallback));
        const int cx = layout.contentX, cy = layout.contentY;
        const int cw = layout.resizedWidth, ch = layout.resizedHeight;
        if (cy > 0) padded(cv::Rect(cx, 0, cw, cy)).setTo(toScalar(edgeColors.top));
        if (cy + ch < layout.paddedHeight) padded(cv::Rect(cx, cy + ch, cw, layout.paddedHeight - cy - ch)).setTo(toScalar(edgeColors.bottom));
        if (cx > 0) padded(cv::Rect(0, cy, cx, ch)).setTo(toScalar(edgeColors.left));
        if (cx + cw < layout.paddedWidth) padded(cv::Rect(cx + cw, cy, layout.paddedWidth - cx - cw, ch)).setTo(toScalar(edgeColors.right));
        resized.copyTo(padded(cv::Rect(cx, cy, cw, ch)));

        static constexpr float meanVals[3] = {127.5f, 127.5f, 127.5f};
        static constexpr float normVals[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
        ncnn::Mat ref = ncnn::Mat::from_pixels(padded.data, ncnn::Mat::PIXEL_RGB, padded.cols, padded.rows);
        ref.substract_mean_normalize(meanVals, normVals);

        CHECK(fast.w == ref.w && fast.h == ref.h && fast.c == ref.c);
        for (int c = 0; c < ref.c; ++c) {
            const float* pf = fast.channel(c);
            const float* pr = ref.channel(c);
            for (int i = 0; i < ref.w * ref.h; ++i) {
                CHECK(std::abs(pf[i] - pr[i]) <= 1e-6f);
            }
        }
    }

    // Invalid input type throws std::invalid_argument.
    bool threw = false;
    try {
        cv::Mat bad(16, 16, CV_8UC4, cv::Scalar(0, 0, 0, 255));
        (void)paddleDbBuildNormalizedInput(bad, paddleDbCenteredInputLayout(16, 16), ws);
    } catch (const std::invalid_argument&) {
        threw = true;
    }
    CHECK(threw);
}

static void testExactThresholdAndContourParity() {
    cv::Mat score(64, 96, CV_32FC1);
    cv::RNG rng(99);
    rng.fill(score, cv::RNG::UNIFORM, 0.0f, 1.0f);
    // Include boundary equality and NaN values.
    score.at<float>(0, 0) = 0.3f;
    score.at<float>(0, 1) = std::numeric_limits<float>::quiet_NaN();

    cv::Mat refBin, fastBin;
    cv::threshold(score, refBin, 0.3f, 255.0, cv::THRESH_BINARY);
    refBin.convertTo(refBin, CV_8UC1);
    paddleDbThresholdDirectU8(score, 0.3f, fastBin);
    CHECK(cv::countNonZero(refBin != fastBin) == 0);

    std::vector<cv::Point> contour = {{10, 12}, {55, 12}, {55, 42}, {10, 42}};
    cv::Rect box(8, 7, 51, 45);
    PaddleDbFastWorkspace ws;
    CHECK(paddleDbContourPassesMaxScore(score, contour, box, 0.5f, ws));

    // Test unmasked fast-reject.
    cv::Mat lowScore(64, 96, CV_32FC1, cv::Scalar(0.2f));
    CHECK(!paddleDbContourPassesMaxScore(lowScore, contour, box, 0.5f, ws));

    // Test polygon-masked reject: high score inside bbox but strictly outside triangle contour.
    cv::Mat maskedOnly(64, 96, CV_32FC1, cv::Scalar(0.1f));
    maskedOnly.at<float>(7, 8) = 0.99f; // top-left corner of box, outside triangle
    std::vector<cv::Point> tri = {{30, 15}, {50, 40}, {15, 40}};
    CHECK(!paddleDbContourPassesMaxScore(maskedOnly, tri, box, 0.5f, ws));

    // Exact boundary equality (0.5f == minScore) passes.
    cv::Mat exactEq(64, 96, CV_32FC1, cv::Scalar(0.1f));
    exactEq.at<float>(30, 30) = 0.5f;
    CHECK(paddleDbContourPassesMaxScore(exactEq, tri, box, 0.5f, ws));

    // NaN-only ROI rejects safely.
    cv::Mat allNan(64, 96, CV_32FC1, cv::Scalar(std::numeric_limits<float>::quiet_NaN()));
    CHECK(!paddleDbContourPassesMaxScore(allNan, contour, box, 0.5f, ws));

    cv::Rect bounds(10, 12, 46, 31);
    std::vector<cv::Point> fastPts;
    paddleDbCollectRawPointsInContour(fastBin, contour, bounds, ws, fastPts);

    cv::Mat mask = cv::Mat::zeros(bounds.size(), CV_8UC1);
    std::vector<cv::Point> shifted;
    for (const auto& p : contour) shifted.emplace_back(p.x - bounds.x, p.y - bounds.y);
    cv::fillPoly(mask, std::vector<std::vector<cv::Point>>{shifted}, cv::Scalar(255));
    cv::Mat masked;
    cv::bitwise_and(refBin(bounds), mask, masked);
    std::vector<cv::Point> refPts;
    cv::findNonZero(masked, refPts);
    for (auto& pt : refPts) { pt.x += bounds.x; pt.y += bounds.y; }

    CHECK(fastPts.size() == refPts.size());
    for (size_t i = 0; i < refPts.size(); ++i) CHECK(fastPts[i] == refPts[i]);
}

int main() {
    testInvalidAndBlank();
    testUiClutterNoFalsePositives();
    testDarkAndLightTextRecall();
    testStrideTwo1080pRecall();
    testMultiLineSplit();
    testNoisyPhotoAndOversizedBlobTriggerClutteredFallback();
    testMaxCandidatesFallback();
    testExactNormalizedInputParity();
    testExactThresholdAndContourParity();
    std::printf("ALL fast_text_proposal_tests PASSED (9/9)\n");
    return 0;
}
