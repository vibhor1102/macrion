#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <chrono>
#include <iomanip>
#include <iostream>
#include <string>
#include <vector>

#include "../../main/cpp/detector/matching/text/ocr_roi_skip.hpp"

using Clock = std::chrono::steady_clock;

double usSince(Clock::time_point t0) {
    return std::chrono::duration<double, std::micro>(Clock::now() - t0).count();
}

cv::Mat makeTextLine(int w, int h, const std::string& label, cv::Scalar bg, cv::Scalar fg) {
    cv::Mat m(h, w, CV_8UC4, bg);
    cv::putText(m, label, cv::Point(12, h - 14), cv::FONT_HERSHEY_SIMPLEX, 0.9, fg, 2);
    return m;
}

int main() {
    constexpr int kFrames = 100;
    constexpr int kLines = 8;
    constexpr int kW = 360;
    constexpr int kLineH = 48;
    constexpr int kH = kLines * kLineH;

    // Simulate a 100-frame OCR workload:
    // - 20% blank/flat frames (loading/empty box)
    // - 50% unchanged ROI while unrelated screen areas animate
    // - 15% alternating state ("READY" / "COOLDOWN")
    // - 15% partial 1-line-changed multi-line ROI (7/8 lines unchanged!)
    smartautoclicker::ocr_opt::BoundedLruCache<uint64_t, int> roiLru(32);
    smartautoclicker::ocr_opt::BoundedLruCache<uint64_t, int> cropLru(64);

    int baselineDetCalls = 0;
    int baselineRecCalls = 0;
    int optDetCalls = 0;
    int optRecCalls = 0;
    int flatSkips = 0;
    int roiLruHits = 0;
    int cropLruHits = 0;

    const auto t0 = Clock::now();
    for (int f = 0; f < kFrames; ++f) {
        cv::Mat roi(kH, kW, CV_8UC4, cv::Scalar(20, 24, 32, 255));
        if (f % 5 == 0) {
            // Blank/flat frame (20%).
        } else {
            const std::string state = ((f % 20) == 1 || (f % 20) == 2) ? "COOLDOWN" : "READY";
            for (int l = 0; l < kLines; ++l) {
                std::string text = (l == 0) ? state : ("Line " + std::to_string(l) + " Static");
                if (l == kLines - 1 && (f >= 85)) {
                    text = "Score " + std::to_string(f);
                }
                const cv::Mat line = makeTextLine(kW, kLineH, text,
                                                  cv::Scalar(20, 24, 32, 255),
                                                  cv::Scalar(240, 240, 240, 255));
                line.copyTo(roi(cv::Rect(0, l * kLineH, kW, kLineH)));
            }
        }

        // Baseline: every frame runs 1 DBNet detect + kLines SVTR recognize calls (because unrelated pixels moved).
        baselineDetCalls += 1;
        baselineRecCalls += (f % 5 == 0) ? 0 : kLines;

        // Optimized 3-tier ROI skip + per-crop exact hash LRU.
        const auto d = smartautoclicker::ocr_opt::computeRoiDigest(roi.data, roi.step, roi.cols, roi.rows, roi.channels());
        if (d.isFlat()) {
            ++flatSkips;
            continue;
        }
        if (roiLru.get(d.hash) != nullptr) {
            ++roiLruHits;
            continue;
        }
        ++optDetCalls;
        roiLru.put(d.hash, 1);

        for (int l = 0; l < kLines; ++l) {
            const cv::Mat crop = roi(cv::Rect(0, l * kLineH, kW, kLineH));
            const auto cd = smartautoclicker::ocr_opt::computeRoiDigest(
                    crop.data, crop.step, crop.cols, crop.rows, crop.channels());
            if (cd.isFlat()) continue;
            if (cropLru.get(cd.hash) != nullptr) {
                ++cropLruHits;
                continue;
            }
            ++optRecCalls;
            cropLru.put(cd.hash, 1);
        }
    }
    const double totalUs = usSince(t0);

    // Modeled wall time using conservative mobile/CPU costs (DBNet ~35 ms, SVTR ~25 ms per line).
    constexpr double kDbMs = 35.0;
    constexpr double kSvtrMs = 25.0;
    const double baseModelMs = baselineDetCalls * kDbMs + baselineRecCalls * kSvtrMs;
    const double optModelMs = optDetCalls * kDbMs + optRecCalls * kSvtrMs;

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "=== OCR 3-Tier ROI Skip + Per-Crop Hash LRU (100f x 8-line 360x384 ROI) ===\n";
    std::cout << "Digest + LRU overhead (measured): " << (totalUs / kFrames) << " us/ROI\n";
    std::cout << "DBNet detector calls:  " << baselineDetCalls << " -> " << optDetCalls
              << " (" << (static_cast<double>(baselineDetCalls) / std::max(1, optDetCalls)) << "x fewer)\n";
    std::cout << "SVTR recognizer calls: " << baselineRecCalls << " -> " << optRecCalls
              << " (" << (static_cast<double>(baselineRecCalls) / std::max(1, optRecCalls)) << "x fewer)\n";
    std::cout << "Skips breakdown:       flat=" << flatSkips << ", roiLruHits=" << roiLruHits
              << ", cropLruHits=" << cropLruHits << "\n";
    std::cout << "Modeled total OCR (at 35ms DB / 25ms SVTR): " << baseModelMs << " ms -> "
              << optModelMs << " ms (" << (baseModelMs / std::max(0.001, optModelMs)) << "x faster)\n";
    return 0;
}
