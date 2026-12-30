/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
#ifndef MACRION_COLOR_RGB_TILE_CACHE_HPP
#define MACRION_COLOR_RGB_TILE_CACHE_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

#if defined(__AVX2__)
#include <immintrin.h>
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#endif

namespace smartautoclicker {

    enum class ColorMatchMode : uint8_t {
        /** Original OpenCV cv::mean path (default). */
        Baseline = 0,
        /**
         * Opt-in exact integer RGB-only tile-sum grid (32x32 uint32_t tiles + 16-entry
         * direct-mapped ROI-sum cache) with SIMD RGBA->RGB3 accumulation.
         * Uses exact integer RGB sums and IEEE-754 double division matching OpenCV's
         * `sum / area` mean formula (alpha ignored).
         */
        ExactTileCache = 1,
        /**
         * Opt-in mathematically proven early-exit interval lower bound for non-matching
         * cold ROIs. Guarantees exact boolean `detected`, but on early rejection `diff`
         * is a valid lower bound rather than the full-ROI mean difference. Callers that
         * display or log non-match `diff`/`confidenceRate` should use ExactTileCache.
         */
        ExactBoundEarlyExit = 2,
    };

    struct RgbSum {
        uint64_t r = 0;
        uint64_t g = 0;
        uint64_t b = 0;

        RgbSum& operator+=(const RgbSum& other) {
            r += other.r;
            g += other.g;
            b += other.b;
            return *this;
        }
    };

    struct ColorMatchEvalResult {
        bool valid = false;
        bool detected = false;
        bool earlyExited = false;
        double diff = 1.0;
        uint64_t pixelsScanned = 0;
    };

    inline double computeRgbMeanDiff(const RgbSum& sum, uint64_t area, const std::array<double, 3>& targetRgb) {
        if (area == 0) return 1.0;
        const double areaD = static_cast<double>(area);
        const double meanR = static_cast<double>(sum.r) / areaD;
        const double meanG = static_cast<double>(sum.g) / areaD;
        const double meanB = static_cast<double>(sum.b) / areaD;
        return (std::abs(meanR - targetRgb[0]) +
                std::abs(meanG - targetRgb[1]) +
                std::abs(meanB - targetRgb[2])) / (255.0 * 3.0);
    }

    /**
     * Exact lower bound on `(diff * 100.0)` after scanning `scanned` of `area` pixels.
     * Every unscanned pixel lies in `[0, 255]^3`, so the final sum for channel c lies
     * in `[sum_c, sum_c + 255 * (area - scanned)]`.
     */
    inline double computeRgbMinPossibleDiffPct(
            const RgbSum& partialSum,
            uint64_t scanned,
            uint64_t area,
            const std::array<double, 3>& targetRgb
    ) {
        if (area == 0 || scanned >= area) {
            return computeRgbMeanDiff(partialSum, area, targetRgb) * 100.0;
        }
        const double remainingMax = 255.0 * static_cast<double>(area - scanned);
        const double areaD = static_cast<double>(area);

        auto minChannelAbsDiff = [&](uint64_t s, double target) -> double {
            const double low = static_cast<double>(s);
            const double high = low + remainingMax;
            const double targetSum = target * areaD;
            if (targetSum < low) return low - targetSum;
            if (targetSum > high) return targetSum - high;
            return 0.0;
        };

        const double minAbsSum =
                minChannelAbsDiff(partialSum.r, targetRgb[0]) +
                minChannelAbsDiff(partialSum.g, targetRgb[1]) +
                minChannelAbsDiff(partialSum.b, targetRgb[2]);
        return (minAbsSum / (areaD * (255.0 * 3.0))) * 100.0;
    }

    /** Portable exact scalar RGBA->RGB3 row sum (ignores alpha completely). */
    inline RgbSum sumRgbaRowToRgbScalar(const uint8_t* row, int width) {
        uint64_t r = 0, g = 0, b = 0;
        int x = 0;
        for (; x + 3 < width; x += 4) {
            const uint8_t* p = row + static_cast<size_t>(x) * 4u;
            r += p[0] + p[4] + p[8] + p[12];
            g += p[1] + p[5] + p[9] + p[13];
            b += p[2] + p[6] + p[10] + p[14];
        }
        for (; x < width; ++x) {
            const uint8_t* p = row + static_cast<size_t>(x) * 4u;
            r += p[0];
            g += p[1];
            b += p[2];
        }
        return {r, g, b};
    }

