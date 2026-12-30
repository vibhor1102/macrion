#ifndef MACRION_BOUNDED_TEMPLATE_MATCHER_HPP
#define MACRION_BOUNDED_TEMPLATE_MATCHER_HPP

#include <opencv2/core/mat.hpp>
#include <opencv2/core/types.hpp>
#include <opencv2/imgproc/imgproc.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

#include "hsv_window_search.hpp"

namespace smartautoclicker {

    enum class LowRamMatchMode : int {
        DISABLED = 0,
        BOUNDED_STRIP = 1,
        BOUNDED_STRIP_EXACT_FALLBACK = 2,
    };

    struct BoundedMatchOutput {
        bool found = false;
        cv::Point bestValidLoc{0, 0};
        double bestValidRank = -std::numeric_limits<double>::infinity();
        cv::Point globalBestLoc{0, 0};
        double globalBestRank = -std::numeric_limits<double>::infinity();
        bool hasGlobalBest = false;
        bool usedExactFallback = false;
        bool usedUniformFlatFastPath = false;
        bool hasNearTieAcrossStrips = false;
        bool hasNearTie = false;
        int stripsProcessed = 0;
        size_t peakScratchBytes = 0;
    };

    /**
     * Check whether a CV_8UC4 mat has identical (c0, c1, c2, c3) bytes at every pixel.
     * Required before using the constant-color sliding SQDIFF fast path, because Macrion's
     * `flatTemplate` flag only checks grayscale stddev == 0 (same-luma non-uniform RGBA is possible).
     */
    inline bool isUniformRgbaMat(const cv::Mat& colorMat, std::array<uint8_t, 4>& outColor) {
        if (colorMat.empty() || colorMat.type() != CV_8UC4) return false;
        const uint8_t* first = colorMat.ptr<uint8_t>(0);
        outColor = {first[0], first[1], first[2], first[3]};
        uint32_t packed = 0;
        std::memcpy(&packed, first, sizeof(packed));
        for (int y = 0; y < colorMat.rows; ++y) {
            const uint8_t* row = colorMat.ptr<uint8_t>(y);
            for (int x = 0; x < colorMat.cols; ++x) {
                uint32_t px = 0;
                std::memcpy(&px, row + static_cast<size_t>(x) * 4u, sizeof(px));
                if (px != packed) return false;
            }
        }
        return true;
    }

    /**
     * Exact O(W * H) row-sliding uint64_t 4-channel SQDIFF matcher for uniform-RGBA flat templates,
     * with lazy row-sliding HSV verification and zero full-frame CV_32F output or integral images.
     *
     * Working memory for 1080x2400 is ~50-65 KB instead of ~50-80 MB for 4-channel cv::matchTemplate.
     */
    inline BoundedMatchOutput matchUniformFlatSliding(
            const cv::Mat& screenColorCrop,
            const std::array<uint8_t, 4>& flatColor,
            int templateWidth,
            int templateHeight,
            const std::array<double, 3>& conditionHsvMean,
            int threshold
    ) {
        BoundedMatchOutput out;
        if (screenColorCrop.empty() || screenColorCrop.type() != CV_8UC4) return out;
        const int cropW = screenColorCrop.cols;
        const int cropH = screenColorCrop.rows;
        if (templateWidth <= 0 || templateHeight <= 0 || templateWidth > cropW || templateHeight > cropH) {
            return out;
        }
        const int outRows = cropH - templateHeight + 1;
        const int outCols = cropW - templateWidth + 1;
        const size_t colCount = static_cast<size_t>(cropW);
        const size_t tw = static_cast<size_t>(templateWidth);

        // Precompute per-channel squared difference lookup tables (256 entries * 4 channels = 4 KB).
        std::array<std::array<uint32_t, 256>, 4> lut{};
        for (int c = 0; c < 4; ++c) {
            const int target = static_cast<int>(flatColor[c]);
            for (int v = 0; v < 256; ++v) {
                const int d = v - target;
                lut[c][v] = static_cast<uint32_t>(d * d);
            }
        }

        auto rowSqDiff = [&](const uint8_t* rgbaRow, uint64_t* dstSq) {
            for (size_t x = 0; x < colCount; ++x) {
                const uint8_t* p = rgbaRow + x * 4u;
                dstSq[x] = static_cast<uint64_t>(lut[0][p[0]])
                        + static_cast<uint64_t>(lut[1][p[1]])
                        + static_cast<uint64_t>(lut[2][p[2]])
                        + static_cast<uint64_t>(lut[3][p[3]]);
            }
        };

        std::vector<uint64_t> colSums(colCount, 0u);
        std::vector<uint64_t> rowPrefix(colCount + 1u, 0u);
        std::vector<uint64_t> tmpRow(colCount, 0u);
        std::vector<float> rankRow(static_cast<size_t>(outCols), 0.0f);

        // Lazily initialized HSV row-sliding state (only allocated if an improving candidate passes).
        bool hsvReady = false;
        std::vector<uint64_t> hsvColSums;
        std::vector<uint64_t> hsvRowPrefix;
        std::vector<uint8_t> hsvOldRow;
        std::vector<uint8_t> hsvNewRow;
        cv::Mat rowRgb;
        int hsvCurrentY = -1;

        const double maxError = 255.0 * 255.0
                * static_cast<double>(templateWidth)
                * static_cast<double>(templateHeight)
                * 4.0;
        const double scale = -1.0 / maxError;
        const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);

