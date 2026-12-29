/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <iostream>
#include <random>
#include <string>
#include <vector>

#include "../../main/cpp/detector/matching/text/fuzzy_substring.hpp"

using namespace smartautoclicker;

namespace {

// Unmodified verbatim oracle from baseline text_matcher.cpp (commit 83bce70ba).
class OracleMatcher {
    std::vector<int> comparisonPrevPrevRow;
    std::vector<int> comparisonPrevRow;
    std::vector<int> comparisonCurrRow;

    static char normalizeChar(char c) {
        if (c >= 'A' && c <= 'Z') return static_cast<char>(c + 32);
        return c;
    }

    float similarity(const std::string& recognized, const std::string& target, float minSimilarity) {
        if (recognized.empty() || target.empty()) return 0.f;

        const int n = static_cast<int>(recognized.size());
        const int m = static_cast<int>(target.size());
        const int maxLen = std::max(n, m);

        int maxAllowedDistance = static_cast<int>(std::ceil((1.f - minSimilarity) * maxLen));
        if (std::abs(n - m) > maxAllowedDistance) return 0.f;

        comparisonPrevPrevRow.resize(m + 1);
        comparisonPrevRow.resize(m + 1);
        comparisonCurrRow.resize(m + 1);

        for (int j = 0; j <= m; ++j) comparisonPrevRow[j] = j;

        for (int i = 1; i <= n; ++i) {
            comparisonCurrRow[0] = i;
            int rowMin = comparisonCurrRow[0];

            char ca = normalizeChar(recognized[i - 1]);
            for (int j = 1; j <= m; ++j) {
                char cb = normalizeChar(target[j - 1]);

                int cost = (ca == cb) ? 0 : 1;

                int deletion = comparisonPrevRow[j] + 1;
                int insertion = comparisonCurrRow[j - 1] + 1;
                int substitution = comparisonPrevRow[j - 1] + cost;
                int value = std::min({deletion, insertion, substitution});

                if (i > 1 && j > 1 && ca == normalizeChar(target[j - 2]) && normalizeChar(recognized[i - 2]) == cb) {
                    value = std::min(value, comparisonPrevPrevRow[j - 2] + 1);
                }

                comparisonCurrRow[j] = value;
                rowMin = std::min(rowMin, value);
            }

            if (rowMin > maxAllowedDistance) return 0.f;

            std::swap(comparisonPrevPrevRow, comparisonPrevRow);
            std::swap(comparisonPrevRow, comparisonCurrRow);
        }

        int distance = comparisonPrevRow[m];

        float score = 1.f - (float)distance / (float)maxLen;
        return std::max(0.f, score);
    }

public:
    float bestSubstringSimilarity(const std::string& recognized, const std::string& target, float minSimilarity) {
        if (recognized.empty() || target.empty()) return 0.f;

        if (recognized.find(target) != std::string::npos) return 1.f;

        const int targetLen = static_cast<int>(target.size());
        const int recognizedLen = static_cast<int>(recognized.size());

        if (recognizedLen <= targetLen) return similarity(recognized, target, minSimilarity);

        float bestScore = 0.f;
        const int minWindow = std::max(1, targetLen - 2);
        const int maxWindow = std::min(recognizedLen, targetLen + 4);

        std::string window;
        for (int windowSize = minWindow; windowSize <= maxWindow; ++windowSize) {
            for (int start = 0; start <= recognizedLen - windowSize; ++start) {
                window.assign(recognized.data() + start, windowSize);

                float score = similarity(window, target, minSimilarity);
                if (score > bestScore) {
                    bestScore = score;
                    if (bestScore == 1.f) return bestScore;
                }
            }
        }

        return bestScore;
    }
};

bool floatBitsEqual(float a, float b) {
    uint32_t ua = 0, ub = 0;
    std::memcpy(&ua, &a, sizeof(ua));
    std::memcpy(&ub, &b, sizeof(ub));
    return ua == ub;
}

void assertAllVariantsEqual(
        OracleMatcher& oracle,
        FuzzySubstringScratch& scratch,
        const std::string& rec,
        const std::string& tgt,
        float minSim,
        const char* context
) {
    const float expected = oracle.bestSubstringSimilarity(rec, tgt, minSim);
    const float l1 = exactBestSubstringSimilarity<false, false>(rec, tgt, minSim, scratch);
    const float l12 = exactBestSubstringSimilarity<true, false>(rec, tgt, minSim, scratch);
    const float l123 = exactBestSubstringSimilarity<true, true>(rec, tgt, minSim, scratch);

    if (!floatBitsEqual(expected, l1) || !floatBitsEqual(expected, l12) || !floatBitsEqual(expected, l123)) {
        std::fprintf(stderr,
                "PARITY FAILURE [%s]: recLen=%zu tgtLen=%zu minSim=%.6f "
                "oracle=%.8f l1=%.8f l12=%.8f l123=%.8f\n",
                context, rec.size(), tgt.size(), minSim, expected, l1, l12, l123);
        std::exit(1);
    }
}

void runEdgeCaseTests(OracleMatcher& oracle, FuzzySubstringScratch& scratch) {
    const std::vector<std::pair<std::string, std::string>> cases = {
        {"", ""},
        {"abc", ""},
        {"", "abc"},
        {"a", "a"},
        {"a", "b"},
        {"ab", "ba"},
        {"abcd", "badc"},
        {"abc", "bca"},        // OSA vs full DL distinction
        {"ca", "abc"},         // OSA vs full DL distinction
        {"@AZ[", "@az["},      // ASCII case fold boundaries
        {"Hello WORLD!", "world"},
        {"foo café bar", "cafe"},
        {"foo café bar", "café"},
        {"画面の開始ボタン", "開始"},
        {"مرحبا بالعالم", "بالعالم"},
        {"xxabxx", "ba"},
        {"xxxxxxabc", "acb"},
        {"1234567890", "1235476890"},
    };
    const std::vector<float> thresholds = {-0.1f, 0.0f, 0.33f, 0.5f, 0.75f, 0.8f, 0.95f, 0.99f, 1.0f, 1.1f};
    size_t count = 0;
    for (const auto& [r, t] : cases) {
        for (float th : thresholds) {
            assertAllVariantsEqual(oracle, scratch, r, t, th, "edge");
            ++count;
        }
    }
    std::printf("PASS edge cases: %zu checks\n", count);
}

void enumerateStrings(const std::string& alphabet, int len, std::string& cur, std::vector<std::string>& out) {
    if (static_cast<int>(cur.size()) == len) {
        out.push_back(cur);
        return;
    }
    for (char c : alphabet) {
        cur.push_back(c);
        enumerateStrings(alphabet, len, cur, out);
        cur.pop_back();
    }
}

void runExhaustiveSmallAlphabetTests(OracleMatcher& oracle, FuzzySubstringScratch& scratch) {
    size_t count = 0;
    // Binary alphabet: all target len 1..4 vs all rec len 1..8 across 3 thresholds.
    {
        const std::string alpha = "ab";
        std::vector<std::string> targets, recs;
        std::string cur;
        for (int len = 1; len <= 4; ++len) enumerateStrings(alpha, len, cur, targets);
        for (int len = 1; len <= 8; ++len) enumerateStrings(alpha, len, cur, recs);
        const float thresholds[] = {0.0f, 0.5f, 0.8f};
        for (const auto& t : targets) {
            for (const auto& r : recs) {
                for (float th : thresholds) {
                    assertAllVariantsEqual(oracle, scratch, r, t, th, "exhaustive-bin");
                    ++count;
                }
            }
        }
    }
    // Ternary alphabet: all target len 1..3 vs all rec len 1..6 at 0.5f.
    {
        const std::string alpha = "abc";
        std::vector<std::string> targets, recs;
        std::string cur;
        for (int len = 1; len <= 3; ++len) enumerateStrings(alpha, len, cur, targets);
        for (int len = 1; len <= 6; ++len) enumerateStrings(alpha, len, cur, recs);
        for (const auto& t : targets) {
            for (const auto& r : recs) {
                assertAllVariantsEqual(oracle, scratch, r, t, 0.5f, "exhaustive-tri");
                ++count;
            }
        }
    }
    std::printf("PASS exhaustive small alphabets: %zu checks\n", count);
}

std::string randomStringFromAlphabet(std::mt19937_64& rng, const std::vector<char>& alpha, int len) {
    std::uniform_int_distribution<size_t> dist(0, alpha.size() - 1);
    std::string s(static_cast<size_t>(len), '\0');
    for (int i = 0; i < len; ++i) s[static_cast<size_t>(i)] = alpha[dist(rng)];
    return s;
}

void runRandomizedFuzzTests(OracleMatcher& oracle, FuzzySubstringScratch& scratch) {
    std::mt19937_64 rng(0xC0FFEE20261229ULL);
    std::vector<char> binAlpha = {'a', 'b'};
    std::vector<char> dnaAlpha = {'a', 'b', 'c', 'd'};
    std::vector<char> asciiAlpha;
    for (char c = 'A'; c <= 'Z'; ++c) asciiAlpha.push_back(c);
    for (char c = 'a'; c <= 'z'; ++c) asciiAlpha.push_back(c);
    for (char c = '0'; c <= '9'; ++c) asciiAlpha.push_back(c);
    asciiAlpha.push_back(' ');
    std::vector<char> byteAlpha(256);
    for (int i = 0; i < 256; ++i) byteAlpha[static_cast<size_t>(i)] = static_cast<char>(i);

    const std::vector<std::vector<char>*> alphabets = {&binAlpha, &dnaAlpha, &asciiAlpha, &byteAlpha};
    std::uniform_int_distribution<size_t> alphaDist(0, alphabets.size() - 1);
    std::uniform_int_distribution<int> lenDist(1, 96);
    std::uniform_real_distribution<float> simDist(0.0f, 1.0f);

    size_t count = 0;
    const size_t total = 25000;
    for (size_t i = 0; i < total; ++i) {
        const auto& alpha = *alphabets[alphaDist(rng)];
        const int rLen = lenDist(rng);
        const int tLen = lenDist(rng);
        std::string rec = randomStringFromAlphabet(rng, alpha, rLen);
        std::string tgt = randomStringFromAlphabet(rng, alpha, tLen);
        const float minSim = simDist(rng);

        // Also inject near-matches 30% of the time so Layer 2 dynamic tightening gets hammered.
        if ((i % 10) < 3 && rLen >= 4 && tLen >= 2 && tLen < rLen) {
            std::uniform_int_distribution<int> posDist(0, rLen - tLen);
            const int pos = posDist(rng);
            tgt = rec.substr(static_cast<size_t>(pos), static_cast<size_t>(tLen));
            if (tLen >= 2 && (i % 2 == 0)) std::swap(tgt[0], tgt[1]);
            else tgt[static_cast<size_t>(tLen / 2)] = alpha[0];
        }

        assertAllVariantsEqual(oracle, scratch, rec, tgt, minSim, "fuzz");
        ++count;
    }
    std::printf("PASS randomized fuzz (incl. 0x00-0xFF bytes): %zu checks\n", count);
}

struct BenchCase {
    std::string recognized;
    std::string target;
    float minSimilarity;
};

struct BenchStats {
    double p50Ns;
    double p95Ns;
    double meanNs;
};

template <typename Fn>
BenchStats measureSuite(const std::vector<BenchCase>& cases, int repeats, Fn&& fn) {
    volatile float sink = 0.f;
    // Warmup
    for (const auto& c : cases) sink = fn(c.recognized, c.target, c.minSimilarity);

    std::vector<double> samplesNs;
    samplesNs.reserve(static_cast<size_t>(repeats));
    for (int r = 0; r < repeats; ++r) {
        const auto t0 = std::chrono::steady_clock::now();
        for (const auto& c : cases) {
            sink = fn(c.recognized, c.target, c.minSimilarity);
        }
        const auto t1 = std::chrono::steady_clock::now();
        const double totalNs = std::chrono::duration<double, std::nano>(t1 - t0).count();
        samplesNs.push_back(totalNs / static_cast<double>(cases.size()));
    }
    (void)sink;
    std::sort(samplesNs.begin(), samplesNs.end());
    double sum = 0.0;
    for (double v : samplesNs) sum += v;
    return {
        samplesNs[samplesNs.size() / 2],
        samplesNs[(samplesNs.size() * 95) / 100],
        sum / static_cast<double>(samplesNs.size()),
    };
}

void runBenchmarkGroup(const char* name, const std::vector<BenchCase>& cases, int repeats) {
    OracleMatcher oracle;
    FuzzySubstringScratch scratch;

    const auto sOracle = measureSuite(cases, repeats, [&](const auto& r, const auto& t, float m) {
        return oracle.bestSubstringSimilarity(r, t, m);
    });
    const auto sL1 = measureSuite(cases, repeats, [&](const auto& r, const auto& t, float m) {
        return exactBestSubstringSimilarity<false, false>(r, t, m, scratch);
    });
    const auto sL12 = measureSuite(cases, repeats, [&](const auto& r, const auto& t, float m) {
        return exactBestSubstringSimilarity<true, false>(r, t, m, scratch);
    });
    const auto sL123 = measureSuite(cases, repeats, [&](const auto& r, const auto& t, float m) {
        return exactBestSubstringSimilarity<true, true>(r, t, m, scratch);
    });

    std::printf("\nBenchmark: %s (%zu cases, %d repeats)\n", name, cases.size(), repeats);
    std::printf("  Oracle : p50=%10.1f ns  p95=%10.1f ns  mean=%10.1f ns  (1.00x)\n",
            sOracle.p50Ns, sOracle.p95Ns, sOracle.meanNs);
    std::printf("  L1     : p50=%10.1f ns  p95=%10.1f ns  mean=%10.1f ns  (%.2fx p50)\n",
            sL1.p50Ns, sL1.p95Ns, sL1.meanNs, sOracle.p50Ns / sL1.p50Ns);
    std::printf("  L1+L2  : p50=%10.1f ns  p95=%10.1f ns  mean=%10.1f ns  (%.2fx p50)\n",
            sL12.p50Ns, sL12.p95Ns, sL12.meanNs, sOracle.p50Ns / sL12.p50Ns);
    std::printf("  L1+2+3 : p50=%10.1f ns  p95=%10.1f ns  mean=%10.1f ns  (%.2fx p50)\n",
            sL123.p50Ns, sL123.p95Ns, sL123.meanNs, sOracle.p50Ns / sL123.p50Ns);
}

void runBenchmarks() {
    // 1. Matched short HUD strings (case-folded and 1-typo/transposition OCR reads)
    const std::vector<BenchCase> shortHud = {
        {"Lv. 42 HP 1250/1500", "hp l250", 0.70f},
        {"Claim Daily Reward!", "claim daily reword", 0.75f},
        {"Stamina: 88 / 120", "Stamina: 88", 0.80f},
        {"START BATTEL", "Start Battle", 0.80f},
        {"Press OK to Continue", "continue", 0.80f},
        {"Gold 94,520 Gems 310", "gems 310", 0.80f},
    };
    runBenchmarkGroup("Matched short HUD", shortHud, 2000);

    // 2. Pathological near-match (repetitive prefix + single mismatch at end)
    std::string rep200;
    while (rep200.size() < 200) rep200 += "abababac";
    const std::vector<BenchCase> pathological = {
        {rep200, "abababacabababacababX", 0.75f},
        {rep200, "abababababababababab", 0.65f},
        {std::string(180, 'a') + "bcdefghij", "abcdefghij", 0.70f},
    };
    runBenchmarkGroup("Pathological near-match", pathological, 500);

    // 3. Long non-matching OCR paragraphs
    const std::string para =
        "The quick brown fox jumps over the lazy dog while ancient stone guardians watch over "
        "the northern citadel and merchants gather near the fountain exchanging silver coins "
        "for potions elixirs armor upgrades and enchanted scrolls before sunset arrives across "
        "the valley of emerald towers and quiet rivers flowing toward the eastern harbor.";
    const std::vector<BenchCase> longNonMatch = {
        {para, "Victory Reward", 0.80f},
        {para, "Connection Lost", 0.80f},
        {para, "Insufficient Gems", 0.75f},
        {para, "Confirm Purchase", 0.65f},
    };
    runBenchmarkGroup("Long non-matching (300+ bytes)", longNonMatch, 500);

    // 4. Realistic mixed distribution (weighted: 60% non-match, 25% short HUD, 15% near-match)
    std::vector<BenchCase> mixed;
    for (int i = 0; i < 12; ++i) mixed.push_back(longNonMatch[static_cast<size_t>(i) % longNonMatch.size()]);
    for (int i = 0; i < 5; ++i) mixed.push_back(shortHud[static_cast<size_t>(i) % shortHud.size()]);
    for (int i = 0; i < 3; ++i) mixed.push_back(pathological[static_cast<size_t>(i) % pathological.size()]);
    runBenchmarkGroup("Realistic mixed distribution", mixed, 300);
}

} // namespace

int main() {
    OracleMatcher oracle;
    FuzzySubstringScratch scratch;

    runEdgeCaseTests(oracle, scratch);
    runExhaustiveSmallAlphabetTests(oracle, scratch);
    runRandomizedFuzzTests(oracle, scratch);
    runBenchmarks();
    return 0;
}
