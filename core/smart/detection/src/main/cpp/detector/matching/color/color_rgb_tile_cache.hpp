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
         * Opt-in exact integer RGB-only tile-sum grid (16x16 uint16_t tiles + 64-entry
         * direct-mapped ROI-sum cache) with SIMD RGBA->RGB3 accumulation.
         * Uses exact integer RGB sums and `sum * (1.0 / area)` matching OpenCV 4.13's
         * `cv::mean` rounding (0/6000 channel mismatches verified against real OpenCV).
         */
        ExactTileCache = 1,
        /**
         * Opt-in decision-only mode combining the exact tile cache with closed-interval
         * lower-bound early rejection. Guarantees exact boolean `detected`, but on early
         * rejection `diff` stores a valid lower bound rather than the full-ROI mean diff.
         * Callers that display or log non-match `diff`/`confidenceRate` should use ExactTileCache.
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

    struct DirtyRect {
        int x = 0;
        int y = 0;
        int w = 0;
        int h = 0;
    };

    struct ColorMatchEvalResult {
        bool valid = false;
        bool detected = false;
        bool earlyExited = false;
        double diff = 1.0;
        uint64_t pixelsScanned = 0;
    };

    /**
     * Matches OpenCV 4.13.0 cv::mean's exact `sum * (1.0 / area)` rounding.
     * Verified against real libopencv_core.so.4.13.0: 0/6000 channel mismatches
     * (vs 1964/6000 mismatches for `sum / area`).
     */
    inline double computeRgbMeanDiff(const RgbSum& sum, uint64_t area, const std::array<double, 3>& targetRgb) {
        if (area == 0) return 1.0;
        const double invArea = 1.0 / static_cast<double>(area);
        const double meanR = static_cast<double>(sum.r) * invArea;
        const double meanG = static_cast<double>(sum.g) * invArea;
        const double meanB = static_cast<double>(sum.b) * invArea;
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

    /** Portable exact scalar RGBA->RGB3 sum (ignores alpha completely). */
    inline RgbSum sumRgbaRowToRgbScalar(const uint8_t* row, size_t count) {
        uint64_t r = 0, g = 0, b = 0;
        size_t x = 0;
        for (; x + 3 < count; x += 4) {
            const uint8_t* p = row + x * 4u;
            r += p[0] + p[4] + p[8] + p[12];
            g += p[1] + p[5] + p[9] + p[13];
            b += p[2] + p[6] + p[10] + p[14];
        }
        for (; x < count; ++x) {
            const uint8_t* p = row + x * 4u;
            r += p[0];
            g += p[1];
            b += p[2];
        }
        return {r, g, b};
    }

    /**
     * SIMD-accelerated exact RGBA->RGB3 sum over `count` contiguous pixels.
     * Uses 4x-unrolled `pmovzxbw` + `paddw` uint16x16 accumulators on AVX2
     * (flushing every 512 px; each uint16 lane accumulates <= 64 px, max 16320 <= 65535),
     * and `vld4q_u8` + `vpaddlq_u8` + `vpadalq_u16` on NEON (both ARMv7 and AArch64).
     */
    inline RgbSum sumRgbaContiguousToRgb(const uint8_t* data, size_t count) {
        if (count == 0) return {};

#if defined(__AVX2__)
        RgbSum out{};
        size_t x = 0;
        const __m256i zero = _mm256_setzero_si256();
        constexpr size_t kFlushPixels = 512;

        while (x + 15 < count) {
            __m256i acc0 = zero;
            __m256i acc1 = zero;
            const size_t chunkEnd = std::min(count - 15, x + kFlushPixels);
            for (; x < chunkEnd; x += 16) {
                const uint8_t* p = data + x * 4u;
                acc0 = _mm256_add_epi16(acc0, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p))));
                acc1 = _mm256_add_epi16(acc1, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 16))));
                acc0 = _mm256_add_epi16(acc0, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 32))));
                acc1 = _mm256_add_epi16(acc1, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 48))));
            }
            const __m256i a0Lo = _mm256_cvtepu16_epi32(_mm256_castsi256_si128(acc0));
            const __m256i a0Hi = _mm256_cvtepu16_epi32(_mm256_extracti128_si256(acc0, 1));
            const __m256i a1Lo = _mm256_cvtepu16_epi32(_mm256_castsi256_si128(acc1));
            const __m256i a1Hi = _mm256_cvtepu16_epi32(_mm256_extracti128_si256(acc1, 1));
            const __m256i sum32 = _mm256_add_epi32(_mm256_add_epi32(a0Lo, a0Hi), _mm256_add_epi32(a1Lo, a1Hi));
            alignas(32) uint32_t s[8];
            _mm256_store_si256(reinterpret_cast<__m256i*>(s), sum32);
            out.r += static_cast<uint64_t>(s[0]) + s[4];
            out.g += static_cast<uint64_t>(s[1]) + s[5];
            out.b += static_cast<uint64_t>(s[2]) + s[6];
        }
        if (x < count) {
            out += sumRgbaRowToRgbScalar(data + x * 4u, count - x);
        }
        return out;
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
        uint32x4_t accR32 = vdupq_n_u32(0);
        uint32x4_t accG32 = vdupq_n_u32(0);
        uint32x4_t accB32 = vdupq_n_u32(0);
        RgbSum out{};

        size_t x = 0;
        constexpr size_t kFlushPixels = 16 * 1024;
        while (x + 15 < count) {
            const size_t chunkEnd = std::min(count - 15, x + kFlushPixels);
            for (; x < chunkEnd; x += 16) {
                const uint8x16x4_t px = vld4q_u8(data + x * 4u);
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
        if (x < count) {
            out += sumRgbaRowToRgbScalar(data + x * 4u, count - x);
        }
        return out;
#else
        return sumRgbaRowToRgbScalar(data, count);
#endif
    }

    inline RgbSum sumRgbaRowToRgb(const uint8_t* row, int width) {
        return width > 0 ? sumRgbaContiguousToRgb(row, static_cast<size_t>(width)) : RgbSum{};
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
        const uint8_t* start = rgbaData + static_cast<size_t>(y) * rowStrideBytes + static_cast<size_t>(x) * 4u;
        // Fast path: when rows are contiguous, run a single uninterrupted SIMD pass (no per-row flush).
        if (rowStrideBytes == static_cast<size_t>(w) * 4u) {
            return sumRgbaContiguousToRgb(start, static_cast<size_t>(w) * static_cast<size_t>(h));
        }

        RgbSum total{};
        const uint8_t* row = start;
#if defined(__AVX2__)
        // Keep uint16x16 accumulators alive across multiple rows when w is small/medium.
        const __m256i zero = _mm256_setzero_si256();
        if (w >= 16) {
            __m256i acc0 = zero;
            __m256i acc1 = zero;
            int pxInAcc = 0;
            auto flush = [&]() {
                const __m256i a0Lo = _mm256_cvtepu16_epi32(_mm256_castsi256_si128(acc0));
                const __m256i a0Hi = _mm256_cvtepu16_epi32(_mm256_extracti128_si256(acc0, 1));
                const __m256i a1Lo = _mm256_cvtepu16_epi32(_mm256_castsi256_si128(acc1));
                const __m256i a1Hi = _mm256_cvtepu16_epi32(_mm256_extracti128_si256(acc1, 1));
                const __m256i sum32 = _mm256_add_epi32(_mm256_add_epi32(a0Lo, a0Hi), _mm256_add_epi32(a1Lo, a1Hi));
                alignas(32) uint32_t s[8];
                _mm256_store_si256(reinterpret_cast<__m256i*>(s), sum32);
                total.r += static_cast<uint64_t>(s[0]) + s[4];
                total.g += static_cast<uint64_t>(s[1]) + s[5];
                total.b += static_cast<uint64_t>(s[2]) + s[6];
                acc0 = zero;
                acc1 = zero;
                pxInAcc = 0;
            };
            const int vecWidth = w & ~15;
            const bool hasTail = (vecWidth < w);
            for (int ry = 0; ry < h; ++ry) {
                for (int rx = 0; rx < vecWidth; rx += 16) {
                    if (pxInAcc >= 496) flush();
                    const uint8_t* p = row + static_cast<size_t>(rx) * 4u;
                    acc0 = _mm256_add_epi16(acc0, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p))));
                    acc1 = _mm256_add_epi16(acc1, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 16))));
                    acc0 = _mm256_add_epi16(acc0, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 32))));
                    acc1 = _mm256_add_epi16(acc1, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p + 48))));
                    pxInAcc += 16;
                }
                if (hasTail) {
                    total += sumRgbaRowToRgbScalar(row + static_cast<size_t>(vecWidth) * 4u, static_cast<size_t>(w - vecWidth));
                }
                row += rowStrideBytes;
            }
            if (pxInAcc > 0) flush();
            return total;
        }
