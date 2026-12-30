#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <iomanip>
#include <iostream>
#include <random>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include <opencv2/core.hpp>

#include "detector/images/screen_image.hpp"
#include "detector/matching/color/color_matcher.hpp"

using namespace smartautoclicker;

void logMessage(int, const char*, const char*, ...) {}

#define CHECK(expr)                                                                            \
    do {                                                                                       \
        if (!(expr)) {                                                                         \
            std::cerr << "CHECK FAILED at " << __FILE__ << ":" << __LINE__ << ": " #expr "\n"; \
            std::exit(1);                                                                      \
        }                                                                                      \
    } while (0)

namespace {

cv::Mat makeRandomRgba(int w, int h, uint32_t seed) {
    std::mt19937 rng(seed);
    cv::Mat m(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        uint8_t* p = m.ptr<uint8_t>(y);
        for (int x = 0; x < w * 4; ++x) p[x] = static_cast<uint8_t>(rng() & 0xFFu);
    }
    return m;
}

template <typename Fn>
double measureMedianMs(Fn&& fn, int warmup, int iters) {
    for (int i = 0; i < warmup; ++i) fn();
    std::vector<double> samples;
    samples.reserve(static_cast<size_t>(iters));
    for (int i = 0; i < iters; ++i) {
        const auto t0 = std::chrono::steady_clock::now();
        fn();
        const auto t1 = std::chrono::steady_clock::now();
        samples.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
    }
    std::sort(samples.begin(), samples.end());
    return samples[samples.size() / 2];
}

void verifyRoundingAgainstRealOpenCv() {
    constexpr int W = 1080, H = 2400;
    cv::Mat frame = makeRandomRgba(W, H, 12345);
    int divDiffs = 0;
    int mulDiffs = 0;
    std::mt19937 rng(777);
    for (int i = 0; i < 2000; ++i) {
        const int rw = 1 + static_cast<int>(rng() % 500u);
        const int rh = 1 + static_cast<int>(rng() % 500u);
        const int rx = static_cast<int>(rng() % static_cast<uint32_t>(W - rw + 1));
        const int ry = static_cast<int>(rng() % static_cast<uint32_t>(H - rh + 1));
        const cv::Scalar cvM = cv::mean(frame(cv::Rect(rx, ry, rw, rh)));
        const RgbSum s = sumRgbaRectToRgb(frame.data, frame.step, rx, ry, rw, rh);
        const double area = static_cast<double>(rw) * static_cast<double>(rh);
        const double invArea = 1.0 / area;
        for (int c = 0; c < 3; ++c) {
            const uint64_t sc = (c == 0) ? s.r : (c == 1 ? s.g : s.b);
            if (static_cast<double>(sc) / area != cvM[c]) ++divDiffs;
            if (static_cast<double>(sc) * invArea != cvM[c]) ++mulDiffs;
        }
    }
    std::cout << "Real OpenCV 4.13.0 cv::mean rounding parity (6000 channel checks):\n"
              << "  sum / area != cv::mean:     " << divDiffs << " / 6000\n"
              << "  sum * (1/area) != cv::mean: " << mulDiffs << " / 6000\n";
    CHECK(mulDiffs == 0);
}

void verifyFullColorMatcherParityAndFallback() {
    constexpr int W = 257, H = 193;
    // Create strided mat via submatrix of a wider buffer.
    cv::Mat backing = makeRandomRgba(W + 37, H + 19, 1337);
    cv::Mat frame = backing(cv::Rect(11, 7, W, H));
    CHECK(!frame.isContinuous());

    ScreenImage si;
    si.processNewData(std::make_unique<cv::Mat>(frame), "io.github.vibhor1102.macrion");

    ColorMatcher base, tile, early;
    base.setMode(ColorMatchMode::Baseline);
    tile.setMode(ColorMatchMode::ExactTileCache);
    early.setMode(ColorMatchMode::ExactBoundEarlyExit);

    std::mt19937 rng(42);
    for (const cv::Rect roi : std::vector<cv::Rect>{
            {0, 0, 1, 1}, {W - 1, H - 1, 1, 1}, {0, 0, 15, 15}, {0, 0, 16, 16}, {0, 0, 17, 17},
            {1, 1, 16, 16}, {1, 1, 33, 33}, {16, 0, 32, H}, {0, 16, W, 32}, {0, 0, W, H},
    }) {
        const cv::Scalar target(rng() & 0xFF, rng() & 0xFF, rng() & 0xFF);
        base.reset();
        tile.reset();
        early.reset();
        base.matchColor(si, target, roi, 30);
        tile.matchColor(si, target, roi, 30);
        early.matchColor(si, target, roi, 30);
        CHECK(tile.getMatchingResults()->isDetected() == base.getMatchingResults()->isDetected());
        CHECK(tile.getMatchingResults()->getResultConfidence() == base.getMatchingResults()->getResultConfidence());
        CHECK(early.getMatchingResults()->isDetected() == base.getMatchingResults()->isDetected());
    }

    for (int i = 0; i < 300; ++i) {
        const int rw = 1 + static_cast<int>(rng() % static_cast<uint32_t>(W));
        const int rh = 1 + static_cast<int>(rng() % static_cast<uint32_t>(H));
        const int rx = static_cast<int>(rng() % static_cast<uint32_t>(W - rw + 1));
        const int ry = static_cast<int>(rng() % static_cast<uint32_t>(H - rh + 1));
        const cv::Rect roi(rx, ry, rw, rh);
        const cv::Scalar target(rng() & 0xFF, rng() & 0xFF, rng() & 0xFF);
        const int threshold = static_cast<int>(rng() % 101u);

        base.reset();
        tile.reset();
        early.reset();
        base.matchColor(si, target, roi, threshold);
        tile.matchColor(si, target, roi, threshold);
        early.matchColor(si, target, roi, threshold);

        const auto* br = base.getMatchingResults();
        const auto* tr = tile.getMatchingResults();
        const auto* er = early.getMatchingResults();
        CHECK(tr->isDetected() == br->isDetected());
        CHECK(tr->getResultConfidence() == br->getResultConfidence());
        CHECK(er->isDetected() == br->isDetected());
        CHECK(er->getResultConfidence() >= br->getResultConfidence() - 1e-9);
    }

    // Verify non-CV_8UC4 falls back cleanly to OpenCV Baseline without crashing.
    cv::Mat rgbMat(64, 64, CV_8UC3, cv::Scalar(10, 20, 30));
    ScreenImage siRgb;
    siRgb.processNewData(std::make_unique<cv::Mat>(rgbMat), "io.github.vibhor1102.macrion");
    base.reset();
    tile.reset();
    base.matchColor(siRgb, cv::Scalar(10, 20, 30), cv::Rect(0, 0, 64, 64), 0);
    tile.matchColor(siRgb, cv::Scalar(10, 20, 30), cv::Rect(0, 0, 64, 64), 0);
    CHECK(tile.getMatchingResults()->isDetected() == base.getMatchingResults()->isDetected());
    CHECK(tile.getMatchingResults()->getResultConfidence() == base.getMatchingResults()->getResultConfidence());

    // Exact threshold boundary equality.
    cv::Mat solid(64, 64, CV_8UC4, cv::Scalar(100, 100, 100, 123));
    ScreenImage siSolid;
    siSolid.processNewData(std::make_unique<cv::Mat>(solid), "io.github.vibhor1102.macrion");
    const cv::Scalar boundaryTarget(151, 151, 151); // diff = 0.2 => 20.0%
    base.reset(); tile.reset(); early.reset();
    base.matchColor(siSolid, boundaryTarget, cv::Rect(0, 0, 64, 64), 20);
    tile.matchColor(siSolid, boundaryTarget, cv::Rect(0, 0, 64, 64), 20);
    early.matchColor(siSolid, boundaryTarget, cv::Rect(0, 0, 64, 64), 20);
    CHECK(base.getMatchingResults()->isDetected() == tile.getMatchingResults()->isDetected());
    CHECK(base.getMatchingResults()->isDetected() == early.getMatchingResults()->isDetected());
    CHECK(tile.getMatchingResults()->getResultConfidence() == base.getMatchingResults()->getResultConfidence());
}

void verifyDirtyRectInvalidationParity() {
    constexpr int W = 512, H = 512;
    cv::Mat frame = makeRandomRgba(W, H, 999);
    ScreenImage si;
    si.processNewData(std::make_unique<cv::Mat>(frame), "io.github.vibhor1102.macrion");

    ColorMatcher base, tile;
    base.setMode(ColorMatchMode::Baseline);
    tile.setMode(ColorMatchMode::ExactTileCache);

    // Warm cache.
    tile.matchColor(si, cv::Scalar(128, 128, 128), cv::Rect(0, 0, W, H), 10);

    // Mutate two disjoint regions and notify dirty rects.
    const std::vector<DirtyRect> dirty = {{13, 29, 77, 63}, {300, 211, 120, 95}};
    for (const auto& d : dirty) {
        frame(cv::Rect(d.x, d.y, d.w, d.h)).setTo(cv::Scalar(240, 15, 200, 77));
    }
    tile.invalidateDirtyRects(si, dirty);

    std::mt19937 rng(2026);
    for (int i = 0; i < 200; ++i) {
        const int rw = 1 + static_cast<int>(rng() % static_cast<uint32_t>(W));
        const int rh = 1 + static_cast<int>(rng() % static_cast<uint32_t>(H));
        const int rx = static_cast<int>(rng() % static_cast<uint32_t>(W - rw + 1));
        const int ry = static_cast<int>(rng() % static_cast<uint32_t>(H - rh + 1));
        const cv::Rect roi(rx, ry, rw, rh);
        const cv::Scalar target(rng() & 0xFF, rng() & 0xFF, rng() & 0xFF);
        base.reset();
        tile.reset();
        base.matchColor(si, target, roi, 25);
        tile.matchColor(si, target, roi, 25);
        CHECK(tile.getMatchingResults()->isDetected() == base.getMatchingResults()->isDetected());
        CHECK(tile.getMatchingResults()->getResultConfidence() == base.getMatchingResults()->getResultConfidence());
    }
    // Also test double-buffered capture: distinct backing buffer + new frameId, same geometry/stride.
    cv::Mat frame2 = frame.clone();
    const std::vector<DirtyRect> dirty2 = {{48, 64, 96, 80}};
    frame2(cv::Rect(dirty2[0].x, dirty2[0].y, dirty2[0].w, dirty2[0].h)).setTo(cv::Scalar(12, 230, 34, 255));
    ScreenImage si2;
    si2.processNewData(std::make_unique<cv::Mat>(frame2), "io.github.vibhor1102.macrion");
    si2.processNewData(std::make_unique<cv::Mat>(frame2), "io.github.vibhor1102.macrion"); // bump frameId
    tile.invalidateDirtyRects(si2, dirty2);
    for (int i = 0; i < 50; ++i) {
        const int rw = 16 + static_cast<int>(rng() % 200u);
        const int rh = 16 + static_cast<int>(rng() % 200u);
        const int rx = static_cast<int>(rng() % static_cast<uint32_t>(W - rw + 1));
        const int ry = static_cast<int>(rng() % static_cast<uint32_t>(H - rh + 1));
        const cv::Rect roi(rx, ry, rw, rh);
        const cv::Scalar target(rng() & 0xFF, rng() & 0xFF, rng() & 0xFF);
        base.reset();
        tile.reset();
        base.matchColor(si2, target, roi, 25);
        tile.matchColor(si2, target, roi, 25);
        CHECK(tile.getMatchingResults()->isDetected() == base.getMatchingResults()->isDetected());
        CHECK(tile.getMatchingResults()->getResultConfidence() == base.getMatchingResults()->getResultConfidence());
    }
}

void verifyConcurrentSafety() {
    cv::Mat frame = makeRandomRgba(256, 256, 31415);
    ScreenImage si;
    si.processNewData(std::make_unique<cv::Mat>(frame), "io.github.vibhor1102.macrion");

    ColorMatcher matcher;
    matcher.setMode(ColorMatchMode::ExactTileCache);

    std::atomic<int> readCount{0};
    std::vector<std::thread> threads;
    for (int t = 0; t < 4; ++t) {
        threads.emplace_back([&, t]() {
            for (int i = 0; i < 500; ++i) {
                if (t == 0 && (i % 10 == 0)) {
                    const ColorMatchMode modes[] = {
                            ColorMatchMode::Baseline,
                            ColorMatchMode::ExactTileCache,
                            ColorMatchMode::ExactBoundEarlyExit,
                    };
                    matcher.setMode(modes[(i / 10) % 3]);
                } else if (t == 1 && (i % 17 == 0)) {
                    matcher.clearCache();
                } else {
                    matcher.reset();
                    matcher.matchColor(si, cv::Scalar(128, 128, 128), cv::Rect(i % 64, (i * 3) % 64, 128, 128), 20);
                    const ColorMatchingResult snap = matcher.getMatchingResultsSnapshot();
                    (void)snap.isDetected();
                    (void)snap.getResultConfidence();
                    readCount.fetch_add(1, std::memory_order_relaxed);
                }
            }
        });
    }
    for (auto& th : threads) th.join();
    CHECK(readCount.load(std::memory_order_relaxed) > 0);
}

void runRealOpenCvBenchmarks() {
    constexpr int W = 1080, H = 2400;
    cv::Mat frame = makeRandomRgba(W, H, 12345);
    cv::Mat blueFrame(H, W, CV_8UC4);
    for (int y = 0; y < H; ++y) {
        uint8_t* p = blueFrame.ptr<uint8_t>(y);
        for (int x = 0; x < W; ++x) {
            p[x * 4 + 0] = static_cast<uint8_t>(x & 0x0F);
            p[x * 4 + 1] = static_cast<uint8_t>(20 + (y & 0x1F));
            p[x * 4 + 2] = static_cast<uint8_t>(200 + ((x + y) & 0x1F));
            p[x * 4 + 3] = 255;
        }
    }

    ScreenImage si;
    si.processNewData(std::make_unique<cv::Mat>(frame), "io.github.vibhor1102.macrion");
    ScreenImage siBlue;
    siBlue.processNewData(std::make_unique<cv::Mat>(blueFrame), "io.github.vibhor1102.macrion");

    ColorMatcher base, tile, early;
    base.setMode(ColorMatchMode::Baseline);
    tile.setMode(ColorMatchMode::ExactTileCache);
    early.setMode(ColorMatchMode::ExactBoundEarlyExit);

    // Measure cache memory after binding a 1080x2400 frame.
    tile.matchColor(si, cv::Scalar(128, 128, 128), cv::Rect(0, 0, 16, 16), 10);
    std::cout << "\n=== Real OpenCV 4.13.0 ColorMatcher Benchmark (1080x2400 RGBA, single-threaded, -O2 -DNDEBUG) ===\n";
    std::cout << "16x16 Tile+ROI cache footprint: " << tile.getCacheMemoryBytes() << " bytes ("
              << std::fixed << std::setprecision(1) << (tile.getCacheMemoryBytes() / 1024.0) << " KiB vs "
              << (frame.total() * frame.elemSize() / (1024.0 * 1024.0)) << " MiB frame)\n\n";

    std::cout << std::left << std::setw(42) << "Workload"
              << std::right << std::setw(11) << "OpenCV 4.13"
              << std::setw(20) << "ExactTileCache"
              << std::setw(20) << "ExactBoundEarly"
              << "\n" << std::string(95, '-') << "\n";

    volatile int sink = 0;
    auto printRow = [](const char* name, double b, double t, double e) {
        std::cout << std::left << std::setw(42) << name
                  << std::right << std::fixed << std::setprecision(3)
                  << std::setw(8) << b << " ms"
                  << std::setw(9) << t << " ms (" << std::setprecision(1) << std::setw(5) << (b / t) << "x)"
                  << std::setprecision(3)
                  << std::setw(9) << e << " ms (" << std::setprecision(1) << std::setw(5) << (b / e) << "x)\n";
    };

    const cv::Rect full(0, 0, W, H);
    const cv::Scalar gray(128, 128, 128), red(255, 0, 0), close(145, 110, 128);

    std::vector<cv::Rect> overlapRois;
    for (int i = 0; i < 20; ++i) {
        const int rw = 500 + (i % 5) * 100;
        const int rh = 800 + (i % 4) * 250;
        overlapRois.emplace_back((i * 23) % (W - rw), (i * 37) % (H - rh), rw, rh);
    }

    // 1. Cold full-screen (close).
    {
        auto b = measureMedianMs([&](){ base.reset(); base.matchColor(si, gray, full, 10); sink += base.getMatchingResults()->isDetected(); }, 3, 15);
        auto t = measureMedianMs([&](){ tile.clearCache(); tile.reset(); tile.matchColor(si, gray, full, 10); sink += tile.getMatchingResults()->isDetected(); }, 3, 15);
        auto e = measureMedianMs([&](){ early.clearCache(); early.reset(); early.matchColor(si, gray, full, 10); sink += early.getMatchingResults()->isDetected(); }, 3, 15);
        printRow("1. Cold full-screen (close)", b, t, e);
    }
    // 2. Cold full-screen (mismatch).
    {
        auto b = measureMedianMs([&](){ base.reset(); base.matchColor(siBlue, red, full, 5); sink += base.getMatchingResults()->isDetected(); }, 3, 15);
        auto t = measureMedianMs([&](){ tile.clearCache(); tile.reset(); tile.matchColor(siBlue, red, full, 5); sink += tile.getMatchingResults()->isDetected(); }, 3, 15);
        auto e = measureMedianMs([&](){ early.clearCache(); early.reset(); early.matchColor(siBlue, red, full, 5); sink += early.getMatchingResults()->isDetected(); }, 3, 15);
        printRow("2. Cold full-screen (mismatch)", b, t, e);
    }
    // 3. 10x repeated full-screen.
    {
        const std::vector<cv::Scalar> ts = {{255,0,0},{0,255,0},{0,0,255},{255,255,0},{255,0,255},{0,255,255},{0,0,0},{255,255,255},{128,128,128},{64,64,64}};
        auto b = measureMedianMs([&](){ for (const auto& c : ts){ base.reset(); base.matchColor(si, c, full, 5); sink += base.getMatchingResults()->isDetected(); } }, 2, 7);
        auto t = measureMedianMs([&](){ tile.clearCache(); for (const auto& c : ts){ tile.reset(); tile.matchColor(si, c, full, 5); sink += tile.getMatchingResults()->isDetected(); } }, 2, 7);
        auto e = measureMedianMs([&](){ early.clearCache(); for (const auto& c : ts){ early.reset(); early.matchColor(si, c, full, 5); sink += early.getMatchingResults()->isDetected(); } }, 2, 7);
        printRow("3. 10x repeated full-screen (1 frame)", b, t, e);
    }
    // 4. 20x repeated full-screen.
    {
        std::vector<cv::Scalar> ts;
        for (int i = 0; i < 20; ++i) ts.emplace_back((i * 13) & 255, (i * 29) & 255, (i * 47) & 255);
        auto b = measureMedianMs([&](){ for (const auto& c : ts){ base.reset(); base.matchColor(si, c, full, 5); sink += base.getMatchingResults()->isDetected(); } }, 2, 7);
        auto t = measureMedianMs([&](){ tile.clearCache(); for (const auto& c : ts){ tile.reset(); tile.matchColor(si, c, full, 5); sink += tile.getMatchingResults()->isDetected(); } }, 2, 7);
        auto e = measureMedianMs([&](){ early.clearCache(); for (const auto& c : ts){ early.reset(); early.matchColor(si, c, full, 5); sink += early.getMatchingResults()->isDetected(); } }, 2, 7);
        printRow("4. 20x repeated full-screen (1 frame)", b, t, e);
    }
    // 5. 20x overlapping large ROIs.
    {
        auto b = measureMedianMs([&](){ for (const auto& r : overlapRois){ base.reset(); base.matchColor(si, gray, r, 10); sink += base.getMatchingResults()->isDetected(); } }, 2, 7);
        auto t = measureMedianMs([&](){ tile.clearCache(); for (const auto& r : overlapRois){ tile.reset(); tile.matchColor(si, gray, r, 10); sink += tile.getMatchingResults()->isDetected(); } }, 2, 7);
        auto e = measureMedianMs([&](){ early.clearCache(); for (const auto& r : overlapRois){ early.reset(); early.matchColor(si, gray, r, 10); sink += early.getMatchingResults()->isDetected(); } }, 2, 7);
        printRow("5. 20x overlapping large ROIs (cold)", b, t, e);
    }
    // 6. 20x odd-aligned 401x401 ROIs.
    {
        std::vector<cv::Rect> rois;
        for (int i = 0; i < 20; ++i) rois.emplace_back(1 + (i * 19) % (W - 405), 1 + (i * 31) % (H - 405), 401, 401);
        auto b = measureMedianMs([&](){ for (const auto& r : rois){ base.reset(); base.matchColor(si, gray, r, 10); sink += base.getMatchingResults()->isDetected(); } }, 2, 11);
        auto t = measureMedianMs([&](){ tile.clearCache(); for (const auto& r : rois){ tile.reset(); tile.matchColor(si, gray, r, 10); sink += tile.getMatchingResults()->isDetected(); } }, 2, 11);
        auto e = measureMedianMs([&](){ early.clearCache(); for (const auto& r : rois){ early.reset(); early.matchColor(si, gray, r, 10); sink += early.getMatchingResults()->isDetected(); } }, 2, 11);
        printRow("6. 20x odd-aligned 401x401 ROIs", b, t, e);
    }
    // 7. 20x tiny 24x24 indicator ROIs.
    {
        std::vector<cv::Rect> rois;
        for (int i = 0; i < 20; ++i) rois.emplace_back((i * 51) % (W - 24), (i * 113) % (H - 24), 24, 24);
        auto b = measureMedianMs([&](){ for (const auto& r : rois){ base.reset(); base.matchColor(si, gray, r, 10); sink += base.getMatchingResults()->isDetected(); } }, 5, 31);
        auto t = measureMedianMs([&](){ tile.clearCache(); for (const auto& r : rois){ tile.reset(); tile.matchColor(si, gray, r, 10); sink += tile.getMatchingResults()->isDetected(); } }, 5, 31);
        auto e = measureMedianMs([&](){ early.clearCache(); for (const auto& r : rois){ early.reset(); early.matchColor(si, gray, r, 10); sink += early.getMatchingResults()->isDetected(); } }, 5, 31);
        printRow("7. 20x tiny 24x24 indicator ROIs", b, t, e);
    }
    // 8. 20x overlapping late-reject (adversarial).
    {
        auto b = measureMedianMs([&](){ for (const auto& r : overlapRois){ base.reset(); base.matchColor(si, close, r, 3); sink += base.getMatchingResults()->isDetected(); } }, 2, 7);
        auto t = measureMedianMs([&](){ tile.clearCache(); for (const auto& r : overlapRois){ tile.reset(); tile.matchColor(si, close, r, 3); sink += tile.getMatchingResults()->isDetected(); } }, 2, 7);
        auto e = measureMedianMs([&](){ early.clearCache(); for (const auto& r : overlapRois){ early.reset(); early.matchColor(si, close, r, 3); sink += early.getMatchingResults()->isDetected(); } }, 2, 7);
        printRow("8. 20x overlapping late-reject (adv)", b, t, e);
    }
    // 9. 10%-dirty frame (HUD / progress bar update) with 20x overlapping large ROIs.
    {
        const std::vector<DirtyRect> dirty10 = {{0, 0, W, H / 10}};
        // Pre-warm tile cache.
        for (const auto& r : overlapRois) { tile.reset(); tile.matchColor(si, gray, r, 10); }
        for (const auto& r : overlapRois) { early.reset(); early.matchColor(si, gray, r, 10); }
        auto b = measureMedianMs([&](){ for (const auto& r : overlapRois){ base.reset(); base.matchColor(si, gray, r, 10); sink += base.getMatchingResults()->isDetected(); } }, 2, 7);
        auto t = measureMedianMs([&](){ tile.invalidateDirtyRects(si, dirty10); for (const auto& r : overlapRois){ tile.reset(); tile.matchColor(si, gray, r, 10); sink += tile.getMatchingResults()->isDetected(); } }, 2, 7);
        auto e = measureMedianMs([&](){ early.invalidateDirtyRects(si, dirty10); for (const auto& r : overlapRois){ early.reset(); early.matchColor(si, gray, r, 10); sink += early.getMatchingResults()->isDetected(); } }, 2, 7);
        printRow("9. 10%-dirty frame, 20x large ROIs", b, t, e);
    }
    // 10. 0%-dirty static frame with 20x overlapping large ROIs.
    {
        const std::vector<DirtyRect> noDirty;
        for (const auto& r : overlapRois) { tile.reset(); tile.matchColor(si, gray, r, 10); }
        for (const auto& r : overlapRois) { early.reset(); early.matchColor(si, gray, r, 10); }
        auto b = measureMedianMs([&](){ for (const auto& r : overlapRois){ base.reset(); base.matchColor(si, gray, r, 10); sink += base.getMatchingResults()->isDetected(); } }, 2, 7);
        auto t = measureMedianMs([&](){ tile.invalidateDirtyRects(si, noDirty); for (const auto& r : overlapRois){ tile.reset(); tile.matchColor(si, gray, r, 10); sink += tile.getMatchingResults()->isDetected(); } }, 2, 7);
        auto e = measureMedianMs([&](){ early.invalidateDirtyRects(si, noDirty); for (const auto& r : overlapRois){ early.reset(); early.matchColor(si, gray, r, 10); sink += early.getMatchingResults()->isDetected(); } }, 2, 7);
        printRow("10. 0%-dirty static, 20x large ROIs", b, t, e);
    }
    (void)sink;
}

} // namespace

int main() {
    verifyRoundingAgainstRealOpenCv();
    verifyFullColorMatcherParityAndFallback();
    verifyDirtyRectInvalidationParity();
    verifyConcurrentSafety();
    std::cout << "ALL REAL OPENCV 4.13.0 COLOR MATCHER TESTS PASSED\n";
    runRealOpenCvBenchmarks();
    return 0;
}
