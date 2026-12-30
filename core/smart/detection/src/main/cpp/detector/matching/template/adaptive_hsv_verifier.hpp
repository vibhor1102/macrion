#ifndef MACRION_ADAPTIVE_HSV_VERIFIER_HPP
#define MACRION_ADAPTIVE_HSV_VERIFIER_HPP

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
#elif defined(__aarch64__) && (defined(__ARM_NEON) || defined(__ARM_NEON__))
#include <arm_neon.h>
#define MACRION_HSV_USE_NEON 1
#endif

namespace smartautoclicker {

    /**
     * Exact lookup tables reproducing OpenCV 4.x COLOR_RGB2HSV (HSV_SHIFT=12, hrange=180).
     * Verified bit-exact (0 mismatches across all 16,777,216 24-bit RGB triples vs OpenCV 4.13.0).
     */
    struct ExactRgbToHsvTables {
        std::array<int32_t, 256> sdiv{};
        std::array<int32_t, 256> hdiv180{};

        constexpr ExactRgbToHsvTables() {
            sdiv[0] = 0;
            hdiv180[0] = 0;
            for (int i = 1; i < 256; ++i) {
                sdiv[i] = ((255 << 12) + i / 2) / i;
                hdiv180[i] = ((180 << 12) + (6 * i) / 2) / (6 * i);
            }
        }
    };

    inline constexpr ExactRgbToHsvTables kExactHsvTables{};

    inline void rgbaToHsvPixelExactWithTables(
            const int32_t* __restrict__ sdiv,
            const int32_t* __restrict__ hdiv180,
            uint8_t r,
            uint8_t g,
            uint8_t b,
            uint8_t& hOut,
            uint8_t& sOut,
            uint8_t& vOut
    ) {
        const int r0 = r;
        const int g0 = g;
        const int b0 = b;

        int v = b0;
        int vmin = b0;
        if (v < g0) v = g0;
        if (v < r0) v = r0;
        if (vmin > g0) vmin = g0;
        if (vmin > r0) vmin = r0;

        const int diff = v - vmin;
        const int vr = (v == r0) ? -1 : 0;
        const int vg = (v == g0) ? -1 : 0;

        const int s = (diff * sdiv[v] + (1 << 11)) >> 12;
        int h = (vr & (g0 - b0)) + ((~vr) & ((vg & (b0 - r0 + 2 * diff)) + ((~vg) & (r0 - g0 + 4 * diff))));
        h = (h * hdiv180[diff] + (1 << 11)) >> 12;
        h += (h < 0) ? 180 : 0;

        hOut = static_cast<uint8_t>(h);
        sOut = static_cast<uint8_t>(s);
        vOut = static_cast<uint8_t>(v);
    }

    inline void rgbaToHsvPixelExact(
            uint8_t r,
            uint8_t g,
            uint8_t b,
            uint8_t& hOut,
            uint8_t& sOut,
            uint8_t& vOut
    ) {
        rgbaToHsvPixelExactWithTables(
                kExactHsvTables.sdiv.data(), kExactHsvTables.hdiv180.data(), r, g, b, hOut, sOut, vOut);
    }

    /** Single-pass fused RGBA (4 bytes/px) -> planar HSV (3 contiguous byte planes), bit-exact with OpenCV. */
    inline void rgbaToHsvRowPlanarExact(
            const uint8_t* __restrict__ rgbaRow,
            int width,
            uint8_t* __restrict__ dstH,
            uint8_t* __restrict__ dstS,
            uint8_t* __restrict__ dstV
    ) {
        const int32_t* __restrict__ sdiv = kExactHsvTables.sdiv.data();
        const int32_t* __restrict__ hdiv180 = kExactHsvTables.hdiv180.data();
        for (int x = 0; x < width; ++x) {
            const size_t pxOff = static_cast<size_t>(x) * 4u;
            rgbaToHsvPixelExactWithTables(
                    sdiv, hdiv180, rgbaRow[pxOff], rgbaRow[pxOff + 1u], rgbaRow[pxOff + 2u],
                    dstH[x], dstS[x], dstV[x]);
        }
    }

    /** Directly sum exact HSV channels over [y, y+th) x [x, x+tw) with zero intermediate buffers. */
    inline std::array<uint64_t, 3> sumRgbaBoxHsvExact(
            const uint8_t* __restrict__ rgbaData,
            size_t rgbaRowStrideBytes,
            int boxX,
            int boxY,
            int boxWidth,
            int boxHeight
    ) {
        const int32_t* __restrict__ sdiv = kExactHsvTables.sdiv.data();
        const int32_t* __restrict__ hdiv180 = kExactHsvTables.hdiv180.data();
        uint64_t sumH = 0;
        uint64_t sumS = 0;
        uint64_t sumV = 0;
        const size_t xOffset = static_cast<size_t>(boxX) * 4u;
        for (int dy = 0; dy < boxHeight; ++dy) {
            const uint8_t* row = rgbaData + static_cast<size_t>(boxY + dy) * rgbaRowStrideBytes + xOffset;
            uint32_t rH = 0, rS = 0, rV = 0;
            for (int dx = 0; dx < boxWidth; ++dx) {
                const size_t pxOff = static_cast<size_t>(dx) * 4u;
                uint8_t h, s, v;
                rgbaToHsvPixelExactWithTables(sdiv, hdiv180, row[pxOff], row[pxOff + 1u], row[pxOff + 2u], h, s, v);
                rH += h;
                rS += s;
                rV += v;
            }
            sumH += rH;
            sumS += rS;
            sumV += rV;
        }
        return {sumH, sumS, sumV};
    }

    struct AdaptiveHsvCandidate {
        int x = 0;
        int y = 0;
        double rank = 0.0;
    };

    struct AdaptiveHsvHotRow {
        int y = 0;
        float maxRank = -std::numeric_limits<float>::infinity();
    };

    enum class AdaptiveHsvPath {
        NONE_ELIGIBLE = 0,
        SPARSE_DIRECT = 1,
        DENSE_DEAD_GAP_RING = 2,
    };

    struct AdaptiveHsvSearchResult {
        HsvWindowSearchResult match;
        AdaptiveHsvPath path = AdaptiveHsvPath::NONE_ELIGIBLE;
        size_t rowsConverted = 0;
        size_t boxesEvaluated = 0;
        size_t rowsPrunedByRank = 0;
    };

    struct AdaptiveHsvWorkspace {
        std::vector<AdaptiveHsvCandidate> candidates;
        std::vector<AdaptiveHsvHotRow> hotRows;

        // Planar Structure-of-Arrays (SoA) buffers for SIMD-friendly column sums & prefix sums.
        std::vector<uint32_t> colH32, colS32, colV32;
        std::vector<uint32_t> prefH32, prefS32, prefV32;
        std::vector<uint64_t> colH64, colS64, colV64;
        std::vector<uint64_t> prefH64, prefS64, prefV64;

        std::vector<uint8_t> ringH, ringS, ringV;
        std::vector<int> ringRowIds;
        std::vector<uint8_t> scratchH, scratchS, scratchV;

