/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <limits>
#include <random>
#include <vector>

#include "flat_sqdiff_search.hpp"
#include "hsv_window_search.hpp"

using namespace smartautoclicker;

namespace {

struct RefResult {
    bool found = false;
    int bestX = 0;
    int bestY = 0;
    float bestRank = -std::numeric_limits<float>::infinity();
    size_t peakBytes = 0;
};

// Exact reference matching baseline TemplateMatcher::matchTemplate + parseMatchingResult
// when OpenCV runs scalar (CV_DISABLE_OPTIMIZATION=ON in release builds):
//   1. Full 4-channel TM_SQDIFF -> CV_32F results mat
//   2. convertTo(CV_32F, -1.0 / maxError, 1.0)
//   3. minMaxLoc row-major first maximum
//   4. Phase 1 HSV check on global max (with threshold = max(threshold, 1))
//   5. Phase 2 row-major HSV-valid best search via findBestColorValidCandidate
RefResult referenceBaselineFlatMatch(
        const uint8_t* rgbaData,
        size_t rgbaRowStrideBytes,
        int width,
        int height,
        int tw,
        int th,
        const uint8_t* condRgba,
        size_t condStrideBytes,
        const std::array<double, 3>& condHsvMean,
        int threshold
) {
    RefResult out;
    const int effThreshold = std::max(threshold, 1);
    const int rankRows = height - th + 1;
    const int rankCols = width - tw + 1;
    const double maxError = 255.0 * 255.0 * static_cast<double>(tw) * static_cast<double>(th) * 4.0;
    const double negInvMaxError = -1.0 / maxError;

    std::vector<float> results(static_cast<size_t>(rankRows) * static_cast<size_t>(rankCols), 0.0f);
    out.peakBytes = results.capacity() * sizeof(float);

    float highestRank = -std::numeric_limits<float>::infinity();
    int highestX = 0, highestY = 0;

    for (int y = 0; y < rankRows; ++y) {
        for (int x = 0; x < rankCols; ++x) {
            uint64_t sqdiff = 0;
            for (int ty = 0; ty < th; ++ty) {
                const uint8_t* sRow = rgbaData + static_cast<size_t>(y + ty) * rgbaRowStrideBytes + static_cast<size_t>(x) * 4u;
                const uint8_t* cRow = condRgba + static_cast<size_t>(ty) * condStrideBytes;
                for (int tx = 0; tx < tw; ++tx) {
                    for (int ch = 0; ch < 4; ++ch) {
                        const int d = static_cast<int>(sRow[tx * 4 + ch]) - static_cast<int>(cRow[tx * 4 + ch]);
                        sqdiff += static_cast<uint64_t>(d * d);
                    }
                }
            }
            const float rank = static_cast<float>(static_cast<double>(sqdiff) * negInvMaxError + 1.0);
            results[static_cast<size_t>(y) * static_cast<size_t>(rankCols) + static_cast<size_t>(x)] = rank;
            if (rank > highestRank) {
                highestRank = rank;
                highestX = x;
                highestY = y;
            }
        }
    }

    if (std::isfinite(highestRank)) {
        const auto mean = computeRgbaRoiHsvMeanExact(rgbaData, rgbaRowStrideBytes, highestX, highestY, tw, th);
        if (computeHsvColorDiff(mean, condHsvMean) <= effThreshold) {
            out.found = true;
            out.bestX = highestX;
            out.bestY = highestY;
            out.bestRank = highestRank;
            return out;
        }
    }

    // Phase 2: materialize row-by-row HSV matching baseline findBestColorValidCandidateWithRowFiller.
    const HsvWindowSearchResult search = findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                const uint8_t* srcRow = rgbaData + static_cast<size_t>(y) * rgbaRowStrideBytes;
                rgbaRowToHsvExact(srcRow, width, dst);
            },
            width,
            height,
            tw,
            th,
            results.data(),
            static_cast<size_t>(rankCols),
            rankRows,
            rankCols,
            condHsvMean,
            effThreshold,
            true,
            (100.0 - effThreshold) / 100.0);
    out.peakBytes += search.bufferBytes;
    if (search.found) {
        out.found = true;
        out.bestX = search.bestX;
        out.bestY = search.bestY;
        out.bestRank = static_cast<float>(search.bestRank);
    }
    return out;
}

