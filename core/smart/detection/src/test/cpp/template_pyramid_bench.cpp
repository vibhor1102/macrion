#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <random>
#include <vector>

#include "../../main/cpp/detector/matching/template/pyramid_template_search.hpp"

using namespace smartautoclicker::exp;

namespace {

cv::Mat makeTexturedBackground(int w, int h, uint32_t seed) {
    cv::Mat bg(h, w, CV_8UC4);
    std::mt19937 rng(seed);
    std::uniform_int_distribution<int> dist(20, 120);
    for (int y = 0; y < h; ++y) {
        auto* row = bg.ptr<cv::Vec4b>(y);
        for (int x = 0; x < w; ++x) {
            const uint8_t n = static_cast<uint8_t>((dist(rng) + (x / 16) * 3 + (y / 32) * 2) & 0xFF);
            row[x] = cv::Vec4b(n, static_cast<uint8_t>(n / 2), static_cast<uint8_t>(80 + (n / 3)), 255);
        }
    }
    return bg;
}

cv::Mat makeIcon(int w, int h, cv::Scalar primaryColor, bool thinOnly = false) {
    cv::Mat icon(h, w, CV_8UC4, cv::Scalar(30, 30, 35, 255));
    if (thinOnly) {
        cv::rectangle(icon, cv::Rect(1, 1, w - 2, h - 2), primaryColor, 1);
        cv::line(icon, cv::Point(1, h / 2), cv::Point(w - 2, h / 2), cv::Scalar(255, 255, 255, 255), 1);
        return icon;
    }
    cv::circle(icon, cv::Point(w / 2, h / 2), w / 3, primaryColor, cv::FILLED);
    cv::rectangle(icon, cv::Rect(w / 6, h / 6, w / 3, h / 4), cv::Scalar(240, 240, 245, 255), cv::FILLED);
    cv::line(icon, cv::Point(0, 0), cv::Point(w - 1, h - 1), cv::Scalar(20, 20, 20, 255), 4);
    cv::circle(icon, cv::Point(w / 2, h / 2), w / 6, cv::Scalar(25, 25, 30, 255), 3);
    return icon;
}

double medianMs(std::vector<double>& v) {
    std::sort(v.begin(), v.end());
    return v[v.size() / 2];
}

void runWorkload(
        const char* name,
        const std::vector<cv::Mat>& screens,
        const cv::Mat& icon,
        double minConfidence,
        int colorThreshold,
        bool primeAnchor
) {
    const auto tpl = preparePyramidTemplate(icon);
    std::vector<double> baseMs, pyrMs;
    size_t baseBytes = 0, pyrBytes = 0;
    int matchesAgreed = 0, total = static_cast<int>(screens.size());

    LastMatchAnchor anchor;
    if (primeAnchor) {
        cv::Mat g0;
        cv::cvtColor(screens[0], g0, cv::COLOR_RGBA2GRAY);
        auto b0 = matchFullResBaseline(screens[0], g0, tpl, minConfidence, colorThreshold);
        if (b0.found) anchor = {b0.x, b0.y, true};
    }

    double pyrBuildSumMs = 0.0;
    for (const auto& rgba : screens) {
        cv::Mat gray, gray4x;
        cv::cvtColor(rgba, gray, cv::COLOR_RGBA2GRAY);

        auto t0 = std::chrono::steady_clock::now();
        auto b = matchFullResBaseline(rgba, gray, tpl, minConfidence, colorThreshold);
        auto t1 = std::chrono::steady_clock::now();
        baseMs.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
        baseBytes = std::max(baseBytes, b.resultMatrixBytes);

        auto p0 = std::chrono::steady_clock::now();
        cv::resize(gray, gray4x, cv::Size(gray.cols / 4, gray.rows / 4), 0.0, 0.0, cv::INTER_AREA);
        auto p1 = std::chrono::steady_clock::now();
        pyrBuildSumMs += std::chrono::duration<double, std::milli>(p1 - p0).count();

        auto q0 = std::chrono::steady_clock::now();
        auto r = matchAnchorAndPyramid(rgba, gray, gray4x, tpl, anchor, minConfidence, colorThreshold);
        auto q1 = std::chrono::steady_clock::now();
        pyrMs.push_back(std::chrono::duration<double, std::milli>(q1 - q0).count());
        pyrBytes = std::max(pyrBytes, r.resultMatrixBytes);

        if (r.found == b.found) ++matchesAgreed;
    }

    const double bMed = medianMs(baseMs);
    const double pMed = medianMs(pyrMs);
    std::printf(
            "%-26s | opt=%d | base=%7.3f ms (%5zu KiB) | exp=%7.3f ms (%5zu KiB) | %6.1fx | parity=%d/%d | pyrBuild=%.3f ms\n",
            name, cv::useOptimized() ? 1 : 0, bMed, baseBytes / 1024, pMed, pyrBytes / 1024,
            pMed > 0 ? bMed / pMed : 0.0, matchesAgreed, total, pyrBuildSumMs / total);
}

}  // namespace

