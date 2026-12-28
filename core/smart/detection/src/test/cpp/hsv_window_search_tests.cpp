#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <limits>
#include <vector>

#include "hsv_window_search.hpp"

using smartautoclicker::HsvWindowSearchResult;
using smartautoclicker::computeHsvColorDiff;
using smartautoclicker::findBestColorValidCandidate;

namespace {

// Exact reference implementation matching the old CV_64F cv::integral path in template_matcher.cpp.
HsvWindowSearchResult referenceIntegralSearch(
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
    HsvWindowSearchResult out;
    const size_t iw = static_cast<size_t>(hsvWidth) + 1u;
    const size_t ih = static_cast<size_t>(hsvHeight) + 1u;
    std::vector<double> integral(iw * ih * 3u, 0.0);
    out.bufferBytes = integral.capacity() * sizeof(double);

    for (int y = 0; y < hsvHeight; ++y) {
        const uint8_t* srcRow = hsvData + static_cast<size_t>(y) * hsvRowStepBytes;
        double rowAcc0 = 0.0, rowAcc1 = 0.0, rowAcc2 = 0.0;
        const size_t prevOff = static_cast<size_t>(y) * iw * 3u;
        const size_t curOff = static_cast<size_t>(y + 1) * iw * 3u;
        for (int x = 0; x < hsvWidth; ++x) {
            rowAcc0 += srcRow[x * 3];
            rowAcc1 += srcRow[x * 3 + 1];
            rowAcc2 += srcRow[x * 3 + 2];
            const size_t idx = (static_cast<size_t>(x) + 1u) * 3u;
            integral[curOff + idx] = integral[prevOff + idx] + rowAcc0;
            integral[curOff + idx + 1] = integral[prevOff + idx + 1] + rowAcc1;
            integral[curOff + idx + 2] = integral[prevOff + idx + 2] + rowAcc2;
        }
    }

    const double area = static_cast<double>(templateWidth) * static_cast<double>(templateHeight);
    const auto eligible = [&](double rank) {
        return std::isfinite(rank) && (flatTemplate || rank > minimumConfidence);
    };

    for (int y = 0; y < rankRows; ++y) {
        const float* ranks = ranksData + static_cast<size_t>(y) * ranksRowStepFloats;
        const size_t topOff = static_cast<size_t>(y) * iw * 3u;
        const size_t botOff = static_cast<size_t>(y + templateHeight) * iw * 3u;
        for (int x = 0; x < rankCols; ++x) {
            const double rank = ranks[x];
            if (rank <= out.bestRank || !eligible(rank)) continue;
            const size_t left = static_cast<size_t>(x) * 3u;
            const size_t right = static_cast<size_t>(x + templateWidth) * 3u;
            const std::array<double, 3> mean = {
                (integral[botOff + right] - integral[topOff + right] - integral[botOff + left] + integral[topOff + left]) / area,
                (integral[botOff + right + 1] - integral[topOff + right + 1] - integral[botOff + left + 1] + integral[topOff + left + 1]) / area,
                (integral[botOff + right + 2] - integral[topOff + right + 2] - integral[botOff + left + 2] + integral[topOff + left + 2]) / area,
            };
            if (computeHsvColorDiff(mean, conditionHsvMean) > threshold) continue;
            out.found = true;
            out.bestRank = rank;
            out.bestX = x;
            out.bestY = y;
        }
    }
    return out;
}

void assertSameResult(const HsvWindowSearchResult& ref, const HsvWindowSearchResult& actual, const char* label) {
    if (ref.found != actual.found || ref.bestX != actual.bestX || ref.bestY != actual.bestY ||
        ref.bestRank != actual.bestRank) {
        std::cerr << "MISMATCH [" << label << "]: ref=(" << ref.found << "," << ref.bestX << "," << ref.bestY
                  << "," << ref.bestRank << ") actual=(" << actual.found << "," << actual.bestX << ","
                  << actual.bestY << "," << actual.bestRank << ")\n";
        std::abort();
    }
}

void test_more_than_64_wrong_color_candidates() {
    const int w = 203, h = 4, tw = 3, th = 4;
    std::vector<uint8_t> hsv(w * h * 3, 0);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t i = (static_cast<size_t>(y) * w + x) * 3;
            if (x % 2 == 1) { hsv[i] = 0; hsv[i+1] = 0; hsv[i+2] = 255; } // white
            else if (x >= 200) { hsv[i] = 0; hsv[i+1] = 255; hsv[i+2] = 255; } // red
            else { hsv[i] = 60; hsv[i+1] = 255; hsv[i+2] = 129; } // green
        }
    }
    const int rw = w - tw + 1, rh = h - th + 1;
    std::vector<float> ranks(rw * rh, 1.0f);
    const std::array<double, 3> target = {0.0, 170.0, 255.0};
    auto ref = referenceIntegralSearch(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 1, false, 0.9);
    auto act = findBestColorValidCandidate(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 1, false, 0.9);
    assertSameResult(ref, act, ">64 wrong color");
    assert(act.found && act.bestX == 200 && act.bestY == 0);
}

