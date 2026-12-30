#include <array>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <iomanip>
#include <iostream>
#include <random>
#include <string>
#include <vector>

#include "color_rgb_tile_cache.hpp"

using smartautoclicker::ColorMatchEvalResult;
using smartautoclicker::ExactRgbTileSumCache;
using smartautoclicker::RgbSum;
using smartautoclicker::computeRgbMeanDiff;
using smartautoclicker::computeRgbMinPossibleDiffPct;
using smartautoclicker::sumRgbaRowToRgb;
using smartautoclicker::sumRgbaRowToRgbScalar;

#define CHECK(expr)                                                                                 \
    do {                                                                                            \
        if (!(expr)) {                                                                              \
            std::cerr << "CHECK FAILED at " << __FILE__ << ":" << __LINE__ << ": " #expr "\n";      \
            std::exit(1);                                                                           \
        }                                                                                           \
    } while (0)

namespace {

struct Rect {
    int x, y, w, h;
};

struct RefResult {
    bool detected;
    double diff;
};

/**
 * Portable 4-channel RGBA double reference matching ColorMatcher::matchColor's formula.
 * Note: real OpenCV cv::mean uses SIMD integer accumulators internally, so this scalar
 * reference is supplemented below by an integer 4-channel RGBA baseline for fairness.
 */
RefResult referenceMatchColorRgbaMean(
        const uint8_t* rgbaData,
        size_t rowStrideBytes,
        const Rect& roi,
        const std::array<double, 3>& targetRgb,
        int threshold
) {
    // Deliberately accumulates all 4 channels (R, G, B, A) as OpenCV cv::mean does on CV_8UC4.
    double s0 = 0.0, s1 = 0.0, s2 = 0.0, s3 = 0.0;
    for (int y = roi.y; y < roi.y + roi.h; ++y) {
        const uint8_t* row = rgbaData + static_cast<size_t>(y) * rowStrideBytes + static_cast<size_t>(roi.x) * 4u;
        for (int x = 0; x < roi.w; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * 4u;
            s0 += p[0];
            s1 += p[1];
            s2 += p[2];
            s3 += p[3];
        }
    }
    (void)s3;
    const double area = static_cast<double>(roi.w) * static_cast<double>(roi.h);
    const double m0 = s0 / area;
    const double m1 = s1 / area;
    const double m2 = s2 / area;
    const double diff = (std::abs(m0 - targetRgb[0]) +
                         std::abs(m1 - targetRgb[1]) +
                         std::abs(m2 - targetRgb[2])) / (255.0 * 3.0);
    return {(diff * 100.0) <= threshold, diff};
}

/** Fast 4-channel RGBA integer-sum reference (auto-vectorizable, no uint8->double per pixel). */
RefResult referenceMatchColorRgbaUint64(
        const uint8_t* rgbaData,
        size_t rowStrideBytes,
        const Rect& roi,
        const std::array<double, 3>& targetRgb,
        int threshold
) {
    uint64_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;
    for (int y = roi.y; y < roi.y + roi.h; ++y) {
        const uint8_t* row = rgbaData + static_cast<size_t>(y) * rowStrideBytes + static_cast<size_t>(roi.x) * 4u;
        for (int x = 0; x < roi.w; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * 4u;
            s0 += p[0];
            s1 += p[1];
            s2 += p[2];
            s3 += p[3];
        }
    }
    (void)s3;
    const uint64_t area = static_cast<uint64_t>(roi.w) * static_cast<uint64_t>(roi.h);
    const double diff = computeRgbMeanDiff({s0, s1, s2}, area, targetRgb);
    return {(diff * 100.0) <= threshold, diff};
}

/** Reference using exact 64-bit integer RGB sums (no alpha). */
RefResult referenceMatchColorIntMean(
        const uint8_t* rgbaData,
        size_t rowStrideBytes,
        const Rect& roi,
        const std::array<double, 3>& targetRgb,
        int threshold
) {
    RgbSum total{};
    for (int y = roi.y; y < roi.y + roi.h; ++y) {
        const uint8_t* row = rgbaData + static_cast<size_t>(y) * rowStrideBytes + static_cast<size_t>(roi.x) * 4u;
        for (int x = 0; x < roi.w; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * 4u;
            total.r += p[0];
            total.g += p[1];
            total.b += p[2];
        }
    }
    const uint64_t area = static_cast<uint64_t>(roi.w) * static_cast<uint64_t>(roi.h);
    const double diff = computeRgbMeanDiff(total, area, targetRgb);
    return {(diff * 100.0) <= threshold, diff};
}

std::vector<uint8_t> makeRandomRgba(int w, int h, size_t stride, uint32_t seed) {
    std::mt19937 rng(seed);
    std::vector<uint8_t> buf(stride * static_cast<size_t>(h), 0xAA);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = buf.data() + static_cast<size_t>(y) * stride;
        for (int x = 0; x < w * 4; ++x) {
            row[x] = static_cast<uint8_t>(rng() & 0xFFu);
        }
    }
    return buf;
}

