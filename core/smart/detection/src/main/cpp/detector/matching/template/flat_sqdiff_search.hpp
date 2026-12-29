/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_FLAT_SQDIFF_SEARCH_HPP
#define MACRION_FLAT_SQDIFF_SEARCH_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

#include "hsv_window_search.hpp"

#if defined(__AVX2__)
#include <immintrin.h>
#endif
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace smartautoclicker {

    struct FlatSqdiffSearchResult {
        bool found = false;
        int bestX = 0;
        int bestY = 0;
        float bestRank = -std::numeric_limits<float>::infinity();
        uint64_t bestSqdiff = std::numeric_limits<uint64_t>::max();
        bool phase1Hit = false;
        bool earlyZeroHit = false;
        size_t scratchBytes = 0;
        size_t hsvChecks = 0;
    };

    /**
     * Reusable per-matcher scratch storage so steady-state flat-template scans allocate zero bytes.
     */
    struct FlatSqdiffScratch {
        std::vector<uint64_t> colErrSums;
        std::vector<uint32_t> rowErrNew;
        std::vector<uint32_t> rowErrOld;
        std::vector<uint64_t> colHsvSums;
        std::vector<uint64_t> rowHsvPrefix;
        std::vector<uint8_t> hsvRowNew;
        std::vector<uint8_t> hsvRowOld;

        void reserveForWidth(size_t width) {
            if (colErrSums.size() < width) colErrSums.resize(width);
            if (rowErrNew.size() < width) rowErrNew.resize(width);
            if (rowErrOld.size() < width) rowErrOld.resize(width);
        }

        void reserveHsvForWidth(size_t width) {
            const size_t c3 = width * 3u;
            const size_t p3 = (width + 1u) * 3u;
            if (colHsvSums.size() < c3) colHsvSums.resize(c3);
            if (rowHsvPrefix.size() < p3) rowHsvPrefix.resize(p3);
            if (hsvRowNew.size() < c3) hsvRowNew.resize(c3);
            if (hsvRowOld.size() < c3) hsvRowOld.resize(c3);
        }

        [[nodiscard]] size_t capacityBytes() const {
            return (colErrSums.capacity() + colHsvSums.capacity() + rowHsvPrefix.capacity()) * sizeof(uint64_t) +
                   (rowErrNew.capacity() + rowErrOld.capacity()) * sizeof(uint32_t) +
                   (hsvRowNew.capacity() + hsvRowOld.capacity()) * sizeof(uint8_t);
        }
    };

    /**
     * Exact match to OpenCV's `CV_32F` rank conversion in `TemplateMatcher::matchTemplate`:
     *   newResultsMat.convertTo(newResultsMat, CV_32F, -1.0 / maxError, 1.0);
     */
    inline float computeFlatSqdiffRank(uint64_t sqdiff, double negInvMaxError) {
        return static_cast<float>(static_cast<double>(sqdiff) * negInvMaxError + 1.0);
    }

    /**
     * Returns true iff every pixel in the 4-channel RGBA image is byte-for-byte identical.
     * Iso-luminance multi-color templates (gray std-dev == 0 but varying RGBA) return false
     * and must fall back to general 4-channel TM_SQDIFF.
     */
    inline bool isUniformRgba(
            const uint8_t* rgbaData,
            size_t rgbaRowStrideBytes,
            int width,
            int height,
            std::array<uint8_t, 4>& outRgba
    ) {
        if (!rgbaData || width <= 0 || height <= 0) return false;
        const size_t minRowBytes = static_cast<size_t>(width) * 4u;
        if (rgbaRowStrideBytes < minRowBytes) return false;

        uint32_t refPixel = 0;
        std::memcpy(&refPixel, rgbaData, sizeof(refPixel));
        std::memcpy(outRgba.data(), &refPixel, sizeof(refPixel));

        for (int y = 0; y < height; ++y) {
            const uint8_t* row = rgbaData + static_cast<size_t>(y) * rgbaRowStrideBytes;
            int x = 0;
#if defined(__AVX2__)
            const __m256i vRef = _mm256_set1_epi32(static_cast<int32_t>(refPixel));
            for (; x + 8 <= width; x += 8) {
                const __m256i vPx = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(row + x * 4));
                const __m256i vCmp = _mm256_cmpeq_epi32(vPx, vRef);
                if (_mm256_movemask_epi8(vCmp) != -1) return false;
            }
#elif defined(__ARM_NEON)
            const uint32x4_t vRef = vdupq_n_u32(refPixel);
            for (; x + 4 <= width; x += 4) {
                const uint32x4_t vPx = vld1q_u32(reinterpret_cast<const uint32_t*>(row + x * 4));
                const uint32x4_t vCmp = vceqq_u32(vPx, vRef);
                if (vminvq_u32(vCmp) != 0xFFFFFFFFu) return false;
            }
#endif
            for (; x < width; ++x) {
                uint32_t px = 0;
                std::memcpy(&px, row + static_cast<size_t>(x) * 4u, sizeof(px));
                if (px != refPixel) return false;
            }
        }
        return true;
    }

    /**
     * Exact integer lookup tables matching OpenCV's CV_8UC3 RGB2HSV (H in [0, 180), S/V in [0, 255]).
     */
    struct OpenCvHsvTables {
        std::array<int, 256> sdiv{};
        std::array<int, 256> hdiv180{};

        OpenCvHsvTables() {
            constexpr int hsvShift = 12;
            sdiv[0] = 0;
            hdiv180[0] = 0;
            for (int i = 1; i < 256; ++i) {
                sdiv[i] = static_cast<int>(std::llround((255.0 * (1 << hsvShift)) / static_cast<double>(i)));
                hdiv180[i] = static_cast<int>(std::llround((180.0 * (1 << hsvShift)) / (6.0 * static_cast<double>(i))));
            }
        }
    };

    inline const OpenCvHsvTables& openCvHsvTables() {
        static const OpenCvHsvTables tables;
        return tables;
    }

    inline void rgbaPixelToHsvExact(uint8_t r, uint8_t g, uint8_t b, uint8_t& outH, uint8_t& outS, uint8_t& outV) {
        constexpr int hsvShift = 12;
        constexpr int halfShift = 1 << (hsvShift - 1);
        const auto& tbl = openCvHsvTables();

        int v = r;
        int vmin = r;
        if (g > v) v = g;
        if (b > v) v = b;
        if (g < vmin) vmin = g;
        if (b < vmin) vmin = b;

        const int diff = v - vmin;
        int vr = (v == r) ? -1 : 0;
        int vg = (v == g) ? -1 : 0;

        int s = (diff * tbl.sdiv[v] + halfShift) >> hsvShift;
        int h = (vr & (g - b)) + (~vr & ((vg & (b - r + 2 * diff)) + ((~vg) & (r - g + 4 * diff))));
        h = (h * tbl.hdiv180[diff] + halfShift) >> hsvShift;
        h += h < 0 ? 180 : 0;

        outH = static_cast<uint8_t>(h);
        outS = static_cast<uint8_t>(s);
        outV = static_cast<uint8_t>(v);
    }

    /**
     * Fused direct RGBA -> HSV row conversion (eliminates intermediate RGB buffer).
     */
    inline void rgbaRowToHsvExact(const uint8_t* rgbaRow, int width, uint8_t* outHsv) {
        for (int x = 0; x < width; ++x) {
            const uint8_t* p = rgbaRow + static_cast<size_t>(x) * 4u;
            uint8_t* d = outHsv + static_cast<size_t>(x) * 3u;
            rgbaPixelToHsvExact(p[0], p[1], p[2], d[0], d[1], d[2]);
        }
    }

    /**
     * Computes exact 4-channel squared difference sum over a single rectangular ROI for HSV verification.
     */
    inline std::array<double, 3> computeRgbaRoiHsvMeanExact(
            const uint8_t* rgbaData,
            size_t rgbaRowStrideBytes,
            int x0,
            int y0,
            int width,
            int height
    ) {
        uint64_t sumH = 0;
        uint64_t sumS = 0;
        uint64_t sumV = 0;
        for (int y = 0; y < height; ++y) {
            const uint8_t* row = rgbaData + static_cast<size_t>(y0 + y) * rgbaRowStrideBytes + static_cast<size_t>(x0) * 4u;
            for (int x = 0; x < width; ++x) {
                uint8_t h, s, v;
                const uint8_t* p = row + static_cast<size_t>(x) * 4u;
                rgbaPixelToHsvExact(p[0], p[1], p[2], h, s, v);
                sumH += h;
                sumS += s;
                sumV += v;
            }
        }
        const double area = static_cast<double>(width) * static_cast<double>(height);
        return {
            static_cast<double>(sumH) / area,
            static_cast<double>(sumS) / area,
            static_cast<double>(sumV) / area,
        };
    }

    /**
     * Computes per-pixel 4-channel squared error against constant RGBA pixel `c`:
     *   outErr[x] = sum_{k=0..3} (rgbaRow[4*x+k] - c[k])^2  in [0, 260100].
     */
    inline void computeRowSqdiffError(
            const uint8_t* rgbaRow,
            int width,
            const std::array<uint8_t, 4>& c,
            uint32_t* outErr
    ) {
        const int c0 = c[0], c1 = c[1], c2 = c[2], c3 = c[3];
        int x = 0;

#if defined(__AVX2__)
        const __m256i vConst = _mm256_setr_epi16(
                c0, c1, c2, c3, c0, c1, c2, c3,
                c0, c1, c2, c3, c0, c1, c2, c3);
        const __m256i vZero = _mm256_setzero_si256();
        // Process 8 RGBA pixels (32 bytes) per iteration -> 8 uint32_t errors.
        for (; x + 8 <= width; x += 8) {
            const __m256i vPx = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(rgbaRow + x * 4));
            const __m256i vLo = _mm256_unpacklo_epi8(vPx, vZero);
            const __m256i vHi = _mm256_unpackhi_epi8(vPx, vZero);

            const __m256i dLo = _mm256_sub_epi16(vLo, vConst);
            const __m256i dHi = _mm256_sub_epi16(vHi, vConst);

            // Adjacent pairs squared and summed: [R^2+G^2, B^2+A^2] per pixel.
            const __m256i sqLo = _mm256_madd_epi16(dLo, dLo);
            const __m256i sqHi = _mm256_madd_epi16(dHi, dHi);

            // Horizontal add pairs within each 128-bit lane -> [px0, px1, px2, px3] layout scrambled by lane.
            const __m256i h = _mm256_hadd_epi32(sqLo, sqHi);
            // In each 128-bit lane of h:
            //   lane0: [px0, px1, px2, px3]
            //   lane1: [px4, px5, px6, px7]
            _mm256_storeu_si256(reinterpret_cast<__m256i*>(outErr + x), h);
        }