void test_overlapping_wrong_color_and_tie_breaking() {
    const int w = 5, h = 4, tw = 3, th = 4;
    std::vector<uint8_t> hsv(w * h * 3, 0);
    for (int y = 0; y < h; ++y) {
        // col 0 green, col 1 white, col 2 red, col 3 white, col 4 red
        const uint8_t row[5][3] = {
            {60, 255, 129}, {0, 0, 255}, {0, 255, 255}, {0, 0, 255}, {0, 255, 255}
        };
        for (int x = 0; x < w; ++x) {
            const size_t i = (static_cast<size_t>(y) * w + x) * 3;
            hsv[i] = row[x][0]; hsv[i+1] = row[x][1]; hsv[i+2] = row[x][2];
        }
    }
    const int rw = w - tw + 1, rh = h - th + 1;
    std::vector<float> ranks(rw * rh, 0.98f);
    const std::array<double, 3> target = {0.0, 170.0, 255.0};
    auto ref = referenceIntegralSearch(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 1, false, 0.9);
    auto act = findBestColorValidCandidate(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 1, false, 0.9);
    assertSameResult(ref, act, "overlap wrong/valid");
    assert(act.found && act.bestX == 2 && act.bestY == 0);

    // Exact tie-breaking: two valid candidates with identical rank must pick first in row-major order.
    const std::array<double, 3> greenTarget = {60.0, 255.0, 129.0};
    std::vector<uint8_t> allGreen(w * h * 3, 0);
    for (int i = 0; i < w * h; ++i) {
        allGreen[i * 3] = 60; allGreen[i * 3 + 1] = 255; allGreen[i * 3 + 2] = 129;
    }
    auto refTie = referenceIntegralSearch(allGreen.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, greenTarget, 1, true, 0.0);
    auto actTie = findBestColorValidCandidate(allGreen.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, greenTarget, 1, true, 0.0);
    assertSameResult(refTie, actTie, "tie breaking");
    assert(actTie.found && actTie.bestX == 0 && actTie.bestY == 0);
}

void test_non_contiguous_strides_and_boundaries() {
    const int w = 12, h = 10, tw = 4, th = 3;
    const size_t hsvStride = w * 3 + 17; // odd byte padding
    const int rw = w - tw + 1, rh = h - th + 1;
    const size_t rankStride = rw + 5;

    std::vector<uint8_t> hsv(h * hsvStride, 255);
    std::vector<float> ranks(rh * rankStride, -1.0f);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t i = static_cast<size_t>(y) * hsvStride + x * 3;
            hsv[i] = static_cast<uint8_t>((x * 13 + y * 7) % 180);
            hsv[i + 1] = static_cast<uint8_t>((x * 29 + y * 11) % 256);
            hsv[i + 2] = static_cast<uint8_t>((x * 17 + y * 23) % 256);
        }
    }
    for (int y = 0; y < rh; ++y) {
        for (int x = 0; x < rw; ++x) {
            ranks[static_cast<size_t>(y) * rankStride + x] = 0.5f + 0.004f * static_cast<float>(y * rw + x);
        }
    }
    // Include NaN and Inf which must be ignored by std::isfinite.
    ranks[0] = std::numeric_limits<float>::quiet_NaN();
    ranks[1] = std::numeric_limits<float>::infinity();

    const std::array<double, 3> target = {90.0, 128.0, 128.0};
    auto ref = referenceIntegralSearch(hsv.data(), hsvStride, w, h, tw, th, ranks.data(), rankStride, rh, rw, target, 15, false, 0.55);
    auto act = findBestColorValidCandidate(hsv.data(), hsvStride, w, h, tw, th, ranks.data(), rankStride, rh, rw, target, 15, false, 0.55);
    assertSameResult(ref, act, "non-contiguous strides");

    // Degenerate / invalid guards.
    assert(!findBestColorValidCandidate(nullptr, hsvStride, w, h, tw, th, ranks.data(), rankStride, rh, rw, target, 10, false, 0.5).found);
    assert(!findBestColorValidCandidate(hsv.data(), 1, w, h, tw, th, ranks.data(), rankStride, rh, rw, target, 10, false, 0.5).found);
    assert(!findBestColorValidCandidate(hsv.data(), hsvStride, w, h, w + 1, th, ranks.data(), rankStride, rh, rw, target, 10, false, 0.5).found);
    assert(!findBestColorValidCandidate(hsv.data(), hsvStride, w, h, 0, th, ranks.data(), rankStride, rh, rw, target, 10, false, 0.5).found);
    assert(!findBestColorValidCandidate(hsv.data(), hsvStride, w, h, tw, th, ranks.data(), 1, rh, rw, target, 10, false, 0.5).found);
}

