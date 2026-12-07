/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_PADDLE_DB_LINES_HPP
#define MACRION_PADDLE_DB_LINES_HPP

#include <algorithm>
#include <cmath>
#include <limits>
#include <utility>
#include <vector>

namespace smartautoclicker {

namespace detail {

struct RowSpan {
    int count = 0;
    int minX = std::numeric_limits<int>::max();
    int maxX = std::numeric_limits<int>::min();
};

inline void splitProjectionRange(const std::vector<RowSpan>& rows, int rangeFirst, int rangeLast,
                                 std::vector<std::pair<int, int>>& outBands) {
    while (rangeFirst <= rangeLast && rows[rangeFirst].count == 0) ++rangeFirst;
    while (rangeLast >= rangeFirst && rows[rangeLast].count == 0) --rangeLast;
    if (rangeFirst > rangeLast) return;

    const int spanHeight = rangeLast - rangeFirst + 1;
    // Two separate text lines need at least 5 px each plus a 1 px gap.
    if (spanHeight < 11) {
        outBands.emplace_back(rangeFirst, rangeLast);
        return;
    }

    const int len = spanHeight;
    std::vector<int> topPeak(len, 0);
    std::vector<int> topLast(len, rangeFirst);
    std::vector<int> topMinX(len, std::numeric_limits<int>::max());
    std::vector<int> topMaxX(len, std::numeric_limits<int>::min());

    int curPeak = 0;
    int curLast = rangeFirst;
    int curMinX = std::numeric_limits<int>::max();
    int curMaxX = std::numeric_limits<int>::min();
    for (int i = 0; i < len; ++i) {
        const RowSpan& r = rows[rangeFirst + i];
        if (r.count > 0) {
            curPeak = std::max(curPeak, r.count);
            curLast = rangeFirst + i;
            curMinX = std::min(curMinX, r.minX);
            curMaxX = std::max(curMaxX, r.maxX);
        }
        topPeak[i] = curPeak;
        topLast[i] = curLast;
        topMinX[i] = curMinX;
        topMaxX[i] = curMaxX;
    }

    std::vector<int> botPeak(len, 0);
    std::vector<int> botFirst(len, rangeLast);
    std::vector<int> botMinX(len, std::numeric_limits<int>::max());
    std::vector<int> botMaxX(len, std::numeric_limits<int>::min());

    curPeak = 0;
    int curFirst = rangeLast;
    curMinX = std::numeric_limits<int>::max();
    curMaxX = std::numeric_limits<int>::min();
    for (int i = len - 1; i >= 0; --i) {
        botPeak[i] = curPeak;
        botFirst[i] = curFirst;
        botMinX[i] = curMinX;
        botMaxX[i] = curMaxX;
        const RowSpan& r = rows[rangeFirst + i];
        if (r.count > 0) {
            curPeak = std::max(curPeak, r.count);
            curFirst = rangeFirst + i;
            curMinX = std::min(curMinX, r.minX);
            curMaxX = std::max(curMaxX, r.maxX);
        }
    }

    int bestSplit = -1;
    double bestRatio = std::numeric_limits<double>::infinity();
    int bestMinPeak = 0;
    int bestMidDist = std::numeric_limits<int>::max();
    const int centerIdx = len / 2;

    for (int i = 5; i <= len - 6; ++i) {
        const int r = rangeFirst + i;
        const int v = rows[r].count;
        const int h1 = topLast[i - 1] - rangeFirst + 1;
        const int h2 = rangeLast - botFirst[i] + 1;
        if (h1 < 5 || h2 < 5) continue;

        const int p1 = topPeak[i - 1];
        const int p2 = botPeak[i];
        const int minPeak = std::min(p1, p2);
        const int maxPeak = std::max(p1, p2);
        if (minPeak < 6) continue;

        // Require horizontal overlap so a slanted multi-word line is not split diagonally.
        const int xMin1 = topMinX[i - 1];
        const int xMax1 = topMaxX[i - 1];
        const int xMin2 = botMinX[i];
        const int xMax2 = botMaxX[i];
        const int span1 = xMax1 - xMin1 + 1;
        const int span2 = xMax2 - xMin2 + 1;
        const int overlapX = std::min(xMax1, xMax2) - std::max(xMin1, xMin2) + 1;
        if (overlapX <= 0 || overlapX * 4 < std::min(span1, span2)) continue;

        // Guard against splitting tiny punctuation/accent bands off a tall line.
        if (std::min(h1, h2) <= 6) {
            if (v > 0) continue;
            if (minPeak * 5 < maxPeak && std::min(h1, h2) * 2 < std::max(h1, h2)) continue;
        }

        const int maxBridge = static_cast<int>(std::floor(minPeak * 0.12));
        if (v > maxBridge) continue;

        const double ratio = static_cast<double>(v) / static_cast<double>(minPeak);
        const int midDist = std::abs(i - centerIdx);
        const bool better = (ratio < bestRatio - 1e-6) ||
                            (std::abs(ratio - bestRatio) <= 1e-6 &&
                             (minPeak > bestMinPeak ||
                              (minPeak == bestMinPeak && midDist < bestMidDist)));
        if (better) {
            bestSplit = r;
            bestRatio = ratio;
            bestMinPeak = minPeak;
            bestMidDist = midDist;
        }
    }

    if (bestSplit < 0) {
        outBands.emplace_back(rangeFirst, rangeLast);
        return;
    }

    splitProjectionRange(rows, rangeFirst, bestSplit - 1, outBands);
    splitProjectionRange(rows, bestSplit + 1, rangeLast, outBands);
}

} // namespace detail

/**
 * Split raw text kernel points along deep horizontal projection valleys when two or more
 * stacked lines were merged by morphology or tightly packed paragraph spacing.
 */
template<typename Point>
std::vector<std::vector<Point>> paddleDbSplitStackedLinePoints(const std::vector<Point>& points) {
    if (points.empty()) return {};

    int minY = points.front().y;
    int maxY = points.front().y;
    for (const auto& pt : points) {
        minY = std::min(minY, static_cast<int>(pt.y));
        maxY = std::max(maxY, static_cast<int>(pt.y));
    }

    const int height = maxY - minY + 1;
    if (height < 11) return {points};

    std::vector<detail::RowSpan> rows(static_cast<size_t>(height));
    for (const auto& pt : points) {
        auto& row = rows[static_cast<size_t>(pt.y - minY)];
        ++row.count;
        const int x = static_cast<int>(pt.x);
        row.minX = std::min(row.minX, x);
        row.maxX = std::max(row.maxX, x);
    }

    std::vector<std::pair<int, int>> bands;
    detail::splitProjectionRange(rows, 0, height - 1, bands);
    if (bands.size() <= 1) return {points};

    std::vector<std::vector<Point>> splitGroups(bands.size());
    for (const auto& pt : points) {
        const int ry = static_cast<int>(pt.y) - minY;
        for (size_t idx = 0; idx < bands.size(); ++idx) {
            if (ry >= bands[idx].first && ry <= bands[idx].second) {
                splitGroups[idx].push_back(pt);
                break;
            }
        }
    }

    std::vector<std::vector<Point>> result;
    result.reserve(splitGroups.size());
    for (auto& group : splitGroups) {
        if (!group.empty()) {
            result.push_back(std::move(group));
        }
    }
    if (result.empty()) return {points};
    return result;
}

} // namespace smartautoclicker

#endif // MACRION_PADDLE_DB_LINES_HPP