#elif defined(__ARM_NEON)
        const std::array<uint8_t, 8> kConst = {
                c[0], c[1], c[2], c[3], c[0], c[1], c[2], c[3]};
        const uint8x8_t vConst = vld1_u8(kConst.data());
        for (; x + 4 <= width; x += 4) {
            const uint8x16_t vPx = vld1q_u8(rgbaRow + x * 4);
            const uint16x8_t dLo = vabdl_u8(vget_low_u8(vPx), vConst);
            const uint16x8_t dHi = vabdl_u8(vget_high_u8(vPx), vConst);
            const uint32x4_t sLo0 = vmull_u16(vget_low_u16(dLo), vget_low_u16(dLo));
            const uint32x4_t sLo1 = vmull_u16(vget_high_u16(dLo), vget_high_u16(dLo));
            const uint32x4_t sHi0 = vmull_u16(vget_low_u16(dHi), vget_low_u16(dHi));
            const uint32x4_t sHi1 = vmull_u16(vget_high_u16(dHi), vget_high_u16(dHi));
            // Sum pairs (R^2+G^2, B^2+A^2), then sum those pairs to one uint32 per pixel.
            const uint32x4_t pLo = vpaddq_u32(sLo0, sLo1);
            const uint32x4_t pHi = vpaddq_u32(sHi0, sHi1);
            const uint32x4_t sum = vpaddq_u32(pLo, pHi);
            vst1q_u32(outErr + x, sum);
        }
