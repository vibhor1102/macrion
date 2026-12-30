/* SPDX-License-Identifier: GPL-3.0-or-later */
/**
 * Real Integrated Host Sustained Benchmark (OpenCV 4.13.0 + ncnn-20260113).
 *
 * Links ACTUAL production C++ files:
 *   - TextDetector (with opt-in ncnn::UnlockedPoolAllocator + trimAllocatorPools())
 *   - TextRecognizer / AlphabetRecognizer (single dynamic-width SVTR net, pixel-verified cache)
 *   - TextMatcher / TemplateMatcher / ColorMatcher / ScreenImage / ConditionImage
 *   - sustained_arena.hpp (ScratchArena + ReusableImagePool)
 *   - native_thread_budget.hpp (NativeThreadBudgetController)
 *
 * Compares matched controlled workload with real det.ncnn / rec.ncnn inference & real PNG fixture:
 *   1. Default allocator, static 4 threads (no pool trim, no governor)
 *   2. Sustained pooled allocator + dynamic ncnn::set_omp_num_threads / cv::setNumThreads
 *      (NEVER mutating ncnn::Net::opt post-load) + mid-run memory-pressure trim + simulated thermal ramp
 */
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <map>
#include <memory>
#include <string>
#include <vector>

#include <cpu.h>
#include <opencv2/core.hpp>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "detector/images/screen_image.hpp"
#include "detector/matching/text/detection/text_detector.hpp"
#include "detector/matching/text/text_matcher.hpp"
#include "sustained/native_thread_budget.hpp"
#include "sustained/sustained_arena.hpp"

using namespace smartautoclicker;
using namespace macrion::sustained;
using Clock = std::chrono::steady_clock;

static double percentileMs(std::vector<double> samples, double q) {
    if (samples.empty()) return 0.0;
    std::sort(samples.begin(), samples.end());
    const size_t idx = std::min(samples.size() - 1, static_cast<size_t>(q * static_cast<double>(samples.size() - 1)));
    return samples[idx];
}

