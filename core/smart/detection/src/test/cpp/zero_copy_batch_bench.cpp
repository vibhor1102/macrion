#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

namespace {

bool evalColorRoi(const cv::Mat& rgba, const cv::Rect& roi, const cv::Scalar& targetRgb, int threshold) {
    const cv::Scalar m = cv::mean(rgba(roi));
    const double diff = ((std::abs(m[0] - targetRgb[0]) +
                          std::abs(m[1] - targetRgb[1]) +
                          std::abs(m[2] - targetRgb[2])) / (3.0 * 255.0)) * 100.0;
    return diff <= static_cast<double>(threshold);
}

}  // namespace

int main() {
    constexpr int W = 1080, H = 2400, STRIDE = W * 4, kFrames = 100;
    cv::Mat grallocSrc(H, W, CV_8UC4, cv::Scalar(40, 120, 200, 255));
    cv::Mat bitmapCopy(H, W, CV_8UC4);

    // 10 realistic small-ROI Color conditions (100x100 each)
    struct Cond { cv::Rect roi; cv::Scalar target; int threshold; bool shouldDetect; };
    std::vector<Cond> conds;
    for (int i = 0; i < 10; ++i) {
        const int x = 40 + (i % 5) * 200;
        const int y = 200 + (i / 5) * 400;
        conds.push_back({cv::Rect(x, y, 100, 100), cv::Scalar(40, 120, 200), 10, true});
    }

    // Baseline: unconditional 10.37 MB copy into Bitmap + per-condition dispatch
    auto t0 = std::chrono::steady_clock::now();
    int basePass = 0;
    for (int f = 0; f < kFrames; ++f) {
        std::memcpy(bitmapCopy.data, grallocSrc.data, static_cast<size_t>(STRIDE) * H);
        bool allOk = true;
        for (const auto& c : conds) {
            const bool det = evalColorRoi(bitmapCopy, c.roi, c.target, c.threshold);
            if (det != c.shouldDetect) { allOk = false; break; }
        }
        if (allOk) ++basePass;
    }
    const double baseMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t0).count() / kFrames;

    // Experiment: zero-copy direct view (0 B copy) + single batched loop
    auto t1 = std::chrono::steady_clock::now();
    int expPass = 0;
    for (int f = 0; f < kFrames; ++f) {
        cv::Mat directView(H, W, CV_8UC4, grallocSrc.data, static_cast<size_t>(STRIDE));
        bool allOk = true;
        for (const auto& c : conds) {
            const bool det = evalColorRoi(directView, c.roi, c.target, c.threshold);
            if (det != c.shouldDetect) { allOk = false; break; }
        }
        if (allOk) ++expPass;
    }
    const double expMs = std::chrono::duration<double, std::milli>(
            std::chrono::steady_clock::now() - t1).count() / kFrames;

    assert(basePass == kFrames && expPass == kFrames);
    const double baseTrafficMB = (2.0 * STRIDE * H) / (1024.0 * 1024.0);
    const double expTrafficMB = (10.0 * 100 * 100 * 4) / (1024.0 * 1024.0);
    std::printf("1080x2400, 10x 100x100 Color ROIs (%d frames, parity=%d/%d):\n", kFrames, expPass, basePass);
    std::printf("  Baseline (copy + loop):  %.3f ms/frame | %.2f MiB read+write traffic\n", baseMs, baseTrafficMB);
    std::printf("  Zero-copy direct view:   %.3f ms/frame | %.2f MiB ROI read traffic (%.1fx less traffic)\n",
                expMs, expTrafficMB, baseTrafficMB / expTrafficMB);
    std::printf("  Wall-clock speedup:      %.1fx\n", expMs > 0.0 ? baseMs / expMs : 0.0);
    return 0;
}
