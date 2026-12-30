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
#endif

namespace smartautoclicker {

    /**
     * Exact lookup tables reproducing OpenCV 4.x COLOR_RGB2HSV (HSV_SHIFT=12, hrange=180).
     * Verified bit-exact (0 mismatches across all 16,777,216 24-bit RGB triples).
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

    /**
     * Exact single-pixel HSV conversion using caller-hoisted table pointers.
     * Bit-exact with OpenCV 4.x COLOR_RGB2HSV across all 16,777,216 24-bit RGB triples.
     */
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

    /** Single-pass fused RGBA (4 bytes/px) -> HSV (3 bytes/px), bit-exact with OpenCV. */
    inline void rgbaToHsvRowExact(const uint8_t* __restrict__ rgbaRow, int width, uint8_t* __restrict__ dstHsv) {
        const int32_t* __restrict__ sdiv = kExactHsvTables.sdiv.data();
        const int32_t* __restrict__ hdiv180 = kExactHsvTables.hdiv180.data();
        for (int x = 0; x < width; ++x) {
            const uint8_t* px = rgbaRow + static_cast<size_t>(x) * 4u;
            uint8_t* out = dstHsv + static_cast<size_t>(x) * 3u;
            rgbaToHsvPixelExactWithTables(sdiv, hdiv180, px[0], px[1], px[2], out[0], out[1], out[2]);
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
                uint8_t h, s, v;
                rgbaToHsvPixelExactWithTables(sdiv, hdiv180, row[dx * 4], row[dx * 4 + 1], row[dx * 4 + 2], h, s, v);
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
    };

    struct AdaptiveHsvWorkspace {
        std::vector<AdaptiveHsvCandidate> candidates;
        std::vector<uint64_t> colSums;
        std::vector<uint64_t> rowPrefix;
        std::vector<uint8_t> ringBuffer;
        std::vector<int> ringRowIds;
        std::vector<uint8_t> scratchOldRow;
        std::vector<uint8_t> scratchNewRow;
        std::vector<uint8_t> rowHasEligible;

        size_t capacityBytes() const {
            return candidates.capacity() * sizeof(AdaptiveHsvCandidate)
                    + (colSums.capacity() + rowPrefix.capacity()) * sizeof(uint64_t)
                    + ringBuffer.capacity()
                    + ringRowIds.capacity() * sizeof(int)
                    + scratchOldRow.capacity()
                    + scratchNewRow.capacity()
                    + rowHasEligible.capacity();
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
         * Conservative float32 pre-filter threshold strictly below `doubleThresh` so AVX2
         * never drops a float whose double-promoted value strictly exceeds `doubleThresh`.
         */
        inline float safeFloatPreFilterThreshold(double doubleThresh) {
            if (!std::isfinite(doubleThresh)) {
                return doubleThresh > 0.0
                        ? std::numeric_limits<float>::infinity()
                        : -std::numeric_limits<float>::infinity();
            }
            const float f = static_cast<float>(doubleThresh);
            // Step down 1 ULP to guarantee f <= doubleThresh strictly (except at -inf).
            return std::nextafter(f, -std::numeric_limits<float>::infinity());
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
         * Collects eligible candidates in row `y` using AVX2 pre-filtering.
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
#endif
            for (; x < rankCols; ++x) {
                if (isRankStrictlyEligible(ranks[x], negInf, flatTemplate, minimumConfidence)) {
                    if (out.size() >= sparseLimit) return false;
                    out.push_back(AdaptiveHsvCandidate{x, y, static_cast<double>(ranks[x])});
                }
            }
            return true;
        }

        inline void addRowToColSums(const uint8_t* row, size_t colBufLen, uint64_t* colSums) {
            for (size_t i = 0; i < colBufLen; ++i) {
                colSums[i] += row[i];
            }
        }

        inline void subRowFromColSums(const uint8_t* row, size_t colBufLen, uint64_t* colSums) {
            for (size_t i = 0; i < colBufLen; ++i) {
                colSums[i] -= row[i];
            }
        }

    } // namespace detail

    /**
     * Exact demand-driven adaptive HSV color verifier for TemplateMatcher fallback.
     *
     * Architecture:
     * 1. Fast AVX2/scalar scan over `ranks` collecting eligible candidates up to `sparseLimit`.
     * 2. If 0 eligible: returns immediately with zero RGBA->HSV conversions.
     * 3. If 1..sparseLimit eligible: sorts by (rank DESC, y ASC, x ASC) and verifies only
     *    those exact bounding boxes with fused integer RGBA->HSV, stopping on the first match.
     * 4. If >sparseLimit eligible: switches seamlessly to a single-pass ring-buffered fused
     *    RGBA->HSV box-sum search starting at `firstEligibleY`, skipping dead vertical gaps
     *    (never converting rows that cannot contribute to an eligible improving window) and
     *    building prefix sums only across `[firstEligibleX, lastEligibleX + tw]`.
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
        const size_t colBufLen = colCount * 3u;
        const size_t prefixBufLen = (colCount + 1u) * 3u;
        if (colBufLen / 3u != colCount || prefixBufLen / 3u != colCount + 1u) return out;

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

        // Phase 2b: Dense exact dead-gap-skipping ring-buffered fused RGBA->HSV box-sum search.
        out.path = AdaptiveHsvPath::DENSE_DEAD_GAP_RING;
        ws.colSums.assign(colBufLen, 0u);
        if (ws.rowPrefix.size() < prefixBufLen) ws.rowPrefix.resize(prefixBufLen, 0u);

        static constexpr int kMaxRingRows = 512;
        const bool useRing = (templateHeight < kMaxRingRows);
        const int ringSlots = useRing ? (templateHeight + 1) : 0;
        if (useRing) {
            const size_t ringBytes = static_cast<size_t>(ringSlots) * colBufLen;
            if (ws.ringBuffer.size() < ringBytes) ws.ringBuffer.resize(ringBytes);
            ws.ringRowIds.assign(static_cast<size_t>(ringSlots), -1);
        } else {
            if (ws.scratchOldRow.size() < colBufLen) ws.scratchOldRow.resize(colBufLen);
            if (ws.scratchNewRow.size() < colBufLen) ws.scratchNewRow.resize(colBufLen);
        }

        auto getHsvRow = [&](int rowY, bool isOldSlot) -> const uint8_t* {
            if (useRing) {
                const int slot = rowY % ringSlots;
                uint8_t* dst = ws.ringBuffer.data() + static_cast<size_t>(slot) * colBufLen;
                if (ws.ringRowIds[static_cast<size_t>(slot)] != rowY) {
                    const uint8_t* rgbaRow = rgbaData + static_cast<size_t>(rowY) * rgbaRowStrideBytes;
                    rgbaToHsvRowExact(rgbaRow, imageWidth, dst);
                    ws.ringRowIds[static_cast<size_t>(slot)] = rowY;
                    ++out.rowsConverted;
                }
                return dst;
            } else {
                uint8_t* dst = isOldSlot ? ws.scratchOldRow.data() : ws.scratchNewRow.data();
                const uint8_t* rgbaRow = rgbaData + static_cast<size_t>(rowY) * rgbaRowStrideBytes;
                rgbaToHsvRowExact(rgbaRow, imageWidth, dst);
                ++out.rowsConverted;
                return dst;
            }
        };

        auto syncColSumsToRow = [&](int targetY, int& colSumsY) {
            if (colSumsY == targetY) return;
            if (colSumsY < 0 || (targetY - colSumsY) >= templateHeight) {
                // Dead-gap jump: reset and accumulate only [targetY, targetY + th).
                std::fill(ws.colSums.begin(), ws.colSums.end(), 0u);
                for (int r = targetY; r < targetY + templateHeight; ++r) {
                    detail::addRowToColSums(getHsvRow(r, false), colBufLen, ws.colSums.data());
                }
            } else if ((targetY - colSumsY) * 2 < templateHeight) {
                // Small advance: slide incrementally. Subtract old rows before fetching new rows
                // so ring-buffer slot reuse can never alias oldRow and newRow.
                const int step = targetY - colSumsY;
                for (int i = 0; i < step; ++i) {
                    detail::subRowFromColSums(getHsvRow(colSumsY + i, true), colBufLen, ws.colSums.data());
                }
                for (int i = 0; i < step; ++i) {
                    detail::addRowToColSums(getHsvRow(colSumsY + templateHeight + i, false), colBufLen, ws.colSums.data());
                }
            } else {
                // Large advance within window: fewer touches to rebuild directly from ring/rows.
                std::fill(ws.colSums.begin(), ws.colSums.end(), 0u);
                for (int r = targetY; r < targetY + templateHeight; ++r) {
                    detail::addRowToColSums(getHsvRow(r, false), colBufLen, ws.colSums.data());
                }
            }
            colSumsY = targetY;
        };

        int colSumsY = -1;
        const size_t tw = static_cast<size_t>(templateWidth);

        // Precompute division-free conservative rejection constants for the dense inner loop.
        // Any window failing this check is guaranteed to fail computeHsvColorDiff(mean, condHsv) > threshold.
        // Survivors fall through to the exact computeHsvColorDiff check for 100% parity.
        const double scaleH = (100.0 / 3.0) / (90.0 * area);
        const double scaleSV = (100.0 / 3.0) / (255.0 * area);
        const double targetSumH = conditionHsvMean[0] * area;
        const double targetSumS = conditionHsvMean[1] * area;
        const double targetSumV = conditionHsvMean[2] * area;
        const double halfHueSum = 90.0 * area;
        const double fullHueSum = 180.0 * area;
        const double conservativeThresh = static_cast<double>(threshold) + 1e-9;

        for (int y = firstEligibleY; y < rankRows; ++y) {
            const float* ranks = ranksData + static_cast<size_t>(y) * ranksRowStepFloats;
            int firstX = 0;
            int lastX = 0;
            if (!detail::findEligibleRowBounds(
                    ranks, rankCols, out.match.bestRank, flatTemplate, minimumConfidence, firstX, lastX)) {
                continue;
            }

            syncColSumsToRow(y, colSumsY);

            // Build horizontal prefix sums ONLY over [firstX, lastX + tw).
            const size_t prefixStart = static_cast<size_t>(firstX);
            const size_t prefixEnd = static_cast<size_t>(lastX) + tw;
            const size_t startOff = prefixStart * 3u;
            ws.rowPrefix[startOff] = 0u;
            ws.rowPrefix[startOff + 1u] = 0u;
            ws.rowPrefix[startOff + 2u] = 0u;
            for (size_t x = prefixStart; x < prefixEnd; ++x) {
                const size_t idx = x * 3u;
                const size_t next = idx + 3u;
                ws.rowPrefix[next] = ws.rowPrefix[idx] + ws.colSums[idx];
                ws.rowPrefix[next + 1u] = ws.rowPrefix[idx + 1u] + ws.colSums[idx + 1u];
                ws.rowPrefix[next + 2u] = ws.rowPrefix[idx + 2u] + ws.colSums[idx + 2u];
            }

            for (int x = firstX; x <= lastX; ++x) {
                const double rank = static_cast<double>(ranks[x]);
                if (rank <= out.match.bestRank || !std::isfinite(rank) ||
                        (!flatTemplate && rank <= minimumConfidence)) {
                    continue;
                }
                ++out.boxesEvaluated;
                const size_t left = static_cast<size_t>(x) * 3u;
                const size_t right = (static_cast<size_t>(x) + tw) * 3u;
                const uint64_t sumH = ws.rowPrefix[right] - ws.rowPrefix[left];
                const uint64_t sumS = ws.rowPrefix[right + 1u] - ws.rowPrefix[left + 1u];
                const uint64_t sumV = ws.rowPrefix[right + 2u] - ws.rowPrefix[left + 2u];

                // Fast division-free conservative lower-bound reject.
                const double svDiff = (std::abs(static_cast<double>(sumS) - targetSumS)
                        + std::abs(static_cast<double>(sumV) - targetSumV)) * scaleSV;
                if (svDiff > conservativeThresh) continue;
                double hDiffSum = std::abs(static_cast<double>(sumH) - targetSumH);
                if (hDiffSum > halfHueSum) hDiffSum = fullHueSum - hDiffSum;
                if (svDiff + hDiffSum * scaleH > conservativeThresh) continue;

                // Exact verification for all surviving candidates.
                const std::array<double, 3> mean = {
                        static_cast<double>(sumH) / area,
                        static_cast<double>(sumS) / area,
                        static_cast<double>(sumV) / area,
                };
                if (computeHsvColorDiff(mean, conditionHsvMean) > threshold) continue;

                out.match.found = true;
                out.match.bestRank = rank;
                out.match.bestX = x;
                out.match.bestY = y;
            }
        }

        out.match.bufferBytes = ws.capacityBytes();
        return out;
    }

} // namespace smartautoclicker

#endif // MACRION_ADAPTIVE_HSV_VERIFIER_HPP
