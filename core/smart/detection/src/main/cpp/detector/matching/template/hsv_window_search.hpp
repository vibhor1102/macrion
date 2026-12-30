#ifndef MACRION_HSV_WINDOW_SEARCH_HPP
#define MACRION_HSV_WINDOW_SEARCH_HPP

#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

namespace smartautoclicker {

    struct HsvWindowSearchResult {
        bool found = false;
        int bestX = 0;
        int bestY = 0;
        double bestRank = -std::numeric_limits<double>::infinity();
        size_t bufferBytes = 0;
    };

    inline double computeHsvColorDiff(
            const std::array<double, 3>& imageHsvMean,
            const std::array<double, 3>& conditionHsvMean
    ) {
        // Compute shortest arc distance (H channel is circular [0, 180] in OpenCV).
        double hDiff = std::abs(imageHsvMean[0] - conditionHsvMean[0]);
        if (hDiff > 90.0) hDiff = 180.0 - hDiff;

        // S and V channels are linear [0, 255].
        const double sDiff = std::abs(imageHsvMean[1] - conditionHsvMean[1]);
        const double vDiff = std::abs(imageHsvMean[2] - conditionHsvMean[2]);

        // Normalize each channel to [0, 100] then average.
        return ((hDiff / 90.0) + (sDiff / 255.0) + (vDiff / 255.0)) * (100.0 / 3.0);
    }

    /**
     * Core row-sliding uint64_t HSV box-sum search parameterized by a row pointer provider.
     * `getRow(y, isOldRow)` returns a pointer to `hsvWidth * 3` HSV bytes; when called with
     * `isOldRow = true` and `false` in the same iteration, the returned pointers must not alias.
     */
    template <typename RowPtrFn>
    inline HsvWindowSearchResult findBestColorValidCandidateByRow(
            RowPtrFn&& getRow,
            int hsvWidth,
            int hsvHeight,
            int templateWidth,
            int templateHeight,
            const float* ranksData,
            size_t ranksRowStepFloats,
            int rankRows,
            int rankCols,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            bool flatTemplate,
            double minimumConfidence
    ) {
        HsvWindowSearchResult result;
        if (!ranksData) return result;
        if (hsvWidth <= 0 || hsvHeight <= 0 || templateWidth <= 0 || templateHeight <= 0) return result;
        if (rankRows <= 0 || rankCols <= 0) return result;
        if (templateWidth > hsvWidth || templateHeight > hsvHeight) return result;
        if (rankRows > hsvHeight - templateHeight + 1 || rankCols > hsvWidth - templateWidth + 1) {
            return result;
        }
        if (ranksRowStepFloats < static_cast<size_t>(rankCols)) return result;

        const auto eligible = [&](double rank) {
            return std::isfinite(rank) && (flatTemplate || rank > minimumConfidence);
        };

        const size_t colCount = static_cast<size_t>(hsvWidth);
        const size_t colBufLen = colCount * 3u;
        const size_t prefixBufLen = (colCount + 1u) * 3u;

        // Guard against size_t overflow for adversarial huge widths.
        if (colBufLen / 3u != colCount || prefixBufLen / 3u != colCount + 1u) return result;

        std::vector<uint64_t> colSums(colBufLen, 0u);
        std::vector<uint64_t> rowPrefix(prefixBufLen, 0u);
        result.bufferBytes = (colSums.capacity() + rowPrefix.capacity()) * sizeof(uint64_t);

        const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);
        const auto tw = static_cast<size_t>(templateWidth);

        // Initialize column sums for rows [0, templateHeight).
        for (int y = 0; y < templateHeight; ++y) {
            const uint8_t* row = getRow(y, false);
            for (size_t i = 0; i < colBufLen; ++i) {
                colSums[i] += row[i];
            }
        }

        for (int y = 0; y < rankRows; ++y) {
            if (y > 0) {
                const uint8_t* oldRow = getRow(y - 1, true);
                const uint8_t* newRow = getRow(y + templateHeight - 1, false);
                for (size_t i = 0; i < colBufLen; ++i) {
                    colSums[i] = colSums[i] + newRow[i] - oldRow[i];
                }
            }

            const float* ranks = ranksData + static_cast<size_t>(y) * ranksRowStepFloats;

            // Lazy prefix sum: skip building rowPrefix on rows with no eligible improving candidate.
            int firstEligibleX = -1;
            for (int x = 0; x < rankCols; ++x) {
                const double rank = ranks[x];
                if (rank > result.bestRank && eligible(rank)) {
                    firstEligibleX = x;
                    break;
                }
            }
            if (firstEligibleX < 0) continue;

            rowPrefix[0] = 0u;
            rowPrefix[1] = 0u;
            rowPrefix[2] = 0u;
            for (size_t x = 0; x < colCount; ++x) {
                const size_t src = x * 3u;
                const size_t dst = (x + 1u) * 3u;
                rowPrefix[dst] = rowPrefix[src] + colSums[src];
                rowPrefix[dst + 1u] = rowPrefix[src + 1u] + colSums[src + 1u];
                rowPrefix[dst + 2u] = rowPrefix[src + 2u] + colSums[src + 2u];
            }

            for (int x = firstEligibleX; x < rankCols; ++x) {
                const double rank = ranks[x];
                if (rank <= result.bestRank || !eligible(rank)) continue;

                const size_t left = static_cast<size_t>(x) * 3u;
                const size_t right = (static_cast<size_t>(x) + tw) * 3u;
                const std::array<double, 3> mean = {
                    static_cast<double>(rowPrefix[right] - rowPrefix[left]) / area,
                    static_cast<double>(rowPrefix[right + 1u] - rowPrefix[left + 1u]) / area,
                    static_cast<double>(rowPrefix[right + 2u] - rowPrefix[left + 2u]) / area,
                };
                if (computeHsvColorDiff(mean, conditionHsvMean) > threshold) continue;

                result.found = true;
                result.bestRank = rank;
                result.bestX = x;
                result.bestY = y;
            }
        }