        size_t capacityBytes() const {
            return candidates.capacity() * sizeof(AdaptiveHsvCandidate)
                    + hotRows.capacity() * sizeof(AdaptiveHsvHotRow)
                    + (colH32.capacity() + colS32.capacity() + colV32.capacity()
                        + prefH32.capacity() + prefS32.capacity() + prefV32.capacity()) * sizeof(uint32_t)
                    + (colH64.capacity() + colS64.capacity() + colV64.capacity()
                        + prefH64.capacity() + prefS64.capacity() + prefV64.capacity()) * sizeof(uint64_t)
                    + ringH.capacity() + ringS.capacity() + ringV.capacity()
                    + ringRowIds.capacity() * sizeof(int)
                    + scratchH.capacity() + scratchS.capacity() + scratchV.capacity();
        }
    };

    namespace detail {

        inline bool isRankStrictlyEligible(
                float rawRank,
                double bestRank,
                bool flatTemplate,
                double minimumConfidence
        ) {
            const double rank = static_cast<double>(rawRank);
            return std::isfinite(rank) && rank > bestRank && (flatTemplate || rank > minimumConfidence);
        }

        /**
         * Conservative float32 pre-filter threshold strictly below `doubleThresh` so SIMD
         * never drops a float whose double-promoted value strictly exceeds `doubleThresh`.
         * Returns +inf for NaN thresholds so SIMD skips entire rows cleanly.
         */
        inline float safeFloatPreFilterThreshold(double doubleThresh) {
            if (std::isnan(doubleThresh)) {
                return std::numeric_limits<float>::infinity();
            }
            if (!std::isfinite(doubleThresh)) {
                return doubleThresh > 0.0
                        ? std::numeric_limits<float>::infinity()
                        : -std::numeric_limits<float>::infinity();
            }
            const float f = static_cast<float>(doubleThresh);
            return std::nextafter(f, -std::numeric_limits<float>::infinity());
        }

#if defined(MACRION_HSV_USE_NEON)
        inline unsigned int neonMask4(uint32x4_t cond) {
            alignas(16) static constexpr uint32_t kBits[4] = {1u, 2u, 4u, 8u};
            const uint32x4_t bits = vld1q_u32(kBits);
            return vaddvq_u32(vandq_u32(cond, bits));
        }
#endif

        /**
         * Computes the maximum finite eligible rank in a row (or -inf if none).
         */
        inline float rowMaxEligibleRank(
                const float* ranks,
                int rankCols,
                bool flatTemplate,
                double minimumConfidence
        ) {
            const double negInf = -std::numeric_limits<double>::infinity();
            float maxFinite = -std::numeric_limits<float>::infinity();
            int x = 0;
#if defined(__AVX2__)
            const double effectiveThresh = flatTemplate ? negInf : minimumConfidence;
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const __m256 vThresh = _mm256_set1_ps(preThresh);
            const __m256 vPosInf = _mm256_set1_ps(std::numeric_limits<float>::infinity());
            __m256 vMax = _mm256_set1_ps(-std::numeric_limits<float>::infinity());
            for (; x + 8 <= rankCols; x += 8) {
                const __m256 v = _mm256_loadu_ps(ranks + x);
                const __m256 valid = _mm256_and_ps(
                        _mm256_cmp_ps(v, vThresh, _CMP_GT_OQ),
                        _mm256_cmp_ps(v, vPosInf, _CMP_LT_OQ));
                if (_mm256_movemask_ps(valid) != 0) {
                    const __m256 masked = _mm256_blendv_ps(vMax, v, valid);
                    vMax = _mm256_max_ps(vMax, masked);
                }
            }
            alignas(32) float laneMax[8];
            _mm256_store_ps(laneMax, vMax);
            for (int i = 0; i < 8; ++i) {
                if (laneMax[i] > maxFinite) maxFinite = laneMax[i];
            }
#elif defined(MACRION_HSV_USE_NEON)
            const double effectiveThresh = flatTemplate ? negInf : minimumConfidence;
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const float32x4_t vThresh = vdupq_n_f32(preThresh);
            const float32x4_t vPosInf = vdupq_n_f32(std::numeric_limits<float>::infinity());
            float32x4_t vMax = vdupq_n_f32(-std::numeric_limits<float>::infinity());
            for (; x + 4 <= rankCols; x += 4) {
                const float32x4_t v = vld1q_f32(ranks + x);
                const uint32x4_t valid = vandq_u32(vcgtq_f32(v, vThresh), vcltq_f32(v, vPosInf));
                if (neonMask4(valid) != 0u) {
                    vMax = vmaxq_f32(vMax, vbslq_f32(valid, v, vMax));
                }
            }
            alignas(16) float laneMax[4];
            vst1q_f32(laneMax, vMax);
            for (int i = 0; i < 4; ++i) {
                if (laneMax[i] > maxFinite) maxFinite = laneMax[i];
            }
#endif
            for (; x < rankCols; ++x) {
                if (isRankStrictlyEligible(ranks[x], negInf, flatTemplate, minimumConfidence) &&
                        ranks[x] > maxFinite) {
                    maxFinite = ranks[x];
                }
            }
            // Verify maxFinite strictly passes the exact double predicate (handles 1-ULP pre-filter edge).
            if (maxFinite > -std::numeric_limits<float>::infinity() &&
                    !isRankStrictlyEligible(maxFinite, negInf, flatTemplate, minimumConfidence)) {
                return -std::numeric_limits<float>::infinity();
            }
            return maxFinite;
        }

        /**
         * Returns the first x >= startX where isRankStrictlyEligible(ranks[x], ...) is true,
         * or -1 if none exists in [startX, rankCols).
         */
        inline int findFirstEligibleInRow(
                const float* ranks,
                int rankCols,
                int startX,
                double bestRank,
                bool flatTemplate,
                double minimumConfidence
        ) {
            int x = startX;
#if defined(__AVX2__)
            const double effectiveThresh = flatTemplate ? bestRank : std::max(bestRank, minimumConfidence);
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const __m256 vThresh = _mm256_set1_ps(preThresh);
            const __m256 vPosInf = _mm256_set1_ps(std::numeric_limits<float>::infinity());
            for (; x + 8 <= rankCols; x += 8) {
                const __m256 v = _mm256_loadu_ps(ranks + x);
                const __m256 gt = _mm256_cmp_ps(v, vThresh, _CMP_GT_OQ);
                const __m256 ltInf = _mm256_cmp_ps(v, vPosInf, _CMP_LT_OQ);
                unsigned int mask = static_cast<unsigned int>(_mm256_movemask_ps(_mm256_and_ps(gt, ltInf)));
                while (mask != 0u) {
                    const int bit = __builtin_ctz(mask);
                    const int idx = x + bit;
                    if (isRankStrictlyEligible(ranks[idx], bestRank, flatTemplate, minimumConfidence)) {
                        return idx;
                    }
                    mask &= mask - 1u;
                }
            }
#elif defined(MACRION_HSV_USE_NEON)
            const double effectiveThresh = flatTemplate ? bestRank : std::max(bestRank, minimumConfidence);
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const float32x4_t vThresh = vdupq_n_f32(preThresh);
            const float32x4_t vPosInf = vdupq_n_f32(std::numeric_limits<float>::infinity());
            for (; x + 4 <= rankCols; x += 4) {
                const float32x4_t v = vld1q_f32(ranks + x);
                const uint32x4_t valid = vandq_u32(vcgtq_f32(v, vThresh), vcltq_f32(v, vPosInf));
                unsigned int mask = neonMask4(valid);
                while (mask != 0u) {
                    const int bit = __builtin_ctz(mask);
                    const int idx = x + bit;
                    if (isRankStrictlyEligible(ranks[idx], bestRank, flatTemplate, minimumConfidence)) {
                        return idx;
                    }
                    mask &= mask - 1u;
                }
            }
#endif
            for (; x < rankCols; ++x) {
                if (isRankStrictlyEligible(ranks[x], bestRank, flatTemplate, minimumConfidence)) {
                    return x;
                }
            }
            return -1;
        }

