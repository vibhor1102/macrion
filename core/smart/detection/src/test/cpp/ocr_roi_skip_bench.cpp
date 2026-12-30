#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "../../main/cpp/detector/matching/text/ocr_roi_skip_cache.hpp"

using smartautoclicker::exp::BoundedOcrRoiCache;
using smartautoclicker::exp::OcrRoiCacheKey;
using smartautoclicker::exp::computeRoiSignatureRgba;

namespace {

void testSensitivityAndLru() {
    constexpr int W = 200, H = 60, STRIDE = W * 4;
    std::vector<uint8_t> roi(static_cast<size_t>(H) * STRIDE, 20);
    const auto flat = computeRoiSignatureRgba(roi.data(), W, H, STRIDE);
    assert(flat.maxChannelSpread == 0);

    // Single subtle 1px glyph stroke must change hash and spread (never false-skipped at threshold 4)
    roi[static_cast<size_t>(30) * STRIDE + static_cast<size_t>(100) * 4 + 0] = 28;
    const auto onePx = computeRoiSignatureRgba(roi.data(), W, H, STRIDE);
    assert(onePx.hash != flat.hash);
    assert(onePx.maxChannelSpread == 8);

    BoundedOcrRoiCache<std::string> cache(2);
    OcrRoiCacheKey k1{0, 0, W, H, "LATIN", 111};
    OcrRoiCacheKey k2{0, 0, W, H, "LATIN", 222};
    OcrRoiCacheKey k3{0, 0, W, H, "LATIN", 333};
    cache.put(k1, "one");
    cache.put(k2, "two");
    assert(*cache.get(k1) == "one");  // promotes k1
    cache.put(k3, "three");           // evicts k2
    assert(cache.get(k2) == nullptr);
    assert(*cache.get(k1) == "one");
    assert(*cache.get(k3) == "three");
    std::puts("testSensitivityAndLru: PASS");
}

void benchWorkload(const char* label, int w, int h, int staticPct, int blankPct) {
    constexpr int kFrames = 1000;
    constexpr uint8_t kFlatThreshold = 4;
    const size_t stride = static_cast<size_t>(w) * 4;
    std::vector<uint8_t> roi(static_cast<size_t>(h) * stride, 24);
    roi[static_cast<size_t>(h / 2) * stride + static_cast<size_t>(w / 2) * 4 + 0] = 180;

    BoundedOcrRoiCache<int> cache(32);
    int tier1Hits = 0, tier3Skips = 0, fullRuns = 0;

    auto t0 = std::chrono::steady_clock::now();
    for (int f = 0; f < kFrames; ++f) {
        const int bucket = f % 100;
        if (bucket < blankPct) {
            std::fill(roi.begin(), roi.end(), static_cast<uint8_t>(20 + (f % 3)));
        } else {
            roi[static_cast<size_t>(h / 2) * stride + static_cast<size_t>(w / 2) * 4 + 0] =
                    (bucket < blankPct + staticPct)
                            ? static_cast<uint8_t>(180)
                            : static_cast<uint8_t>(40 + (f % 200));
        }

        const auto sig = computeRoiSignatureRgba(roi.data(), w, h, stride);
        if (sig.maxChannelSpread < kFlatThreshold) {
            ++tier3Skips;
            continue;
        }
        OcrRoiCacheKey key{10, 20, w, h, "LATIN", sig.hash};
        if (cache.get(key) != nullptr) {
            ++tier1Hits;
        } else {
            cache.put(std::move(key), f);
            ++fullRuns;
        }
    }
    const double totalMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t0).count();
    const double perRoiUs = totalMs * 1000.0 / kFrames;
    // Illustrative modeled PP-OCR latency (40 ms/ROI); replace with on-device ncnn timings.
    const double modeledBaseMs = kFrames * 40.0;
    const double modeledNewMs = totalMs + fullRuns * 40.0;

    std::printf(
            "%-22s | %dx%d | sig+LRU=%6.2f us/ROI | T1=%3d T3=%3d OCR=%3d | modeled(40ms)=%.1fx\n",
            label, w, h, perRoiUs, tier1Hits, tier3Skips, fullRuns,
            modeledBaseMs / modeledNewMs);
}

}  // namespace

int main() {
    testSensitivityAndLru();
    benchWorkload("90% static, 5% blank", 200, 60, 90, 5);
    benchWorkload("95% static, 0% blank", 200, 60, 95, 0);
    benchWorkload("80% static, 10% blank", 480, 120, 80, 10);
    benchWorkload("0% static, 100% blank", 480, 120, 0, 100);
    return 0;
}