        return result;
    }

    /**
     * Exact row-sliding uint64_t HSV box-sum search with lazy 1-D row prefix sums, writing rows
     * into caller-owned distinct buffers through `void fillHsvRow(int y, uint8_t* dst)` so
     * aliasing bugs are impossible by construction and callers never need a full-screen HSV buffer.
     */
    template <typename RowFiller>
    inline HsvWindowSearchResult findBestColorValidCandidateWithRowFiller(
            RowFiller&& fillHsvRow,
            int hsvWidth,
            int hsvHeight,
            int templateWidth,
            int templateHeight,
            const float* ranksData,
            size_t ranksRowStepFloats,
            int rankRows,
            int rankCols,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            bool flatTemplate,
            double minimumConfidence
    ) {
        if (!ranksData || hsvWidth <= 0 || hsvHeight <= 0 || templateWidth <= 0 || templateHeight <= 0) return {};
        if (rankRows <= 0 || rankCols <= 0 || templateWidth > hsvWidth || templateHeight > hsvHeight) return {};
        if (rankRows > hsvHeight - templateHeight + 1 || rankCols > hsvWidth - templateWidth + 1) return {};
        if (ranksRowStepFloats < static_cast<size_t>(rankCols)) return {};

        const size_t colCount = static_cast<size_t>(hsvWidth);
        const size_t colBufLen = colCount * 3u;
        if (colBufLen / 3u != colCount) return {};

        // Use a circular ring buffer of (templateHeight + 1) rows (capped at 256 rows) so every
        // interior row is converted from RGBA -> RGB -> HSV at most once instead of twice.
        constexpr int kMaxRingRows = 256;
        if (templateHeight + 1 <= kMaxRingRows) {
            const size_t ringRows = static_cast<size_t>(templateHeight) + 1u;
            const size_t totalRingBytes = ringRows * colBufLen;
            std::vector<uint8_t> ring(totalRingBytes, 0u);
            HsvWindowSearchResult result = findBestColorValidCandidateByRow(
                    [&](int y, bool isOldRow) -> const uint8_t* {
                        uint8_t* slot = ring.data() + (static_cast<size_t>(y) % ringRows) * colBufLen;
                        if (!isOldRow) {
                            fillHsvRow(y, slot);
                        }
                        return slot;
                    },
                    hsvWidth,
                    hsvHeight,
                    templateWidth,
                    templateHeight,
                    ranksData,
                    ranksRowStepFloats,
                    rankRows,
                    rankCols,
                    conditionHsvMean,
                    threshold,
                    flatTemplate,
                    minimumConfidence
            );
            result.bufferBytes += ring.capacity() * sizeof(uint8_t);
            return result;
        }

        std::vector<uint8_t> oldRowBuf(colBufLen, 0u);
        std::vector<uint8_t> newRowBuf(colBufLen, 0u);
        HsvWindowSearchResult result = findBestColorValidCandidateByRow(
                [&](int y, bool isOldRow) -> const uint8_t* {
                    auto& buf = isOldRow ? oldRowBuf : newRowBuf;
                    fillHsvRow(y, buf.data());
                    return buf.data();
                },
                hsvWidth,
                hsvHeight,
                templateWidth,
                templateHeight,
                ranksData,
                ranksRowStepFloats,
                rankRows,
                rankCols,
                conditionHsvMean,
                threshold,
                flatTemplate,
                minimumConfidence
        );
        result.bufferBytes += (oldRowBuf.capacity() + newRowBuf.capacity()) * sizeof(uint8_t);
        return result;
    }

    /**
     * Exact sliding-window HSV pre-pass (Hunter 1 Scheme B).
     *
     * Returns false ONLY when provably zero candidate windows inside [hsvWidth x hsvHeight]
     * satisfy computeHsvColorDiff(mean(W), conditionHsvMean) <= effectiveThreshold + eps.
     * Uses a ring buffer so every row is converted RGBA -> RGB -> HSV at most once, with
     * zero retained full-screen HSV buffer.
     */
    template <typename RowFiller>
    inline bool hasAnyColorValidCandidateWithRowFiller(
            RowFiller&& fillHsvRow,
            int hsvWidth,
            int hsvHeight,
            int templateWidth,
            int templateHeight,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            double eps = 1e-6
    ) {
        if (hsvWidth <= 0 || hsvHeight <= 0 || templateWidth <= 0 || templateHeight <= 0) return false;
        if (templateWidth > hsvWidth || templateHeight > hsvHeight) return false;

        const size_t colCount = static_cast<size_t>(hsvWidth);
        const size_t colBufLen = colCount * 3u;
        const size_t prefixBufLen = (colCount + 1u) * 3u;
        if (colBufLen / 3u != colCount || prefixBufLen / 3u != colCount + 1u) return true;

        const int outRows = hsvHeight - templateHeight + 1;
        const int outCols = hsvWidth - templateWidth + 1;
        const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);
        const double maxDiff = static_cast<double>(threshold) + eps;
        const auto tw = static_cast<size_t>(templateWidth);

        std::vector<uint64_t> colSums(colBufLen, 0u);
        std::vector<uint64_t> rowPrefix(prefixBufLen, 0u);

        constexpr int kMaxRingRows = 256;
        const bool useRing = (templateHeight + 1 <= kMaxRingRows);
        const size_t ringRows = useRing ? static_cast<size_t>(templateHeight) + 1u : 2u;
        std::vector<uint8_t> rowBuf(ringRows * colBufLen, 0u);

        // Initialize column sums for rows [0, templateHeight).
        for (int y = 0; y < templateHeight; ++y) {
            uint8_t* slot = rowBuf.data() + (static_cast<size_t>(y) % ringRows) * colBufLen;
            fillHsvRow(y, slot);
            for (size_t i = 0; i < colBufLen; ++i) {
                colSums[i] += slot[i];
            }
        }

        for (int y = 0; y < outRows; ++y) {
            if (y > 0) {
                const uint8_t* oldRow;
                uint8_t* newRow;
                if (useRing) {
                    oldRow = rowBuf.data() + (static_cast<size_t>(y - 1) % ringRows) * colBufLen;
                    newRow = rowBuf.data() + (static_cast<size_t>(y + templateHeight - 1) % ringRows) * colBufLen;
                    fillHsvRow(y + templateHeight - 1, newRow);
                } else {
                    uint8_t* oldSlot = rowBuf.data();
                    newRow = rowBuf.data() + colBufLen;
                    fillHsvRow(y - 1, oldSlot);
                    fillHsvRow(y + templateHeight - 1, newRow);
                    oldRow = oldSlot;
                }
                for (size_t i = 0; i < colBufLen; ++i) {
                    colSums[i] = colSums[i] + newRow[i] - oldRow[i];
                }
            }

            rowPrefix[0] = 0u;
            rowPrefix[1] = 0u;
            rowPrefix[2] = 0u;
            for (size_t x = 0; x < colCount; ++x) {
                const size_t src = x * 3u;
                const size_t dst = (x + 1u) * 3u;
                rowPrefix[dst] = rowPrefix[src] + colSums[src];
                rowPrefix[dst + 1u] = rowPrefix[src + 1u] + colSums[src + 1u];
                rowPrefix[dst + 2u] = rowPrefix[src + 2u] + colSums[src + 2u];
            }

            for (int x = 0; x < outCols; ++x) {
                const size_t left = static_cast<size_t>(x) * 3u;
                const size_t right = (static_cast<size_t>(x) + tw) * 3u;
                const std::array<double, 3> mean = {
                    static_cast<double>(rowPrefix[right] - rowPrefix[left]) / area,
                    static_cast<double>(rowPrefix[right + 1u] - rowPrefix[left + 1u]) / area,
                    static_cast<double>(rowPrefix[right + 2u] - rowPrefix[left + 2u]) / area,
                };
                if (computeHsvColorDiff(mean, conditionHsvMean) <= maxDiff) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Convenience wrapper over an already-materialized HSV buffer.
     * Kept for host tests and direct HSV callers without allocating extra row buffers.
     */
    inline HsvWindowSearchResult findBestColorValidCandidate(
            const uint8_t* hsvData,
            size_t hsvRowStepBytes,
            int hsvWidth,
            int hsvHeight,
            int templateWidth,
            int templateHeight,
            const float* ranksData,
            size_t ranksRowStepFloats,
            int rankRows,
            int rankCols,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            bool flatTemplate,
            double minimumConfidence
    ) {
        if (!hsvData || hsvWidth <= 0) return {};
        const size_t minHsvStride = static_cast<size_t>(hsvWidth) * 3u;
        if (minHsvStride / 3u != static_cast<size_t>(hsvWidth) || hsvRowStepBytes < minHsvStride) {
            return {};
        }

        return findBestColorValidCandidateByRow(
                [&](int y, bool) -> const uint8_t* {
                    return hsvData + static_cast<size_t>(y) * hsvRowStepBytes;
                },
                hsvWidth,
                hsvHeight,
                templateWidth,
                templateHeight,
                ranksData,
                ranksRowStepFloats,
                rankRows,
                rankCols,
                conditionHsvMean,
                threshold,
                flatTemplate,
                minimumConfidence
        );
    }

} // namespace smartautoclicker

#endif // MACRION_HSV_WINDOW_SEARCH_HPP
