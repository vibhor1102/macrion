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
        std::vector<uint8_t> oldRowBuf(colBufLen, 0u);
        std::vector<uint8_t> newRowBuf(colBufLen, 0u);
        result.bufferBytes = (colSums.capacity() + rowPrefix.capacity()) * sizeof(uint64_t)
                + (oldRowBuf.capacity() + newRowBuf.capacity()) * sizeof(uint8_t);

        const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);
        const auto tw = static_cast<size_t>(templateWidth);

        // Initialize column sums for rows [0, templateHeight).
        for (int y = 0; y < templateHeight; ++y) {
            fillHsvRow(y, newRowBuf.data());
            for (size_t i = 0; i < colBufLen; ++i) {
                colSums[i] += newRowBuf[i];
            }
        }

        for (int y = 0; y < rankRows; ++y) {
            if (y > 0) {
                fillHsvRow(y - 1, oldRowBuf.data());
                fillHsvRow(y + templateHeight - 1, newRowBuf.data());
                for (size_t i = 0; i < colBufLen; ++i) {
                    colSums[i] = colSums[i] + newRowBuf[i] - oldRowBuf[i];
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
        HsvWindowSearchResult result;
        if (!hsvData || !ranksData) return result;
        if (hsvWidth <= 0 || hsvHeight <= 0 || templateWidth <= 0 || templateHeight <= 0) return result;
        if (rankRows <= 0 || rankCols <= 0) return result;
        if (templateWidth > hsvWidth || templateHeight > hsvHeight) return result;
        if (rankRows > hsvHeight - templateHeight + 1 || rankCols > hsvWidth - templateWidth + 1) {
            return result;
        }
        const size_t minHsvStride = static_cast<size_t>(hsvWidth) * 3u;
        if (hsvRowStepBytes < minHsvStride || ranksRowStepFloats < static_cast<size_t>(rankCols)) {
            return result;
        }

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
            const uint8_t* row = hsvData + static_cast<size_t>(y) * hsvRowStepBytes;
            for (size_t i = 0; i < colBufLen; ++i) {
                colSums[i] += row[i];
            }
        }

        for (int y = 0; y < rankRows; ++y) {
            if (y > 0) {
                const uint8_t* oldRow = hsvData + static_cast<size_t>(y - 1) * hsvRowStepBytes;
                const uint8_t* newRow = hsvData + static_cast<size_t>(y + templateHeight - 1) * hsvRowStepBytes;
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

} // namespace smartautoclicker

#endif // MACRION_HSV_WINDOW_SEARCH_HPP
