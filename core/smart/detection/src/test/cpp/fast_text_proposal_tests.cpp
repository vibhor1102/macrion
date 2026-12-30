/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

#include <net.h>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include "ocr_fast_text_proposer.hpp"
#include "paddle_db_fast_path.hpp"

using namespace smartautoclicker;

static void testInvalidAndBlank() {
    FastTextProposerWorkspace ws;
    cv::Mat empty;
    assert(proposeFastTextLines(empty, ws).status == FastTextProposerStatus::EmptyFallback);

    cv::Mat tiny(3, 10, CV_8UC3, cv::Scalar(0, 0, 0));
    assert(proposeFastTextLines(tiny, ws).status == FastTextProposerStatus::EmptyFallback);

    cv::Mat wrongType(64, 128, CV_8UC4, cv::Scalar(0, 0, 0, 255));
    assert(proposeFastTextLines(wrongType, ws).status == FastTextProposerStatus::EmptyFallback);

    cv::Mat blank(540, 960, CV_8UC3, cv::Scalar(34, 38, 48));
    auto out = proposeFastTextLines(blank, ws);
    assert(out.status == FastTextProposerStatus::EmptyFallback);
    assert(out.boxes.empty());
}

static void testUiClutterNoFalsePositives() {
    FastTextProposerWorkspace ws;
    cv::Mat clutter(1080, 1920, CV_8UC3, cv::Scalar(28, 32, 42));
    for (int x = 100; x < 1920; x += 220) cv::line(clutter, {x, 0}, {x, 1080}, {90, 95, 110}, 2);
    for (int y = 80; y < 1080; y += 160) cv::line(clutter, {0, y}, {1920, y}, {90, 95, 110}, 2);
    cv::rectangle(clutter, {200, 200, 500, 260}, {60, 70, 90}, 2);
    auto out = proposeFastTextLines(clutter, ws);
    assert(out.status == FastTextProposerStatus::EmptyFallback);
    assert(out.boxes.empty());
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
        if (out.status != FastTextProposerStatus::Ok || out.boxes.size() != 3) {
            std::printf("mode=%d status=%d boxes=%zu\n", mode, static_cast<int>(out.status), out.boxes.size());
            for (const auto& b : out.boxes) std::printf("  (%d,%d %dx%d)\n", b.x, b.y, b.width, b.height);
        }
        assert(out.status == FastTextProposerStatus::Ok);
        assert(out.boxes.size() == 3);
    }
}

static void testMultiLineSplit() {
    FastTextProposerWorkspace ws;
    cv::Mat img(220, 420, CV_8UC3, cv::Scalar(20, 24, 32));
    cv::Scalar fg(235, 240, 245);
    cv::putText(img, "Line One Text", {24, 52}, cv::FONT_HERSHEY_SIMPLEX, 0.85, fg, 2, cv::LINE_AA);
    cv::putText(img, "Line Two Text", {24, 112}, cv::FONT_HERSHEY_SIMPLEX, 0.85, fg, 2, cv::LINE_AA);
    cv::putText(img, "Line Three Text", {24, 172}, cv::FONT_HERSHEY_SIMPLEX, 0.85, fg, 2, cv::LINE_AA);
    auto out = proposeFastTextLines(img, ws);
    assert(out.status == FastTextProposerStatus::Ok);
    assert(out.boxes.size() == 3);
}

static void testNoisyPhotoTriggersClutteredFallback() {
    FastTextProposerWorkspace ws;
    cv::Mat noisy(720, 1280, CV_8UC3);
    cv::RNG rng(42);
    rng.fill(noisy, cv::RNG::UNIFORM, 0, 220);
    cv::GaussianBlur(noisy, noisy, cv::Size(3, 3), 0.8);
    auto out = proposeFastTextLines(noisy, ws);
    assert(out.status == FastTextProposerStatus::ClutteredFallback);
    assert(out.boxes.empty());
}

static void testExactNormalizedInputParity() {
    cv::Mat img(120, 210, CV_8UC3);
    cv::RNG rng(7);
    rng.fill(img, cv::RNG::UNIFORM, 0, 256);

    const auto layout = paddleDbCenteredInputLayout(img.cols, img.rows);
    PaddleDbFastWorkspace ws;
    ncnn::Mat fast = paddleDbBuildNormalizedInput(img, layout, ws);

    // Reference baseline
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

    assert(fast.w == ref.w && fast.h == ref.h && fast.c == ref.c);
    for (int c = 0; c < ref.c; ++c) {
        const float* pf = fast.channel(c);
        const float* pr = ref.channel(c);
        for (int i = 0; i < ref.w * ref.h; ++i) {
            assert(std::abs(pf[i] - pr[i]) <= 1e-6f);
        }
    }
}

static void testExactThresholdAndContourParity() {
    cv::Mat score(64, 96, CV_32FC1);
    cv::RNG rng(99);
    rng.fill(score, cv::RNG::UNIFORM, 0.0f, 1.0f);

    cv::Mat refBin, fastBin;
    cv::threshold(score, refBin, 0.3f, 255.0, cv::THRESH_BINARY);
    refBin.convertTo(refBin, CV_8UC1);
    paddleDbThresholdDirectU8(score, 0.3f, fastBin);
    assert(cv::countNonZero(refBin != fastBin) == 0);

    std::vector<cv::Point> contour = {{10, 12}, {55, 12}, {55, 42}, {10, 42}};
    cv::Rect box(8, 7, 51, 45);
    PaddleDbFastWorkspace ws;
    assert(paddleDbContourPassesMaxScore(score, contour, box, 0.5f, ws));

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

    assert(fastPts.size() == refPts.size());
    for (size_t i = 0; i < refPts.size(); ++i) assert(fastPts[i] == refPts[i]);
}

int main() {
    testInvalidAndBlank();
    testUiClutterNoFalsePositives();
    testDarkAndLightTextRecall();
    testMultiLineSplit();
    testNoisyPhotoTriggersClutteredFallback();
    testExactNormalizedInputParity();
    testExactThresholdAndContourParity();
    std::printf("ALL fast_text_proposal_tests PASSED (7/7)\n");
    return 0;
}