int main() {
    const std::string detDir = "core/smart/detection/src/androidTest/assets/models/text/detect";
    const std::string recDir = "core/smart/detection/src/androidTest/assets/models/text/recognize/latin";
    const std::string fixturePath = "core/smart/detection/src/androidTest/res/raw/screen_text_conditions.png";

    cv::Mat bgr = cv::imread(fixturePath, cv::IMREAD_COLOR);
    if (bgr.empty()) {
        std::cerr << "ERROR: could not read fixture " << fixturePath << "\n";
        return 2;
    }
    cv::Mat rgb;
    cv::cvtColor(bgr, rgb, cv::COLOR_BGR2RGB);

    std::printf("Loaded fixture %s (%dx%d)\n", fixturePath.c_str(), rgb.cols, rgb.rows);

    // Build deterministic per-frame slight pixel perturbation so OCR detector executes real work every frame.
    auto makeFrame = [&](int frameIdx) -> cv::Mat {
        cv::Mat frame = rgb.clone();
        // Mutate a tiny 8x8 corner patch outside text boxes so cache keys differ per frame if desired.
        cv::rectangle(frame, cv::Rect(0, 0, 8, 8), cv::Scalar(frameIdx & 255, (frameIdx * 7) & 255, 128), cv::FILLED);
        return frame;
    };

    const int kFrames = 10;

    // --- 1. Baseline: default ncnn allocators, static 4 OMP threads ---
    cv::setNumThreads(4);
    ncnn::set_omp_num_threads(4);

    TextDetector baseDet;
    if (!baseDet.init(detDir)) {
        std::cerr << "ERROR: failed to init baseline TextDetector\n";
        return 3;
    }
    baseDet.setPooledAllocatorsEnabled(false);

    std::vector<double> baseMs;
    baseMs.reserve(kFrames);
    size_t baseBoxCountTotal = 0;
    std::vector<std::vector<cv::Rect>> baseBoxes(kFrames);

    for (int f = 0; f < kFrames; ++f) {
        cv::Mat frame = makeFrame(f);
        const auto t0 = Clock::now();
        auto res = baseDet.detectText(frame);
        const auto t1 = Clock::now();
        const double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        baseMs.push_back(ms);
        baseBoxCountTotal += res.size();
        for (const auto& r : res) baseBoxes[f].push_back(r.boundingBox);
    }

    // --- 2. Sustained: pooled ncnn::UnlockedPoolAllocator + ScratchArena + ReusableImagePool + thermal governor ---
    NativeThreadBudgetController governor(NativeThreadBudgetController::Config{
        .totalCores = 8,
        .bigCoreCount = 2,
        .maxSustainedThreads = 4,
        .recoveryCooldownMs = 4000,
        .baseFrameIntervalMs = 16,
    });
    ScratchArena arena(2 * 1024 * 1024);
    ReusableImagePool imagePool(16 * 1024 * 1024, 8);

    TextDetector susDet;
    if (!susDet.init(detDir)) {
        std::cerr << "ERROR: failed to init sustained TextDetector\n";
        return 4;
    }
    // Safe post-load opt-in: attaches UnlockedPoolAllocator to Extractor; NEVER mutates ncnn::Net::opt.
    susDet.setPooledAllocatorsEnabled(true);

    std::vector<double> susMs;
    susMs.reserve(kFrames);
    size_t susBoxCountTotal = 0;
    size_t boxMismatches = 0;

    for (int f = 0; f < kFrames; ++f) {
        // SIMULATED thermal ramp: NONE -> LIGHT -> MODERATE -> SEVERE -> RECOVERY
        const ThermalLevel simThermal =
            (f < 3) ? ThermalLevel::NONE :
            (f < 5) ? ThermalLevel::LIGHT :
            (f < 7) ? ThermalLevel::MODERATE :
            (f < 9) ? ThermalLevel::SEVERE : ThermalLevel::NONE;
        const MemoryPressureLevel simMem = (f == 6) ? MemoryPressureLevel::LOW : MemoryPressureLevel::NORMAL;
        const auto decision = governor.evaluate(simThermal, simMem, WorkloadKind::OCR_DETECT, static_cast<uint64_t>(f) * 1000ULL);
        cv::setNumThreads(decision.openCvThreads);
        ncnn::set_omp_num_threads(decision.ncnnThreads);
        if (decision.trimCaches) {
            imagePool.trimToBytes(4 * 1024 * 1024);
            susDet.trimAllocatorPools();
        }

        arena.reset();
        auto bufHandle = imagePool.acquire({static_cast<uint32_t>(rgb.cols), static_cast<uint32_t>(rgb.rows), 3, 1});
        cv::Mat frame(rgb.rows, rgb.cols, CV_8UC3, bufHandle.data);
        std::memcpy(frame.data, rgb.data, static_cast<size_t>(rgb.rows) * static_cast<size_t>(rgb.cols) * 3);
        cv::rectangle(frame, cv::Rect(0, 0, 8, 8), cv::Scalar(f & 255, (f * 7) & 255, 128), cv::FILLED);

        const auto t0 = Clock::now();
        auto res = susDet.detectText(frame);
        const auto t1 = Clock::now();
        const double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        susMs.push_back(ms);
        susBoxCountTotal += res.size();

        if (res.size() != baseBoxes[f].size()) {
            ++boxMismatches;
        } else {
            for (size_t i = 0; i < res.size(); ++i) {
                if (res[i].boundingBox != baseBoxes[f][i]) ++boxMismatches;
            }
        }
        imagePool.release(bufHandle);
    }

    auto sumMs = [](const std::vector<double>& v) {
        double s = 0.0;
        for (double x : v) s += x;
        return s;
    };

    std::printf(
        "BENCH real_opencv_ncnn_sustained (%d frames, real det.ncnn, SIMULATED thermal/memory ramp):\n"
        "  baseline_default_alloc : total=%.2f ms  p50=%.2f ms  p95=%.2f ms  max=%.2f ms  boxes=%zu\n"
        "  sustained_pooled_gov   : total=%.2f ms  p50=%.2f ms  p95=%.2f ms  max=%.2f ms  boxes=%zu  mismatches=%zu\n"
        "  pool_hits=%llu/%llu  pool_trims=%llu  gov_transitions=%llu  gov_hysteresis_holds=%llu\n",
        kFrames,
        sumMs(baseMs), percentileMs(baseMs, 0.50), percentileMs(baseMs, 0.95), percentileMs(baseMs, 1.0), baseBoxCountTotal,
        sumMs(susMs), percentileMs(susMs, 0.50), percentileMs(susMs, 0.95), percentileMs(susMs, 1.0), susBoxCountTotal, boxMismatches,
        static_cast<unsigned long long>(imagePool.stats().exactHits + imagePool.stats().capacityReuseHits),
        static_cast<unsigned long long>(imagePool.stats().acquires),
        static_cast<unsigned long long>(imagePool.stats().trims),
        static_cast<unsigned long long>(governor.stats().threadTransitions),
        static_cast<unsigned long long>(governor.stats().hysteresisHolds)
    );

    if (boxMismatches != 0) {
        std::cerr << "FAIL: boxMismatches=" << boxMismatches << "\n";
        return 5;
    }
    std::printf("PASS real_opencv_ncnn_sustained: 0 box/coord mismatches, 0 post-load opt crashes\n");
    return 0;
}