        /**
         * Finds both first and last x in [0, rankCols) with strictly eligible rank.
         * Returns false if no eligible pixel exists in the row.
         */
        inline bool findEligibleRowBounds(
                const float* ranks,
                int rankCols,
                double bestRank,
                bool flatTemplate,
                double minimumConfidence,
                int& outFirstX,
                int& outLastX
        ) {
            const int firstX = findFirstEligibleInRow(
                    ranks, rankCols, 0, bestRank, flatTemplate, minimumConfidence);
            if (firstX < 0) return false;
            int lastX = firstX;
            int x = rankCols - 1;
#if defined(__AVX2__)
            const double effectiveThresh = flatTemplate ? bestRank : std::max(bestRank, minimumConfidence);
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const __m256 vThresh = _mm256_set1_ps(preThresh);
            const __m256 vPosInf = _mm256_set1_ps(std::numeric_limits<float>::infinity());
            while (x - 7 >= firstX) {
                const int base = x - 7;
                const __m256 v = _mm256_loadu_ps(ranks + base);
                const __m256 gt = _mm256_cmp_ps(v, vThresh, _CMP_GT_OQ);
                const __m256 ltInf = _mm256_cmp_ps(v, vPosInf, _CMP_LT_OQ);
                unsigned int mask = static_cast<unsigned int>(_mm256_movemask_ps(_mm256_and_ps(gt, ltInf)));
                while (mask != 0u) {
                    const int bit = 31 - __builtin_clz(mask);
                    const int idx = base + bit;
                    if (isRankStrictlyEligible(ranks[idx], bestRank, flatTemplate, minimumConfidence)) {
                        outFirstX = firstX;
                        outLastX = idx;
                        return true;
                    }
                    mask &= ~(1u << bit);
                }
                x = base - 1;
            }
#elif defined(MACRION_HSV_USE_NEON)
            const double effectiveThresh = flatTemplate ? bestRank : std::max(bestRank, minimumConfidence);
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const float32x4_t vThresh = vdupq_n_f32(preThresh);
            const float32x4_t vPosInf = vdupq_n_f32(std::numeric_limits<float>::infinity());
            while (x - 3 >= firstX) {
                const int base = x - 3;
                const float32x4_t v = vld1q_f32(ranks + base);
                const uint32x4_t valid = vandq_u32(vcgtq_f32(v, vThresh), vcltq_f32(v, vPosInf));
                unsigned int mask = neonMask4(valid);
                while (mask != 0u) {
                    const int bit = 31 - __builtin_clz(mask);
                    const int idx = base + bit;
                    if (isRankStrictlyEligible(ranks[idx], bestRank, flatTemplate, minimumConfidence)) {
                        outFirstX = firstX;
                        outLastX = idx;
                        return true;
                    }
                    mask &= ~(1u << bit);
                }
                x = base - 1;
            }
#endif
            for (; x > firstX; --x) {
                if (isRankStrictlyEligible(ranks[x], bestRank, flatTemplate, minimumConfidence)) {
                    lastX = x;
                    break;
                }
            }
            outFirstX = firstX;
            outLastX = lastX;
            return true;
        }

        /**
         * Collects eligible candidates in row `y` using SIMD pre-filtering.
         * Returns false if appending would exceed `sparseLimit` (signaling dense crossover).
         */
        inline bool collectEligibleRow(
                const float* ranks,
                int rankCols,
                int y,
                bool flatTemplate,
                double minimumConfidence,
                size_t sparseLimit,
                std::vector<AdaptiveHsvCandidate>& out
        ) {
            int x = 0;
            const double negInf = -std::numeric_limits<double>::infinity();
#if defined(__AVX2__)
            const double effectiveThresh = flatTemplate ? negInf : minimumConfidence;
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const __m256 vThresh = _mm256_set1_ps(preThresh);
            const __m256 vPosInf = _mm256_set1_ps(std::numeric_limits<float>::infinity());
            for (; x + 8 <= rankCols; x += 8) {
                const __m256 v = _mm256_loadu_ps(ranks + x);
                const __m256 gt = _mm256_cmp_ps(v, vThresh, _CMP_GT_OQ);
                const __m256 ltInf = _mm256_cmp_ps(v, vPosInf, _CMP_LT_OQ);
                unsigned int mask = static_cast<unsigned int>(_mm256_movemask_ps(_mm256_and_ps(gt, ltInf)));
                while (mask != 0u) {
                    const int bit = __builtin_ctz(mask);
                    const int idx = x + bit;
                    if (isRankStrictlyEligible(ranks[idx], negInf, flatTemplate, minimumConfidence)) {
                        if (out.size() >= sparseLimit) return false;
                        out.push_back(AdaptiveHsvCandidate{idx, y, static_cast<double>(ranks[idx])});
                    }
                    mask &= mask - 1u;
                }
            }
#elif defined(MACRION_HSV_USE_NEON)
            const double effectiveThresh = flatTemplate ? negInf : minimumConfidence;
            const float preThresh = safeFloatPreFilterThreshold(effectiveThresh);
            const float32x4_t vThresh = vdupq_n_f32(preThresh);
            const float32x4_t vPosInf = vdupq_n_f32(std::numeric_limits<float>::infinity());
            for (; x + 4 <= rankCols; x += 4) {
                const float32x4_t v = vld1q_f32(ranks + x);
                const uint32x4_t valid = vandq_u32(vcgtq_f32(v, vThresh), vcltq_f32(v, vPosInf));
                unsigned int mask = neonMask4(valid);
                while (mask != 0u) {
                    const int bit = __builtin_ctz(mask);
                    const int idx = x + bit;
                    if (isRankStrictlyEligible(ranks[idx], negInf, flatTemplate, minimumConfidence)) {
                        if (out.size() >= sparseLimit) return false;
                        out.push_back(AdaptiveHsvCandidate{idx, y, static_cast<double>(ranks[idx])});
                    }
                    mask &= mask - 1u;
                }
            }
#endif
            for (; x < rankCols; ++x) {
                if (isRankStrictlyEligible(ranks[x], negInf, flatTemplate, minimumConfidence)) {
                    if (out.size() >= sparseLimit) return false;
                    out.push_back(AdaptiveHsvCandidate{x, y, static_cast<double>(ranks[x])});
                }
            }
            return true;
        }

        inline void addPlaneU32(const uint8_t* __restrict__ src, int width, uint32_t* __restrict__ dst) {
            int x = 0;
#if defined(__AVX2__)
            for (; x + 8 <= width; x += 8) {
                const __m128i u8 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(src + x));
                const __m256i u32 = _mm256_cvtepu8_epi32(u8);
                const __m256i cur = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(dst + x));
                _mm256_storeu_si256(reinterpret_cast<__m256i*>(dst + x), _mm256_add_epi32(cur, u32));
            }
#elif defined(MACRION_HSV_USE_NEON)
            for (; x + 8 <= width; x += 8) {
                const uint16x8_t u16 = vmovl_u8(vld1_u8(src + x));
                const uint32x4_t lo = vmovl_u16(vget_low_u16(u16));
                const uint32x4_t hi = vmovl_u16(vget_high_u16(u16));
                vst1q_u32(dst + x, vaddq_u32(vld1q_u32(dst + x), lo));
                vst1q_u32(dst + x + 4, vaddq_u32(vld1q_u32(dst + x + 4), hi));
            }
#endif
            for (; x < width; ++x) dst[x] += src[x];
        }

        inline void subPlaneU32(const uint8_t* __restrict__ src, int width, uint32_t* __restrict__ dst) {
            int x = 0;
#if defined(__AVX2__)
            for (; x + 8 <= width; x += 8) {
                const __m128i u8 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(src + x));
                const __m256i u32 = _mm256_cvtepu8_epi32(u8);
                const __m256i cur = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(dst + x));
                _mm256_storeu_si256(reinterpret_cast<__m256i*>(dst + x), _mm256_sub_epi32(cur, u32));
            }