void testSimdVsScalarParity() {
    std::mt19937 rng(42);
    for (int width : {0, 1, 2, 3, 4, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65, 257, 1080}) {
        std::vector<uint8_t> row(static_cast<size_t>(std::max(width, 1)) * 4u);
        for (auto& b : row) b = static_cast<uint8_t>(rng() & 0xFFu);
        const RgbSum scalar = sumRgbaRowToRgbScalar(row.data(), width);
        const RgbSum simd = sumRgbaRowToRgb(row.data(), width);
        CHECK(simd.r == scalar.r);
        CHECK(simd.g == scalar.g);
        CHECK(simd.b == scalar.b);
    }

    // Extreme values with varying alpha (must be completely ignored).
    const int extW = 137;
    std::vector<uint8_t> ext(static_cast<size_t>(extW) * 4u);
    for (int x = 0; x < extW; ++x) {
        ext[x * 4 + 0] = 255;
        ext[x * 4 + 1] = 0;
        ext[x * 4 + 2] = 255;
        ext[x * 4 + 3] = static_cast<uint8_t>(x & 0xFF);
    }
    const RgbSum extSum = sumRgbaRowToRgb(ext.data(), extW);
    CHECK(extSum.r == static_cast<uint64_t>(extW) * 255u);
    CHECK(extSum.g == 0u);
    CHECK(extSum.b == static_cast<uint64_t>(extW) * 255u);
}