#endif
        for (int ry = 0; ry < h; ++ry) {
            total += sumRgbaContiguousToRgb(row, static_cast<size_t>(w));
            row += rowStrideBytes;
        }
        return total;
    }

    /** Specialized zero-flush exact 16x16 tile sum (256 pixels * 255 = 65280 <= UINT16_MAX). */
    inline RgbSum sumRgbaTile16x16(const uint8_t* rgbaData, size_t rowStrideBytes, int x, int y) {
        const uint8_t* row = rgbaData + static_cast<size_t>(y) * rowStrideBytes + static_cast<size_t>(x) * 4u;
#if defined(__AVX2__)
        const __m256i zero = _mm256_setzero_si256();
        __m256i acc0 = zero;
        __m256i acc1 = zero;
        // 16 rows * 16 px = 256 px total (128 px per accumulator -> max 32640 <= 65535).
        for (int ry = 0; ry < 16; ++ry) {
            acc0 = _mm256_add_epi16(acc0, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(row))));
            acc1 = _mm256_add_epi16(acc1, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(row + 16))));
            acc0 = _mm256_add_epi16(acc0, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(row + 32))));
            acc1 = _mm256_add_epi16(acc1, _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(row + 48))));
            row += rowStrideBytes;
        }
        const __m256i a0Lo = _mm256_cvtepu16_epi32(_mm256_castsi256_si128(acc0));
        const __m256i a0Hi = _mm256_cvtepu16_epi32(_mm256_extracti128_si256(acc0, 1));
        const __m256i a1Lo = _mm256_cvtepu16_epi32(_mm256_castsi256_si128(acc1));
        const __m256i a1Hi = _mm256_cvtepu16_epi32(_mm256_extracti128_si256(acc1, 1));
        const __m256i sum32 = _mm256_add_epi32(_mm256_add_epi32(a0Lo, a0Hi), _mm256_add_epi32(a1Lo, a1Hi));
        alignas(32) uint32_t s[8];
        _mm256_store_si256(reinterpret_cast<__m256i*>(s), sum32);
        return {
                static_cast<uint64_t>(s[0]) + s[4],
                static_cast<uint64_t>(s[1]) + s[5],
                static_cast<uint64_t>(s[2]) + s[6],
        };
