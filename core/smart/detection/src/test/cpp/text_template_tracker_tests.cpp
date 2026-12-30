/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <cmath>
#include <iostream>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <string>

#include "../../main/cpp/detector/matching/text/text_template_tracker.hpp"

using namespace smartautoclicker;

namespace {

    cv::Mat makeTextCanvas(
            const std::string& text,
            cv::Size size,
            cv::Point origin,
            double fontScale,
            int thickness,
            cv::Scalar fg,
            cv::Scalar bg,
            cv::Rect& outTightBox)
    {
        cv::Mat img(size, CV_8UC3, bg);
        int baseline = 0;
        const cv::Size textSize = cv::getTextSize(text, cv::FONT_HERSHEY_SIMPLEX, fontScale, thickness, &baseline);
        cv::putText(img, text, origin, cv::FONT_HERSHEY_SIMPLEX, fontScale, fg, thickness, cv::LINE_AA);
        const int pad = 4;
        outTightBox = cv::Rect(
                origin.x - pad,
                origin.y - textSize.height - pad,
                textSize.width + 2 * pad,
                textSize.height + baseline + 2 * pad) & cv::Rect(0, 0, size.width, size.height);
        return img;
    }

    void addAnimatedBackground(cv::Mat& img, const cv::Rect& excludeIgnore, int phase, double alpha) {
        cv::Mat bg(img.size(), CV_8UC3);
        for (int y = 0; y < bg.rows; ++y) {
            cv::Vec3b* row = bg.ptr<cv::Vec3b>(y);
            for (int x = 0; x < bg.cols; ++x) {
                const float wave1 = std::sin((x + phase * 7) * 0.04f) * 35.0f;
                const float wave2 = std::cos((y - phase * 5) * 0.06f) * 28.0f;
                const int r = std::clamp(static_cast<int>(55 + wave1 + wave2), 0, 255);
                const int g = std::clamp(static_cast<int>(80 + wave1 * 0.7f - wave2 * 0.8f), 0, 255);
                const int b = std::clamp(static_cast<int>(120 - wave1 * 0.6f + wave2), 0, 255);
                row[x] = cv::Vec3b(static_cast<uint8_t>(r), static_cast<uint8_t>(g), static_cast<uint8_t>(b));
            }
        }
        (void)excludeIgnore;
        cv::addWeighted(img, 1.0 - alpha, bg, alpha, 0.0, img);
    }

    void testDefaultOff() {
        TextTemplateTracker tracker;
        assert(!tracker.isEnabled());
        cv::Rect box;
        cv::Mat img = makeTextCanvas("START", cv::Size(240, 80), cv::Point(40, 52), 1.0, 2, {255, 255, 255}, {20, 20, 20}, box);
        TextTemplateTracker::CacheKey key{"START", "LATIN", cv::Rect(0, 0, 240, 80), 90};
        tracker.observeTeacherResult(key, img, true, 100.0f, 0.98f, box, "START", false, 100);
        assert(tracker.size() == 0);
        const auto res = tracker.tryMatch(key, img, 101);
        assert(!res.matched);
        assert(res.rejectReason == TextTemplateRejectReason::DISABLED);
    }

    void testPromoteMatchAndAnimatedBackground() {
        TextTemplateTracker tracker;
        TextTemplateTrackerConfig cfg;
        cfg.enabled = true;
        cfg.revalidateIntervalChecks = 10;
        tracker.setConfig(cfg);

        cv::Rect box;
        cv::Mat train = makeTextCanvas("PLAY NOW", cv::Size(320, 96), cv::Point(48, 60), 1.0, 2, {245, 245, 245}, {20, 30, 50}, box);
        TextTemplateTracker::CacheKey key{"PLAY NOW", "LATIN", cv::Rect(0, 0, 320, 96), 90};
        tracker.observeTeacherResult(key, train, true, 100.0f, 0.97f, box, "PLAY NOW", false, 1000);
        assert(tracker.size() == 1);
        assert(tracker.currentBytes() > 0);

        for (int i = 1; i <= 5; ++i) {
            cv::Rect shiftedBox;
            cv::Mat frame = makeTextCanvas("PLAY NOW", cv::Size(320, 96), cv::Point(48 + i, 60 + (i % 2)), 1.0, 2, {245, 245, 245}, {20, 30, 50}, shiftedBox);
            addAnimatedBackground(frame, shiftedBox, i * 3, 0.40);
            const auto out = tracker.tryMatch(key, frame, 1000 + i * 50);
            assert(out.matched);
            assert(out.globalCorrelation >= 0.78f);
            assert(out.minStripCorrelation >= 0.65f);
            assert(out.teacherText == "PLAY NOW");
        }
    }