void testTileCacheExactParityAndEdgeCases() {
    // Non-contiguous strided frame with odd dimensions.
    const int w = 257;
    const int h = 193;
    const size_t stride = static_cast<size_t>(w) * 4u + 64u;
    const std::vector<uint8_t> frame = makeRandomRgba(w, h, stride, 1337);

    ExactRgbTileSumCache cache;
    cache.bindFrame(frame.data(), w, h, stride, 1);

    // Invalid / OOB / empty ROIs.
    CHECK(!cache.matchColorExact(0, 0, 0, 10, {0, 0, 0}, 5).valid);
    CHECK(!cache.matchColorExact(0, 0, 10, 0, {0, 0, 0}, 5).valid);
    CHECK(!cache.matchColorExact(-1, 0, 10, 10, {0, 0, 0}, 5).valid);
    CHECK(!cache.matchColorExact(0, -1, 10, 10, {0, 0, 0}, 5).valid);
    CHECK(!cache.matchColorExact(w - 5, 0, 10, 10, {0, 0, 0}, 5).valid);
    CHECK(!cache.matchColorExact(0, h - 5, 10, 10, {0, 0, 0}, 5).valid);
    CHECK(!cache.matchColorExactBoundEarlyExit(w, 0, 1, 1, {0, 0, 0}, 5).valid);

    // Targeted boundary sizes: 1x1, 31x31, 32x32, 33x33, full frame, odd offsets.
    const std::vector<Rect> edgeRois = {
            {0, 0, 1, 1},
            {w - 1, h - 1, 1, 1},
            {0, 0, 31, 31},
            {0, 0, 32, 32},
            {0, 0, 33, 33},
            {1, 1, 31, 31},
            {1, 1, 32, 32},
            {1, 1, 33, 33},
            {31, 31, 65, 65},
            {32, 32, 64, 64},
            {32, 0, 64, h},
            {0, 32, w, 64},
            {0, 0, w, h},
    };
    std::mt19937 rng(99);
    for (const auto& roi : edgeRois) {
        const std::array<double, 3> target = {
                static_cast<double>(rng() & 0xFFu),
                static_cast<double>(rng() & 0xFFu),
                static_cast<double>(rng() & 0xFFu),
        };
        const RefResult ref = referenceMatchColorRgbaMean(frame.data(), stride, roi, target, 40);
        const ColorMatchEvalResult got = cache.matchColorExact(roi.x, roi.y, roi.w, roi.h, target, 40);
        CHECK(got.valid);
        CHECK(got.detected == ref.detected);
        CHECK(std::abs(got.diff - ref.diff) < 1e-12);
    }

    // 400 random overlapping ROIs across multiple thresholds.
    for (int i = 0; i < 400; ++i) {
        const int rw = 1 + static_cast<int>(rng() % static_cast<uint32_t>(w));
        const int rh = 1 + static_cast<int>(rng() % static_cast<uint32_t>(h));
        const int rx = static_cast<int>(rng() % static_cast<uint32_t>(w - rw + 1));
        const int ry = static_cast<int>(rng() % static_cast<uint32_t>(h - rh + 1));
        const std::array<double, 3> target = {
                static_cast<double>(rng() & 0xFFu),
                static_cast<double>(rng() & 0xFFu),
                static_cast<double>(rng() & 0xFFu),
        };
        const int threshold = static_cast<int>(rng() % 101u);
        const Rect roi{rx, ry, rw, rh};
        const RefResult ref = referenceMatchColorIntMean(frame.data(), stride, roi, target, threshold);
        const ColorMatchEvalResult got = cache.matchColorExact(rx, ry, rw, rh, target, threshold);
        CHECK(got.valid);
        CHECK(got.detected == ref.detected);
        CHECK(std::abs(got.diff - ref.diff) < 1e-12);
    }

    // Verify frameId change invalidates stale data even with identical pointer/dimensions.
    std::vector<uint8_t> mutableFrame(static_cast<size_t>(128) * 128u * 4u, 0);
    cache.bindFrame(mutableFrame.data(), 128, 128, 128 * 4u, 10);
    const ColorMatchEvalResult before = cache.matchColorExact(0, 0, 128, 128, {0, 0, 0}, 0);
    CHECK(before.valid && before.detected && before.diff == 0.0);

    std::fill(mutableFrame.begin(), mutableFrame.end(), 255);
    cache.bindFrame(mutableFrame.data(), 128, 128, 128 * 4u, 11);
    const ColorMatchEvalResult after = cache.matchColorExact(0, 0, 128, 128, {0, 0, 0}, 0);
    CHECK(after.valid && !after.detected && std::abs(after.diff - 1.0) < 1e-12);

    // Verify frameId == 0 never falsely hits a cached frame.
    std::fill(mutableFrame.begin(), mutableFrame.end(), 0);
    cache.bindFrame(mutableFrame.data(), 128, 128, 128 * 4u, 0);
    const ColorMatchEvalResult zeroId1 = cache.matchColorExact(0, 0, 128, 128, {0, 0, 0}, 0);
    CHECK(zeroId1.valid && zeroId1.detected);
    std::fill(mutableFrame.begin(), mutableFrame.end(), 255);
    cache.bindFrame(mutableFrame.data(), 128, 128, 128 * 4u, 0);
    const ColorMatchEvalResult zeroId2 = cache.matchColorExact(0, 0, 128, 128, {0, 0, 0}, 0);
    CHECK(zeroId2.valid && !zeroId2.detected);

    // Verify exact threshold boundary equality (diff * 100.0 == threshold).
    {
        // Solid frame (100, 100, 100) vs target (151, 100, 100) => diff = 51 / (3 * 255) = 1/15?
        // Use exact integer percentage: delta sum = 3 * 255 * (threshold / 100) = 153 for threshold=20.
        std::vector<uint8_t> solid(static_cast<size_t>(64) * 64u * 4u, 255);
        for (size_t i = 0; i < 64u * 64u; ++i) {
            solid[i * 4 + 0] = 100;
            solid[i * 4 + 1] = 100;
            solid[i * 4 + 2] = 100;
            solid[i * 4 + 3] = static_cast<uint8_t>(i & 0xFFu);
        }
        cache.bindFrame(solid.data(), 64, 64, 64 * 4u, 99);
        const std::array<double, 3> exactBoundaryTarget{151.0, 151.0, 151.0}; // (51*3)/(255*3)*100 == 20.0 exactly
        const ColorMatchEvalResult eqExact = cache.matchColorExact(0, 0, 64, 64, exactBoundaryTarget, 20);
        const ColorMatchEvalResult eqEarly = cache.matchColorExactBoundEarlyExit(0, 0, 64, 64, exactBoundaryTarget, 20, 8);
        CHECK(eqExact.valid && eqExact.detected && eqExact.diff == 0.2);
        CHECK(eqEarly.valid && eqEarly.detected && !eqEarly.earlyExited && eqEarly.diff == 0.2);
        const ColorMatchEvalResult belowExact = cache.matchColorExact(0, 0, 64, 64, exactBoundaryTarget, 19);
        const ColorMatchEvalResult belowEarly = cache.matchColorExactBoundEarlyExit(0, 0, 64, 64, exactBoundaryTarget, 19, 8);
        CHECK(belowExact.valid && !belowExact.detected);
        CHECK(belowEarly.valid && !belowEarly.detected);
    }

    // Verify geometry change (rotation) resets cache cleanly.
    std::vector<uint8_t> rotated = makeRandomRgba(128, 256, 128 * 4u, 77);
    cache.bindFrame(rotated.data(), 128, 256, 128 * 4u, 12);
    const RefResult rotRef = referenceMatchColorRgbaMean(rotated.data(), 128 * 4u, {0, 0, 128, 256}, {128, 128, 128}, 10);
    const ColorMatchEvalResult rotGot = cache.matchColorExact(0, 0, 128, 256, {128, 128, 128}, 10);
    CHECK(rotGot.valid && rotGot.detected == rotRef.detected && std::abs(rotGot.diff - rotRef.diff) < 1e-12);
}