void benchmark_1080x2400(const char* mode, bool dense) {
    const int w = 1080, h = 2400, tw = 100, th = 100;
    const int rw = w - tw + 1, rh = h - th + 1;
    std::vector<uint8_t> hsv(static_cast<size_t>(w) * h * 3u, 0);
    for (int y = 0; y < h; ++y) {
        uint8_t* row = hsv.data() + static_cast<size_t>(y) * w * 3u;
        for (int x = 0; x < w; ++x) {
            row[x * 3] = static_cast<uint8_t>((x + y) % 180);
            row[x * 3 + 1] = 200;
            row[x * 3 + 2] = 150;
        }
    }
    // Paint one valid patch near bottom-right.
    for (int y = 2100; y < 2200; ++y) {
        uint8_t* row = hsv.data() + static_cast<size_t>(y) * w * 3u;
        for (int x = 900; x < 1000; ++x) {
            row[x * 3] = 30; row[x * 3 + 1] = 240; row[x * 3 + 2] = 240;
        }
    }

    std::vector<float> ranks(static_cast<size_t>(rw) * rh, dense ? 0.95f : 0.2f);
    if (!dense) {
        // 5 sparse wrong-color candidates + 1 valid candidate.
        ranks[10 * rw + 10] = 0.99f;
        ranks[300 * rw + 200] = 0.98f;
        ranks[700 * rw + 500] = 0.97f;
        ranks[1200 * rw + 400] = 0.96f;
        ranks[1600 * rw + 600] = 0.95f;
        ranks[2100 * rw + 900] = 0.94f;
    } else {
        ranks[2100 * rw + 900] = 0.94f;
    }
    const std::array<double, 3> target = {30.0, 240.0, 240.0};

    const auto t0 = std::chrono::steady_clock::now();
    auto ref = referenceIntegralSearch(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 5, false, 0.90);
    const auto t1 = std::chrono::steady_clock::now();
    auto act = findBestColorValidCandidate(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 5, false, 0.90);
    const auto t2 = std::chrono::steady_clock::now();

    assertSameResult(ref, act, mode);
    const double refMs = std::chrono::duration<double, std::milli>(t1 - t0).count();
    const double actMs = std::chrono::duration<double, std::milli>(t2 - t1).count();
    std::cout << "BENCH[" << mode << " 1080x2400]: ref=" << refMs << "ms (" << (ref.bufferBytes / 1024)
              << " KiB) | sliding=" << actMs << "ms (" << (act.bufferBytes / 1024) << " KiB) | memReduction="
              << (static_cast<double>(ref.bufferBytes) / act.bufferBytes) << "x\n";
}