        auto toOpenCvScore = [&](uint64_t sqdiff) -> float {
            // Match OpenCV TM_SQDIFF (CV_32F) followed by convertTo(CV_32F, -1.0 / maxError, 1.0).
            const double sqdiffF = static_cast<double>(static_cast<float>(sqdiff));
            return static_cast<float>(sqdiffF * scale + 1.0);
        };

        auto fillHsvRow = [&](int y, uint8_t* dst) {
            const cv::Mat srcRow = screenColorCrop.row(y);
            cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
            cv::Mat dstHsv(1, cropW, CV_8UC3, dst);
            cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
        };

        auto advanceHsvToRow = [&](int targetY) {
            const size_t hsvRowLen = colCount * 3u;
            if (!hsvReady) {
                hsvColSums.assign(hsvRowLen, 0u);
                hsvRowPrefix.assign((colCount + 1u) * 3u, 0u);
                hsvOldRow.assign(hsvRowLen, 0u);
                hsvNewRow.assign(hsvRowLen, 0u);
                for (int y = targetY; y < targetY + templateHeight; ++y) {
                    fillHsvRow(y, hsvNewRow.data());
                    for (size_t i = 0; i < hsvRowLen; ++i) {
                        hsvColSums[i] += hsvNewRow[i];
                    }
                }
                hsvCurrentY = targetY;
                hsvReady = true;
                return;
            }
            if (targetY == hsvCurrentY) return;

            // If jumping far ahead (> templateHeight), reset window instead of scanning skipped rows.
            if (targetY - hsvCurrentY >= templateHeight) {
                std::fill(hsvColSums.begin(), hsvColSums.end(), 0u);
                for (int y = targetY; y < targetY + templateHeight; ++y) {
                    fillHsvRow(y, hsvNewRow.data());
                    for (size_t i = 0; i < hsvRowLen; ++i) {
                        hsvColSums[i] += hsvNewRow[i];
                    }
                }
                hsvCurrentY = targetY;
                return;
            }

            while (hsvCurrentY < targetY) {
                fillHsvRow(hsvCurrentY, hsvOldRow.data());
                fillHsvRow(hsvCurrentY + templateHeight, hsvNewRow.data());
                for (size_t i = 0; i < hsvRowLen; ++i) {
                    hsvColSums[i] = hsvColSums[i] + hsvNewRow[i] - hsvOldRow[i];
                }
                ++hsvCurrentY;
            }
        };

        // Initialize column sums for rows [0, templateHeight).
        for (int y = 0; y < templateHeight; ++y) {
            rowSqDiff(screenColorCrop.ptr<uint8_t>(y), tmpRow.data());
            for (size_t x = 0; x < colCount; ++x) {
                colSums[x] += tmpRow[x];
            }
        }