std::array<double, 3> hsvMeanFromConstant(const std::array<uint8_t, 4>& c) {
    uint8_t h, s, v;
    rgbaPixelToHsvExact(c[0], c[1], c[2], h, s, v);
    return {static_cast<double>(h), static_cast<double>(s), static_cast<double>(v)};
}

std::vector<uint8_t> makeUniformCondition(int w, int h, const std::array<uint8_t, 4>& c) {
    std::vector<uint8_t> buf(static_cast<size_t>(w) * static_cast<size_t>(h) * 4u);
    for (int i = 0; i < w * h; ++i) {
        buf[i * 4 + 0] = c[0];
        buf[i * 4 + 1] = c[1];
        buf[i * 4 + 2] = c[2];
        buf[i * 4 + 3] = c[3];
    }
    return buf;
}

void testHsvTableAll16M() {
    size_t mismatches = 0;
    for (int r = 0; r < 256; ++r) {
        for (int g = 0; g < 256; ++g) {
            for (int b = 0; b < 256; ++b) {
                uint8_t h, s, v;
                rgbaPixelToHsvExact(static_cast<uint8_t>(r), static_cast<uint8_t>(g), static_cast<uint8_t>(b), h, s, v);
                const int vmax = std::max({r, g, b});
                const int vmin = std::min({r, g, b});
                const int diff = vmax - vmin;
                if (v != vmax || h >= 180) ++mismatches;
                if (diff == 0 && (h != 0 || s != 0)) ++mismatches;
                // Check within 1 LSB of exact double HSV (OpenCV fixed-point rounding table).
                if (diff > 0) {
                    const double expS = (255.0 * diff) / vmax;
                    if (std::abs(static_cast<double>(s) - expS) > 1.0) ++mismatches;
                    double expH = 0.0;
                    if (vmax == r) expH = 30.0 * (g - b) / diff;
                    else if (vmax == g) expH = 60.0 + 30.0 * (b - r) / diff;
                    else expH = 120.0 + 30.0 * (r - g) / diff;
                    if (expH < 0.0) expH += 180.0;
                    double hDelta = std::abs(static_cast<double>(h) - expH);
                    if (hDelta > 90.0) hDelta = 180.0 - hDelta;
                    if (hDelta > 1.0) ++mismatches;
                }
            }
        }
    }
    assert(mismatches == 0);
    std::cout << "[PASS] HSV exact table sanity across all 16,777,216 RGB triples\n";
}

void testIsUniformRgba() {
    std::array<uint8_t, 4> out{};
    for (int w = 1; w <= 35; ++w) {
        const int h = 3;
        const size_t stride = static_cast<size_t>(w) * 4u + 12u; // Padded stride
        std::vector<uint8_t> buf(stride * h, 0xCC);
        const std::array<uint8_t, 4> c = {17, 142, 233, 250};
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                std::memcpy(&buf[y * stride + x * 4], c.data(), 4);
            }
        }
        assert(isUniformRgba(buf.data(), stride, w, h, out));
        assert(out == c);

        // Mutate each channel at the last pixel and ensure detection.
        for (int ch = 0; ch < 4; ++ch) {
            buf[(h - 1) * stride + (w - 1) * 4 + ch] ^= 1;
            assert(!isUniformRgba(buf.data(), stride, w, h, out));
            buf[(h - 1) * stride + (w - 1) * 4 + ch] ^= 1;
        }
    }
    // Iso-luminance multi-color template must return false.
    const std::vector<uint8_t> iso = {255, 0, 0, 255, 0, 129, 0, 255};
    assert(!isUniformRgba(iso.data(), 8, 2, 1, out));
    std::cout << "[PASS] isUniformRgba (widths 1..35, padded stride, all 4 channels, iso-luminance)\n";
}