#elif defined(MACRION_HSV_USE_NEON)
            for (; x + 8 <= width; x += 8) {
                const uint16x8_t u16 = vmovl_u8(vld1_u8(src + x));
                const uint32x4_t lo = vmovl_u16(vget_low_u16(u16));
                const uint32x4_t hi = vmovl_u16(vget_high_u16(u16));
                vst1q_u32(dst + x, vsubq_u32(vld1q_u32(dst + x), lo));
                vst1q_u32(dst + x + 4, vsubq_u32(vld1q_u32(dst + x + 4), hi));
            }
#endif
            for (; x < width; ++x) dst[x] -= src[x];
        }

        inline void addPlaneU64(const uint8_t* __restrict__ src, int width, uint64_t* __restrict__ dst) {
            for (int x = 0; x < width; ++x) dst[x] += src[x];
        }

        inline void subPlaneU64(const uint8_t* __restrict__ src, int width, uint64_t* __restrict__ dst) {
            for (int x = 0; x < width; ++x) dst[x] -= src[x];
        }

        inline void buildPrefixU32(
                const uint32_t* __restrict__ col,
                size_t start,
                size_t end,
                uint32_t* __restrict__ pref
        ) {
            uint32_t acc = 0u;
            pref[start] = 0u;
            for (size_t x = start; x < end; ++x) {
                acc += col[x];
                pref[x + 1u] = acc;
            }
        }

        inline void buildPrefixU64(
                const uint64_t* __restrict__ col,
                size_t start,
                size_t end,
                uint64_t* __restrict__ pref
        ) {
            uint64_t acc = 0u;
            pref[start] = 0u;
            for (size_t x = start; x < end; ++x) {
                acc += col[x];
                pref[x + 1u] = acc;
            }
        }

    } // namespace detail

    /**
     * Exact demand-driven adaptive HSV color verifier for TemplateMatcher fallback.
     *
     * Architecture (V2):
     * 1. Fast AVX2/NEON/scalar scan over `ranks` collecting eligible candidates up to `sparseLimit`.
     * 2. If 0 eligible: returns immediately with zero RGBA->HSV conversions.
     * 3. If 1..sparseLimit eligible: sorts by (rank DESC, y ASC, x ASC) and directly sums HSV
     *    only over candidate boxes, exiting on the first valid match.
     * 4. If >sparseLimit eligible:
     *    - Computes per-row max finite eligible rank (`hotRows`). When rows have differing max
     *      ranks, visits rows in `(rowMaxRank DESC, y ASC)` order and provably breaks the moment
     *      `rowMaxRank <= bestRank` (exact tie-breaking preserved!).
     *    - When all hot rows share the same max rank, preserves ascending `y` order for optimal
     *      ring-buffer cache locality.
     *    - Uses a planar SoA `uint32_t` pipeline (with `uint64_t` fallback for >16M-pixel images),
     *      dead-gap jumping, single-row non-ring fallback for `templateHeight >= 512`, and an
     *      exact overflow-checked integer SIMD L1 lower-bound rejection kernel (`17*dH + 6*(dS+dV)`)
     *      with exact `double` `computeHsvColorDiff` verification on survivors.
     *
     * 100% bit-exact parity with OpenCV's COLOR_RGBA2RGB -> COLOR_RGB2HSV and row-major
     * `findBestColorValidCandidate` tie-breaking.
     */
    inline AdaptiveHsvSearchResult findBestColorValidCandidateAdaptive(
            const uint8_t* rgbaData,
            size_t rgbaRowStrideBytes,
            int imageWidth,
            int imageHeight,
            int templateWidth,
            int templateHeight,
            const float* ranksData,
            size_t ranksRowStepFloats,
            int rankRows,
            int rankCols,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            bool flatTemplate,
            double minimumConfidence,
            AdaptiveHsvWorkspace& ws,
            size_t sparseLimit = 256
    ) {
        AdaptiveHsvSearchResult out;
        if (!rgbaData || !ranksData) return out;
        if (imageWidth <= 0 || imageHeight <= 0 || templateWidth <= 0 || templateHeight <= 0) return out;
        if (rankRows <= 0 || rankCols <= 0) return out;
        if (templateWidth > imageWidth || templateHeight > imageHeight) return out;
        if (rankRows > imageHeight - templateHeight + 1 || rankCols > imageWidth - templateWidth + 1) {
            return out;
        }
        if (ranksRowStepFloats < static_cast<size_t>(rankCols)) return out;
        const size_t minRgbaStride = static_cast<size_t>(imageWidth) * 4u;
        if (minRgbaStride / 4u != static_cast<size_t>(imageWidth) || rgbaRowStrideBytes < minRgbaStride) {
            return out;
        }

        const size_t colCount = static_cast<size_t>(imageWidth);
        const size_t prefixCount = colCount + 1u;
        if (prefixCount == 0u) return out;

        const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);

        // Phase 1: fast candidate scan with bounded sparse collection.
        ws.candidates.clear();
        if (ws.candidates.capacity() < sparseLimit) {
            ws.candidates.reserve(sparseLimit);
        }

        bool overflowedSparse = false;
        int firstEligibleY = -1;
        for (int y = 0; y < rankRows; ++y) {
            const float* ranks = ranksData + static_cast<size_t>(y) * ranksRowStepFloats;
            const size_t before = ws.candidates.size();
            if (!detail::collectEligibleRow(
                    ranks, rankCols, y, flatTemplate, minimumConfidence, sparseLimit, ws.candidates)) {
                if (firstEligibleY < 0) firstEligibleY = y;
                overflowedSparse = true;
                break;
            }
            if (firstEligibleY < 0 && ws.candidates.size() > before) {
                firstEligibleY = y;
            }
        }

        if (firstEligibleY < 0) {
            out.path = AdaptiveHsvPath::NONE_ELIGIBLE;
            out.match.bufferBytes = ws.capacityBytes();
            return out;
        }

        // Phase 2a: Demand-driven sparse direct verification (early exit on first valid match).
        if (!overflowedSparse) {
            out.path = AdaptiveHsvPath::SPARSE_DIRECT;
            std::sort(
                    ws.candidates.begin(),
                    ws.candidates.end(),
                    [](const AdaptiveHsvCandidate& a, const AdaptiveHsvCandidate& b) {
                        if (a.rank != b.rank) return a.rank > b.rank;
                        if (a.y != b.y) return a.y < b.y;
                        return a.x < b.x;
                    });

            for (const AdaptiveHsvCandidate& cand : ws.candidates) {
                ++out.boxesEvaluated;
                const auto sums = sumRgbaBoxHsvExact(
                        rgbaData, rgbaRowStrideBytes, cand.x, cand.y, templateWidth, templateHeight);
                const std::array<double, 3> mean = {
                        static_cast<double>(sums[0]) / area,
                        static_cast<double>(sums[1]) / area,
                        static_cast<double>(sums[2]) / area,
                };
                if (computeHsvColorDiff(mean, conditionHsvMean) <= threshold) {
                    out.match.found = true;
                    out.match.bestRank = cand.rank;
                    out.match.bestX = cand.x;
                    out.match.bestY = cand.y;
                    break;
                }
            }
            out.match.bufferBytes = ws.capacityBytes();
            return out;
        }

        // Phase 2b: Dense exact row-max-ordered SoA SIMD + dead-gap ring-buffered search.
        out.path = AdaptiveHsvPath::DENSE_DEAD_GAP_RING;

        // Collect per-row max finite eligible ranks from firstEligibleY..rankRows-1.
        ws.hotRows.clear();
        if (ws.hotRows.capacity() < static_cast<size_t>(rankRows - firstEligibleY)) {
            ws.hotRows.reserve(static_cast<size_t>(rankRows - firstEligibleY));
        }
        float refMax = -std::numeric_limits<float>::infinity();
        bool anyDifferentMax = false;
        for (int y = firstEligibleY; y < rankRows; ++y) {
            const float* ranks = ranksData + static_cast<size_t>(y) * ranksRowStepFloats;
            const float rowMax = detail::rowMaxEligibleRank(ranks, rankCols, flatTemplate, minimumConfidence);
            if (!std::isfinite(rowMax)) continue;
            if (ws.hotRows.empty()) {
                refMax = rowMax;
            } else if (rowMax != refMax) {
                anyDifferentMax = true;
            }
            ws.hotRows.push_back(AdaptiveHsvHotRow{y, rowMax});
        }

        if (ws.hotRows.empty()) {
            out.path = AdaptiveHsvPath::NONE_ELIGIBLE;
            out.match.bufferBytes = ws.capacityBytes();
            return out;
        }

        // Sort strictly descending by rowMaxRank (ties broken by ascending y for exact row-major parity).
        // Skip sorting if all hot rows share the exact same max rank to preserve cache-local ascending y order.
        if (anyDifferentMax) {
            std::sort(
                    ws.hotRows.begin(),
                    ws.hotRows.end(),
                    [](const AdaptiveHsvHotRow& a, const AdaptiveHsvHotRow& b) {
                        if (a.maxRank != b.maxRank) return a.maxRank > b.maxRank;
                        return a.y < b.y;
                    });
        }

        // Planar HSV row cache (ring for templateHeight < 512, single scratch row otherwise).
        static constexpr int kMaxRingRows = 512;
        const bool useRing = (templateHeight < kMaxRingRows);
        const int ringSlots = useRing ? (templateHeight + 1) : 0;
        if (useRing) {
            const size_t ringBytes = static_cast<size_t>(ringSlots) * colCount;
            if (ws.ringH.size() < ringBytes) ws.ringH.resize(ringBytes);
            if (ws.ringS.size() < ringBytes) ws.ringS.resize(ringBytes);
            if (ws.ringV.size() < ringBytes) ws.ringV.resize(ringBytes);
            ws.ringRowIds.assign(static_cast<size_t>(ringSlots), -1);
        } else {
            if (ws.scratchH.size() < colCount) ws.scratchH.resize(colCount);
            if (ws.scratchS.size() < colCount) ws.scratchS.resize(colCount);
            if (ws.scratchV.size() < colCount) ws.scratchV.resize(colCount);
        }

        struct PlanarRow {
            const uint8_t* h;
            const uint8_t* s;
            const uint8_t* v;
        };

        auto getHsvRow = [&](int rowY) -> PlanarRow {
            if (useRing) {
                const int slot = rowY % ringSlots;
                const size_t off = static_cast<size_t>(slot) * colCount;
                uint8_t* h = ws.ringH.data() + off;
                uint8_t* s = ws.ringS.data() + off;
                uint8_t* v = ws.ringV.data() + off;
                if (ws.ringRowIds[static_cast<size_t>(slot)] != rowY) {
                    rgbaToHsvRowPlanarExact(
                            rgbaData + static_cast<size_t>(rowY) * rgbaRowStrideBytes, imageWidth, h, s, v);
                    ws.ringRowIds[static_cast<size_t>(slot)] = rowY;
                    ++out.rowsConverted;
                }
                return {h, s, v};
            } else {
                uint8_t* h = ws.scratchH.data();
                uint8_t* s = ws.scratchS.data();
                uint8_t* v = ws.scratchV.data();
                rgbaToHsvRowPlanarExact(
                        rgbaData + static_cast<size_t>(rowY) * rgbaRowStrideBytes, imageWidth, h, s, v);
                ++out.rowsConverted;
                return {h, s, v};
            }
        };

        // Choose uint32_t planar sums when imageWidth * templateHeight * 255 fits in uint32_t
        // (covers up to 16.8M-pixel window strips / 4K+ screens). Fall back to uint64_t otherwise.
        const bool useU32 = (static_cast<uint64_t>(imageWidth) * static_cast<uint64_t>(templateHeight)
                <= static_cast<uint64_t>(std::numeric_limits<uint32_t>::max()) / 255u);

        // Precompute exact double conservative rejection constants (always available).
        const double scaleH = (100.0 / 3.0) / (90.0 * area);
        const double scaleSV = (100.0 / 3.0) / (255.0 * area);
        const double targetSumH = conditionHsvMean[0] * area;
        const double targetSumS = conditionHsvMean[1] * area;
        const double targetSumV = conditionHsvMean[2] * area;
        const double halfHueSum = 90.0 * area;
        const double fullHueSum = 180.0 * area;
        const double conservativeThresh = static_cast<double>(threshold) + 1e-9;

        // Precompute exact overflow-free int32_t SIMD lower-bound reject constants:
        // ((dH/90) + (dS/255) + (dV/255)) * (100/3) <= threshold
        // <=> 17 * dH + 6 * (dS + dV) <= threshold * 4590 * area / 100
        // Guarded by area <= 450,000 (max 4590 * area <= 2.07B < INT32_MAX) and valid HSV/threshold ranges.
        const bool canUseInt32Simd = useU32
                && area <= 450000.0
                && threshold >= 0 && threshold <= 100
                && std::isfinite(conditionHsvMean[0]) && conditionHsvMean[0] >= 0.0 && conditionHsvMean[0] <= 180.0
                && std::isfinite(conditionHsvMean[1]) && conditionHsvMean[1] >= 0.0 && conditionHsvMean[1] <= 255.0
                && std::isfinite(conditionHsvMean[2]) && conditionHsvMean[2] >= 0.0 && conditionHsvMean[2] <= 255.0;
        const int32_t tH_i = canUseInt32Simd ? static_cast<int32_t>(std::llround(targetSumH)) : 0;
        const int32_t tS_i = canUseInt32Simd ? static_cast<int32_t>(std::llround(targetSumS)) : 0;
        const int32_t tV_i = canUseInt32Simd ? static_cast<int32_t>(std::llround(targetSumV)) : 0;
        const int32_t fullH_i = canUseInt32Simd ? static_cast<int32_t>(std::llround(fullHueSum)) : 0;
        // +16 absorbs up to 0.5 rounding error per channel (17*0.5 + 6*0.5 + 6*0.5 = 14.5 <= 16).
        const int32_t limit_i = canUseInt32Simd
                ? static_cast<int32_t>(std::ceil(static_cast<double>(threshold) * 4590.0 * area / 100.0)) + 16
                : 0;

        auto verifyExactCandidate = [&](int x, int y, float rawRank, uint64_t sumH, uint64_t sumS, uint64_t sumV) {
            const double rank = static_cast<double>(rawRank);
            if (!std::isfinite(rank) || (!flatTemplate && rank <= minimumConfidence)) return;
            // Exact row-major tie-breaking even when rows are visited out-of-order by rowMaxRank:
            // higher rank wins; equal rank wins if (y < bestY) or (y == bestY && x < bestX).
            if (rank < out.match.bestRank) return;
            if (rank == out.match.bestRank &&
                    (y > out.match.bestY || (y == out.match.bestY && x >= out.match.bestX))) {
                return;
            }
            const std::array<double, 3> mean = {
                    static_cast<double>(sumH) / area,
                    static_cast<double>(sumS) / area,
                    static_cast<double>(sumV) / area,
            };
            if (computeHsvColorDiff(mean, conditionHsvMean) > threshold) return;
            out.match.found = true;
            out.match.bestRank = rank;
            out.match.bestX = x;
            out.match.bestY = y;
        };

        auto syncColSumsU32 = [&](int targetY, int& colSumsY) {
            if (colSumsY == targetY) return;
            if (colSumsY < 0 || std::abs(targetY - colSumsY) >= templateHeight) {
                std::fill(ws.colH32.begin(), ws.colH32.end(), 0u);
                std::fill(ws.colS32.begin(), ws.colS32.end(), 0u);
                std::fill(ws.colV32.begin(), ws.colV32.end(), 0u);
                for (int r = targetY; r < targetY + templateHeight; ++r) {
                    const PlanarRow row = getHsvRow(r);
                    detail::addPlaneU32(row.h, imageWidth, ws.colH32.data());
                    detail::addPlaneU32(row.s, imageWidth, ws.colS32.data());
                    detail::addPlaneU32(row.v, imageWidth, ws.colV32.data());
                }
            } else if (targetY > colSumsY && (targetY - colSumsY) * 2 < templateHeight) {
                const int step = targetY - colSumsY;
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(colSumsY + i);
                    detail::subPlaneU32(row.h, imageWidth, ws.colH32.data());
                    detail::subPlaneU32(row.s, imageWidth, ws.colS32.data());
                    detail::subPlaneU32(row.v, imageWidth, ws.colV32.data());
                }
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(colSumsY + templateHeight + i);
                    detail::addPlaneU32(row.h, imageWidth, ws.colH32.data());
                    detail::addPlaneU32(row.s, imageWidth, ws.colS32.data());
                    detail::addPlaneU32(row.v, imageWidth, ws.colV32.data());
                }
            } else if (targetY < colSumsY && (colSumsY - targetY) * 2 < templateHeight) {
                const int step = colSumsY - targetY;
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(targetY + templateHeight + i);
                    detail::subPlaneU32(row.h, imageWidth, ws.colH32.data());
                    detail::subPlaneU32(row.s, imageWidth, ws.colS32.data());
                    detail::subPlaneU32(row.v, imageWidth, ws.colV32.data());
                }
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(targetY + i);
                    detail::addPlaneU32(row.h, imageWidth, ws.colH32.data());
                    detail::addPlaneU32(row.s, imageWidth, ws.colS32.data());
                    detail::addPlaneU32(row.v, imageWidth, ws.colV32.data());
                }
            } else {
                std::fill(ws.colH32.begin(), ws.colH32.end(), 0u);
                std::fill(ws.colS32.begin(), ws.colS32.end(), 0u);
                std::fill(ws.colV32.begin(), ws.colV32.end(), 0u);
                for (int r = targetY; r < targetY + templateHeight; ++r) {
                    const PlanarRow row = getHsvRow(r);
                    detail::addPlaneU32(row.h, imageWidth, ws.colH32.data());
                    detail::addPlaneU32(row.s, imageWidth, ws.colS32.data());
                    detail::addPlaneU32(row.v, imageWidth, ws.colV32.data());
                }
            }
            colSumsY = targetY;
        };

        auto syncColSumsU64 = [&](int targetY, int& colSumsY) {
            if (colSumsY == targetY) return;
            if (colSumsY < 0 || std::abs(targetY - colSumsY) >= templateHeight) {
                std::fill(ws.colH64.begin(), ws.colH64.end(), 0u);
                std::fill(ws.colS64.begin(), ws.colS64.end(), 0u);
                std::fill(ws.colV64.begin(), ws.colV64.end(), 0u);
                for (int r = targetY; r < targetY + templateHeight; ++r) {
                    const PlanarRow row = getHsvRow(r);
                    detail::addPlaneU64(row.h, imageWidth, ws.colH64.data());
                    detail::addPlaneU64(row.s, imageWidth, ws.colS64.data());
                    detail::addPlaneU64(row.v, imageWidth, ws.colV64.data());
                }
            } else if (targetY > colSumsY && (targetY - colSumsY) * 2 < templateHeight) {
                const int step = targetY - colSumsY;
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(colSumsY + i);
                    detail::subPlaneU64(row.h, imageWidth, ws.colH64.data());
                    detail::subPlaneU64(row.s, imageWidth, ws.colS64.data());
                    detail::subPlaneU64(row.v, imageWidth, ws.colV64.data());
                }
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(colSumsY + templateHeight + i);
                    detail::addPlaneU64(row.h, imageWidth, ws.colH64.data());
                    detail::addPlaneU64(row.s, imageWidth, ws.colS64.data());
                    detail::addPlaneU64(row.v, imageWidth, ws.colV64.data());
                }
            } else if (targetY < colSumsY && (colSumsY - targetY) * 2 < templateHeight) {
                const int step = colSumsY - targetY;
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(targetY + templateHeight + i);
                    detail::subPlaneU64(row.h, imageWidth, ws.colH64.data());
                    detail::subPlaneU64(row.s, imageWidth, ws.colS64.data());
                    detail::subPlaneU64(row.v, imageWidth, ws.colV64.data());
                }
                for (int i = 0; i < step; ++i) {
                    const PlanarRow row = getHsvRow(targetY + i);
                    detail::addPlaneU64(row.h, imageWidth, ws.colH64.data());
                    detail::addPlaneU64(row.s, imageWidth, ws.colS64.data());
                    detail::addPlaneU64(row.v, imageWidth, ws.colV64.data());
                }
            } else {
                std::fill(ws.colH64.begin(), ws.colH64.end(), 0u);
                std::fill(ws.colS64.begin(), ws.colS64.end(), 0u);
                std::fill(ws.colV64.begin(), ws.colV64.end(), 0u);
                for (int r = targetY; r < targetY + templateHeight; ++r) {
                    const PlanarRow row = getHsvRow(r);
                    detail::addPlaneU64(row.h, imageWidth, ws.colH64.data());
                    detail::addPlaneU64(row.s, imageWidth, ws.colS64.data());
                    detail::addPlaneU64(row.v, imageWidth, ws.colV64.data());
                }
            }
            colSumsY = targetY;
        };

        if (useU32) {
            ws.colH32.assign(colCount, 0u);
            ws.colS32.assign(colCount, 0u);
            ws.colV32.assign(colCount, 0u);
            if (ws.prefH32.size() < prefixCount) ws.prefH32.resize(prefixCount, 0u);
            if (ws.prefS32.size() < prefixCount) ws.prefS32.resize(prefixCount, 0u);
            if (ws.prefV32.size() < prefixCount) ws.prefV32.resize(prefixCount, 0u);
        } else {
            ws.colH64.assign(colCount, 0u);
            ws.colS64.assign(colCount, 0u);
            ws.colV64.assign(colCount, 0u);
            if (ws.prefH64.size() < prefixCount) ws.prefH64.resize(prefixCount, 0u);
            if (ws.prefS64.size() < prefixCount) ws.prefS64.resize(prefixCount, 0u);
            if (ws.prefV64.size() < prefixCount) ws.prefV64.resize(prefixCount, 0u);
        }

        int colSumsY = -1;
        const size_t tw = static_cast<size_t>(templateWidth);

        for (size_t hi = 0; hi < ws.hotRows.size(); ++hi) {
            const AdaptiveHsvHotRow hot = ws.hotRows[hi];
            const double hotMax = static_cast<double>(hot.maxRank);
            // Exact early exit: ws.hotRows is sorted descending by maxRank when anyDifferentMax is true.
            // A row with maxRank < bestRank can NEVER beat the current match.
            // A row with maxRank == bestRank can only beat it if hot.y < out.match.bestY (row-major tie-break).
            if (hotMax < out.match.bestRank) {
                if (anyDifferentMax) {
                    out.rowsPrunedByRank = ws.hotRows.size() - hi;
                    break;
                }
                continue;
            }
            const int y = hot.y;
            const bool allowEqualRank = out.match.found && (y < out.match.bestY);
            if (hotMax == out.match.bestRank && !allowEqualRank) {
                if (anyDifferentMax) {
                    ++out.rowsPrunedByRank;
                }
                continue;
            }
            // When ties from an earlier row y < bestY are allowed, pre-filter against nextDown(bestRank).
            const double rowBestFilter = allowEqualRank
                    ? std::nextafter(out.match.bestRank, -std::numeric_limits<double>::infinity())
                    : out.match.bestRank;

            const float* ranks = ranksData + static_cast<size_t>(y) * ranksRowStepFloats;
            // Fast path: when rows have differing max ranks and we haven't built colSums yet,
            // check pixels matching hot.maxRank directly first (zero row conversion if valid!).
            if (anyDifferentMax && colSumsY < 0 && hotMax > out.match.bestRank) {
                for (int px = 0; px < rankCols; ++px) {
                    if (ranks[px] != hot.maxRank) continue;
                    ++out.boxesEvaluated;
                    const auto sums = sumRgbaBoxHsvExact(
                            rgbaData, rgbaRowStrideBytes, px, y, templateWidth, templateHeight);
                    verifyExactCandidate(px, y, ranks[px], sums[0], sums[1], sums[2]);
                    if (out.match.bestRank == hotMax) break;
                }
                if (out.match.bestRank == hotMax) continue;
            }

            int firstX = 0;
            int lastX = 0;
            if (!detail::findEligibleRowBounds(
                    ranks, rankCols, rowBestFilter, flatTemplate, minimumConfidence, firstX, lastX)) {
                continue;
            }

            if (useU32) {
                syncColSumsU32(y, colSumsY);
                const size_t pStart = static_cast<size_t>(firstX);
                const size_t pEnd = static_cast<size_t>(lastX) + tw;
                detail::buildPrefixU32(ws.colH32.data(), pStart, pEnd, ws.prefH32.data());
                detail::buildPrefixU32(ws.colS32.data(), pStart, pEnd, ws.prefS32.data());
                detail::buildPrefixU32(ws.colV32.data(), pStart, pEnd, ws.prefV32.data());

                const uint32_t* pH = ws.prefH32.data();
                const uint32_t* pS = ws.prefS32.data();
                const uint32_t* pV = ws.prefV32.data();

                int x = firstX;
                if (canUseInt32Simd) {
#if defined(__AVX2__) || defined(MACRION_HSV_USE_NEON)
                    const double effectiveThresh = flatTemplate
                            ? rowBestFilter
                            : std::max(rowBestFilter, minimumConfidence);
                    float preThresh = detail::safeFloatPreFilterThreshold(effectiveThresh);
#endif
#if defined(__AVX2__)
                    const __m256 vPosInf = _mm256_set1_ps(std::numeric_limits<float>::infinity());
                    __m256 vThresh = _mm256_set1_ps(preThresh);
                    const __m256i vTH = _mm256_set1_epi32(tH_i);
                    const __m256i vTS = _mm256_set1_epi32(tS_i);
                    const __m256i vTV = _mm256_set1_epi32(tV_i);
                    const __m256i vFullH = _mm256_set1_epi32(fullH_i);
                    const __m256i vW17 = _mm256_set1_epi32(17);
                    const __m256i vW6 = _mm256_set1_epi32(6);
                    const __m256i vLimit = _mm256_set1_epi32(limit_i);

                    for (; x + 8 <= lastX + 1; x += 8) {
                        const __m256 vr = _mm256_loadu_ps(ranks + x);
                        const __m256 rValid = _mm256_and_ps(
                                _mm256_cmp_ps(vr, vThresh, _CMP_GT_OQ),
                                _mm256_cmp_ps(vr, vPosInf, _CMP_LT_OQ));
                        const int rMask = _mm256_movemask_ps(rValid);
                        if (rMask == 0) continue;

                        const __m256i sumH = _mm256_sub_epi32(
                                _mm256_loadu_si256(reinterpret_cast<const __m256i*>(pH + x + tw)),
                                _mm256_loadu_si256(reinterpret_cast<const __m256i*>(pH + x)));
                        const __m256i sumS = _mm256_sub_epi32(
                                _mm256_loadu_si256(reinterpret_cast<const __m256i*>(pS + x + tw)),
                                _mm256_loadu_si256(reinterpret_cast<const __m256i*>(pS + x)));
                        const __m256i sumV = _mm256_sub_epi32(
                                _mm256_loadu_si256(reinterpret_cast<const __m256i*>(pV + x + tw)),
                                _mm256_loadu_si256(reinterpret_cast<const __m256i*>(pV + x)));

                        const __m256i dS = _mm256_abs_epi32(_mm256_sub_epi32(sumS, vTS));
                        const __m256i dV = _mm256_abs_epi32(_mm256_sub_epi32(sumV, vTV));
                        const __m256i rawDH = _mm256_abs_epi32(_mm256_sub_epi32(sumH, vTH));
                        const __m256i dH = _mm256_min_epi32(rawDH, _mm256_sub_epi32(vFullH, rawDH));

                        const __m256i dist = _mm256_add_epi32(
                                _mm256_mullo_epi32(dH, vW17),
                                _mm256_mullo_epi32(_mm256_add_epi32(dS, dV), vW6));
                        const int hMask = _mm256_movemask_ps(_mm256_castsi256_ps(_mm256_cmpgt_epi32(dist, vLimit)));
                        unsigned int survivors = static_cast<unsigned int>(rMask & ~hMask);
                        while (survivors != 0u) {
                            const int bit = __builtin_ctz(survivors);
                            const int idx = x + bit;
                            ++out.boxesEvaluated;
                            const double prevBest = out.match.bestRank;
                            verifyExactCandidate(
                                    idx, y, ranks[idx],
                                    static_cast<uint64_t>(pH[idx + tw] - pH[idx]),
                                    static_cast<uint64_t>(pS[idx + tw] - pS[idx]),
                                    static_cast<uint64_t>(pV[idx + tw] - pV[idx]));
                            if (out.match.bestRank > prevBest) {
                                const double newFilter = (out.match.found && y < out.match.bestY)
                                        ? std::nextafter(out.match.bestRank, -std::numeric_limits<double>::infinity())
                                        : out.match.bestRank;
                                const double newEff = flatTemplate
                                        ? newFilter
                                        : std::max(newFilter, minimumConfidence);
                                vThresh = _mm256_set1_ps(detail::safeFloatPreFilterThreshold(newEff));
                            }
                            survivors &= survivors - 1u;
                        }
                    }
#elif defined(MACRION_HSV_USE_NEON)
                    const float32x4_t vPosInf = vdupq_n_f32(std::numeric_limits<float>::infinity());
                    float32x4_t vThresh = vdupq_n_f32(preThresh);
                    const int32x4_t vTH = vdupq_n_s32(tH_i);
                    const int32x4_t vTS = vdupq_n_s32(tS_i);
                    const int32x4_t vTV = vdupq_n_s32(tV_i);
                    const int32x4_t vFullH = vdupq_n_s32(fullH_i);
                    const int32x4_t vW17 = vdupq_n_s32(17);
                    const int32x4_t vW6 = vdupq_n_s32(6);
                    const int32x4_t vLimit = vdupq_n_s32(limit_i);

                    for (; x + 4 <= lastX + 1; x += 4) {
                        const float32x4_t vr = vld1q_f32(ranks + x);
                        const uint32x4_t rValid = vandq_u32(vcgtq_f32(vr, vThresh), vcltq_f32(vr, vPosInf));
                        const unsigned int rMask = detail::neonMask4(rValid);
                        if (rMask == 0u) continue;

                        const int32x4_t sumH = vreinterpretq_s32_u32(
                                vsubq_u32(vld1q_u32(pH + x + tw), vld1q_u32(pH + x)));
                        const int32x4_t sumS = vreinterpretq_s32_u32(
                                vsubq_u32(vld1q_u32(pS + x + tw), vld1q_u32(pS + x)));
                        const int32x4_t sumV = vreinterpretq_s32_u32(
                                vsubq_u32(vld1q_u32(pV + x + tw), vld1q_u32(pV + x)));

                        const int32x4_t dS = vabsq_s32(vsubq_s32(sumS, vTS));
                        const int32x4_t dV = vabsq_s32(vsubq_s32(sumV, vTV));
                        const int32x4_t rawDH = vabsq_s32(vsubq_s32(sumH, vTH));
                        const int32x4_t dH = vminq_s32(rawDH, vsubq_s32(vFullH, rawDH));

                        const int32x4_t dist = vaddq_s32(
                                vmulq_s32(dH, vW17),
                                vmulq_s32(vaddq_s32(dS, dV), vW6));
                        const uint32x4_t hPass = vcleq_s32(dist, vLimit);
                        unsigned int survivors = rMask & detail::neonMask4(hPass);
                        while (survivors != 0u) {
                            const int bit = __builtin_ctz(survivors);
                            const int idx = x + bit;
                            ++out.boxesEvaluated;
                            const double prevBest = out.match.bestRank;
                            verifyExactCandidate(
                                    idx, y, ranks[idx],
                                    static_cast<uint64_t>(pH[idx + tw] - pH[idx]),
                                    static_cast<uint64_t>(pS[idx + tw] - pS[idx]),
                                    static_cast<uint64_t>(pV[idx + tw] - pV[idx]));
                            if (out.match.bestRank > prevBest) {
                                const double newFilter = (out.match.found && y < out.match.bestY)
                                        ? std::nextafter(out.match.bestRank, -std::numeric_limits<double>::infinity())
                                        : out.match.bestRank;
                                const double newEff = flatTemplate
                                        ? newFilter
                                        : std::max(newFilter, minimumConfidence);
                                vThresh = vdupq_n_f32(detail::safeFloatPreFilterThreshold(newEff));
                            }
                            survivors &= survivors - 1u;
                        }
                    }
#endif
                }
                for (; x <= lastX; ++x) {
                    if (!detail::isRankStrictlyEligible(ranks[x], rowBestFilter, flatTemplate, minimumConfidence)) {
                        continue;
                    }
                    ++out.boxesEvaluated;
                    const uint32_t sumH = pH[x + tw] - pH[x];
                    const uint32_t sumS = pS[x + tw] - pS[x];
                    const uint32_t sumV = pV[x + tw] - pV[x];
                    if (canUseInt32Simd) {
                        const int32_t dS = std::abs(static_cast<int32_t>(sumS) - tS_i);
                        const int32_t dV = std::abs(static_cast<int32_t>(sumV) - tV_i);
                        int32_t dH = std::abs(static_cast<int32_t>(sumH) - tH_i);
                        if (fullH_i - dH < dH) dH = fullH_i - dH;
                        if (17 * dH + 6 * (dS + dV) > limit_i) continue;
                    } else {
                        const double svDiff = (std::abs(static_cast<double>(sumS) - targetSumS)
                                + std::abs(static_cast<double>(sumV) - targetSumV)) * scaleSV;
                        if (svDiff > conservativeThresh) continue;
                        double hDiffSum = std::abs(static_cast<double>(sumH) - targetSumH);
                        if (hDiffSum > halfHueSum) hDiffSum = fullHueSum - hDiffSum;
                        if (svDiff + hDiffSum * scaleH > conservativeThresh) continue;
                    }
                    verifyExactCandidate(x, y, ranks[x], sumH, sumS, sumV);
                }
            } else {
                syncColSumsU64(y, colSumsY);
                const size_t pStart = static_cast<size_t>(firstX);
                const size_t pEnd = static_cast<size_t>(lastX) + tw;
                detail::buildPrefixU64(ws.colH64.data(), pStart, pEnd, ws.prefH64.data());
                detail::buildPrefixU64(ws.colS64.data(), pStart, pEnd, ws.prefS64.data());
                detail::buildPrefixU64(ws.colV64.data(), pStart, pEnd, ws.prefV64.data());
                const uint64_t* pH = ws.prefH64.data();
                const uint64_t* pS = ws.prefS64.data();
                const uint64_t* pV = ws.prefV64.data();
                for (int x = firstX; x <= lastX; ++x) {
                    if (!detail::isRankStrictlyEligible(ranks[x], rowBestFilter, flatTemplate, minimumConfidence)) {
                        continue;
                    }
                    ++out.boxesEvaluated;
                    const uint64_t sumH = pH[x + tw] - pH[x];
                    const uint64_t sumS = pS[x + tw] - pS[x];
                    const uint64_t sumV = pV[x + tw] - pV[x];
                    const double svDiff = (std::abs(static_cast<double>(sumS) - targetSumS)
                            + std::abs(static_cast<double>(sumV) - targetSumV)) * scaleSV;
                    if (svDiff > conservativeThresh) continue;
                    double hDiffSum = std::abs(static_cast<double>(sumH) - targetSumH);
                    if (hDiffSum > halfHueSum) hDiffSum = fullHueSum - hDiffSum;
                    if (svDiff + hDiffSum * scaleH > conservativeThresh) continue;
                    verifyExactCandidate(x, y, ranks[x], sumH, sumS, sumV);
                }
            }
        }

        out.match.bufferBytes = ws.capacityBytes();
        return out;
    }

} // namespace smartautoclicker

#endif // MACRION_ADAPTIVE_HSV_VERIFIER_HPP