#endif

        for (; x < width; ++x) {
            const uint8_t* p = rgbaRow + static_cast<size_t>(x) * 4u;
            const int d0 = static_cast<int>(p[0]) - c0;
            const int d1 = static_cast<int>(p[1]) - c1;
            const int d2 = static_cast<int>(p[2]) - c2;
            const int d3 = static_cast<int>(p[3]) - c3;
            outErr[x] = static_cast<uint32_t>(d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3);
        }
    }

    /**
     * Exact flat constant-RGBA template search using a single scalar error integral
     * (row-sliding column sums + register horizontal sliding sum) and fused SIMD row ops.
     *
     * Preserves 100% parity with baseline `TemplateMatcher::matchTemplate` + `parseMatchingResult`:
     *   - All 4 channels (R, G, B, A) participate in TM_SQDIFF.
     *   - Exact IEEE 754 float32 rank rounding: `float(double(sqdiff) * (-1.0 / maxError) + 1.0)`.
     *   - Row-major first-maximum tie-breaking.
     *   - Phase 1 global-max HSV check (with exact zero-error early exit).
     *   - Phase 2 row-major HSV-valid best search only when Phase 1 fails HSV acceptance.
     *   - `threshold` clamped to `>= 1` matching baseline `std::max(threshold, 1)`.
     */
    template <typename RoiHsvMeanFn>
    inline FlatSqdiffSearchResult findBestFlatTemplateMatchWithHsvFn(
            const uint8_t* rgbaData,
            size_t rgbaRowStrideBytes,
            int width,
            int height,
            int templateWidth,
            int templateHeight,
            const std::array<uint8_t, 4>& constRgba,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            FlatSqdiffScratch& scratch,
            RoiHsvMeanFn&& roiHsvMeanFn
    ) {
        FlatSqdiffSearchResult out;
        if (!rgbaData || width <= 0 || height <= 0 || templateWidth <= 0 || templateHeight <= 0) return out;
        if (templateWidth > width || templateHeight > height) return out;
        const size_t minRowBytes = static_cast<size_t>(width) * 4u;
        if (rgbaRowStrideBytes < minRowBytes) return out;

        const int effThreshold = std::max(threshold, 1);
        const int rankRows = height - templateHeight + 1;
        const int rankCols = width - templateWidth + 1;
        const double maxError = 255.0 * 255.0 * static_cast<double>(templateWidth) *
                                static_cast<double>(templateHeight) * 4.0;
        const double negInvMaxError = -1.0 / maxError;

        const auto w = static_cast<size_t>(width);
        const auto tw = static_cast<size_t>(templateWidth);
        scratch.reserveForWidth(w);

        uint64_t* colErr = scratch.colErrSums.data();
        uint32_t* errNew = scratch.rowErrNew.data();
        uint32_t* errOld = scratch.rowErrOld.data();
        std::fill_n(colErr, w, 0u);

        // Initialize column sums for rows [0, templateHeight).
        for (int y = 0; y < templateHeight; ++y) {
            const uint8_t* row = rgbaData + static_cast<size_t>(y) * rgbaRowStrideBytes;
            computeRowSqdiffError(row, width, constRgba, errNew);
            for (size_t x = 0; x < w; ++x) {
                colErr[x] += errNew[x];
            }
        }

        // ---- Pass 1: find global max rank (exact row-major tie break) with zero HSV conversion ----
        float bestRawRank = -std::numeric_limits<float>::infinity();
        uint64_t bestRawSqdiff = std::numeric_limits<uint64_t>::max();
        int bestRawX = 0;
        int bestRawY = 0;

        for (int y = 0; y < rankRows; ++y) {
            if (y > 0) {
                const uint8_t* oldRow = rgbaData + static_cast<size_t>(y - 1) * rgbaRowStrideBytes;
                const uint8_t* newRow = rgbaData + static_cast<size_t>(y + templateHeight - 1) * rgbaRowStrideBytes;
                computeRowSqdiffError(oldRow, width, constRgba, errOld);
                computeRowSqdiffError(newRow, width, constRgba, errNew);
                for (size_t x = 0; x < w; ++x) {
                    colErr[x] = colErr[x] + errNew[x] - errOld[x];
                }
            }

            uint64_t winSum = 0;
            for (size_t x = 0; x < tw; ++x) winSum += colErr[x];

            for (int x = 0; x < rankCols; ++x) {
                if (winSum < bestRawSqdiff) {
                    const float rank = computeFlatSqdiffRank(winSum, negInvMaxError);
                    if (rank > bestRawRank) {
                        bestRawRank = rank;
                        bestRawSqdiff = winSum;
                        bestRawX = x;
                        bestRawY = y;

                        // Exact early exit: sqdiff == 0 is the global maximum possible rank (1.0f),
                        // and row-major traversal visits the first tie first.
                        if (winSum == 0u) {
                            ++out.hsvChecks;
                            const std::array<double, 3> mean = roiHsvMeanFn(x, y, templateWidth, templateHeight);
                            if (computeHsvColorDiff(mean, conditionHsvMean) <= effThreshold) {
                                out.found = true;
                                out.bestX = x;
                                out.bestY = y;
                                out.bestRank = rank;
                                out.bestSqdiff = 0u;
                                out.phase1Hit = true;
                                out.earlyZeroHit = true;
                                out.scratchBytes = scratch.capacityBytes();
                                return out;
                            }
                            // Phase 1 rejected this first exact zero-error tie; proceed to Phase 2
                            // so we don't miss a later zero-error or near-zero HSV-valid match.
                            goto phase2_hsv_search;
                        }
                    }
                }
                if (x + 1 < rankCols) {
                    winSum = winSum + colErr[static_cast<size_t>(x) + tw] - colErr[static_cast<size_t>(x)];
                }
            }
        }

        // Phase 1 HSV check on the global maximum rank location.
        if (std::isfinite(bestRawRank)) {
            ++out.hsvChecks;
            const std::array<double, 3> mean = roiHsvMeanFn(bestRawX, bestRawY, templateWidth, templateHeight);
            if (computeHsvColorDiff(mean, conditionHsvMean) <= effThreshold) {
                out.found = true;
                out.bestX = bestRawX;
                out.bestY = bestRawY;
                out.bestRank = bestRawRank;
                out.bestSqdiff = bestRawSqdiff;
                out.phase1Hit = true;
                out.scratchBytes = scratch.capacityBytes();
                return out;
            }
        }

    phase2_hsv_search:
        // ---- Pass 2 (only on Phase-1 HSV reject): fused error + exact HSV row-sliding search ----
        scratch.reserveHsvForWidth(w);
        const size_t colBufLen = w * 3u;
        uint64_t* colHsv = scratch.colHsvSums.data();
        uint64_t* rowHsvPrefix = scratch.rowHsvPrefix.data();
        uint8_t* hsvNew = scratch.hsvRowNew.data();
        uint8_t* hsvOld = scratch.hsvRowOld.data();
        std::fill_n(colErr, w, 0u);
        std::fill_n(colHsv, colBufLen, 0u);

        for (int y = 0; y < templateHeight; ++y) {
            const uint8_t* row = rgbaData + static_cast<size_t>(y) * rgbaRowStrideBytes;
            computeRowSqdiffError(row, width, constRgba, errNew);
            rgbaRowToHsvExact(row, width, hsvNew);
            for (size_t x = 0; x < w; ++x) colErr[x] += errNew[x];
            for (size_t i = 0; i < colBufLen; ++i) colHsv[i] += hsvNew[i];
        }

        const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);
        float bestValidRank = -std::numeric_limits<float>::infinity();
        uint64_t bestValidSqdiff = std::numeric_limits<uint64_t>::max();
        int bestValidX = 0;
        int bestValidY = 0;
        bool foundValid = false;

        for (int y = 0; y < rankRows; ++y) {
            if (y > 0) {
                const uint8_t* oldRow = rgbaData + static_cast<size_t>(y - 1) * rgbaRowStrideBytes;
                const uint8_t* newRow = rgbaData + static_cast<size_t>(y + templateHeight - 1) * rgbaRowStrideBytes;
                computeRowSqdiffError(oldRow, width, constRgba, errOld);
                computeRowSqdiffError(newRow, width, constRgba, errNew);
                rgbaRowToHsvExact(oldRow, width, hsvOld);
                rgbaRowToHsvExact(newRow, width, hsvNew);
                for (size_t x = 0; x < w; ++x) {
                    colErr[x] = colErr[x] + errNew[x] - errOld[x];
                }
                for (size_t i = 0; i < colBufLen; ++i) {
                    colHsv[i] = colHsv[i] + hsvNew[i] - hsvOld[i];
                }
            }

            uint64_t winSum = 0;
            for (size_t x = 0; x < tw; ++x) winSum += colErr[x];

            // Build HSV prefix sum lazily only if this row contains a rank that can beat bestValidRank.
            bool prefixBuilt = false;
            for (int x = 0; x < rankCols; ++x) {
                if (winSum < bestValidSqdiff) {
                    const float rank = computeFlatSqdiffRank(winSum, negInvMaxError);
                    if (rank > bestValidRank) {
                        if (!prefixBuilt) {
                            rowHsvPrefix[0] = 0u;
                            rowHsvPrefix[1] = 0u;
                            rowHsvPrefix[2] = 0u;
                            for (size_t px = 0; px < w; ++px) {
                                const size_t s = px * 3u;
                                const size_t d = (px + 1u) * 3u;
                                rowHsvPrefix[d] = rowHsvPrefix[s] + colHsv[s];
                                rowHsvPrefix[d + 1u] = rowHsvPrefix[s + 1u] + colHsv[s + 1u];
                                rowHsvPrefix[d + 2u] = rowHsvPrefix[s + 2u] + colHsv[s + 2u];
                            }
                            prefixBuilt = true;
                        }

                        const size_t left = static_cast<size_t>(x) * 3u;
                        const size_t right = (static_cast<size_t>(x) + tw) * 3u;
                        const std::array<double, 3> mean = {
                            static_cast<double>(rowHsvPrefix[right] - rowHsvPrefix[left]) / area,
                            static_cast<double>(rowHsvPrefix[right + 1u] - rowHsvPrefix[left + 1u]) / area,
                            static_cast<double>(rowHsvPrefix[right + 2u] - rowHsvPrefix[left + 2u]) / area,
                        };
                        ++out.hsvChecks;
                        if (computeHsvColorDiff(mean, conditionHsvMean) <= effThreshold) {
                            foundValid = true;
                            bestValidRank = rank;
                            bestValidSqdiff = winSum;
                            bestValidX = x;
                            bestValidY = y;
                        }
                    }
                }
                if (x + 1 < rankCols) {
                    winSum = winSum + colErr[static_cast<size_t>(x) + tw] - colErr[static_cast<size_t>(x)];
                }
            }
        }

        if (foundValid) {
            out.found = true;
            out.bestX = bestValidX;
            out.bestY = bestValidY;
            out.bestRank = bestValidRank;
            out.bestSqdiff = bestValidSqdiff;
        }
        out.scratchBytes = scratch.capacityBytes();
        return out;
    }

    inline FlatSqdiffSearchResult findBestFlatTemplateMatch(
            const uint8_t* rgbaData,
            size_t rgbaRowStrideBytes,
            int width,
            int height,
            int templateWidth,
            int templateHeight,
            const std::array<uint8_t, 4>& constRgba,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            FlatSqdiffScratch& scratch
    ) {
        return findBestFlatTemplateMatchWithHsvFn(
                rgbaData,
                rgbaRowStrideBytes,
                width,
                height,
                templateWidth,
                templateHeight,
                constRgba,
                conditionHsvMean,
                threshold,
                scratch,
                [&](int x, int y, int tw, int th) {
                    return computeRgbaRoiHsvMeanExact(rgbaData, rgbaRowStrideBytes, x, y, tw, th);
                });
    }

} // namespace smartautoclicker

#endif // MACRION_FLAT_SQDIFF_SEARCH_HPP