    /** SIMD-accelerated exact RGBA->RGB3 row sum (AVX2 / NEON / scalar fallback). */
    inline RgbSum sumRgbaRowToRgb(const uint8_t* row, int width) {
        if (width <= 0) return {};

#if defined(__AVX2__)
        const __m256i zero = _mm256_setzero_si256();
        const __m256i rMask = _mm256_setr_epi8(
                0, 4, 8, 12, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
                0, 4, 8, 12, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1);
        const __m256i gMask = _mm256_setr_epi8(
                1, 5, 9, 13, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
                1, 5, 9, 13, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1);
        const __m256i bMask = _mm256_setr_epi8(
                2, 6, 10, 14, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
                2, 6, 10, 14, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1);

        __m256i accR = zero;
        __m256i accG = zero;
        __m256i accB = zero;

        int x = 0;
        for (; x + 7 < width; x += 8) {
            const __m256i px = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(row + static_cast<size_t>(x) * 4u));
            accR = _mm256_add_epi64(accR, _mm256_sad_epu8(_mm256_shuffle_epi8(px, rMask), zero));
            accG = _mm256_add_epi64(accG, _mm256_sad_epu8(_mm256_shuffle_epi8(px, gMask), zero));
            accB = _mm256_add_epi64(accB, _mm256_sad_epu8(_mm256_shuffle_epi8(px, bMask), zero));
        }

        alignas(32) uint64_t rLanes[4];
        alignas(32) uint64_t gLanes[4];
        alignas(32) uint64_t bLanes[4];
        _mm256_store_si256(reinterpret_cast<__m256i*>(rLanes), accR);
        _mm256_store_si256(reinterpret_cast<__m256i*>(gLanes), accG);
        _mm256_store_si256(reinterpret_cast<__m256i*>(bLanes), accB);

        RgbSum out{
                rLanes[0] + rLanes[2],
                gLanes[0] + gLanes[2],
                bLanes[0] + bLanes[2],
        };
        if (x < width) {
            out += sumRgbaRowToRgbScalar(row + static_cast<size_t>(x) * 4u, width - x);
        }
        return out;
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
        uint32x4_t accR32 = vdupq_n_u32(0);
        uint32x4_t accG32 = vdupq_n_u32(0);
        uint32x4_t accB32 = vdupq_n_u32(0);
        RgbSum out{};

        int x = 0;
        // Flush uint32x4_t accumulators before any possibility of overflow on ultra-wide rows.
        constexpr int kFlushPixels = 16 * 1024;
        while (x + 15 < width) {
            const int chunkEnd = std::min(width - 15, x + kFlushPixels);
            for (; x < chunkEnd; x += 16) {
                const uint8x16x4_t px = vld4q_u8(row + static_cast<size_t>(x) * 4u);
                accR32 = vpadalq_u16(accR32, vpaddlq_u8(px.val[0]));
                accG32 = vpadalq_u16(accG32, vpaddlq_u8(px.val[1]));
                accB32 = vpadalq_u16(accB32, vpaddlq_u8(px.val[2]));
            }
#if defined(__aarch64__)
            out.r += vaddvq_u32(accR32);
            out.g += vaddvq_u32(accG32);
            out.b += vaddvq_u32(accB32);
#else
            out.r += static_cast<uint64_t>(vgetq_lane_u32(accR32, 0)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accR32, 1)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accR32, 2)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accR32, 3));
            out.g += static_cast<uint64_t>(vgetq_lane_u32(accG32, 0)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accG32, 1)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accG32, 2)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accG32, 3));
            out.b += static_cast<uint64_t>(vgetq_lane_u32(accB32, 0)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accB32, 1)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accB32, 2)) +
                     static_cast<uint64_t>(vgetq_lane_u32(accB32, 3));
#endif
            accR32 = vdupq_n_u32(0);
            accG32 = vdupq_n_u32(0);
            accB32 = vdupq_n_u32(0);
        }

        if (x < width) {
            out += sumRgbaRowToRgbScalar(row + static_cast<size_t>(x) * 4u, width - x);
        }
        return out;
#else
        return sumRgbaRowToRgbScalar(row, width);
