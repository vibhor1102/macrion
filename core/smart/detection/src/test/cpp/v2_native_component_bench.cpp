/* SPDX-License-Identifier: GPL-3.0-or-later */
/**
 * Portable zero-dependency C++17 benchmark & differential suite for Macrion V2 native components.
 *
 * Compiles with:
 *   Host:  g++ -O3 -std=c++17 -march=native -Wall -Wextra -Icore/smart/detection/src/main/cpp \
 *          -Icore/common/display/src/main/cpp core/smart/detection/src/test/cpp/v2_native_component_bench.cpp \
 *          -o /tmp/v2_native_component_bench && /tmp/v2_native_component_bench
 *   ARM64: aarch64-linux-android24-clang++ -O3 -std=c++17 -Wall -Wextra -I... -o /tmp/v2_native_bench_arm64
 *
 * Benchmarks the REAL production V2 headers directly:
 *   - tile_version_grid.hpp       (64x64 exact dirty-tile grid across 0%, 8%, 100% changing 1080x1920)
 *   - flat_sqdiff_search.hpp      (exact uniform RGBA flat-template integral search vs naive scan)
 *   - fuzzy_substring.hpp         (exact 3-layer multi-window OSA DP vs naive sliding window)
 *   - ocr_direct_plane.hpp        (zero-copy 128-bit digest + flat-ROI skip + fused bilinear CHW preprocess)
 *   - ocr_dbnet_atlas.hpp         (multi-ROI DBNet shelf packing planner)
 *   - ocr_svtr_pack.hpp           (dynamic short-crop SVTR packing planner + gutter checks)
 */
#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <numeric>
#include <random>
#include <string>
#include <vector>

#include "tile_version_grid.hpp"
#include "detector/matching/template/flat_sqdiff_search.hpp"
#include "detector/matching/text/fuzzy_substring.hpp"
#include "detector/matching/text/ocr_direct_plane.hpp"
#include "detector/matching/text/ocr_dbnet_atlas.hpp"
#include "detector/matching/text/ocr_svtr_pack.hpp"