void testAdversarialParity() {
    FlatSqdiffScratch scratch;

    // 1. 1x1 template: true color at (99, 1) must beat equivalent grayscale pixels.
    {
        const int W = 100, H = 2;
        std::vector<uint8_t> screen(W * H * 4);
        for (int i = 0; i < W * H; ++i) {
            screen[i * 4 + 0] = 0;
            screen[i * 4 + 1] = 129;
            screen[i * 4 + 2] = 0;
            screen[i * 4 + 3] = 255;
        }
        screen[((1 * W) + 99) * 4 + 0] = 255;
        screen[((1 * W) + 99) * 4 + 1] = 0;
        screen[((1 * W) + 99) * 4 + 2] = 0;
        screen[((1 * W) + 99) * 4 + 3] = 255;
        const std::array<uint8_t, 4> c = {255, 0, 0, 255};
        const auto cond = makeUniformCondition(1, 1, c);
        const auto hsv = hsvMeanFromConstant(c);
        const auto ref = referenceBaselineFlatMatch(screen.data(), W * 4, W, H, 1, 1, cond.data(), 4, hsv, 0);
        const auto got = findBestFlatTemplateMatch(screen.data(), W * 4, W, H, 1, 1, c, hsv, 0, scratch);
        assert(got.found == ref.found && got.found);
        assert(got.bestX == 99 && got.bestY == 1);
        assert(got.bestX == ref.bestX && got.bestY == ref.bestY && got.bestRank == ref.bestRank);
    }

    // 2. threshold = 0 semantics (clamped to 1).
    {
        const int W = 16, H = 16;
        const std::array<uint8_t, 4> c = {100, 100, 100, 255};
        const std::array<uint8_t, 4> s = {102, 100, 100, 255}; // tiny HSV diff <= 1.0
        auto screen = makeUniformCondition(W, H, s);
        auto cond = makeUniformCondition(4, 4, c);
        const auto hsv = hsvMeanFromConstant(c);
        const auto ref = referenceBaselineFlatMatch(screen.data(), W * 4, W, H, 4, 4, cond.data(), 16, hsv, 0);
        const auto got = findBestFlatTemplateMatch(screen.data(), W * 4, W, H, 4, 4, c, hsv, 0, scratch);
        assert(got.found == ref.found && got.found);
        assert(got.bestX == ref.bestX && got.bestY == ref.bestY && got.bestRank == ref.bestRank);
    }

    // 3. Alpha-only mismatch must rank A=255 ahead of A=0 when template A=255.
    {
        const int W = 20, H = 8;
        const std::array<uint8_t, 4> c = {40, 80, 120, 255};
        auto screen = makeUniformCondition(W, H, {40, 80, 120, 0});
        for (int y = 2; y < 6; ++y) {
            for (int x = 10; x < 14; ++x) {
                screen[(y * W + x) * 4 + 3] = 255;
            }
        }
        auto cond = makeUniformCondition(4, 4, c);
        const auto hsv = hsvMeanFromConstant(c);
        const auto ref = referenceBaselineFlatMatch(screen.data(), W * 4, W, H, 4, 4, cond.data(), 16, hsv, 5);
        const auto got = findBestFlatTemplateMatch(screen.data(), W * 4, W, H, 4, 4, c, hsv, 5, scratch);
        assert(got.found == ref.found && got.found);
        assert(got.bestX == 10 && got.bestY == 2);
        assert(got.bestX == ref.bestX && got.bestY == ref.bestY && got.bestRank == ref.bestRank);
    }

    // 4. Phase-1 HSV reject forcing Phase-2 fallback past many wrong-color candidates.
    {
        const int W = 40, H = 6;
        const std::array<uint8_t, 4> c = {0, 0, 255, 255};
        // Fill screen with a pattern that has zero-ish RGB error? Even better: pass a mismatched condHsvMean
        // so Phase 1 rejects the exact zero-error match at (0,0) and Phase 2 must find the valid patch.
        auto screen = makeUniformCondition(W, H, c);
        for (int y = 0; y < 4; ++y) {
            for (int x = 30; x < 34; ++x) {
                screen[(y * W + x) * 4 + 0] = 255;
                screen[(y * W + x) * 4 + 1] = 0;
                screen[(y * W + x) * 4 + 2] = 0;
                screen[(y * W + x) * 4 + 3] = 255;
            }
        }
        auto cond = makeUniformCondition(4, 4, c);
        const auto redHsv = hsvMeanFromConstant({255, 0, 0, 255}); // Force Phase-1 reject on blue!
        const auto ref = referenceBaselineFlatMatch(screen.data(), W * 4, W, H, 4, 4, cond.data(), 16, redHsv, 5);
        const auto got = findBestFlatTemplateMatch(screen.data(), W * 4, W, H, 4, 4, c, redHsv, 5, scratch);
        assert(got.found == ref.found && got.found);
        assert(got.bestX == 30 && got.bestY == 0);
        assert(got.bestX == ref.bestX && got.bestY == ref.bestY && got.bestRank == ref.bestRank);
        assert(!got.phase1Hit);
    }

    // 5. Exact float32 tie between sqdiff=0 and sqdiff=1 on a large template (64x64).
    {
        const int W = 70, H = 65;
        const std::array<uint8_t, 4> c = {128, 128, 128, 255};
        auto screen = makeUniformCondition(W, H, c);
        // Put 1-LSB error in top-left corner so (0,0) has sqdiff=1 (rounds to 1.0f!) and (1,0) has sqdiff=0.
        screen[0] = 129;
        auto cond = makeUniformCondition(64, 64, c);
        const auto hsv = hsvMeanFromConstant(c);
        const auto ref = referenceBaselineFlatMatch(screen.data(), W * 4, W, H, 64, 64, cond.data(), 64 * 4, hsv, 5);
        const auto got = findBestFlatTemplateMatch(screen.data(), W * 4, W, H, 64, 64, c, hsv, 5, scratch);
        assert(got.found == ref.found && got.found);
        assert(got.bestX == ref.bestX && got.bestY == ref.bestY && got.bestRank == ref.bestRank);
    }

    // 6. Full miss (no HSV-valid candidate).
    {
        const int W = 20, H = 20;
        const std::array<uint8_t, 4> c = {0, 0, 255, 255};
        auto screen = makeUniformCondition(W, H, {0, 255, 0, 255});
        auto cond = makeUniformCondition(5, 5, c);
        const auto hsv = hsvMeanFromConstant(c);
        const auto ref = referenceBaselineFlatMatch(screen.data(), W * 4, W, H, 5, 5, cond.data(), 20, hsv, 5);
        const auto got = findBestFlatTemplateMatch(screen.data(), W * 4, W, H, 5, 5, c, hsv, 5, scratch);
        assert(!ref.found && !got.found);
    }

    // 7. 300 randomized adversarial trials (with padded stride, all 4 channels, thresholds 0..100).
    std::mt19937 rng(20261229u);
    const std::array<int, 5> thresholds = {0, 1, 5, 20, 60};
    for (int trial = 0; trial < 300; ++trial) {
        const int W = 1 + static_cast<int>(rng() % 32);
        const int H = 1 + static_cast<int>(rng() % 24);
        const int tw = 1 + static_cast<int>(rng() % W);
        const int th = 1 + static_cast<int>(rng() % H);
        const size_t pad = (rng() % 4) * 4u;
        const size_t stride = static_cast<size_t>(W) * 4u + pad;

        std::vector<uint8_t> screen(stride * H);
        for (int y = 0; y < H; ++y) {
            for (int x = 0; x < W * 4; ++x) {
                screen[y * stride + x] = static_cast<uint8_t>(rng() & 0xFF);
            }
        }
        const std::array<uint8_t, 4> c = {
            static_cast<uint8_t>(rng() & 0xFF),
            static_cast<uint8_t>(rng() & 0xFF),
            static_cast<uint8_t>(rng() & 0xFF),
            static_cast<uint8_t>(rng() & 0xFF),
        };
        const bool injectExact = (rng() % 3) == 0;
        if (injectExact) {
            const int ix = static_cast<int>(rng() % (W - tw + 1));
            const int iy = static_cast<int>(rng() % (H - th + 1));
            for (int y = 0; y < th; ++y) {
                for (int x = 0; x < tw; ++x) {
                    std::memcpy(&screen[(iy + y) * stride + (ix + x) * 4], c.data(), 4);
                }
            }
        }

        const auto cond = makeUniformCondition(tw, th, c);
        const auto hsv = (rng() % 5 == 0)
                ? hsvMeanFromConstant({static_cast<uint8_t>(rng() & 0xFF), static_cast<uint8_t>(rng() & 0xFF), static_cast<uint8_t>(rng() & 0xFF), 255})
                : hsvMeanFromConstant(c);
        const int thr = thresholds[rng() % thresholds.size()];

        const auto ref = referenceBaselineFlatMatch(screen.data(), stride, W, H, tw, th, cond.data(), static_cast<size_t>(tw) * 4u, hsv, thr);
        const auto got = findBestFlatTemplateMatch(screen.data(), stride, W, H, tw, th, c, hsv, thr, scratch);
        assert(got.found == ref.found);
        if (ref.found) {
            assert(got.bestX == ref.bestX && got.bestY == ref.bestY);
            assert(got.bestRank == ref.bestRank);
        }
    }
    std::cout << "[PASS] 6 adversarial + 300 randomized parity trials (exact found/x/y/float32-rank)\n";
}