#elif defined(__ARM_NEON) || defined(__ARM_NEON__)
        uint16x8_t accR = vdupq_n_u16(0);
        uint16x8_t accG = vdupq_n_u16(0);
        uint16x8_t accB = vdupq_n_u16(0);
        for (int ry = 0; ry < 16; ++ry) {
            const uint8x16x4_t px = vld4q_u8(row);
            accR = vaddq_u16(accR, vpaddlq_u8(px.val[0]));
            accG = vaddq_u16(accG, vpaddlq_u8(px.val[1]));
            accB = vaddq_u16(accB, vpaddlq_u8(px.val[2]));
            row += rowStrideBytes;
        }
#if defined(__aarch64__)
        return {
                vaddlvq_u16(accR),
                vaddlvq_u16(accG),
                vaddlvq_u16(accB),
        };
#else
        auto sumU16x8 = [](uint16x8_t v) -> uint64_t {
            const uint32x4_t p32 = vpaddlq_u16(v);
            return static_cast<uint64_t>(vgetq_lane_u32(p32, 0)) +
                   static_cast<uint64_t>(vgetq_lane_u32(p32, 1)) +
                   static_cast<uint64_t>(vgetq_lane_u32(p32, 2)) +
                   static_cast<uint64_t>(vgetq_lane_u32(p32, 3));
        };
        return {sumU16x8(accR), sumU16x8(accG), sumU16x8(accB)};
#endif
#else
        RgbSum total{};
        for (int ry = 0; ry < 16; ++ry) {
            total += sumRgbaRowToRgbScalar(row, 16);
            row += rowStrideBytes;
        }
        return total;