        for (int y = 0; y < outRows; ++y) {
            if (y > 0) {
                rowSqDiff(screenColorCrop.ptr<uint8_t>(y - 1), tmpRow.data());
                for (size_t x = 0; x < colCount; ++x) {
                    colSums[x] -= tmpRow[x];
                }
                rowSqDiff(screenColorCrop.ptr<uint8_t>(y + templateHeight - 1), tmpRow.data());
                for (size_t x = 0; x < colCount; ++x) {
                    colSums[x] += tmpRow[x];
                }
            }

            rowPrefix[0] = 0u;
            for (size_t x = 0; x < colCount; ++x) {
                rowPrefix[x + 1u] = rowPrefix[x] + colSums[x];
            }

            int firstImprovingValidX = -1;
            for (int x = 0; x < outCols; ++x) {
                const uint64_t sq = rowPrefix[static_cast<size_t>(x) + tw] - rowPrefix[static_cast<size_t>(x)];
                const float rank = toOpenCvScore(sq);
                rankRow[static_cast<size_t>(x)] = rank;
                if (std::isfinite(rank)) {
                    if (!out.hasGlobalBest || rank > out.globalBestRank) {
                        out.hasGlobalBest = true;
                        out.globalBestRank = rank;
                        out.globalBestLoc = {x, y};
                    }
                    if (firstImprovingValidX < 0 && rank > out.bestValidRank) {
                        firstImprovingValidX = x;
                    }
                }
            }

            if (firstImprovingValidX < 0) continue;

            advanceHsvToRow(y);
            hsvRowPrefix[0] = 0u;
            hsvRowPrefix[1] = 0u;
            hsvRowPrefix[2] = 0u;
            for (size_t x = 0; x < colCount; ++x) {
                const size_t src = x * 3u;
                const size_t dst = (x + 1u) * 3u;
                hsvRowPrefix[dst] = hsvRowPrefix[src] + hsvColSums[src];
                hsvRowPrefix[dst + 1u] = hsvRowPrefix[src + 1u] + hsvColSums[src + 1u];
                hsvRowPrefix[dst + 2u] = hsvRowPrefix[src + 2u] + hsvColSums[src + 2u];
            }

            for (int x = firstImprovingValidX; x < outCols; ++x) {
                const double rank = rankRow[static_cast<size_t>(x)];
                if (!std::isfinite(rank) || rank <= out.bestValidRank) continue;

                const size_t left = static_cast<size_t>(x) * 3u;
                const size_t right = (static_cast<size_t>(x) + tw) * 3u;
                const std::array<double, 3> mean = {
                    static_cast<double>(hsvRowPrefix[right] - hsvRowPrefix[left]) / area,
                    static_cast<double>(hsvRowPrefix[right + 1u] - hsvRowPrefix[left + 1u]) / area,
                    static_cast<double>(hsvRowPrefix[right + 2u] - hsvRowPrefix[left + 2u]) / area,
                };
                if (computeHsvColorDiff(mean, conditionHsvMean) > threshold) continue;

                out.found = true;
                out.bestValidRank = rank;
                out.bestValidLoc = {x, y};
            }
        }