    void testRejectsAdversarialSimilarLabels() {
        TextTemplateTracker tracker;
        TextTemplateTrackerConfig cfg;
        cfg.enabled = true;
        tracker.setConfig(cfg);

        cv::Rect box;
        cv::Mat train = makeTextCanvas("START", cv::Size(260, 90), cv::Point(48, 58), 1.1, 2, {255, 255, 255}, {15, 25, 40}, box);
        TextTemplateTracker::CacheKey key{"START", "LATIN", cv::Rect(0, 0, 260, 90), 90};
        tracker.observeTeacherResult(key, train, true, 100.0f, 0.98f, box, "START", false, 1000);

        for (const char* adv : {"STAGE", "STARE", "STARK", "SMART", "SPORT", "CHART", "BLANK"}) {
            cv::Rect advBox;
            cv::Mat frame = makeTextCanvas(adv, cv::Size(260, 90), cv::Point(48, 58), 1.1, 2, {255, 255, 255}, {15, 25, 40}, advBox);
            const auto out = tracker.tryMatch(key, frame, 1100);
            assert(!out.matched);
        }
    }

    void testRevalidationAndEviction() {
        TextTemplateTracker tracker;
        TextTemplateTrackerConfig cfg;
        cfg.enabled = true;
        cfg.revalidateIntervalChecks = 2;
        cfg.maxAgeMs = 0;
        tracker.setConfig(cfg);

        cv::Rect box;
        cv::Mat img = makeTextCanvas("CLAIM", cv::Size(240, 80), cv::Point(40, 52), 1.0, 2, {255, 255, 255}, {20, 20, 20}, box);
        TextTemplateTracker::CacheKey key{"CLAIM", "LATIN", cv::Rect(0, 0, 240, 80), 90};
        tracker.observeTeacherResult(key, img, true, 100.0f, 0.98f, box, "CLAIM", false, 1000);

        assert(tracker.tryMatch(key, img, 1010).matched);
        assert(tracker.tryMatch(key, img, 1020).matched);
        const auto reval = tracker.tryMatch(key, img, 1030);
        assert(!reval.matched);
        assert(reval.rejectReason == TextTemplateRejectReason::REVALIDATION_DUE);

        // Teacher disagreement evicts immediately.
        tracker.observeTeacherResult(key, img, false, 0.0f, 0.0f, {}, "", false, 1040);
        assert(tracker.size() == 0);
        assert(tracker.currentBytes() == 0);
    }

    void testCacheBoundsAndNoCrossConditionLeak() {
        TextTemplateTracker tracker;
        TextTemplateTrackerConfig cfg;
        cfg.enabled = true;
        cfg.maxEntries = 3;
        tracker.setConfig(cfg);

        for (int i = 0; i < 6; ++i) {
            const std::string label = "BTN " + std::to_string(i);
            cv::Rect box;
            cv::Mat img = makeTextCanvas(label, cv::Size(240, 80), cv::Point(40, 52), 1.0, 2, {255, 255, 255}, {20, 20, 20}, box);
            TextTemplateTracker::CacheKey key{label, "LATIN", cv::Rect(0, 0, 240, 80), 90};
            tracker.observeTeacherResult(key, img, true, 100.0f, 0.98f, box, label, false, 1000 + i);
            assert(tracker.size() <= 3);
        }
        assert(tracker.getStats().evictionsCapacity == 3);

        // Different ROI key must not match a cached entry.
        cv::Rect box;
        cv::Mat img = makeTextCanvas("BTN 5", cv::Size(240, 80), cv::Point(40, 52), 1.0, 2, {255, 255, 255}, {20, 20, 20}, box);
        TextTemplateTracker::CacheKey wrongRoi{"BTN 5", "LATIN", cv::Rect(0, 0, 239, 80), 90};
        const auto miss = tracker.tryMatch(wrongRoi, img, 2000);
        assert(!miss.matched);
        assert(miss.rejectReason == TextTemplateRejectReason::NO_ENTRY);
    }

} // namespace

int main() {
    testDefaultOff();
    testPromoteMatchAndAnimatedBackground();
    testRejectsAdversarialSimilarLabels();
    testRevalidationAndEviction();
    testCacheBoundsAndNoCrossConditionLeak();
    std::cout << "text_template_tracker_tests: PASS" << std::endl;
    return 0;
}
