/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_FUZZY_SUBSTRING_HPP
#define MACRION_FUZZY_SUBSTRING_HPP

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace smartautoclicker {

inline char normalizeAsciiLower(char c) noexcept {
    if (c >= 'A' && c <= 'Z') return static_cast<char>(c + 32);
    return c;
}

inline unsigned char toUnsignedByte(char c) noexcept {
    return static_cast<unsigned char>(c);
}

inline float fuzzyScoreFromDistance(int distance, int maxLen) noexcept {
    const float score = 1.f - static_cast<float>(distance) / static_cast<float>(maxLen);
    return std::max(0.f, score);
}

inline int fuzzyMaxAllowedDistance(int maxLen, float minSimilarity) noexcept {
    return static_cast<int>(std::ceil((1.f - minSimilarity) * static_cast<float>(maxLen)));
}

/**
 * Reusable scratch storage for zero-allocation exact fuzzy substring matching.
 * Header-only with no OpenCV or Android dependencies so it can be host-tested directly.
 */
struct FuzzySubstringScratch {
    std::vector<char> normRecognized;
    std::vector<char> normTarget;
    std::vector<int> prevPrevRow;
    std::vector<int> prevRow;
    std::vector<int> currRow;

    void ensureRowCapacity(size_t len) {
        if (prevPrevRow.size() < len) prevPrevRow.resize(len);
        if (prevRow.size() < len) prevRow.resize(len);
        if (currRow.size() < len) currRow.resize(len);
    }
};

/**
 * Conservative integer distance upper bound `d` such that no distance > d can achieve
 * `fuzzyScoreFromDistance(dist, maxLen) > bestScore`.
 * Uses direct float verification at the boundary so rounding can never prune a valid match.
 */
inline int maxDistanceToBeatScore(int maxLen, float bestScore, int limitMax) noexcept {
    if (limitMax < 0) return -1;
    if (bestScore <= 0.f) return limitMax;
    if (bestScore >= 1.f) return -1;

    int candidate = static_cast<int>(std::ceil((1.f - bestScore) * static_cast<float>(maxLen))) + 1;
    if (candidate > limitMax) candidate = limitMax;
    while (candidate >= 0 && fuzzyScoreFromDistance(candidate, maxLen) <= bestScore) {
        --candidate;
    }
    return candidate;
}

/**
 * Exact banded Optimal String Alignment (restricted Damerau-Levenshtein) distance between
 * two pre-normalized byte strings when only distances <= `limit` matter.
 * Returns `limit + 1` (or higher) if the true distance exceeds `limit`.
 */
inline int osaDistanceBanded(
        const char* a,
        int n,
        const char* b,
        int m,
        int limit,
        FuzzySubstringScratch& scratch
) noexcept {
    if (limit < 0 || std::abs(n - m) > limit) return limit + 1;
    if (n == 0) return m;
    if (m == 0) return n;

    const int sentinel = limit + 2;
    scratch.ensureRowCapacity(static_cast<size_t>(m + 2));
    int* prevPrev = scratch.prevPrevRow.data();
    int* prev = scratch.prevRow.data();
    int* curr = scratch.currRow.data();

    const int row0End = std::min(m, limit);
    for (int j = 0; j <= row0End; ++j) prev[j] = j;
    for (int j = row0End + 1; j <= m + 1; ++j) prev[j] = sentinel;

    int prevJStart = 0;
    int prevJEnd = row0End;
    int prevPrevJStart = 1;
    int prevPrevJEnd = 0;

    for (int i = 1; i <= n; ++i) {
        const int jStart = std::max(1, i - limit);
        const int jEnd = std::min(m, i + limit);
        if (jStart > jEnd) return limit + 1;

        curr[0] = (i <= limit) ? i : sentinel;
        int rowMin = curr[0];

        const char ca = a[i - 1];
        const char aPrev = (i > 1) ? a[i - 2] : '\0';

        for (int j = jStart; j <= jEnd; ++j) {
            const char cb = b[j - 1];
            const int cost = (ca == cb) ? 0 : 1;

            const int up = (j >= prevJStart && j <= prevJEnd) ? prev[j] : sentinel;
            const int left = (j == jStart) ? (jStart == 1 ? curr[0] : sentinel) : curr[j - 1];
            const int diag = (j - 1 >= prevJStart && j - 1 <= prevJEnd) ? prev[j - 1] : sentinel;

            int value = std::min({up + 1, left + 1, diag + cost});

            if (i > 1 && j > 1 && ca == b[j - 2] && aPrev == cb) {
                const int trans = (j - 2 >= prevPrevJStart && j - 2 <= prevPrevJEnd)
                        ? prevPrev[j - 2]
                        : sentinel;
                const int transCost = trans + 1;
                if (transCost < value) value = transCost;
            }

            curr[j] = value;
            if (value < rowMin) rowMin = value;
        }

        if (rowMin > limit) return limit + 1;

        prevPrevJStart = prevJStart;
        prevPrevJEnd = prevJEnd;
        prevJStart = (i <= limit) ? 0 : jStart;
        prevJEnd = jEnd;

        int* tmp = prevPrev;
        prevPrev = prev;
        prev = curr;
        curr = tmp;
    }

    return (m >= prevJStart && m <= prevJEnd) ? prev[m] : (limit + 1);
}

/**
 * Exact equivalent of the original TextMatcher::similarity quirk where early exit checks
 * `rowMin > maxAllowedDistance` per row rather than `dp[n][m] > maxAllowedDistance` at the end.
 */
inline float osaSimilarityExactOracle(
        const char* a,
        int n,
        const char* b,
        int m,
        float minSimilarity,
        FuzzySubstringScratch& scratch
) noexcept {
    const int maxLen = std::max(n, m);
    const int maxAllowed = fuzzyMaxAllowedDistance(maxLen, minSimilarity);
    if (std::abs(n - m) > maxAllowed) return 0.f;

    scratch.ensureRowCapacity(static_cast<size_t>(m + 1));
    int* prevPrev = scratch.prevPrevRow.data();
    int* prev = scratch.prevRow.data();
    int* curr = scratch.currRow.data();

    for (int j = 0; j <= m; ++j) prev[j] = j;

    for (int i = 1; i <= n; ++i) {
        curr[0] = i;
        int rowMin = curr[0];

        const char ca = a[i - 1];
        const char aPrev = (i > 1) ? a[i - 2] : '\0';
        for (int j = 1; j <= m; ++j) {
            const char cb = b[j - 1];
            const int cost = (ca == cb) ? 0 : 1;

            int value = std::min({prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost});
            if (i > 1 && j > 1 && ca == b[j - 2] && aPrev == cb) {
                const int trans = prevPrev[j - 2] + 1;
                if (trans < value) value = trans;
            }
            curr[j] = value;
            if (value < rowMin) rowMin = value;
        }

        if (rowMin > maxAllowed) return 0.f;

        int* tmp = prevPrev;
        prevPrev = prev;
        prev = curr;
        curr = tmp;
    }

    return fuzzyScoreFromDistance(prev[m], maxLen);
}

/**
 * Prefix-shared fallback used ONLY in the rare case where Phase A found no window with
 * score >= minSimilarity. Matches the original oracle's exact per-row `rowMin > maxAllowed`
 * early-exit behavior across all window lengths [minWindow, maxWindow] starting at every `start`.
 */
inline float exactSubThresholdFallback(
        const char* normR,
        int n,
        const char* normT,
        int m,
        int minWindow,
        int maxWindow,
        const std::array<int, 8>& windowMaxLen,
        const std::array<int, 8>& windowMaxAllowed,
        const std::array<int, 256>& targetCount,
        float initialBestScore,
        FuzzySubstringScratch& scratch
) noexcept {
    float bestScore = initialBestScore;
    const int lastStart = n - minWindow;
    scratch.ensureRowCapacity(static_cast<size_t>(m + 1));

    // Exact pruning: for any window W[0..i) and any prefix T[0..j), transpositions preserve
    // byte counts, so every byte in W[0..i) exceeding targetCount[b] forces rowMin >= excess.
    // Whenever excess(W[0..minWindow)) > limitMax, the original oracle MUST have hit
    // rowMin > limitMax at or before row minWindow for every window length >= minWindow!
    std::array<int, 256> prefCount{};
    int prefExcess = 0;
    for (int i = 0; i < minWindow; ++i) {
        const unsigned char b = toUnsignedByte(normR[i]);
        if (prefCount[b] >= targetCount[b]) ++prefExcess;
        ++prefCount[b];
    }

    for (int start = 0; start <= lastStart; ++start) {
        const int maxL = std::min(maxWindow, n - start);
        const int limitMax = windowMaxAllowed[static_cast<size_t>(maxL - minWindow)];

        if (limitMax >= 0 && prefExcess <= limitMax) {
            const char* a = normR + start;
            int* prevPrev = scratch.prevPrevRow.data();
            int* prev = scratch.prevRow.data();
            int* curr = scratch.currRow.data();

            // Check if any row in 1..minWindow exceeds limitMax using exact banded rowMin check.
            // (For computing rowMin <= limitMax, cells with |j - i| > limitMax are strictly > limitMax.)
            // Only fall through to full-width DP if the window survives past minWindow.
            const int sentinel = limitMax + 2;
            const int row0End = std::min(m, limitMax);
            for (int j = 0; j <= row0End; ++j) prev[j] = j;
            for (int j = row0End + 1; j <= m; ++j) prev[j] = sentinel;
            int prevJStart = 0;
            int prevJEnd = row0End;
            int prevPrevJStart = 1;
            int prevPrevJEnd = 0;

            bool survivedBeforeMinWindow = true;
            const int preLimit = minWindow - 1;
            for (int i = 1; i <= preLimit; ++i) {
                const int jStart = std::max(1, i - limitMax);
                const int jEnd = std::min(m, i + limitMax);
                if (jStart > jEnd) {
                    survivedBeforeMinWindow = false;
                    break;
                }
                curr[0] = (i <= limitMax) ? i : sentinel;
                int rowMin = curr[0];

                const char ca = a[i - 1];
                const char aPrev = (i > 1) ? a[i - 2] : '\0';
                for (int j = jStart; j <= jEnd; ++j) {
                    const char cb = normT[j - 1];
                    const int cost = (ca == cb) ? 0 : 1;

                    const int up = (j >= prevJStart && j <= prevJEnd) ? prev[j] : sentinel;
                    const int left = (j == jStart) ? (jStart == 1 ? curr[0] : sentinel) : curr[j - 1];
                    const int diag = (j - 1 >= prevJStart && j - 1 <= prevJEnd) ? prev[j - 1] : sentinel;

                    int value = std::min({up + 1, left + 1, diag + cost});
                    if (i > 1 && j > 1 && ca == normT[j - 2] && aPrev == cb) {
                        const int trans = (j - 2 >= prevPrevJStart && j - 2 <= prevPrevJEnd)
                                ? prevPrev[j - 2]
                                : sentinel;
                        const int transCost = trans + 1;
                        if (transCost < value) value = transCost;
                    }
                    curr[j] = value;
                    if (value < rowMin) rowMin = value;
                }

                if (rowMin > limitMax) {
                    survivedBeforeMinWindow = false;
                    break;
                }

                prevPrevJStart = prevJStart;
                prevPrevJEnd = prevJEnd;
                prevJStart = (i <= limitMax) ? 0 : jStart;
                prevJEnd = jEnd;

                int* tmp = prevPrev;
                prevPrev = prev;
                prev = curr;
                curr = tmp;
            }

            if (survivedBeforeMinWindow) {
                prevPrev = scratch.prevPrevRow.data();
                prev = scratch.prevRow.data();
                curr = scratch.currRow.data();
                for (int j = 0; j <= m; ++j) prev[j] = j;

                int maxRowMinSoFar = 0;
                for (int i = 1; i <= maxL; ++i) {
                    curr[0] = i;
                    int rowMin = curr[0];

                    const char ca = a[i - 1];
                    const char aPrev = (i > 1) ? a[i - 2] : '\0';
                    for (int j = 1; j <= m; ++j) {
                        const char cb = normT[j - 1];
                        const int cost = (ca == cb) ? 0 : 1;

                        int value = std::min({prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost});
                        if (i > 1 && j > 1 && ca == normT[j - 2] && aPrev == cb) {
                            const int trans = prevPrev[j - 2] + 1;
                            if (trans < value) value = trans;
                        }
                        curr[j] = value;
                        if (value < rowMin) rowMin = value;
                    }

                    if (rowMin > limitMax) break;
                    if (rowMin > maxRowMinSoFar) maxRowMinSoFar = rowMin;

                    if (i >= minWindow) {
                        const size_t offset = static_cast<size_t>(i - minWindow);
                        const int rowMaxLen = windowMaxLen[offset];
                        const int rowAllowed = windowMaxAllowed[offset];
                        if (std::abs(i - m) <= rowAllowed && maxRowMinSoFar <= rowAllowed) {
                            const float score = fuzzyScoreFromDistance(curr[m], rowMaxLen);
                            if (score > bestScore) {
                                bestScore = score;
                                if (bestScore == 1.f) return 1.f;
                            }
                        }
                    }

                    int* tmp = prevPrev;
                    prevPrev = prev;
                    prev = curr;
                    curr = tmp;
                }
            }
        }

        if (start < lastStart) {
            const unsigned char oldByte = toUnsignedByte(normR[start]);
            if (prefCount[oldByte] > targetCount[oldByte]) --prefExcess;
            --prefCount[oldByte];

            const unsigned char newByte = toUnsignedByte(normR[start + minWindow]);
            if (prefCount[newByte] >= targetCount[newByte]) ++prefExcess;
            ++prefCount[newByte];
        }
    }

    return bestScore;
}

/**
 * Exact equivalent of TextMatcher::bestSubstringSimilarity combining:
 *   Layer 1: Pre-normalized prefix-shared multi-window OSA DP (zero inner-loop copies)
 *   Layer 2: Proven OSA diagonal banding (|i - j| invariant under transpositions) + dynamic bestScore pruning
 *   Layer 3: O(1) sliding byte-histogram lower bound (transpositions preserve byte counts)
 *
 * Preserves byte-level ASCII-folding semantics, exact window bounds [max(1, m-2), min(n, m+4)],
 * case-sensitive exact fast path, threshold early exits, and IEEE float scores.
 */
template <bool EnableLayer2 = true, bool EnableLayer3 = true>
inline float exactBestSubstringSimilarity(
        const std::string& recognized,
        const std::string& target,
        float minSimilarity,
        FuzzySubstringScratch& scratch
) noexcept {
    if (recognized.empty() || target.empty()) return 0.f;

    // Preserve the exact case-sensitive substring fast path.
    if (recognized.find(target) != std::string::npos) return 1.f;

    const int n = static_cast<int>(recognized.size());
    const int m = static_cast<int>(target.size());

    // Pre-normalize both byte strings once into reusable scratch buffers.
    scratch.normTarget.resize(static_cast<size_t>(m));
    char* normT = scratch.normTarget.data();
    for (int j = 0; j < m; ++j) normT[j] = normalizeAsciiLower(target[j]);

    scratch.normRecognized.resize(static_cast<size_t>(n));
    char* normR = scratch.normRecognized.data();
    for (int i = 0; i < n; ++i) normR[i] = normalizeAsciiLower(recognized[i]);

    // Fast path matching the original when recognizedLen <= targetLen.
    if (n <= m) {
        return osaSimilarityExactOracle(normR, n, normT, m, minSimilarity, scratch);
    }

    const int minWindow = std::max(1, m - 2);
    const int maxWindow = std::min(n, m + 4);
    const int lastStart = n - minWindow;

    // Target byte histogram for Layer 3 O(1) sliding lower bound.
    std::array<int, 256> targetCount{};
    std::array<int, 256> winCount{};
    int matchedBytes = 0;
    if constexpr (EnableLayer3) {
        for (int j = 0; j < m; ++j) {
            ++targetCount[toUnsignedByte(normT[j])];
        }
        const int initLen = std::min(maxWindow, n);
        for (int i = 0; i < initLen; ++i) {
            const unsigned char b = toUnsignedByte(normR[i]);
            if (winCount[b] < targetCount[b]) ++matchedBytes;
            ++winCount[b];
        }
    }

    scratch.ensureRowCapacity(static_cast<size_t>(m + 2));
    float bestScore = 0.f;

    // Precompute per-window allowed distances for O(1) lookup inside the inner loop.
    std::array<int, 8> windowMaxAllowed{};
    std::array<int, 8> windowMaxLen{};
    const int spanCount = maxWindow - minWindow + 1;
    // maxWindow - minWindow <= (m + 4) - max(1, m - 2) <= 6, so spanCount <= 7 always.
    for (int offset = 0; offset < spanCount; ++offset) {
        const int len = minWindow + offset;
        const int maxLen = std::max(len, m);
        windowMaxLen[static_cast<size_t>(offset)] = maxLen;
        windowMaxAllowed[static_cast<size_t>(offset)] = fuzzyMaxAllowedDistance(maxLen, minSimilarity);
    }

    for (int start = 0; start <= lastStart; ++start) {
        const int maxL = std::min(maxWindow, n - start);
        const int maxMaxLen = std::max(maxL, m);
        const int limitMax = windowMaxAllowed[static_cast<size_t>(maxL - minWindow)];

        int limit = limitMax;
        if constexpr (EnableLayer2) {
            if (bestScore > 0.f) {
                limit = maxDistanceToBeatScore(maxMaxLen, bestScore, limitMax);
            }
        }

        bool skip = (limit < 0);
        if constexpr (EnableLayer3) {
            // Transpositions preserve byte counts; insertions/substitutions recover at most 1 missing byte each.
            if (!skip && (m - matchedBytes) > limit) {
                skip = true;
            }
        }

        if (!skip) {
            // Exact case-insensitive substring hit gives score 1.f immediately.
            if (maxL >= m && std::memcmp(normR + start, normT, static_cast<size_t>(m)) == 0) {
                return 1.f;
            }

            const char* a = normR + start;
            const int sentinel = limit + 2;
            int* prevPrev = scratch.prevPrevRow.data();
            int* prev = scratch.prevRow.data();
            int* curr = scratch.currRow.data();

            const int band = EnableLayer2 ? limit : m;
            const int row0End = std::min(m, band);
            for (int j = 0; j <= row0End; ++j) prev[j] = j;
            for (int j = row0End + 1; j <= m + 1; ++j) prev[j] = sentinel;

            int prevJStart = 0;
            int prevJEnd = row0End;
            int prevPrevJStart = 1;
            int prevPrevJEnd = 0;

            for (int i = 1; i <= maxL; ++i) {
                const int jStart = EnableLayer2 ? std::max(1, i - limit) : 1;
                const int jEnd = EnableLayer2 ? std::min(m, i + limit) : m;
                if (jStart > jEnd) break;

                curr[0] = (i <= band) ? i : sentinel;
                int rowMin = curr[0];

                const char ca = a[i - 1];
                const char aPrev = (i > 1) ? a[i - 2] : '\0';

                for (int j = jStart; j <= jEnd; ++j) {
                    const char cb = normT[j - 1];
                    const int cost = (ca == cb) ? 0 : 1;

                    const int up = (j >= prevJStart && j <= prevJEnd) ? prev[j] : sentinel;
                    const int left = (j == jStart) ? (jStart == 1 ? curr[0] : sentinel) : curr[j - 1];
                    const int diag = (j - 1 >= prevJStart && j - 1 <= prevJEnd) ? prev[j - 1] : sentinel;

                    int value = std::min({up + 1, left + 1, diag + cost});

                    if (i > 1 && j > 1 && ca == normT[j - 2] && aPrev == cb) {
                        const int trans = (j - 2 >= prevPrevJStart && j - 2 <= prevPrevJEnd)
                                ? prevPrev[j - 2]
                                : sentinel;
                        const int transCost = trans + 1;
                        if (transCost < value) value = transCost;
                    }

                    curr[j] = value;
                    if (value < rowMin) rowMin = value;
                }

                if (rowMin > limit) break;

                // Evaluate this row if it corresponds to a valid window length [minWindow, maxL].
                if (i >= minWindow && jEnd == m) {
                    const int dist = curr[m];
                    const size_t offset = static_cast<size_t>(i - minWindow);
                    const int rowMaxLen = windowMaxLen[offset];
                    const int rowAllowed = windowMaxAllowed[offset];

                    if (dist <= limit && std::abs(i - m) <= rowAllowed && dist <= rowAllowed) {
                        const float score = fuzzyScoreFromDistance(dist, rowMaxLen);
                        if (score > bestScore) {
                            bestScore = score;
                            if (bestScore == 1.f) return 1.f;
                            if constexpr (EnableLayer2) {
                                const int tightened = maxDistanceToBeatScore(maxMaxLen, bestScore, limitMax);
                                if (tightened < limit) {
                                    limit = tightened;
                                    if (limit < 0) break;
                                }
                            }
                        }
                    }
                }

                prevPrevJStart = prevJStart;
                prevPrevJEnd = prevJEnd;
                prevJStart = (i <= band) ? 0 : jStart;
                prevJEnd = jEnd;

                int* tmp = prevPrev;
                prevPrev = prev;
                prev = curr;
                curr = tmp;
            }
        }

        // Slide rolling window histogram for start -> start + 1 in O(1).
        if constexpr (EnableLayer3) {
            if (start < lastStart) {
                const unsigned char oldByte = toUnsignedByte(normR[start]);
                if (winCount[oldByte] <= targetCount[oldByte]) --matchedBytes;
                --winCount[oldByte];

                const int nextEnd = start + 1 + maxWindow;
                if (nextEnd <= n) {
                    const unsigned char newByte = toUnsignedByte(normR[nextEnd - 1]);
                    if (winCount[newByte] < targetCount[newByte]) ++matchedBytes;
                    ++winCount[newByte];
                }
            }
        }
    }

    // If Phase A proved a score >= minSimilarity, no window failing its own rowAllowed
    // can mathematically beat it (dist > ceil((1-s)*L) => score < s <= bestScore).
    if (bestScore >= minSimilarity) {
        return bestScore;
    }

    // Ensure targetCount is populated for the exact fallback's excess-byte filter even when EnableLayer3 is false.
    if constexpr (!EnableLayer3) {
        for (int j = 0; j < m; ++j) {
            ++targetCount[toUnsignedByte(normT[j])];
        }
    }

    // Rare exact-parity fallback for the original oracle's per-row `rowMin > maxAllowed`
    // behavior (can yield a positive sub-threshold score < minSimilarity).
    return exactSubThresholdFallback(
            normR, n, normT, m, minWindow, maxWindow, windowMaxLen, windowMaxAllowed, targetCount, bestScore, scratch);
}

} // namespace smartautoclicker

#endif // MACRION_FUZZY_SUBSTRING_HPP