        out.usedUniformFlatFastPath = true;
        out.stripsProcessed = 1;
        out.peakScratchBytes = (colSums.capacity() + rowPrefix.capacity() + tmpRow.capacity()) * sizeof(uint64_t)
                + rankRow.capacity() * sizeof(float)
                + (hsvColSums.capacity() + hsvRowPrefix.capacity()) * sizeof(uint64_t)
                + (hsvOldRow.capacity() + hsvNewRow.capacity()) * sizeof(uint8_t)
                + (rowRgb.total() * rowRgb.elemSize());
        return out;
    }

    /**
     * Bounded-memory horizontal strip template matcher for both TM_CCOEFF_NORMED (gray) and
     * non-uniform flat TM_SQDIFF (RGBA).
     *
     * Eliminates retained full-frame grayMat, full-frame CV_32F output mat, and full-frame
     * OpenCV DFT/integral-image scratch buffers. Uses a single reusable stripGray buffer and
     * stripResult buffer, plus strip-scoped row-sliding HSV verification only when a strip
     * contains an eligible candidate that can beat the current bestValidRank.
     */
    inline BoundedMatchOutput matchTemplateStripped(
            const cv::Mat& screenColorCrop,
            const cv::Mat& conditionColor,
            const cv::Mat& conditionGray,
            const std::array<double, 3>& conditionHsvMean,
            int threshold,
            bool flatTemplate,
            int stripOutRows = 64
    ) {
        BoundedMatchOutput out;
        if (screenColorCrop.empty() || screenColorCrop.type() != CV_8UC4) return out;
        const int cropW = screenColorCrop.cols;
        const int cropH = screenColorCrop.rows;
        const int tw = conditionGray.cols;
        const int th = conditionGray.rows;
        if (tw <= 0 || th <= 0 || tw > cropW || th > cropH) return out;

        const int totalOutRows = cropH - th + 1;
        const int totalOutCols = cropW - tw + 1;
        const int clampedStripRows = std::max(1, std::min(stripOutRows, totalOutRows));
        const double minimumConfidence = (100.0 - threshold) / 100.0;
        const double maxError = flatTemplate
                ? 255.0 * 255.0 * static_cast<double>(conditionColor.total()) * conditionColor.channels()
                : 1.0;

        auto eligible = [&](double rank) {
            return std::isfinite(rank) && (flatTemplate || rank > minimumConfidence);
        };

        cv::Mat stripGray;
        cv::Mat stripResult;
        cv::Mat rowRgb;
        if (!flatTemplate) {
            stripGray.create(clampedStripRows + th - 1, cropW, CV_8UC1);
        }
        stripResult.create(clampedStripRows, totalOutCols, CV_32F);

        int prevGrayRowsFilled = 0;
        constexpr double NEAR_TIE_EPS = 1e-4;
        std::vector<std::pair<double, cv::Point>> stripGlobalPeaks;
        std::vector<std::pair<double, cv::Point>> stripValidPeaks;
        double highestSameStripValidTieRank = -std::numeric_limits<double>::infinity();
        double highestSameStripGlobalTieRank = -std::numeric_limits<double>::infinity();

        auto checkHsvValidAt = [&](const cv::Mat& stripColor, int x, int y) -> bool {
            const cv::Rect candRect(x, y, tw, th);
            cv::Mat roiRgb;
            cv::Mat roiHsv;
            cv::cvtColor(stripColor(candRect), roiRgb, cv::COLOR_RGBA2RGB);
            cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
            const auto mean = cv::mean(roiHsv);
            return computeHsvColorDiff({mean[0], mean[1], mean[2]}, conditionHsvMean) <= threshold;
        };

        auto scanSameStripNearTie = [&](
                const cv::Mat& stripColor,
                const cv::Mat& resultView,
                const cv::Point& refLocal,
                double refRank,
                bool requireHsvValid) -> bool {
            const double minRank = refRank - NEAR_TIE_EPS;
            for (int r = 0; r < resultView.rows; ++r) {
                const float* row = resultView.ptr<float>(r);
                for (int c = 0; c < resultView.cols; ++c) {
                    if (c == refLocal.x && r == refLocal.y) continue;
                    const double val = row[c];
                    if (!std::isfinite(val) || val < minRank) continue;
                    if (requireHsvValid && !eligible(val)) continue;
                    if (!requireHsvValid || checkHsvValidAt(stripColor, c, r)) {
                        return true;
                    }
                }
            }
            return false;
        };

        for (int sy = 0; sy < totalOutRows; sy += clampedStripRows) {
            const int curOutRows = std::min(clampedStripRows, totalOutRows - sy);
            const int curInRows = curOutRows + th - 1;
            const cv::Rect stripInRect(0, sy, cropW, curInRows);
            const cv::Mat stripColor = screenColorCrop(stripInRect);
            cv::Mat resultView = stripResult(cv::Rect(0, 0, totalOutCols, curOutRows));

            if (flatTemplate) {
                cv::matchTemplate(stripColor, conditionColor, resultView, cv::TM_SQDIFF);
                resultView.convertTo(resultView, CV_32F, -1.0 / maxError, 1.0);
            } else {
                cv::Mat grayView = stripGray(cv::Rect(0, 0, cropW, curInRows));
                if (sy > 0 && prevGrayRowsFilled >= th - 1) {
                    // Reuse the overlapping bottom (th - 1) grayscale rows from the previous strip.
                    const int overlap = th - 1;
                    const int srcStart = prevGrayRowsFilled - overlap;
                    if (overlap > 0) {
                        for (int r = 0; r < overlap; ++r) {
                            std::memmove(
                                    grayView.ptr<uint8_t>(r),
                                    stripGray.ptr<uint8_t>(srcStart + r),
                                    static_cast<size_t>(cropW));
                        }
                    }
                    const int newRows = curInRows - overlap;
                    if (newRows > 0) {
                        cv::Mat newColor = screenColorCrop(cv::Rect(0, sy + overlap, cropW, newRows));
                        cv::Mat newGrayDst = grayView(cv::Rect(0, overlap, cropW, newRows));
                        cv::cvtColor(newColor, newGrayDst, cv::COLOR_RGBA2GRAY);
                    }
                } else {
                    cv::cvtColor(stripColor, grayView, cv::COLOR_RGBA2GRAY);
                }
                prevGrayRowsFilled = curInRows;

                cv::matchTemplate(grayView, conditionGray, resultView, cv::TM_CCOEFF_NORMED);
            }

            ++out.stripsProcessed;

            double stripMax = -std::numeric_limits<double>::infinity();
            cv::Point stripMaxLoc(0, 0);
            cv::minMaxLoc(resultView, nullptr, &stripMax, nullptr, &stripMaxLoc);

            if (std::isfinite(stripMax)) {
                const cv::Point globalLoc(stripMaxLoc.x, sy + stripMaxLoc.y);
                stripGlobalPeaks.emplace_back(stripMax, globalLoc);
                if (!out.hasGlobalBest || stripMax > out.globalBestRank ||
                        (stripMax == out.globalBestRank &&
                         (globalLoc.y < out.globalBestLoc.y ||
                          (globalLoc.y == out.globalBestLoc.y && globalLoc.x < out.globalBestLoc.x)))) {
                    out.hasGlobalBest = true;
                    out.globalBestRank = stripMax;
                    out.globalBestLoc = globalLoc;
                }
            }

            // Skip HSV completely for this strip if its maximum cannot beat current bestValidRank
            // within the near-tie margin or is ineligible under threshold.
            if (!eligible(stripMax) || stripMax + NEAR_TIE_EPS < out.bestValidRank) {
                continue;
            }

            // Fast path: check strip's highest-ranked candidate directly before row-sliding HSV.
            {
                const cv::Rect candRect(stripMaxLoc.x, stripMaxLoc.y, tw, th);
                cv::Mat roiRgb;
                cv::Mat roiHsv;
                cv::cvtColor(stripColor(candRect), roiRgb, cv::COLOR_RGBA2RGB);
                cv::cvtColor(roiRgb, roiHsv, cv::COLOR_RGB2HSV);
                const size_t fastPathBytes = stripGray.total() * stripGray.elemSize()
                        + stripResult.total() * stripResult.elemSize()
                        + roiRgb.total() * roiRgb.elemSize()
                        + roiHsv.total() * roiHsv.elemSize();
                out.peakScratchBytes = std::max(out.peakScratchBytes, fastPathBytes);

                const auto mean = cv::mean(roiHsv);
                if (computeHsvColorDiff({mean[0], mean[1], mean[2]}, conditionHsvMean) <= threshold) {
                    const cv::Point validLoc(stripMaxLoc.x, sy + stripMaxLoc.y);
                    stripValidPeaks.emplace_back(stripMax, validLoc);
                    if (stripMax > out.bestValidRank) {
                        out.found = true;
                        out.bestValidRank = stripMax;
                        out.bestValidLoc = validLoc;
                    }
                    // Also detect same-strip HSV-valid near-ties (not visible from minMaxLoc alone).
                    if (stripMax + NEAR_TIE_EPS >= out.bestValidRank &&
                            scanSameStripNearTie(stripColor, resultView, stripMaxLoc, stripMax, true)) {
                        highestSameStripValidTieRank = std::max(highestSameStripValidTieRank, stripMax);
                    }
                    continue;
                }
            }

            // Strip-scoped row-sliding HSV search (never allocates full-screen HSV).
            const HsvWindowSearchResult search = findBestColorValidCandidateWithRowFiller(
                    [&](int y, uint8_t* dst) {
                        const cv::Mat srcRow = stripColor.row(y);
                        cv::cvtColor(srcRow, rowRgb, cv::COLOR_RGBA2RGB);
                        cv::Mat dstHsv(1, cropW, CV_8UC3, dst);
                        cv::cvtColor(rowRgb, dstHsv, cv::COLOR_RGB2HSV);
                    },
                    cropW,
                    curInRows,
                    tw,
                    th,
                    resultView.ptr<float>(0),
                    resultView.step / sizeof(float),
                    curOutRows,
                    totalOutCols,
                    conditionHsvMean,
                    threshold,
                    flatTemplate,
                    minimumConfidence);

            if (search.found) {
                const cv::Point validLoc(search.bestX, sy + search.bestY);
                stripValidPeaks.emplace_back(search.bestRank, validLoc);
                if (search.bestRank > out.bestValidRank) {
                    out.found = true;
                    out.bestValidRank = search.bestRank;
                    out.bestValidLoc = validLoc;
                }
                if (search.bestRank + NEAR_TIE_EPS >= out.bestValidRank &&
                        scanSameStripNearTie(stripColor, resultView, {search.bestX, search.bestY}, search.bestRank, true)) {
                    highestSameStripValidTieRank = std::max(highestSameStripValidTieRank, search.bestRank);
                }
            } else if (std::isfinite(stripMax) && stripMax + NEAR_TIE_EPS >= out.globalBestRank &&
                    scanSameStripNearTie(stripColor, resultView, stripMaxLoc, stripMax, false)) {
                highestSameStripGlobalTieRank = std::max(highestSameStripGlobalTieRank, stripMax);
            }
            const size_t hsvBytes = search.bufferBytes + rowRgb.total() * rowRgb.elemSize();
            const size_t stripBytes = stripGray.total() * stripGray.elemSize()
                    + stripResult.total() * stripResult.elemSize()
                    + hsvBytes;
            out.peakScratchBytes = std::max(out.peakScratchBytes, stripBytes);
        }

        // Flag same-strip OR cross-strip near-tie using HSV-valid peaks when a match exists
        // (or global peaks when unmatched) so BOUNDED_STRIP_EXACT_FALLBACK matches full-frame DFT.
        const auto& relevantPeaks = out.found ? stripValidPeaks : stripGlobalPeaks;
        if (out.hasGlobalBest) {
            const double referenceRank = out.found ? out.bestValidRank : out.globalBestRank;
            const cv::Point referenceLoc = out.found ? out.bestValidLoc : out.globalBestLoc;
            for (const auto& [peakRank, peakLoc] : relevantPeaks) {
                if (peakLoc != referenceLoc && std::abs(peakRank - referenceRank) <= NEAR_TIE_EPS) {
                    out.hasNearTieAcrossStrips = true;
                    out.hasNearTie = true;
                    break;
                }
            }
            const double sameStripTieRank = out.found
                    ? highestSameStripValidTieRank
                    : highestSameStripGlobalTieRank;
            if (std::isfinite(sameStripTieRank) && sameStripTieRank + NEAR_TIE_EPS >= referenceRank) {
                out.hasNearTie = true;
            }
        }

        const size_t baseStripBytes = stripGray.total() * stripGray.elemSize()
                + stripResult.total() * stripResult.elemSize();
        out.peakScratchBytes = std::max(out.peakScratchBytes, baseStripBytes);
        return out;
    }

} // namespace smartautoclicker

#endif // MACRION_BOUNDED_TEMPLATE_MATCHER_HPP