void testEarlyExitSoundness() {
    // Adversarial: top 90% pure blue (0, 0, 255), bottom 10% pure red (255, 0, 0).
    // Verify early exit NEVER produces a false negative or false positive at ANY threshold 0..100.
    const int w = 256;
    const int h = 256;
    const size_t stride = static_cast<size_t>(w) * 4u;
    std::vector<uint8_t> frame(stride * static_cast<size_t>(h), 255);
    for (int y = 0; y < h; ++y) {
        const bool red = y >= (h * 9) / 10;
        uint8_t* row = frame.data() + static_cast<size_t>(y) * stride;
        for (int x = 0; x < w; ++x) {
            row[x * 4 + 0] = red ? 255 : 0;
            row[x * 4 + 1] = 0;
            row[x * 4 + 2] = red ? 0 : 255;
            row[x * 4 + 3] = 128;
        }
    }

    ExactRgbTileSumCache cache;
    const std::vector<std::array<double, 3>> targets = {
            {0, 0, 255}, {255, 0, 0}, {0, 255, 0}, {25, 0, 230}, {255, 255, 255}, {0, 0, 0},
    };
    uint64_t frameId = 1;
    for (const auto& target : targets) {
        for (int threshold = 0; threshold <= 100; ++threshold) {
            cache.bindFrame(frame.data(), w, h, stride, frameId++);
            const RefResult ref = referenceMatchColorIntMean(frame.data(), stride, {0, 0, w, h}, target, threshold);
            const ColorMatchEvalResult got = cache.matchColorExactBoundEarlyExit(0, 0, w, h, target, threshold, 8);
            CHECK(got.valid);
            CHECK(got.detected == ref.detected);
            if (got.earlyExited) {
                CHECK(!got.detected);
                CHECK(got.diff <= ref.diff + 1e-9);
            } else {
                CHECK(std::abs(got.diff - ref.diff) < 1e-12);
            }
        }
    }

    // Randomized adversarial fuzzing of early exit across 300 cases.
    std::mt19937 rng(2026);
    const std::vector<uint8_t> randFrame = makeRandomRgba(w, h, stride, 555);
    for (int i = 0; i < 300; ++i) {
        const int rw = 33 + static_cast<int>(rng() % (w - 32));
        const int rh = 33 + static_cast<int>(rng() % (h - 32));
        const int rx = static_cast<int>(rng() % (w - rw + 1));
        const int ry = static_cast<int>(rng() % (h - rh + 1));
        const std::array<double, 3> target = {
                static_cast<double>(rng() & 0xFFu),
                static_cast<double>(rng() & 0xFFu),
                static_cast<double>(rng() & 0xFFu),
        };
        const int threshold = static_cast<int>(rng() % 101u);
        cache.bindFrame(randFrame.data(), w, h, stride, frameId++);
        const RefResult ref = referenceMatchColorIntMean(randFrame.data(), stride, {rx, ry, rw, rh}, target, threshold);
        const ColorMatchEvalResult got = cache.matchColorExactBoundEarlyExit(rx, ry, rw, rh, target, threshold, 8);
        CHECK(got.valid);
        CHECK(got.detected == ref.detected);
        if (got.earlyExited) {
            CHECK(!got.detected);
            CHECK(got.diff <= ref.diff + 1e-9);
        }
    }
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

void runBenchmarks() {
    constexpr int W = 1080;
    constexpr int H = 2400;
    constexpr size_t Stride = static_cast<size_t>(W) * 4u;
    const std::vector<uint8_t> frame = makeRandomRgba(W, H, Stride, 12345);

    // Blue-ish frame for early-exit mismatch test (e.g., checking for pure red screen flash).
    std::vector<uint8_t> blueFrame(Stride * static_cast<size_t>(H), 255);
    for (int y = 0; y < H; ++y) {
        uint8_t* row = blueFrame.data() + static_cast<size_t>(y) * Stride;
        for (int x = 0; x < W; ++x) {
            row[x * 4 + 0] = static_cast<uint8_t>(x & 0x0F);
            row[x * 4 + 1] = static_cast<uint8_t>(20 + (y & 0x1F));
            row[x * 4 + 2] = static_cast<uint8_t>(200 + ((x + y) & 0x1F));
            row[x * 4 + 3] = 255;
        }
    }

    ExactRgbTileSumCache cache;
    volatile uint64_t sink = 0;
    uint64_t frameId = 1;

    auto printRow = [](const std::string& name, double dblMs, double intMs, double exactMs, double earlyMs, const std::string& note) {
        std::cout << std::left << std::setw(40) << name
                  << std::right << std::fixed << std::setprecision(3)
                  << std::setw(8) << dblMs << " ms"
                  << std::setw(8) << intMs << " ms"
                  << std::setw(8) << exactMs << " ms (" << std::setprecision(1) << std::setw(4) << (intMs / exactMs) << "x)"
                  << std::setprecision(3)
                  << std::setw(8) << earlyMs << " ms (" << std::setprecision(1) << std::setw(4) << (intMs / earlyMs) << "x)"
                  << "  " << note << "\n";
    };

    std::cout << "\n=== Exact Color Matching Benchmark (1080x2400 RGBA, single-threaded, -O2 -DNDEBUG) ===\n";
    std::cout << "Speedups shown relative to fast 4-ch uint64 RGBA ref (host OpenCV libs not installed).\n";
#if defined(__AVX2__)
    std::cout << "SIMD backend: AVX2\n";
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
    std::cout << "SIMD backend: NEON\n";
#else
    std::cout << "SIMD backend: Scalar\n";
#endif
    cache.bindFrame(frame.data(), W, H, Stride, 1);
    std::cout << "Tile+ROI cache footprint (1080x2400): " << cache.memoryBytes() << " bytes ("
              << std::fixed << std::setprecision(1) << (cache.memoryBytes() / 1024.0) << " KiB vs "
              << (frame.size() / (1024.0 * 1024.0)) << " MiB frame)\n\n";

    std::cout << std::left << std::setw(40) << "Workload"
              << std::right << std::setw(11) << "Ref(dbl)"
              << std::setw(11) << "Ref(u64)"
              << std::setw(19) << "ExactTileCache"
              << std::setw(19) << "ExactBoundEarly"
              << "  Note\n";
    std::cout << std::string(126, '-') << "\n";

    // 1. Single cold whole-screen check (match/random).
    {
        const Rect full{0, 0, W, H};
        const std::array<double, 3> target{128, 128, 128};
        const double d = measureMedianMs([&]() {
            sink += referenceMatchColorRgbaMean(frame.data(), Stride, full, target, 10).detected ? 1 : 0;
        }, 3, 15);
        const double u = measureMedianMs([&]() {
            sink += referenceMatchColorRgbaUint64(frame.data(), Stride, full, target, 10).detected ? 1 : 0;
        }, 3, 15);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            sink += cache.matchColorExact(full.x, full.y, full.w, full.h, target, 10).detected ? 1 : 0;
        }, 3, 15);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            sink += cache.matchColorExactBoundEarlyExit(full.x, full.y, full.w, full.h, target, 10).detected ? 1 : 0;
        }, 3, 15);
        printRow("1. Single cold full-screen (close)", d, u, e, x, "worst-case cold match");
    }

    // 2. Single cold whole-screen mismatch (blue screen vs pure red, threshold 5%).
    {
        const Rect full{0, 0, W, H};
        const std::array<double, 3> target{255, 0, 0};
        uint64_t earlyScanned = 0;
        const double d = measureMedianMs([&]() {
            sink += referenceMatchColorRgbaMean(blueFrame.data(), Stride, full, target, 5).detected ? 1 : 0;
        }, 3, 15);
        const double u = measureMedianMs([&]() {
            sink += referenceMatchColorRgbaUint64(blueFrame.data(), Stride, full, target, 5).detected ? 1 : 0;
        }, 3, 15);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(blueFrame.data(), W, H, Stride, ++frameId);
            sink += cache.matchColorExact(full.x, full.y, full.w, full.h, target, 5).detected ? 1 : 0;
        }, 3, 15);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(blueFrame.data(), W, H, Stride, ++frameId);
            const auto r = cache.matchColorExactBoundEarlyExit(full.x, full.y, full.w, full.h, target, 5);
            earlyScanned = r.pixelsScanned;
            sink += r.detected ? 1 : 0;
        }, 3, 15);
        const double pct = 100.0 * static_cast<double>(earlyScanned) / static_cast<double>(W * H);
        std::ostringstream note;
        note << "scanned " << std::fixed << std::setprecision(1) << pct << "% pixels";
        printRow("2. Single cold full-screen (mismatch)", d, u, e, x, note.str());
    }

    // 3. 10 repeated whole-screen color checks (same frame, different target colors).
    {
        const Rect full{0, 0, W, H};
        std::vector<std::array<double, 3>> targets = {
                {255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {255, 255, 0}, {255, 0, 255},
                {0, 255, 255}, {0, 0, 0}, {255, 255, 255}, {128, 128, 128}, {64, 64, 64},
        };
        const double d = measureMedianMs([&]() {
            for (const auto& t : targets) {
                sink += referenceMatchColorRgbaMean(frame.data(), Stride, full, t, 5).detected ? 1 : 0;
            }
        }, 2, 7);
        const double u = measureMedianMs([&]() {
            for (const auto& t : targets) {
                sink += referenceMatchColorRgbaUint64(frame.data(), Stride, full, t, 5).detected ? 1 : 0;
            }
        }, 2, 7);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& t : targets) {
                sink += cache.matchColorExact(full.x, full.y, full.w, full.h, t, 5).detected ? 1 : 0;
            }
        }, 2, 7);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& t : targets) {
                sink += cache.matchColorExactBoundEarlyExit(full.x, full.y, full.w, full.h, t, 5).detected ? 1 : 0;
            }
        }, 2, 7);
        printRow("3. 10x repeated full-screen (1 frame)", d, u, e, x, "ROI cache hits #2..#10");
    }

    // 4. 20 overlapping large UI-panel ROIs (500x500 to 900x1800) on 1 frame.
    {
        std::vector<Rect> rois;
        for (int i = 0; i < 20; ++i) {
            const int rw = 500 + (i % 5) * 100;
            const int rh = 800 + (i % 4) * 250;
            const int rx = (i * 23) % (W - rw);
            const int ry = (i * 37) % (H - rh);
            rois.push_back({rx, ry, rw, rh});
        }
        const std::array<double, 3> target{128, 128, 128};
        const double d = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaMean(frame.data(), Stride, r, target, 10).detected ? 1 : 0;
            }
        }, 2, 7);
        const double u = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaUint64(frame.data(), Stride, r, target, 10).detected ? 1 : 0;
            }
        }, 2, 7);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExact(r.x, r.y, r.w, r.h, target, 10).detected ? 1 : 0;
            }
        }, 2, 7);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExactBoundEarlyExit(r.x, r.y, r.w, r.h, target, 10).detected ? 1 : 0;
            }
        }, 2, 7);
        printRow("4. 20x overlapping large ROIs (1 frame)", d, u, e, x, "tile reuse across panels");
    }

    // 5. 20 misaligned odd-sized overlapping ROIs (401x401).
    {
        std::vector<Rect> rois;
        for (int i = 0; i < 20; ++i) {
            rois.push_back({1 + (i * 19) % (W - 405), 1 + (i * 31) % (H - 405), 401, 401});
        }
        const std::array<double, 3> target{128, 128, 128};
        const double d = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaMean(frame.data(), Stride, r, target, 10).detected ? 1 : 0;
            }
        }, 2, 11);
        const double u = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaUint64(frame.data(), Stride, r, target, 10).detected ? 1 : 0;
            }
        }, 2, 11);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExact(r.x, r.y, r.w, r.h, target, 10).detected ? 1 : 0;
            }
        }, 2, 11);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExactBoundEarlyExit(r.x, r.y, r.w, r.h, target, 10).detected ? 1 : 0;
            }
        }, 2, 11);
        printRow("5. 20x odd-aligned 401x401 ROIs", d, u, e, x, "tile + border strip SIMD");
    }

    // 6. 20 disjoint tiny 24x24 indicator button checks.
    {
        std::vector<Rect> rois;
        for (int i = 0; i < 20; ++i) {
            rois.push_back({(i * 51) % (W - 24), (i * 113) % (H - 24), 24, 24});
        }
        const std::array<double, 3> target{128, 128, 128};
        const double d = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaMean(frame.data(), Stride, r, target, 10).detected ? 1 : 0;
            }
        }, 5, 31);
        const double u = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaUint64(frame.data(), Stride, r, target, 10).detected ? 1 : 0;
            }
        }, 5, 31);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExact(r.x, r.y, r.w, r.h, target, 10).detected ? 1 : 0;
            }
        }, 5, 31);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExactBoundEarlyExit(r.x, r.y, r.w, r.h, target, 10).detected ? 1 : 0;
            }
        }, 5, 31);
        printRow("6. 20x tiny 24x24 indicator ROIs", d, u, e, x, "direct SIMD bypasses tiles");
    }

    // 7. Adversarial: 20 overlapping large ROIs with near-threshold mismatch (late reject).
    {
        std::vector<Rect> rois;
        for (int i = 0; i < 20; ++i) {
            const int rw = 500 + (i % 5) * 100;
            const int rh = 800 + (i % 4) * 250;
            const int rx = (i * 23) % (W - rw);
            const int ry = (i * 37) % (H - rh);
            rois.push_back({rx, ry, rw, rh});
        }
        // Close to random mean (~127.5) so early-exit scans deeply before failing.
        const std::array<double, 3> target{145, 110, 128};
        const double d = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaMean(frame.data(), Stride, r, target, 3).detected ? 1 : 0;
            }
        }, 2, 7);
        const double u = measureMedianMs([&]() {
            for (const auto& r : rois) {
                sink += referenceMatchColorRgbaUint64(frame.data(), Stride, r, target, 3).detected ? 1 : 0;
            }
        }, 2, 7);
        const double e = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExact(r.x, r.y, r.w, r.h, target, 3).detected ? 1 : 0;
            }
        }, 2, 7);
        const double x = measureMedianMs([&]() {
            cache.bindFrame(frame.data(), W, H, Stride, ++frameId);
            for (const auto& r : rois) {
                sink += cache.matchColorExactBoundEarlyExit(r.x, r.y, r.w, r.h, target, 3).detected ? 1 : 0;
            }
        }, 2, 7);
        printRow("7. 20x overlapping late-reject (adv)", d, u, e, x, "tile cache wins on overlap");
    }
    (void)sink;
}

} // namespace

int main() {
    testSimdVsScalarParity();
    testTileCacheExactParityAndEdgeCases();
    testEarlyExitSoundness();
    std::cout << "ALL COLOR RGB TILE CACHE TESTS PASSED\n";
    runBenchmarks();
    return 0;
}