void test_reviewer_edge_cases() {
    // 1. Flat-template fallback after wrong-color highest candidate (minimumConfidence bypassed).
    {
        const int w = 6, h = 2, tw = 2, th = 2;
        std::vector<uint8_t> hsv(w * h * 3, 0);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const size_t i = (static_cast<size_t>(y) * w + x) * 3;
                if (x >= 4) { hsv[i] = 179; hsv[i + 1] = 255; hsv[i + 2] = 255; } // near-red wrap-around
                else { hsv[i] = 60; hsv[i + 1] = 255; hsv[i + 2] = 128; } // green
            }
        }
        const int rw = w - tw + 1, rh = h - th + 1;
        std::vector<float> ranks(rw * rh, 0.1f); // below non-flat minimumConfidence
        ranks[0] = 0.99f; // wrong-color highest
        const std::array<double, 3> target = {1.0, 255.0, 255.0}; // circular hue distance = 2
        auto ref = referenceIntegralSearch(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 2, true, 0.95);
        auto act = findBestColorValidCandidate(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 2, true, 0.95);
        assertSameResult(ref, act, "flat fallback + circular hue wrap");
        assert(act.found && act.bestX == 4 && act.bestY == 0);
    }

    // 2. 1x1 template & template equal to ROI (rankRows=1, rankCols=1).
    {
        const std::vector<uint8_t> hsv = {10, 200, 180};
        const std::vector<float> rank = {0.95f};
        const std::array<double, 3> target = {10.0, 200.0, 180.0};
        auto ref = referenceIntegralSearch(hsv.data(), 3, 1, 1, 1, 1, rank.data(), 1, 1, 1, target, 1, false, 0.9);
        auto act = findBestColorValidCandidate(hsv.data(), 3, 1, 1, 1, 1, rank.data(), 1, 1, 1, target, 1, false, 0.9);
        assertSameResult(ref, act, "1x1 == ROI");
        assert(act.found && act.bestX == 0 && act.bestY == 0);
    }

    // 3. Explicit -Inf rejected.
    {
        const std::vector<uint8_t> hsv(4 * 3, 100);
        const std::vector<float> ranks = {-std::numeric_limits<float>::infinity(), 0.95f};
        const std::array<double, 3> target = {100.0, 100.0, 100.0};
        auto ref = referenceIntegralSearch(hsv.data(), 12, 4, 1, 3, 1, ranks.data(), 2, 1, 2, target, 1, false, 0.9);
        auto act = findBestColorValidCandidate(hsv.data(), 12, 4, 1, 3, 1, ranks.data(), 2, 1, 2, target, 1, false, 0.9);
        assertSameResult(ref, act, "explicit -Inf");
        assert(act.found && act.bestX == 1);
    }

    // 4. Row-filler path writes into caller-owned distinct dst buffers and matches materialized HSV bit-for-bit.
    {
        const int w = 16, h = 12, tw = 4, th = 3;
        std::vector<uint8_t> hsv(w * h * 3, 0);
        for (size_t i = 0; i < hsv.size(); ++i) hsv[i] = static_cast<uint8_t>((i * 37) % 180);
        const int rw = w - tw + 1, rh = h - th + 1;
        std::vector<float> ranks(rw * rh, 0.96f);
        const std::array<double, 3> target = {90.0, 90.0, 90.0};
        auto direct = findBestColorValidCandidate(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 20, false, 0.9);
        auto viaFiller = smartautoclicker::findBestColorValidCandidateWithRowFiller(
                [&](int y, uint8_t* dst) {
                    const uint8_t* src = hsv.data() + static_cast<size_t>(y) * w * 3u;
                    for (size_t i = 0; i < static_cast<size_t>(w) * 3u; ++i) dst[i] = src[i];
                },
                w, h, tw, th, ranks.data(), rw, rh, rw, target, 20, false, 0.9);
        assertSameResult(direct, viaFiller, "row-filler parity");
    }

    // 5. Multi-row aliasing regression: wrong-color top strip (y=0) with higher rank, valid lower-row winner (y=6).
    {
        const int w = 10, h = 10, tw = 3, th = 3;
        const int rw = w - tw + 1, rh = h - th + 1; // 8x8 -> rankRows > 1
        std::vector<uint8_t> hsv(w * h * 3, 0);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const size_t i = (static_cast<size_t>(y) * w + x) * 3u;
                if (y >= 6 && y < 9 && x >= 4 && x < 7) {
                    // Valid lower-row green match.
                    hsv[i] = 60; hsv[i + 1] = 255; hsv[i + 2] = 255;
                } else {
                    // Distinctly wrong-color red top/surrounding strips.
                    hsv[i] = 0; hsv[i + 1] = 255; hsv[i + 2] = 255;
                }
            }
        }
        std::vector<float> ranks(rw * rh, 0.1f);
        ranks[0 * rw + 0] = 0.99f; // higher-rank wrong-color candidate at y=0
        ranks[6 * rw + 4] = 0.95f; // valid lower-row winner at y=6
        const std::array<double, 3> target = {60.0, 255.0, 255.0};

        auto ref = referenceIntegralSearch(hsv.data(), w * 3, w, h, tw, th, ranks.data(), rw, rh, rw, target, 5, false, 0.9);
        assert(ref.found && ref.bestX == 4 && ref.bestY == 6);

        auto viaFiller = smartautoclicker::findBestColorValidCandidateWithRowFiller(
                [&](int y, uint8_t* dst) {
                    const uint8_t* src = hsv.data() + static_cast<size_t>(y) * w * 3u;
                    for (size_t i = 0; i < static_cast<size_t>(w) * 3u; ++i) dst[i] = src[i];
                },
                w, h, tw, th, ranks.data(), rw, rh, rw, target, 5, false, 0.9);
        assertSameResult(ref, viaFiller, "multi-row aliasing regression");
        assert(viaFiller.found && viaFiller.bestX == 4 && viaFiller.bestY == 6);
    }
}