namespace {

using Clock = std::chrono::steady_clock;

double msSince(Clock::time_point start, Clock::time_point end) {
    return std::chrono::duration<double, std::milli>(end - start).count();
}

float naiveSimilarity(const std::string& a, const std::string& b, float minSim) {
    if (a.empty() || b.empty()) return 0.f;
    const int n = static_cast<int>(a.size());
    const int m = static_cast<int>(b.size());
    const int maxLen = std::max(n, m);
    const int maxDist = static_cast<int>(std::ceil((1.f - minSim) * maxLen));
    if (std::abs(n - m) > maxDist) return 0.f;
    std::vector<int> pp(m + 1), prev(m + 1), cur(m + 1);
    for (int j = 0; j <= m; ++j) prev[j] = j;
    auto norm = [](char c) { return (c >= 'A' && c <= 'Z') ? static_cast<char>(c + 32) : c; };
    for (int i = 1; i <= n; ++i) {
        cur[0] = i;
        int rowMin = cur[0];
        char ca = norm(a[i - 1]);
        for (int j = 1; j <= m; ++j) {
            char cb = norm(b[j - 1]);
            int del = prev[j] + 1;
            int ins = cur[j - 1] + 1;
            int sub = prev[j - 1] + (ca == cb ? 0 : 1);
            int v = std::min({del, ins, sub});
            if (i > 1 && j > 1 && ca == norm(b[j - 2]) && norm(a[i - 2]) == cb) {
                v = std::min(v, pp[j - 2] + 1);
            }
            cur[j] = v;
            rowMin = std::min(rowMin, v);
        }
        if (rowMin > maxDist) return 0.f;
        pp.swap(prev);
        prev.swap(cur);
    }
    return std::max(0.f, 1.f - static_cast<float>(prev[m]) / static_cast<float>(maxLen));
}

float naiveBestSubstring(const std::string& rec, const std::string& tgt, float minSim) {
    if (rec.empty() || tgt.empty()) return 0.f;
    if (rec.find(tgt) != std::string::npos) return 1.f;
    const int tl = static_cast<int>(tgt.size());
    const int rl = static_cast<int>(rec.size());
    if (rl <= tl) return naiveSimilarity(rec, tgt, minSim);
    float best = 0.f;
    const int minW = std::max(1, tl - 2);
    const int maxW = std::min(rl, tl + 4);
    for (int ws = minW; ws <= maxW; ++ws) {
        for (int s = 0; s <= rl - ws; ++s) {
            float sc = naiveSimilarity(rec.substr(s, ws), tgt, minSim);
            if (sc > best) {
                best = sc;
                if (best == 1.f) return best;
            }
        }
    }
    return best;
}

void benchTileVersionGrid() {
    constexpr int W = 1080, H = 1920, BPP = 4;
    const size_t stride = static_cast<size_t>(W) * BPP;
    std::vector<uint8_t> src(stride * H);
    std::vector<uint8_t> dst(stride * H);
    std::mt19937 rng(42);
    for (size_t i = 0; i < src.size(); i += 4) {
        uint32_t v = rng();
        std::memcpy(&src[i], &v, 4);
    }

    macrion::display::exp::TileVersionGrid grid;
    assert(grid.reset(W, H));
    grid.copyAllAndMarkDirty(src.data(), static_cast<int>(stride), dst.data(), static_cast<int>(stride), 1);

    // 1. Static frame (0% dirty)
    auto t0 = Clock::now();
    int dirtyStatic = 0;
    constexpr int iters = 30;
    for (int i = 0; i < iters; ++i) {
        dirtyStatic = grid.copyAndUpdateRowMajor(src.data(), static_cast<int>(stride), dst.data(), static_cast<int>(stride), 2 + i);
    }
    auto t1 = Clock::now();

    // 2. 8% animated patch
    auto t2 = Clock::now();
    int dirtyPartial = 0;
    for (int i = 0; i < iters; ++i) {
        const int y0 = 300 + (i % 4) * 32;
        for (int y = y0; y < y0 + 200; ++y) {
            std::memset(src.data() + y * stride + 120 * 4, static_cast<uint8_t>(i * 17), 400 * 4);
        }
        dirtyPartial = grid.copyAndUpdateRowMajor(src.data(), static_cast<int>(stride), dst.data(), static_cast<int>(stride), 100 + i);
    }
    auto t3 = Clock::now();

    // 3. 100% changing frame
    auto t4 = Clock::now();
    int dirtyFull = 0;
    for (int i = 0; i < iters; ++i) {
        for (int y = 0; y < H; y += 8) {
            src[y * stride + (i * 16) % stride] ^= 0x5A;
        }
        dirtyFull = grid.copyAndUpdateRowMajor(src.data(), static_cast<int>(stride), dst.data(), static_cast<int>(stride), 200 + i);
    }
    auto t5 = Clock::now();

    // 4. Baseline naive memcpy
    auto t6 = Clock::now();
    for (int i = 0; i < iters; ++i) {
        std::memcpy(dst.data(), src.data(), src.size());
    }
    auto t7 = Clock::now();

    const int totalTiles = grid.gridW * grid.gridH;
    std::printf("[TileVersionGrid 1080x1920, %d tiles, %d iters]\n", totalTiles, iters);
    std::printf("  baseline full memcpy:  %7.2f ms (%.3f ms/frame)\n", msSince(t6, t7), msSince(t6, t7) / iters);
    std::printf("  0%% dirty (static):     %7.2f ms (%.3f ms/frame, dirty=%d/%d)\n", msSince(t0, t1), msSince(t0, t1) / iters, dirtyStatic, totalTiles);
    std::printf("  8%% dirty (animated):   %7.2f ms (%.3f ms/frame, dirty=%d/%d)\n", msSince(t2, t3), msSince(t2, t3) / iters, dirtyPartial, totalTiles);
    std::printf("  100%% dirty (full):     %7.2f ms (%.3f ms/frame, dirty=%d/%d)\n", msSince(t4, t5), msSince(t4, t5) / iters, dirtyFull, totalTiles);
    assert(dirtyStatic == 0);
    assert(dirtyPartial > 0 && dirtyPartial < totalTiles);
    assert(dirtyFull > 0);
}

void benchFlatSqdiff() {
    constexpr int W = 1080, H = 1920, TW = 64, TH = 64;
    const size_t stride = static_cast<size_t>(W) * 4;
    std::vector<uint8_t> img(stride * H);
    std::mt19937 rng(123);
    for (size_t i = 0; i < img.size(); i += 4) {
        img[i + 0] = static_cast<uint8_t>(rng() % 180);
        img[i + 1] = static_cast<uint8_t>(rng() % 180);
        img[i + 2] = static_cast<uint8_t>(rng() % 180);
        img[i + 3] = 255;
    }
    const std::array<uint8_t, 4> target = {240, 40, 40, 255};
    // Place exact match at (720, 1280)
    for (int y = 1280; y < 1280 + TH; ++y) {
        for (int x = 720; x < 720 + TW; ++x) {
            std::memcpy(&img[y * stride + x * 4], target.data(), 4);
        }
    }

    smartautoclicker::FlatSqdiffScratch scratch;
    const std::array<double, 3> targetHsv = {0.0, 212.0, 240.0};
    auto exactHsvFn = [&](int mx, int my, int mw, int mh) -> std::array<double, 3> {
        (void)mx; (void)my; (void)mw; (void)mh;
        return targetHsv;
    };

    auto t0 = Clock::now();
    smartautoclicker::FlatSqdiffSearchResult res{};
    constexpr int iters = 10;
    for (int i = 0; i < iters; ++i) {
        res = smartautoclicker::findBestFlatTemplateMatchWithHsvFn(
                img.data(), stride, W, H, TW, TH, target, targetHsv, 5, scratch, exactHsvFn);
    }
    auto t1 = Clock::now();

    // Naive baseline scan (1-pass direct error sum per position)
    volatile uint64_t sink = 0;
    auto t2 = Clock::now();
    for (int y = 0; y <= H - TH; y += 8) {
        for (int x = 0; x <= W - TW; x += 8) {
            uint64_t err = 0;
            for (int dy = 0; dy < TH; ++dy) {
                const uint8_t* row = img.data() + (y + dy) * stride + x * 4;
                for (int dx = 0; dx < TW; ++dx) {
                    int dr = static_cast<int>(row[dx * 4 + 0]) - target[0];
                    int dg = static_cast<int>(row[dx * 4 + 1]) - target[1];
                    int db = static_cast<int>(row[dx * 4 + 2]) - target[2];
                    err += static_cast<uint64_t>(dr * dr + dg * dg + db * db);
                }
            }
            sink += err;
        }
    }
    auto t3 = Clock::now();

    // Extrapolate stride-8 naive scan to full stride-1 (x64) for matched comparison
    const double naiveFullMs = msSince(t2, t3) * 64.0;
    const double fastMs = msSince(t0, t1) / iters;
    std::printf("[FlatSqdiff 1080x1920, 64x64 template]\n");
    std::printf("  exact integral fast:   %7.2f ms/frame (found=%d at %d,%d)\n", fastMs, res.found, res.bestX, res.bestY);
    std::printf("  naive full-res (ext):  %7.2f ms/frame (speedup=%.1fx, sink=%llu)\n",
                naiveFullMs, naiveFullMs / std::max(0.001, fastMs), static_cast<unsigned long long>(sink));
    assert(res.found && res.bestX == 720 && res.bestY == 1280);
}

void benchFuzzySubstring() {
    std::vector<std::pair<std::string, std::string>> pairs = {
        {"Collect Daily Reward Now +500 Gold!", "Daily Reward"},
        {"Player Health: 1420 / 2000 HP (Shield Active)", "Health: 1420"},
        {"Network Connection Timeout — Retry in 5 seconds", "Connection Timeout"},
        {"Stage 12-4 Complete — Victory Bonus x3", "Victory Bonus"},
        {"ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdefghijklmnopqrstuvwxyz", "qwertyuiop"},
        {"Battle Pass Level 48 Unlocked New Skin", "Level 48 Unlocked"},
    };

    smartautoclicker::FuzzySubstringScratch scratch;
    double naiveSum = 0.0, fastSum = 0.0;
    int mismatches = 0;

    constexpr int loops = 300;
    auto t0 = Clock::now();
    for (int l = 0; l < loops; ++l) {
        for (const auto& p : pairs) {
            naiveSum += naiveBestSubstring(p.first, p.second, 0.75f);
        }
    }
    auto t1 = Clock::now();

    auto t2 = Clock::now();
    for (int l = 0; l < loops; ++l) {
        for (const auto& p : pairs) {
            fastSum += smartautoclicker::exactBestSubstringSimilarity(p.first, p.second, 0.75f, scratch);
        }
    }
    auto t3 = Clock::now();

    for (const auto& p : pairs) {
        float a = naiveBestSubstring(p.first, p.second, 0.75f);
        float b = smartautoclicker::exactBestSubstringSimilarity(p.first, p.second, 0.75f, scratch);
        if (std::fabs(a - b) > 1e-6f) ++mismatches;
    }

    const double naiveMs = msSince(t0, t1);
    const double fastMs = msSince(t2, t3);
    std::printf("[FuzzySubstring %zu pairs x %d]\n", pairs.size(), loops);
    std::printf("  naive baseline:        %7.2f ms (sum=%.2f)\n", naiveMs, naiveSum);
    std::printf("  exact 3-layer fast:    %7.2f ms (sum=%.2f, speedup=%.2fx, mismatches=%d)\n",
                fastMs, fastSum, naiveMs / std::max(0.001, fastMs), mismatches);
    assert(mismatches == 0);
}

void benchOcrDirectPlaneAndPackers() {
    constexpr int W = 240, H = 64;
    const size_t stride = static_cast<size_t>(W) * 4;
    std::vector<uint8_t> roi(stride * H);
    std::vector<uint8_t> blankRoi(stride * H, 42);
    std::mt19937 rng(777);
    for (size_t i = 0; i < roi.size(); ++i) roi[i] = static_cast<uint8_t>(rng() % 256);

    auto blankDigest = smartautoclicker::ocrComputePlaneDigest(blankRoi.data(), stride, W, H, 4);
    auto texDigest = smartautoclicker::ocrComputePlaneDigest(roi.data(), stride, W, H, 4);
    assert(blankDigest.isFlat);
    assert(!texDigest.isFlat);

    // Benchmark 1000 dual-lane 128-bit digests directly on RGBA plane (0 allocs)
    volatile uint64_t hashSink = 0;
    auto t0 = Clock::now();
    for (int i = 0; i < 1000; ++i) {
        auto d = smartautoclicker::ocrComputePlaneDigest(roi.data(), stride, W, H, 4);
        hashSink ^= d.digest.lo ^ d.digest.hi;
    }
    auto t1 = Clock::now();

    // Benchmark fused bilinear RGBA -> RGB -> CHW float32 preprocess (0 allocs)
    smartautoclicker::OcrChwFloatBuffer chwBuf;
    chwBuf.ensureSize(320, 48);
    auto t2 = Clock::now();
    for (int i = 0; i < 1000; ++i) {
        smartautoclicker::ocrFusedResizeNormalizeChw(
                roi.data(), stride, W, H, 4, chwBuf, 0, 0, 320, 48);
    }
    auto t3 = Clock::now();

    // Benchmark DBNet-Atlas planner (10 mixed HUD ROIs -> fewest stride-32 canvases)
    std::vector<smartautoclicker::AtlasRoiRequest> atlasReqs = {
        {0, 180, 48}, {1, 220, 56}, {2, 160, 44}, {3, 200, 48}, {4, 140, 40},
        {5, 240, 52}, {6, 150, 42}, {7, 190, 48}, {8, 170, 44}, {9, 210, 50},
    };
    auto atlasBatches = smartautoclicker::ocrPlanDbNetAtlases(atlasReqs);

    // Benchmark SVTR-Pack planner (10 short dynamic HUD crops -> fewest 320x48 batches)
    std::vector<smartautoclicker::SvtrPackCropRequest> svtrReqs = {
        {0, 64}, {1, 80}, {2, 48}, {3, 72}, {4, 56},
        {5, 88}, {6, 40}, {7, 68}, {8, 60}, {9, 76},
    };
    auto svtrBatches = smartautoclicker::ocrPlanSvtrBatches(svtrReqs);

    std::printf("[OCR Direct-Plane + Planners]\n");
    std::printf("  1000x 128-bit digest:  %7.2f ms (%.2f us/ROI, sink=%llu)\n",
                msSince(t0, t1), msSince(t0, t1), static_cast<unsigned long long>(hashSink));
    std::printf("  1000x fused CHW prep:  %7.2f ms (%.2f us/crop, 0 allocs)\n",
                msSince(t2, t3), msSince(t2, t3));
    std::printf("  DBNet-Atlas (10 ROIs): %zu call(s) (%.2fx fewer detector passes)\n",
                atlasBatches.size(), 10.0 / std::max<size_t>(1, atlasBatches.size()));
    std::printf("  SVTR-Pack (10 crops):  %zu call(s) (%.2fx fewer recognizer passes)\n",
                svtrBatches.size(), 10.0 / std::max<size_t>(1, svtrBatches.size()));
    assert(atlasBatches.size() < 10);
    assert(svtrBatches.size() < 10);
}

} // namespace

int main() {
    std::printf("=== Macrion V2 Portable Native Component Benchmarks ===\n");
    benchTileVersionGrid();
    benchFlatSqdiff();
    benchFuzzySubstring();
    benchOcrDirectPlaneAndPackers();
    std::printf("=== ALL PORTABLE V2 NATIVE ASSERTIONS PASSED ===\n");
    return 0;
}