double percentileUs(std::vector<double>& samples, double p) {
    std::sort(samples.begin(), samples.end());
    const size_t idx = std::min(samples.size() - 1, static_cast<size_t>(std::floor(p * (samples.size() - 1))));
    return samples[idx];
}

void runBenchmarks() {
    constexpr int W = 1080;
    constexpr int H = 2400;
    constexpr size_t stride = W * 4u;
    std::vector<uint8_t> screen(stride * H);
    std::mt19937 rng(42u);
    for (size_t i = 0; i < screen.size(); ++i) {
        screen[i] = static_cast<uint8_t>(rng() & 0xFF);
    }

    const std::array<uint8_t, 4> c = {46, 175, 80, 255};
    const auto hsv = hsvMeanFromConstant(c);
    FlatSqdiffScratch scratch;

    struct Case {
        const char* name;
        int tw;
        int th;
        int mode; // 0 = phase1 exact hit at 90% Y, 1 = full miss (no match), 2 = phase2 reject->hit
        int iters;
    };
    const std::vector<Case> cases = {
        {"8x8_hit90", 8, 8, 0, 12},
        {"32x32_hit90", 32, 32, 0, 10},
        {"64x64_hit90", 64, 64, 0, 10},
        {"200x200_hit90", 200, 200, 0, 8},
        {"64x64_miss", 64, 64, 1, 8},
        {"64x64_phase2", 64, 64, 2, 8},
    };

    std::cout << "\n=== 1080x2400 Flat-Template Benchmark (Host AVX2/GCC -O3) ===\n";
    std::cout << std::left << std::setw(18) << "Case"
              << std::right << std::setw(12) << "Ref p50 ms"
              << std::setw(12) << "New p50 ms"
              << std::setw(12) << "New p95 ms"
              << std::setw(10) << "Speedup"
              << std::setw(12) << "New KB"
              << std::setw(12) << "Ref MB" << "\n";

    for (const auto& tc : cases) {
        auto frame = screen;
        const auto cond = makeUniformCondition(tc.tw, tc.th, c);
        std::array<double, 3> targetHsv = hsv;
        if (tc.mode == 0) {
            // Exact match at 90% down the screen.
            const int ix = W / 2 - tc.tw / 2;
            const int iy = static_cast<int>(H * 0.9) - tc.th;
            for (int y = 0; y < tc.th; ++y) {
                for (int x = 0; x < tc.tw; ++x) {
                    std::memcpy(&frame[(iy + y) * stride + (ix + x) * 4], c.data(), 4);
                }
            }
        } else if (tc.mode == 2) {
            // Put exact match at top (rejected by HSV target) and valid match near bottom.
            for (int y = 0; y < tc.th; ++y) {
                for (int x = 0; x < tc.tw; ++x) {
                    std::memcpy(&frame[y * stride + x * 4], c.data(), 4);
                }
            }
            const std::array<uint8_t, 4> red = {255, 0, 0, 255};
            targetHsv = hsvMeanFromConstant(red);
            const int ix = W / 2 - tc.tw / 2;
            const int iy = static_cast<int>(H * 0.9) - tc.th;
            for (int y = 0; y < tc.th; ++y) {
                for (int x = 0; x < tc.tw; ++x) {
                    std::memcpy(&frame[(iy + y) * stride + (ix + x) * 4], red.data(), 4);
                }
            }
        }

        // Measure NEW (all-dirty: flip 1 pixel outside match area per iter to prevent CPU caching illusions).
        std::vector<double> newMs;
        FlatSqdiffSearchResult lastGot;
        for (int i = 0; i < tc.iters; ++i) {
            frame[(H - 1) * stride + (W - 1) * 4] ^= 1;
            const auto t0 = std::chrono::steady_clock::now();
            lastGot = findBestFlatTemplateMatch(frame.data(), stride, W, H, tc.tw, tc.th, c, targetHsv, 5, scratch);
            const auto t1 = std::chrono::steady_clock::now();
            newMs.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
        }

        // Measure reference baseline once (or twice for small templates — brute force 200x200 is ~100B MACs).
        double refMs = 0.0;
        const double refMb = static_cast<double>((H - tc.th + 1) * (W - tc.tw + 1) * sizeof(float)) / (1024.0 * 1024.0);
        if (tc.tw <= 32) {
            const auto t0 = std::chrono::steady_clock::now();
            const auto ref = referenceBaselineFlatMatch(frame.data(), stride, W, H, tc.tw, tc.th, cond.data(), static_cast<size_t>(tc.tw) * 4u, targetHsv, 5);
            const auto t1 = std::chrono::steady_clock::now();
            refMs = std::chrono::duration<double, std::milli>(t1 - t0).count();
            assert(lastGot.found == ref.found);
            if (ref.found) assert(lastGot.bestX == ref.bestX && lastGot.bestY == ref.bestY);
        } else {
            // Extrapolate brute-force baseline from a single row strip (16 rows) so benchmark finishes in seconds.
            const int stripH = tc.th + 15;
            const auto t0 = std::chrono::steady_clock::now();
            (void)referenceBaselineFlatMatch(frame.data(), stride, W, stripH, tc.tw, tc.th, cond.data(), static_cast<size_t>(tc.tw) * 4u, targetHsv, 5);
            const auto t1 = std::chrono::steady_clock::now();
            const double stripMs = std::chrono::duration<double, std::milli>(t1 - t0).count();
            refMs = stripMs * (static_cast<double>(H - tc.th + 1) / 16.0);
        }

        const double p50 = percentileUs(newMs, 0.50);
        const double p95 = percentileUs(newMs, 0.95);
        std::cout << std::left << std::setw(18) << tc.name
                  << std::right << std::fixed << std::setprecision(2)
                  << std::setw(12) << refMs
                  << std::setw(12) << p50
                  << std::setw(12) << p95
                  << std::setw(9) << (refMs / p50) << "x"
                  << std::setw(12) << (static_cast<double>(lastGot.scratchBytes) / 1024.0)
                  << std::setw(12) << refMb << "\n";
    }
}

} // namespace

int main() {
    testHsvTableAll16M();
    testIsUniformRgba();
    testAdversarialParity();
    runBenchmarks();
    return 0;
}