void benchmark_roi_vs_fullscreen_hsv() {
    // Compare full-screen RGBA->HSV conversion vs 1/10/50 100x100 ROI conversions on 1080x2400.
    const int w = 1080, h = 2400;
    const size_t fullBytes = static_cast<size_t>(w) * h * 3u;
    std::vector<uint8_t> rgba(static_cast<size_t>(w) * h * 4u, 128);
    std::vector<uint8_t> fullHsv(fullBytes, 0);
    std::vector<uint8_t> roiHsv(100u * 100u * 3u, 0);

    auto convertPixel = [](const uint8_t* in, uint8_t* out) {
        // Lightweight pointwise stand-in to measure memory-bandwidth/cache ratio on host (no system OpenCV).
        out[0] = static_cast<uint8_t>((in[0] + in[1]) % 180);
        out[1] = in[1];
        out[2] = in[2];
    };

    const auto tFull0 = std::chrono::steady_clock::now();
    for (size_t p = 0; p < static_cast<size_t>(w) * h; ++p) convertPixel(&rgba[p * 4], &fullHsv[p * 3]);
    const auto tFull1 = std::chrono::steady_clock::now();
    const double fullMs = std::chrono::duration<double, std::milli>(tFull1 - tFull0).count();
    std::cout << "HSV_COST[full 1080x2400]: " << fullMs << "ms (" << (fullBytes * 2 / 1024) << " KiB peak rgb+hsv)\n";

    for (int rois : {1, 10, 50}) {
        const auto t0 = std::chrono::steady_clock::now();
        for (int r = 0; r < rois; ++r) {
            const int rx = (r * 17) % (w - 100);
            const int ry = (r * 41) % (h - 100);
            for (int y = 0; y < 100; ++y) {
                const size_t srcBase = (static_cast<size_t>(ry + y) * w + rx) * 4u;
                const size_t dstBase = static_cast<size_t>(y) * 100u * 3u;
                for (int x = 0; x < 100; ++x) convertPixel(&rgba[srcBase + x * 4], &roiHsv[dstBase + x * 3]);
            }
        }
        const auto t1 = std::chrono::steady_clock::now();
        const double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        std::cout << "HSV_COST[" << rois << " x 100x100 ROI]: " << ms << "ms (" << (roiHsv.size() * 2 / 1024)
                  << " KiB peak rgb+hsv)\n";
    }
}

} // namespace

int main() {
    test_more_than_64_wrong_color_candidates();
    test_overlapping_wrong_color_and_tie_breaking();
    test_non_contiguous_strides_and_boundaries();
    test_reviewer_edge_cases();
    benchmark_1080x2400("sparse", false);
    benchmark_1080x2400("dense", true);
    const char* runBenchEnv = std::getenv("MACRION_RUN_BENCHMARKS");
    if (runBenchEnv != nullptr && std::strcmp(runBenchEnv, "true") == 0) {
        benchmark_roi_vs_fullscreen_hsv();
    }
    std::cout << "hsv_window_search_tests: ALL PASSED\n";
    return 0;
}