#endif
    }

    /**
     * Exact lazy 16x16 RGB tile-sum cache with:
     *  - O(1) generation-counter full invalidation on new frames
     *  - Incremental dirty-rect invalidation (`bindFrameWithDirtyRects`) preserving unchanged tiles
     *  - 64-entry direct-mapped exact ROI-sum cache
     *  - Tile-cache-backed interval lower-bound early rejection
     */
    class ExactRgbTileSumCache {
    public:
        static constexpr int kTileSize = 16;
        static constexpr size_t kRoiCacheSize = 64;

        // Each 16x16 tile max channel sum is 256 * 255 = 65280, exact in uint16_t.
        // Total entry size = 12 bytes (122 KiB for 1080x2400 vs 9.9 MiB frame).
        struct TileEntry {
            uint16_t r = 0;
            uint16_t g = 0;
            uint16_t b = 0;
            uint16_t pad = 0;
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

        /** Binds a frame, lazily invalidating all cached tiles when `frameId` or pointer changes. */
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
                allocateGrid(width, height);
            } else {
                advanceGeneration();
            }
        }

        /**
         * Binds a new frame that shares the same dimensions/stride as the previous frame,
         * invalidating only the tiles and cached ROIs intersecting `dirtyRects`.
         * Callers MUST guarantee all pixel modifications lie within `dirtyRects`.
         */
        void bindFrameWithDirtyRects(
                const uint8_t* rgbaData,
                int width,
                int height,
                size_t rowStrideBytes,
                uint64_t frameId,
                const std::vector<DirtyRect>& dirtyRects
        ) {
            if (!rgbaData || width <= 0 || height <= 0 || rowStrideBytes < static_cast<size_t>(width) * 4u) {
                reset();
                return;
            }

            const bool canReuseTiles =
                    boundData != nullptr &&
                    frameId != 0 &&
                    width == boundWidth &&
                    height == boundHeight &&
                    rowStrideBytes == boundRowStride;
            if (!canReuseTiles) {
                bindFrame(rgbaData, width, height, rowStrideBytes, frameId);
                return;
            }

            boundData = rgbaData;
            boundFrameId = frameId;
            if (dirtyRects.empty()) return;

            for (const auto& dr : dirtyRects) {
                if (dr.w <= 0 || dr.h <= 0) continue;
                const int x0 = std::max(0, dr.x);
                const int y0 = std::max(0, dr.y);
                const int x1 = std::min(boundWidth, static_cast<int>(std::min<int64_t>(boundWidth, static_cast<int64_t>(dr.x) + dr.w)));
                const int y1 = std::min(boundHeight, static_cast<int>(std::min<int64_t>(boundHeight, static_cast<int64_t>(dr.y) + dr.h)));
                if (x0 >= x1 || y0 >= y1) continue;

                const int tx0 = x0 / kTileSize;
                const int ty0 = y0 / kTileSize;
                const int tx1 = (x1 - 1) / kTileSize;
                const int ty1 = (y1 - 1) / kTileSize;
                for (int ty = ty0; ty <= ty1; ++ty) {
                    const size_t rowOffset = static_cast<size_t>(ty) * static_cast<size_t>(tilesX);
                    for (int tx = tx0; tx <= tx1; ++tx) {
                        tiles[rowOffset + static_cast<size_t>(tx)].gen = 0u;
                    }
                }

                for (auto& entry : roiCache) {
                    if (entry.gen != currentGen) continue;
                    const bool overlaps =
                            entry.x < x1 && entry.x + entry.w > x0 &&
                            entry.y < y1 && entry.y + entry.h > y0;
                    if (overlaps) entry.gen = 0u;
                }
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
         * Uses the 64-entry ROI cache first, then exact 16x16 interior tiles + border strips.
         */
        RgbSum queryRect(int x, int y, int w, int h, uint64_t* pixelsScannedOut = nullptr) {
            if (pixelsScannedOut) *pixelsScannedOut = 0;
            if (!isValidRoi(x, y, w, h)) return {};

            const size_t slot = hashRoi(x, y, w, h) & (kRoiCacheSize - 1u);
            RoiCacheEntry& cached = roiCache[slot];
            if (cached.gen == currentGen &&
                    cached.x == x && cached.y == y &&
                    cached.w == w && cached.h == h) {
                return cached.sum;
            }

            const int xEnd = x + w;
            const int yEnd = y + h;
            const int tx0 = (x + kTileSize - 1) / kTileSize;
            const int tx1 = xEnd / kTileSize;
            const int ty0 = (y + kTileSize - 1) / kTileSize;
            const int ty1 = yEnd / kTileSize;

            uint64_t scanned = 0;
            RgbSum total{};

            if (tx0 >= tx1 || ty0 >= ty1) {
                total = sumRgbaRectToRgb(boundData, boundRowStride, x, y, w, h);
                scanned = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
            } else {
                const int interiorX0 = tx0 * kTileSize;
                const int interiorX1 = tx1 * kTileSize;
                const int interiorY0 = ty0 * kTileSize;
                const int interiorY1 = ty1 * kTileSize;

                if (y < interiorY0) {
                    const int stripH = interiorY0 - y;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, y, w, stripH);
                    scanned += static_cast<uint64_t>(w) * static_cast<uint64_t>(stripH);
                }
                if (interiorY1 < yEnd) {
                    const int stripH = yEnd - interiorY1;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, interiorY1, w, stripH);
                    scanned += static_cast<uint64_t>(w) * static_cast<uint64_t>(stripH);
                }
                const int interiorH = interiorY1 - interiorY0;
                if (x < interiorX0) {
                    const int stripW = interiorX0 - x;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, interiorY0, stripW, interiorH);
                    scanned += static_cast<uint64_t>(stripW) * static_cast<uint64_t>(interiorH);
                }
                if (interiorX1 < xEnd) {
                    const int stripW = xEnd - interiorX1;
                    total += sumRgbaRectToRgb(boundData, boundRowStride, interiorX1, interiorY0, stripW, interiorH);
                    scanned += static_cast<uint64_t>(stripW) * static_cast<uint64_t>(interiorH);
                }

                for (int ty = ty0; ty < ty1; ++ty) {
                    const size_t rowOffset = static_cast<size_t>(ty) * static_cast<size_t>(tilesX);
                    for (int tx = tx0; tx < tx1; ++tx) {
                        TileEntry& tile = tiles[rowOffset + static_cast<size_t>(tx)];
                        if (tile.gen != currentGen) {
                            const RgbSum tileSum = sumRgbaTile16x16(
                                    boundData, boundRowStride, tx * kTileSize, ty * kTileSize);
                            tile.r = static_cast<uint16_t>(tileSum.r);
                            tile.g = static_cast<uint16_t>(tileSum.g);
                            tile.b = static_cast<uint16_t>(tileSum.b);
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

        /** Evaluates a color condition using the exact tile/ROI cache (exact `diff` and `detected`). */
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
         * Evaluates a color condition using BOTH the 16x16 tile cache AND exact closed-interval
         * lower-bound early rejection across tile-row bands.
         * Populates missed tiles as it scans, so overlapping late-rejecting ROIs reuse cached work.
         */
        ColorMatchEvalResult matchColorExactBoundEarlyExit(
                int x,
                int y,
                int w,
                int h,
                const std::array<double, 3>& targetRgb,
                int threshold
        ) {
            if (!isValidRoi(x, y, w, h)) return {};

            const size_t slot = hashRoi(x, y, w, h) & (kRoiCacheSize - 1u);
            const RoiCacheEntry& cached = roiCache[slot];
            if (cached.gen == currentGen &&
                    cached.x == x && cached.y == y &&
                    cached.w == w && cached.h == h) {
                const uint64_t area = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
                const double diff = computeRgbMeanDiff(cached.sum, area, targetRgb);
                return {true, (diff * 100.0) <= threshold, false, diff, 0};
            }

            if (threshold >= 100) {
                return matchColorExact(x, y, w, h, targetRgb, threshold);
            }

            const uint64_t area = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
            const int xEnd = x + w;
            const int yEnd = y + h;
            const int tx0 = (x + kTileSize - 1) / kTileSize;
            const int tx1 = xEnd / kTileSize;
            const int ty0 = (y + kTileSize - 1) / kTileSize;
            const int ty1 = yEnd / kTileSize;

            if (tx0 >= tx1 || ty0 >= ty1) {
                return matchColorExact(x, y, w, h, targetRgb, threshold);
            }

            constexpr double kRoundingSafetyMargin = 1e-9;
            const int interiorX0 = tx0 * kTileSize;
            const int interiorX1 = tx1 * kTileSize;
            const int interiorY0 = ty0 * kTileSize;
            const int interiorY1 = ty1 * kTileSize;
            const bool hasLeft = x < interiorX0;
            const bool hasRight = interiorX1 < xEnd;
            const int leftW = hasLeft ? (interiorX0 - x) : 0;
            const int rightW = hasRight ? (xEnd - interiorX1) : 0;

            RgbSum total{};
            uint64_t accountPixels = 0;
            uint64_t physicalScanned = 0;

            auto tryEarlyReject = [&]() -> ColorMatchEvalResult {
                if (accountPixels >= area) return {};
                const double minDiffPct = computeRgbMinPossibleDiffPct(total, accountPixels, area, targetRgb);
                if (minDiffPct > static_cast<double>(threshold) + kRoundingSafetyMargin) {
                    return {
                            .valid = true,
                            .detected = false,
                            .earlyExited = true,
                            .diff = minDiffPct / 100.0,
                            .pixelsScanned = physicalScanned,
                    };
                }
                return {};
            };

            if (y < interiorY0) {
                const int stripH = interiorY0 - y;
                total += sumRgbaRectToRgb(boundData, boundRowStride, x, y, w, stripH);
                const uint64_t stripPx = static_cast<uint64_t>(w) * static_cast<uint64_t>(stripH);
                accountPixels += stripPx;
                physicalScanned += stripPx;
                if (auto rej = tryEarlyReject(); rej.valid) return rej;
            }

            // Scan interior band-by-band (each band is 16 rows tall), reusing/populating tiles.
            for (int ty = ty0; ty < ty1; ++ty) {
                const int bandY = ty * kTileSize;
                if (hasLeft) {
                    total += sumRgbaRectToRgb(boundData, boundRowStride, x, bandY, leftW, kTileSize);
                    const uint64_t px = static_cast<uint64_t>(leftW) * kTileSize;
                    accountPixels += px;
                    physicalScanned += px;
                }
                if (hasRight) {
                    total += sumRgbaRectToRgb(boundData, boundRowStride, interiorX1, bandY, rightW, kTileSize);
                    const uint64_t px = static_cast<uint64_t>(rightW) * kTileSize;
                    accountPixels += px;
                    physicalScanned += px;
                }
                const size_t rowOffset = static_cast<size_t>(ty) * static_cast<size_t>(tilesX);
                for (int tx = tx0; tx < tx1; ++tx) {
                    TileEntry& tile = tiles[rowOffset + static_cast<size_t>(tx)];
                    if (tile.gen != currentGen) {
                        const RgbSum tileSum = sumRgbaTile16x16(
                                boundData, boundRowStride, tx * kTileSize, bandY);
                        tile.r = static_cast<uint16_t>(tileSum.r);
                        tile.g = static_cast<uint16_t>(tileSum.g);
                        tile.b = static_cast<uint16_t>(tileSum.b);
                        tile.gen = currentGen;
                        physicalScanned += static_cast<uint64_t>(kTileSize) * kTileSize;
                    }
                    total.r += tile.r;
                    total.g += tile.g;
                    total.b += tile.b;
                    accountPixels += static_cast<uint64_t>(kTileSize) * kTileSize;
                }
                if (auto rej = tryEarlyReject(); rej.valid) return rej;
            }

            if (interiorY1 < yEnd) {
                const int stripH = yEnd - interiorY1;
                total += sumRgbaRectToRgb(boundData, boundRowStride, x, interiorY1, w, stripH);
                const uint64_t stripPx = static_cast<uint64_t>(w) * static_cast<uint64_t>(stripH);
                accountPixels += stripPx;
                physicalScanned += stripPx;
            }

            roiCache[slot] = RoiCacheEntry{x, y, w, h, currentGen, total};
            const double diff = computeRgbMeanDiff(total, area, targetRgb);
            return {
                    .valid = true,
                    .detected = (diff * 100.0) <= threshold,
                    .earlyExited = false,
                    .diff = diff,
                    .pixelsScanned = physicalScanned,
            };
        }

    private:
        void allocateGrid(int width, int height) {
            tilesX = (width + kTileSize - 1) / kTileSize;
            tilesY = (height + kTileSize - 1) / kTileSize;
            tiles.assign(static_cast<size_t>(tilesX) * static_cast<size_t>(tilesY), TileEntry{});
            roiCache.fill(RoiCacheEntry{});
            currentGen = 1u;
        }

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