int main() {
    constexpr int W = 1080, H = 2400;
    cv::Mat baseBg = makeTexturedBackground(W, H, 42);
    cv::Mat icon100 = makeIcon(100, 100, cv::Scalar(220, 60, 40, 255));
    cv::Mat decoy100 = makeIcon(100, 100, cv::Scalar(60, 220, 40, 255));
    cv::Mat thin16 = makeIcon(16, 16, cv::Scalar(220, 60, 40, 255), /*thinOnly=*/true);

    // W1: Static hit (20 frames)
    std::vector<cv::Mat> w1;
    cv::Mat f1 = baseBg.clone();
    icon100.copyTo(f1(cv::Rect(420, 1100, 100, 100)));
    for (int i = 0; i < 20; ++i) w1.push_back(f1);

    // W2: Moving hit (15 frames, random positions)
    std::vector<cv::Mat> w2;
    std::mt19937 rng(99);
    std::uniform_int_distribution<int> rx(0, W - 100), ry(0, H - 100);
    for (int i = 0; i < 15; ++i) {
        cv::Mat f = baseBg.clone();
        icon100.copyTo(f(cv::Rect(rx(rng), ry(rng), 100, 100)));
        w2.push_back(f);
    }

    // W3: Negative busy textured frame (15 frames)
    std::vector<cv::Mat> w3;
    for (int i = 0; i < 15; ++i) w3.push_back(baseBg);

    // W4: Color-decoy grid (12 identical shapes, 11 wrong color, 1 right color)
    std::vector<cv::Mat> w4;
    cv::Mat f4 = baseBg.clone();
    for (int i = 0; i < 12; ++i) {
        const int x = 80 + (i % 3) * 320;
        const int y = 200 + (i / 3) * 480;
        (i == 10 ? icon100 : decoy100).copyTo(f4(cv::Rect(x, y, 100, 100)));
    }
    for (int i = 0; i < 10; ++i) w4.push_back(f4);

    // W5: Tiny 16x16 thin-border icon (counterexample: gated to 1x fallback)
    std::vector<cv::Mat> w5;
    cv::Mat f5 = baseBg.clone();
    thin16.copyTo(f5(cv::Rect(500, 1200, 16, 16)));
    for (int i = 0; i < 10; ++i) w5.push_back(f5);

    std::printf("OpenCV %s (1080x2400 RGBA_8888, threshold=0.90, colorTol=8)\n", cv::getVersionString().c_str());
    for (bool opt : {false, true}) {
        cv::setUseOptimized(opt);
        runWorkload("W1 static 100x100 hit", w1, icon100, 0.90, 8, true);
        runWorkload("W2 moving 100x100 hit", w2, icon100, 0.90, 8, false);
        runWorkload("W3 negative busy frame", w3, icon100, 0.90, 8, false);
        runWorkload("W4 color-decoy (12 icons)", w4, icon100, 0.90, 8, false);
        runWorkload("W5 tiny 16x16 thin", w5, thin16, 0.90, 8, false);
        std::puts("---");
    }
    return 0;
}
