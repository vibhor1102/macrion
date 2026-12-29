/*
 * Host-native differential tests for Macrion's C++ detection & OCR pipeline.
 *
 * Uses the real production C++ sources linked against host OpenCV and ncnn
 * libraries so native matching/OCR changes can be validated in under a second
 * without an Android NDK rebuild or emulator round-trip.
 *
 * NOTE: Host tests do NOT replace Android ABI, JNI, Bitmap, or lifecycle tests.
 */

#include <chrono>
#include <cstdlib>
#include <iostream>
#include <map>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include <opencv2/core.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "detector/images/condition_image.hpp"
#include "detector/images/screen_image.hpp"
#include "detector/matching/color/color_matcher.hpp"
#include "detector/matching/template/template_matcher.hpp"
#include "detector/matching/text/text_matcher.hpp"

using namespace smartautoclicker;

namespace {

int gFailures = 0;

void check(bool condition, const std::string& message) {
    if (!condition) {
        std::cerr << "FAIL: " << message << "\n";
        ++gFailures;
    }
}

std::string repoPath(const std::string& rel) {
    return std::string(MACRION_REPO_ROOT) + "/" + rel;
}

cv::Mat loadRgbaPng(const std::string& relPath) {
    cv::Mat bgra = cv::imread(repoPath(relPath), cv::IMREAD_UNCHANGED);
    if (bgra.empty()) {
        throw std::runtime_error("Failed to load fixture: " + relPath);
    }
    cv::Mat rgba;
    if (bgra.channels() == 4) {
        cv::cvtColor(bgra, rgba, cv::COLOR_BGRA2RGBA);
    } else if (bgra.channels() == 3) {
        cv::cvtColor(bgra, rgba, cv::COLOR_BGR2RGBA);
    } else if (bgra.channels() == 1) {
        cv::cvtColor(bgra, rgba, cv::COLOR_GRAY2RGBA);
    } else {
        throw std::runtime_error("Unsupported channel count in " + relPath);
    }
    return rgba;
}

void runColorTests() {
    std::cout << "[color] running...\n";

    // Mirrors ColorMatcherTests.matchesOnlyTheSelectedPixelWithinTolerance()
    auto screenMat = std::make_unique<cv::Mat>(4, 4, CV_8UC4, cv::Scalar(0, 0, 255, 255)); // Blue RGBA
    screenMat->at<cv::Vec4b>(1, 2) = cv::Vec4b(255, 0, 0, 255); // Red at (x=2, y=1)

    ScreenImage screen;
    screen.processNewData(std::move(screenMat), "host-color");

    ColorMatcher matcher;
    const cv::Rect redPixel(2, 1, 1, 1);
    const cv::Rect bluePixel(1, 1, 1, 1);
    const cv::Scalar red(255, 0, 0, 255);
    const cv::Scalar nearRed(225, 0, 0, 255);

    matcher.reset();
    matcher.matchColor(screen, red, redPixel, 0);
    check(matcher.getMatchingResults()->isDetected(), "Exact red pixel should match with threshold 0");

    matcher.reset();
    matcher.matchColor(screen, red, bluePixel, 0);
    check(!matcher.getMatchingResults()->isDetected(), "Blue pixel must not match red");

    matcher.reset();
    matcher.matchColor(screen, nearRed, redPixel, 3);
    check(!matcher.getMatchingResults()->isDetected(), "Near-red (delta 30) must fail at threshold 3");

    matcher.reset();
    matcher.matchColor(screen, nearRed, redPixel, 4);
    check(matcher.getMatchingResults()->isDetected(), "Near-red (delta 30) should pass at threshold 4");

    // Boundary / invalid ROI rejection
    check(!ColorMatcher::isRoiValidForMatching(cv::Rect(0, 0, 4, 4), cv::Rect(5, 0, 1, 1)),
          "Out-of-bounds ROI must be rejected");
    check(!ColorMatcher::isRoiValidForMatching(cv::Rect(0, 0, 4, 4), cv::Rect(1, 1, 0, 1)),
          "Zero-width ROI must be rejected");

    std::cout << "[color] done.\n";
}

void runTemplateTests() {
    std::cout << "[template] running...\n";

    cv::Mat screenRgba = loadRgbaPng("core/smart/detection/src/androidTest/res/raw/screen_1.png");
    cv::Mat condRgba = loadRgbaPng("core/smart/detection/src/androidTest/res/raw/condition_1.png");
    cv::Mat grayCondRgba = loadRgbaPng("core/smart/detection/src/androidTest/res/raw/condition_1_grayscale.png");

    ScreenImage screen;
    screen.processNewData(std::make_unique<cv::Mat>(screenRgba.clone()), "host-template");

    // 1. Real condition_1.png against screen_1.png
    {
        ConditionImage cond;
        cond.processNewData(std::make_unique<cv::Mat>(condRgba.clone()), condRgba.cols, condRgba.rows);

        TemplateMatcher matcher;
        matcher.matchTemplate(screen, cond, cv::Rect(0, 0, screenRgba.cols, screenRgba.rows), 5);
        const auto* res = matcher.getMatchingResults();
        check(res->isDetected(), "condition_1.png should be detected in screen_1.png");
        check(res->getResultConfidence() >= 0.90, "condition_1.png match confidence should be >= 0.90");

        // 2. Prepared template cache path must match direct path
        PreparedConditionData prepared = ConditionImage::prepareFromMat(condRgba, condRgba.cols, condRgba.rows);
        ConditionImage cachedCond;
        cachedCond.loadPrepared(prepared);

        TemplateMatcher cachedMatcher;
        cachedMatcher.matchTemplate(screen, cachedCond, cv::Rect(0, 0, screenRgba.cols, screenRgba.rows), 5);
        const auto* cachedRes = cachedMatcher.getMatchingResults();
        check(cachedRes->isDetected() == res->isDetected(), "Prepared template match must agree with direct match");
        check(cachedRes->getResultArea() == res->getResultArea(), "Prepared template match area must match direct");
    }

    // 3. Grayscale variant must not produce false positive when color differs (or match consistently)
    {
        ConditionImage grayCond;
        grayCond.processNewData(
            std::make_unique<cv::Mat>(grayCondRgba.clone()),
            grayCondRgba.cols,
            grayCondRgba.rows);
        TemplateMatcher matcher;
        matcher.matchTemplate(screen, grayCond, cv::Rect(0, 0, screenRgba.cols, screenRgba.rows), 5);
        check(!matcher.getMatchingResults()->isDetected(),
              "condition_1_grayscale.png must not match color condition_1 in screen_1.png at strict threshold 5");
    }

    // 4. Flat-color template SQDIFF path
    {
        auto flatScreen = std::make_unique<cv::Mat>(120, 120, CV_8UC4, cv::Scalar(20, 40, 60, 255));
        cv::rectangle(*flatScreen, cv::Rect(40, 50, 24, 24), cv::Scalar(240, 220, 30, 255), cv::FILLED);
        ScreenImage s;
        s.processNewData(std::move(flatScreen), "host-flat");

        cv::Mat flatTemplate(24, 24, CV_8UC4, cv::Scalar(240, 220, 30, 255));
        ConditionImage c;
        c.processNewData(std::make_unique<cv::Mat>(flatTemplate), 24, 24);

        TemplateMatcher matcher;
        matcher.matchTemplate(s, c, cv::Rect(0, 0, 120, 120), 2);
        const auto* res = matcher.getMatchingResults();
        check(res->isDetected(), "Flat color template should be detected at exact square");
        check(std::abs(res->getResultAreaCenterX() - 52) <= 2 && std::abs(res->getResultAreaCenterY() - 62) <= 2,
              "Flat color template center should be near (52, 62)");
    }

    // 5. Invalid ROI check (template larger than search area)
    check(!TemplateMatcher::isRoiValidForMatching(
              cv::Rect(0, 0, 100, 100),
              cv::Rect(0, 0, 50, 50),
              cv::Rect(0, 0, 30, 30)),
          "Template larger than search ROI must be rejected");

    std::cout << "[template] done.\n";
}

void runOcrTests() {
    std::cout << "[ocr] loading models...\n";
    auto t0 = std::chrono::steady_clock::now();

    TextMatcher matcher;
    const std::string detDir = repoPath("core/smart/detection-models/src/main/assets/models/text/detect");
    const std::map<std::string, std::string> recModels = {
        {"latin", repoPath("core/smart/detection-models/src/main/assets/models/text/recognize/latin")}
    };
    if (!matcher.init(detDir, recModels) || !matcher.isInitialized()) {
        check(false, "TextMatcher failed to initialize host ncnn models");
        return;
    }

    auto tInit = std::chrono::steady_clock::now();
    std::cout << "[ocr] models loaded in "
              << std::chrono::duration_cast<std::chrono::milliseconds>(tInit - t0).count() << " ms\n";

    // 1. One-pixel-wide search in tall frame returns no match (mirrors TextMatcherTests)
    {
        auto thin = std::make_unique<cv::Mat>(1200, 32, CV_8UC4, cv::Scalar(255, 255, 255, 255));
        ScreenImage screen;
        screen.processNewData(std::move(thin), "host-ocr-thin");
        auto* res = matcher.matchText(screen, "START", "latin", cv::Rect(8, 0, 1, 1200), 90);
        check(res != nullptr && !res->isDetected(), "1px-wide ROI must not match");
    }

    // 2. Real fixture: screen_text_conditions.png
    {
        cv::Mat textScreen = loadRgbaPng("core/smart/detection/src/androidTest/res/raw/screen_text_conditions.png");
        ScreenImage screen;
        screen.processNewData(std::make_unique<cv::Mat>(textScreen.clone()), "host-ocr-fixture");

        const cv::Rect fullArea(0, 0, textScreen.cols, textScreen.rows);
        auto* neg = matcher.matchText(screen, "DEFINITELY_NOT_PRESENT_XYZ99", "latin", fullArea, 90);
        check(neg != nullptr && !neg->isDetected(), "Absent text must not match screen_text_conditions.png");

        // Second query on same frame/ROI exercises the same-frame OCR ROI cache.
        auto tCache0 = std::chrono::steady_clock::now();
        auto* neg2 = matcher.matchText(screen, "ANOTHER_MISSING_TOKEN_QQQ", "latin", fullArea, 90);
        auto tCache1 = std::chrono::steady_clock::now();
        check(neg2 != nullptr && !neg2->isDetected(), "Cached ROI absent text must not match");
        auto cacheMs = std::chrono::duration_cast<std::chrono::milliseconds>(tCache1 - tCache0).count();
        std::cout << "[ocr] cached same-frame ROI lookup: " << cacheMs << " ms\n";
    }

    // 3. Synthetic rendered text (cv::putText) positive + negative check
    {
        cv::Mat canvas(240, 720, CV_8UC4, cv::Scalar(255, 255, 255, 255));
        cv::putText(canvas, "START ROUND", cv::Point(80, 145),
                    cv::FONT_HERSHEY_SIMPLEX, 2.2, cv::Scalar(0, 0, 0, 255), 5, cv::LINE_AA);
        ScreenImage screen;
        screen.processNewData(std::make_unique<cv::Mat>(canvas), "host-ocr-synth");

        const cv::Rect area(0, 0, 720, 240);
        auto* pos = matcher.matchText(screen, "START ROUND", "latin", area, 85);
        check(pos != nullptr && pos->isDetected(),
              "Synthetic 'START ROUND' should be detected (confidence=" +
              std::to_string(pos ? pos->getResultConfidence() : -1.0) + ")");

        auto* neg = matcher.matchText(screen, "ROUND OVER", "latin", area, 90);
        check(neg != nullptr && !neg->isDetected(),
              "Synthetic 'START ROUND' must not match 'ROUND OVER'");
    }

    // 4. Synthetic number recognition check
    {
        cv::Mat canvas(200, 480, CV_8UC4, cv::Scalar(255, 255, 255, 255));
        cv::putText(canvas, "12345", cv::Point(90, 130),
                    cv::FONT_HERSHEY_SIMPLEX, 2.5, cv::Scalar(0, 0, 0, 255), 5, cv::LINE_AA);
        ScreenImage screen;
        screen.processNewData(std::make_unique<cv::Mat>(canvas), "host-ocr-number");

        auto* num = matcher.matchNumber(screen, cv::Rect(0, 0, 480, 200), 80, NumberFormat::AUTO);
        check(num != nullptr && num->isDetected(), "Synthetic number '12345' should be detected");
        if (num && num->isDetected()) {
            std::cout << "[ocr] recognized number: '" << num->getRecognizedText() << "'\n";
        }
    }

    std::cout << "[ocr] done.\n";
}

} // namespace

int main(int argc, char** argv) {
    std::string suite = "all";
    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--suite" && i + 1 < argc) {
            suite = argv[++i];
        } else {
            std::cerr << "Unknown argument: " << arg << "\n";
            return 2;
        }
    }

    try {
        if (suite == "all" || suite == "color") runColorTests();
        if (suite == "all" || suite == "template") runTemplateTests();
        if (suite == "all" || suite == "ocr") runOcrTests();
    } catch (const std::exception& e) {
        std::cerr << "EXCEPTION: " << e.what() << "\n";
        return 1;
    }

    if (gFailures > 0) {
        std::cerr << "native_detection_tests (" << suite << "): " << gFailures << " FAILURE(S)\n";
        return 1;
    }
    std::cout << "native_detection_tests (" << suite << "): ALL PASSED\n";
    return 0;
}
