#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <iomanip>
#include <iostream>
#include <limits>
#include <random>
#include <vector>

#include "adaptive_hsv_verifier.hpp"

using namespace smartautoclicker;

namespace {

HsvWindowSearchResult runBaselineExact(
        const uint8_t* rgba,
        size_t rgbaStride,
        int w, int h,
        int tw, int th,
        const float* ranks,
        size_t ranksStep,
        int rw, int rh,
        const std::array<double, 3>& targetHsv,
        int threshold,
        bool flat,
        double minConf
) {
    return findBestColorValidCandidateWithRowFiller(
            [&](int y, uint8_t* dst) {
                rgbaToHsvRowExact(rgba + static_cast<size_t>(y) * rgbaStride, w, dst);
            },
            w, h, tw, th, ranks, ranksStep, rh, rw, targetHsv, threshold, flat, minConf);
}

void assertSame(
        const HsvWindowSearchResult& ref,
        const HsvWindowSearchResult& act,
        const char* label
) {
    if (ref.found != act.found || ref.bestX != act.bestX || ref.bestY != act.bestY ||
            ref.bestRank != act.bestRank) {
        std::cerr << "MISMATCH [" << label << "]: ref=(" << ref.found << "," << ref.bestX
                  << "," << ref.bestY << "," << ref.bestRank << ") act=(" << act.found
                  << "," << act.bestX << "," << act.bestY << "," << act.bestRank << ")\n";
        std::abort();
    }
}

void test_empty_and_invalid_inputs() {
    AdaptiveHsvWorkspace ws;
    std::vector<uint8_t> rgba(16 * 16 * 4, 128);
    std::vector<float> ranks(10 * 10, 0.5f);
    std::array<double, 3> target = {0.0, 0.0, 128.0};

    assert(!findBestColorValidCandidateAdaptive(nullptr, 64, 16, 16, 4, 4, ranks.data(), 13, 13, 13, target, 10, false, 0.8, ws).match.found);
    assert(!findBestColorValidCandidateAdaptive(rgba.data(), 64, 16, 16, 4, 4, nullptr, 13, 13, 13, target, 10, false, 0.8, ws).match.found);
    assert(!findBestColorValidCandidateAdaptive(rgba.data(), 60, 16, 16, 4, 4, ranks.data(), 13, 13, 13, target, 10, false, 0.8, ws).match.found);
    assert(!findBestColorValidCandidateAdaptive(rgba.data(), 64, 16, 16, 20, 4, ranks.data(), 13, 13, 13, target, 10, false, 0.8, ws).match.found);

    // No eligible ranks -> zero boxes evaluated, zero rows converted.
    std::vector<float> lowRanks(13 * 13, 0.1f);
    auto none = findBestColorValidCandidateAdaptive(
            rgba.data(), 64, 16, 16, 4, 4, lowRanks.data(), 13, 13, 13, target, 10, false, 0.8, ws);
    assert(!none.match.found);
    assert(none.path == AdaptiveHsvPath::NONE_ELIGIBLE);
    assert(none.rowsConverted == 0 && none.boxesEvaluated == 0);
}

void test_special_floats_and_double_boundary() {
    AdaptiveHsvWorkspace ws;
    const int w = 32, h = 16, tw = 4, th = 4;
    const int rw = w - tw + 1, rh = h - th + 1;
    std::vector<uint8_t> rgba(w * h * 4, 0);
    // Paint valid red block at (10, 5)
    for (int y = 5; y < 9; ++y) {
        for (int x = 10; x < 14; ++x) {
            size_t o = (static_cast<size_t>(y) * w + x) * 4;
            rgba[o] = 255; rgba[o + 1] = 0; rgba[o + 2] = 0; rgba[o + 3] = 255;
        }
    }
    const std::array<double, 3> target = {0.0, 255.0, 255.0};
    std::vector<float> ranks(rw * rh, 0.0f);
    ranks[0] = std::numeric_limits<float>::quiet_NaN();
    ranks[1] = std::numeric_limits<float>::infinity();
    ranks[2] = -std::numeric_limits<float>::infinity();
    ranks[5 * rw + 10] = 0.8000001f; // strictly > double 0.8

    auto ref = runBaselineExact(rgba.data(), w * 4, w, h, tw, th, ranks.data(), rw, rw, rh, target, 5, false, 0.8);
    auto act = findBestColorValidCandidateAdaptive(rgba.data(), w * 4, w, h, tw, th, ranks.data(), rw, rh, rw, target, 5, false, 0.8, ws);
    assertSame(ref, act.match, "special floats");
    assert(act.match.found && act.match.bestX == 10 && act.match.bestY == 5);
}

void test_differential_fuzz_sparse_dense_and_gaps() {
    std::mt19937 rng(1337);
    AdaptiveHsvWorkspace ws;

    for (int trial = 0; trial < 120; ++trial) {
        const int w = 24 + static_cast<int>(rng() % 96);
        const int h = 24 + static_cast<int>(rng() % 96);
        const int tw = 1 + static_cast<int>(rng() % std::min(16, w));
        const int th = 1 + static_cast<int>(rng() % std::min(16, h));
        const int stridePad = static_cast<int>(rng() % 16) * 4;
        const size_t rgbaStride = static_cast<size_t>(w) * 4 + stridePad;
        const int rw = w - tw + 1;
        const int rh = h - th + 1;
        const size_t rankStep = static_cast<size_t>(rw) + (rng() % 7);

        std::vector<uint8_t> rgba(static_cast<size_t>(h) * rgbaStride, 255);
        for (int y = 0; y < h; ++y) {
            uint8_t* row = rgba.data() + static_cast<size_t>(y) * rgbaStride;
            for (int x = 0; x < w; ++x) {
                row[x * 4] = static_cast<uint8_t>(rng() & 255);
                row[x * 4 + 1] = static_cast<uint8_t>(rng() & 255);
                row[x * 4 + 2] = static_cast<uint8_t>(rng() & 255);
                row[x * 4 + 3] = static_cast<uint8_t>(rng() & 255);
            }
        }

        const int mode = trial % 4;
        const bool flat = (rng() % 5 == 0);
        const double minConf = 0.7;
        const int threshold = 1 + static_cast<int>(rng() % 60);
        const std::array<double, 3> target = {
                static_cast<double>(rng() % 180),
                static_cast<double>(rng() % 256),
                static_cast<double>(rng() % 256),
        };

        std::vector<float> ranks(static_cast<size_t>(rh) * rankStep, flat ? -1.0f : 0.1f);
        if (mode == 0) {
            // Sparse random peaks with ties.
            int n = 1 + static_cast<int>(rng() % 40);
            for (int i = 0; i < n; ++i) {
                int rx = static_cast<int>(rng() % rw);
                int ry = static_cast<int>(rng() % rh);
                ranks[static_cast<size_t>(ry) * rankStep + rx] = 0.71f + 0.05f * static_cast<float>(rng() % 5);
            }
        } else if (mode == 1) {
            // Dense band with ties.
            for (int ry = 0; ry < rh; ++ry) {
                for (int rx = 0; rx < rw; ++rx) {
                    if ((rng() % 3) == 0) {
                        ranks[static_cast<size_t>(ry) * rankStep + rx] = 0.75f + 0.05f * static_cast<float>(rng() % 4);
                    }
                }
            }
        } else if (mode == 2) {
            // Dead-gap stripes triggering jump + small-step + rebuild branches.
            for (int ry = 0; ry < rh; ++ry) {
                const bool hot = (ry % (th + 7)) < 3 || (ry % (th + 7)) == th + 3;
                if (!hot) continue;
                for (int rx = 0; rx < rw; ++rx) {
                    ranks[static_cast<size_t>(ry) * rankStep + rx] = 0.82f + 0.02f * static_cast<float>(rng() % 3);
                }
            }
        } else {
            // Horizontal narrow column strip testing partial rowPrefix bounds.
            int x0 = static_cast<int>(rng() % rw);
            int x1 = std::min(rw - 1, x0 + static_cast<int>(rng() % 8));
            for (int ry = 0; ry < rh; ++ry) {
                for (int rx = x0; rx <= x1; ++rx) {
                    ranks[static_cast<size_t>(ry) * rankStep + rx] = 0.9f;
                }
            }
        }

        // Force dense crossover on half the trials with small sparseLimit.
        const size_t limit = (trial % 2 == 0) ? 256 : 8;
        auto ref = runBaselineExact(rgba.data(), rgbaStride, w, h, tw, th, ranks.data(), rankStep, rw, rh, target, threshold, flat, minConf);
        auto act = findBestColorValidCandidateAdaptive(rgba.data(), rgbaStride, w, h, tw, th, ranks.data(), rankStep, rh, rw, target, threshold, flat, minConf, ws, limit);
        assertSame(ref, act.match, "fuzz trial");
    }
}

void test_huge_template_fallback_no_ring() {
    AdaptiveHsvWorkspace ws;
    const int w = 64, h = 540, tw = 8, th = 520;
    const int rw = w - tw + 1, rh = h - th + 1;
    std::vector<uint8_t> rgba(static_cast<size_t>(w) * h * 4, 255);
    std::vector<float> ranks(static_cast<size_t>(rw) * rh, 0.9f);
    std::array<double, 3> target = {0.0, 0.0, 255.0};

    auto ref = runBaselineExact(rgba.data(), w * 4, w, h, tw, th, ranks.data(), rw, rw, rh, target, 1, false, 0.8);
    auto act = findBestColorValidCandidateAdaptive(rgba.data(), w * 4, w, h, tw, th, ranks.data(), rw, rh, rw, target, 1, false, 0.8, ws, 4);
    assertSame(ref, act.match, "huge template >512");
    assert(act.path == AdaptiveHsvPath::DENSE_DEAD_GAP_RING);
    assert(act.match.found);
}

void test_benchmark_summary() {
    const int W = 1080, H = 2400, tw = 96, th = 96;
    const int rw = W - tw + 1, rh = H - th + 1;
    std::vector<uint8_t> rgba(static_cast<size_t>(W) * H * 4);
    std::mt19937 rng(42);
    for (int y = 0; y < H; ++y) {
        uint8_t* p = rgba.data() + static_cast<size_t>(y) * W * 4;
        for (int x = 0; x < W; ++x) {
            uint32_t r = rng();
            p[x * 4] = static_cast<uint8_t>(r & 63);
            p[x * 4 + 1] = static_cast<uint8_t>(80 + ((r >> 8) & 127));
            p[x * 4 + 2] = static_cast<uint8_t>(120 + ((r >> 16) & 127));
            p[x * 4 + 3] = 255;
        }
    }
    for (int y = 1800; y < 1800 + th; ++y) {
        uint8_t* p = rgba.data() + static_cast<size_t>(y) * W * 4;
        for (int x = 700; x < 700 + tw; ++x) {
            p[x * 4] = 220; p[x * 4 + 1] = 30; p[x * 4 + 2] = 30; p[x * 4 + 3] = 255;
        }
    }
    const std::array<double, 3> targetHsv = {0.0, 220.0, 220.0};
    AdaptiveHsvWorkspace ws;
    std::vector<float> ranks(static_cast<size_t>(rh) * rw, 0.1f);
    for (int i = 0; i < 16; ++i) {
        int x = (i * 97 + 13) % rw;
        int y = (i * 151 + 23) % (rh - 200);
        ranks[static_cast<size_t>(y) * rw + x] = 0.99f - i * 0.001f;
    }
    ranks[static_cast<size_t>(1800) * rw + 700] = 0.85f;
    auto act = findBestColorValidCandidateAdaptive(
            rgba.data(), W * 4, W, H, tw, th, ranks.data(), rw, rh, rw, targetHsv, 10, false, 0.8, ws);
    assert(act.match.found && act.match.bestX == 700 && act.match.bestY == 1800);
    assert(act.path == AdaptiveHsvPath::SPARSE_DIRECT);
    assert(act.boxesEvaluated == 17);
}

} // namespace

int main() {
    test_empty_and_invalid_inputs();
    test_special_floats_and_double_boundary();
    test_differential_fuzz_sparse_dense_and_gaps();
    test_huge_template_fallback_no_ring();
    test_benchmark_summary();
    std::cout << "adaptive_hsv_verifier_tests: ALL PASSED\n";
    return 0;
}