#endif
    }

    /** Direct exact SIMD RGBA->RGB3 sum over a rectangular sub-region. */
    inline RgbSum sumRgbaRectToRgb(
            const uint8_t* rgbaData,
            size_t rowStrideBytes,
            int x,
            int y,
            int w,
            int h
    ) {
        if (!rgbaData || w <= 0 || h <= 0) return {};
        RgbSum total{};
        const uint8_t* row = rgbaData + static_cast<size_t>(y) * rowStrideBytes + static_cast<size_t>(x) * 4u;
        for (int ry = 0; ry < h; ++ry) {
            total += sumRgbaRowToRgb(row, w);
            row += rowStrideBytes;
        }
        return total;
    }

    /**
     * Exact single-frame lazy 32x32 RGB tile-sum cache with a 16-entry direct-mapped
     * ROI-sum cache. Zero extra memory allocation after warm-up; O(1) generation-based
     * frame invalidation.
     */
    class ExactRgbTileSumCache {
    public:
        static constexpr int kTileSize = 32;
        static constexpr size_t kRoiCacheSize = 16;

        struct TileEntry {
            uint32_t r = 0;
            uint32_t g = 0;
            uint32_t b = 0;
            uint32_t gen = 0;
        };

        struct RoiCacheEntry {
            int x = 0;
            int y = 0;
            int w = 0;
            int h = 0;
            uint32_t gen = 0;
            RgbSum sum{};
        };

        void bindFrame(
                const uint8_t* rgbaData,
                int width,
                int height,
                size_t rowStrideBytes,
                uint64_t frameId
        ) {
            if (!rgbaData || width <= 0 || height <= 0 || rowStrideBytes < static_cast<size_t>(width) * 4u) {
                reset();
                return;
            }

            const bool sameFrame =
                    frameId != 0 &&
                    frameId == boundFrameId &&
                    rgbaData == boundData &&
                    width == boundWidth &&
                    height == boundHeight &&
                    rowStrideBytes == boundRowStride;
            if (sameFrame) return;

            const bool geometryChanged = (width != boundWidth || height != boundHeight);
            boundData = rgbaData;
            boundWidth = width;
            boundHeight = height;
            boundRowStride = rowStrideBytes;
            boundFrameId = frameId;

            if (geometryChanged) {
                tilesX = (width + kTileSize - 1) / kTileSize;
                tilesY = (height + kTileSize - 1) / kTileSize;
                tiles.assign(static_cast<size_t>(tilesX) * static_cast<size_t>(tilesY), TileEntry{});
                roiCache.fill(RoiCacheEntry{});
                currentGen = 1u;
            } else {
                advanceGeneration();
            }
        }

        void reset() {
            boundData = nullptr;
            boundWidth = 0;
            boundHeight = 0;
            boundRowStride = 0;
            boundFrameId = 0;
            tilesX = 0;
            tilesY = 0;
            currentGen = 1u;
            tiles.clear();
            roiCache.fill(RoiCacheEntry{});
        }

        [[nodiscard]] size_t memoryBytes() const {
            return tiles.capacity() * sizeof(TileEntry) + sizeof(roiCache);
        }

        [[nodiscard]] bool isValidRoi(int x, int y, int w, int h) const {
            if (!boundData || w <= 0 || h <= 0 || x < 0 || y < 0) return false;
            return static_cast<int64_t>(x) + w <= boundWidth &&
                    static_cast<int64_t>(y) + h <= boundHeight;
        }

        /**
         * Returns the exact RGB sum for ROI [x, y, w, h] within the currently bound frame.
         * Out-of-bounds or invalid ROIs return {0, 0, 0} with `pixelsScanned = 0`.
         */
        RgbSum queryRect(int x, int y, int w, int h, uint64_t* pixelsScannedOut = nullptr) {
            if (pixelsScannedOut) *pixelsScannedOut = 0;
            if (!isValidRoi(x, y, w, h)) return {};

            // 1. Check 16-entry direct-mapped exact ROI-sum cache.
            const size_t slot = hashRoi(x, y, w, h) & (kRoiCacheSize - 1u);
            RoiCacheEntry& cached = roiCache[slot];
            if (cached.gen == currentGen &&
                    cached.x == x && cached.y == y &&
                    cached.w == w && cached.h == h) {
                return cached.sum;
            }

            const int xEnd = x + w;
            const int yEnd = y + h;

            // 2. Compute aligned interior tile bounds: [interiorX0, interiorX1) x [interiorY0, interiorY1).
            const int tx0 = (x + kTileSize - 1) / kTileSize;
            const int tx1 = xEnd / kTileSize;
            const int ty0 = (y + kTileSize - 1) / kTileSize;
            const int ty1 = yEnd / kTileSize;

            uint64_t scanned = 0;
            RgbSum total{};

            if (tx0 >= tx1 || ty0 >= ty1) {
                // Small or strip ROI contains no complete 32x32 tile; scan directly with SIMD.
                total = sumRgbaRectToRgb(boundData, boundRowStride, x, y, w, h);
                scanned = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
            } else {
                const int interiorX0 = tx0 * kTileSize;
                const int interiorX1 = tx1 * kTileSize;
                const int interiorY0 = ty0 * kTileSize;
                const int interiorY1 = ty1 * kTileSize;

                // Top partial strip (full width).
                if (y < interiorY0) {
                    const int stripH = interiorY0 - y;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, y, w, stripH);
                    scanned += static_cast<uint64_t>(w) * static_cast<uint64_t>(stripH);
                }
                // Bottom partial strip (full width).
                if (interiorY1 < yEnd) {
                    const int stripH = yEnd - interiorY1;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, interiorY1, w, stripH);
                    scanned += static_cast<uint64_t>(w) * static_cast<uint64_t>(stripH);
                }
                // Left partial strip (interior rows only).
                const int interiorH = interiorY1 - interiorY0;
                if (x < interiorX0) {
                    const int stripW = interiorX0 - x;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, interiorY0, stripW, interiorH);
                    scanned += static_cast<uint64_t>(stripW) * static_cast<uint64_t>(interiorH);
                }
                // Right partial strip (interior rows only).
                if (interiorX1 < xEnd) {
                    const int stripW = xEnd - interiorX1;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, interiorX1, interiorY0, stripW, interiorH);
                    scanned += static_cast<uint64_t>(stripW) * static_cast<uint64_t>(interiorH);
                }

                // Interior full 32x32 tiles (each computed at most once per frame).
                for (int ty = ty0; ty < ty1; ++ty) {
                    const size_t rowOffset = static_cast<size_t>(ty) * static_cast<size_t>(tilesX);
                    for (int tx = tx0; tx < tx1; ++tx) {
                        TileEntry& tile = tiles[rowOffset + static_cast<size_t>(tx)];
                        if (tile.gen != currentGen) {
                            const RgbSum tileSum = sumRgbaRectToRgb(
                                    boundData,
                                    boundRowStride,
                                    tx * kTileSize,
                                    ty * kTileSize,
                                    kTileSize,
                                    kTileSize);
                            tile.r = static_cast<uint32_t>(tileSum.r);
                            tile.g = static_cast<uint32_t>(tileSum.g);
                            tile.b = static_cast<uint32_t>(tileSum.b);
                            tile.gen = currentGen;
                            scanned += static_cast<uint64_t>(kTileSize) * static_cast<uint64_t>(kTileSize);
                        }
                        total.r += tile.r;
                        total.g += tile.g;
                        total.b += tile.b;
                    }
                }
            }

            cached = RoiCacheEntry{x, y, w, h, currentGen, total};
            if (pixelsScannedOut) *pixelsScannedOut = scanned;
            return total;
        }

        /** Evaluates a color condition using the exact tile/ROI cache. */
        ColorMatchEvalResult matchColorExact(
                int x,
                int y,
                int w,
                int h,
                const std::array<double, 3>& targetRgb,
                int threshold
        ) {
            if (!isValidRoi(x, y, w, h)) return {};
            uint64_t scanned = 0;
            const RgbSum sum = queryRect(x, y, w, h, &scanned);
            const uint64_t area = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
            const double diff = computeRgbMeanDiff(sum, area, targetRgb);
            return {
                    .valid = true,
                    .detected = (diff * 100.0) <= threshold,
                    .earlyExited = false,
                    .diff = diff,
                    .pixelsScanned = scanned,
            };
        }

        /**
         * Evaluates a color condition using exact early-exit lower-bound pruning.
         * Checks the exact interval lower bound every `chunkRows` rows when the ROI
         * is not already in the ROI cache.
         */
        ColorMatchEvalResult matchColorExactBoundEarlyExit(
                int x,
                int y,
                int w,
                int h,
                const std::array<double, 3>& targetRgb,
                int threshold,
                int chunkRows = 16
        ) {
            if (!isValidRoi(x, y, w, h)) return {};

            // Always take an O(1) exact cache hit if available.
            const size_t slot = hashRoi(x, y, w, h) & (kRoiCacheSize - 1u);
            const RoiCacheEntry& cached = roiCache[slot];
            if (cached.gen == currentGen &&
                    cached.x == x && cached.y == y &&
                    cached.w == w && cached.h == h) {
                const uint64_t area = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
                const double diff = computeRgbMeanDiff(cached.sum, area, targetRgb);
                return {true, (diff * 100.0) <= threshold, false, diff, 0};
            }

            if (threshold >= 100 || chunkRows <= 0) {
                return matchColorExact(x, y, w, h, targetRgb, threshold);
            }

            const uint64_t area = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
            // Tiny ROIs finish faster without bound-check overhead.
            if (area <= static_cast<uint64_t>(kTileSize) * static_cast<uint64_t>(kTileSize)) {
                return matchColorExact(x, y, w, h, targetRgb, threshold);
            }

            constexpr double kRoundingSafetyMargin = 1e-9;
            RgbSum partial{};
            uint64_t scanned = 0;
            const uint8_t* row = boundData + static_cast<size_t>(y) * boundRowStride + static_cast<size_t>(x) * 4u;

            for (int ry = 0; ry < h; ) {
                const int rowsThisChunk = std::min(chunkRows, h - ry);
                for (int i = 0; i < rowsThisChunk; ++i) {
                    partial += sumRgbaRowToRgb(row, w);
                    row += boundRowStride;
                }
                ry += rowsThisChunk;
                scanned += static_cast<uint64_t>(rowsThisChunk) * static_cast<uint64_t>(w);

                if (ry < h) {
                    const double minDiffPct = computeRgbMinPossibleDiffPct(partial, scanned, area, targetRgb);
                    if (minDiffPct > static_cast<double>(threshold) + kRoundingSafetyMargin) {
                        return {
                                .valid = true,
                                .detected = false,
                                .earlyExited = true,
                                .diff = minDiffPct / 100.0,
                                .pixelsScanned = scanned,
                        };
                    }
                }
            }

            // Full scan completed: populate the exact ROI cache entry too.
            roiCache[slot] = RoiCacheEntry{x, y, w, h, currentGen, partial};
            const double diff = computeRgbMeanDiff(partial, area, targetRgb);
            return {
                    .valid = true,
                    .detected = (diff * 100.0) <= threshold,
                    .earlyExited = false,
                    .diff = diff,
                    .pixelsScanned = scanned,
            };
        }

    private:
        void advanceGeneration() {
            ++currentGen;
            if (currentGen == 0u) {
                currentGen = 1u;
                for (auto& tile : tiles) tile.gen = 0u;
                for (auto& entry : roiCache) entry.gen = 0u;
            }
        }

        static size_t hashRoi(int x, int y, int w, int h) {
            uint64_t h1 = static_cast<uint32_t>(x);
            uint64_t h2 = static_cast<uint32_t>(y);
            uint64_t h3 = static_cast<uint32_t>(w);
            uint64_t h4 = static_cast<uint32_t>(h);
            uint64_t mix = (h1 * 0x9E3779B185EBCA87ULL) ^
                           (h2 * 0xC2B2AE3D27D4EB4FULL) ^
                           (h3 * 0x165667B19E3779F9ULL) ^
                           (h4 * 0x27D4EB2F165667C5ULL);
            return static_cast<size_t>(mix ^ (mix >> 32));
        }

        const uint8_t* boundData = nullptr;
        int boundWidth = 0;
        int boundHeight = 0;
        size_t boundRowStride = 0;
        uint64_t boundFrameId = 0;
        int tilesX = 0;
        int tilesY = 0;
        uint32_t currentGen = 1u;
        std::vector<TileEntry> tiles;
        std::array<RoiCacheEntry, kRoiCacheSize> roiCache{};
    };

} // namespace smartautoclicker

#endif // MACRION_COLOR_RGB_TILE_CACHE_HPP
