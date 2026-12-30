/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>

#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <malloc.h>
#include <memory>
#include <string>
#include <vector>

#include "detector/images/condition_image.hpp"
#include "detector/images/prepared_template_cache.hpp"
#include "detector/images/screen_image.hpp"
#include "detector/matching/template/template_matcher.hpp"
#include "logs/log.h"

void logMessage(int /*priority*/, const char* /*tag*/, const char* /*fmt*/, ...) {}

using namespace smartautoclicker;

namespace {

constexpr int kTemplateCount = 40;
constexpr int kScreenW = 630;
constexpr int kScreenH = 1400;
constexpr int kWarmFrames = 3;

struct ProcMem {
    long vmHwmKb = 0;
    long vmRssKb = 0;
    long pssKb = 0;
};

ProcMem readProcMem() {
    ProcMem m;
    {
        std::ifstream status("/proc/self/status");
        std::string line;
        while (std::getline(status, line)) {
            if (line.rfind("VmHWM:", 0) == 0) {
                m.vmHwmKb = std::strtol(line.c_str() + 6, nullptr, 10);
            } else if (line.rfind("VmRSS:", 0) == 0) {
                m.vmRssKb = std::strtol(line.c_str() + 6, nullptr, 10);
            }
        }
    }
    {
        std::ifstream smaps("/proc/self/smaps_rollup");
        std::string line;
        while (std::getline(smaps, line)) {
            if (line.rfind("Pss:", 0) == 0) {
                m.pssKb = std::strtol(line.c_str() + 4, nullptr, 10);
            }
        }
    }
    return m;
}

int calculateInSampleSize(int srcW, int srcH, int targetW, int targetH) {
    if (srcW <= 0 || srcH <= 0 || targetW <= 0 || targetH <= 0) return 1;
    int sample = 1;
    if (srcH > targetH || srcW > targetW) {
        int halfH = srcH / 2;
        int halfW = srcW / 2;
        while (halfH / sample >= targetH && halfW / sample >= targetW) {
            sample *= 2;
        }
    }
    return sample;
}

cv::Mat makeTexturedRgba(int w, int h, int seed) {
    cv::Mat m(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        auto* row = m.ptr<cv::Vec4b>(y);
        for (int x = 0; x < w; ++x) {
            row[x] = cv::Vec4b(
                    static_cast<uint8_t>((x * 7 + y * 3 + seed * 31) & 0xFF),
                    static_cast<uint8_t>((x * 5 ^ y * 11 ^ (seed * 17)) & 0xFF),
                    static_cast<uint8_t>((x + y * 13 + seed * 23) & 0xFF),
                    255);
        }
    }
    return m;
}

cv::Mat makeUniformRgba(int w, int h, int seed) {
    const cv::Vec4b px(
            static_cast<uint8_t>((seed * 37 + 40) & 0xFF),
            static_cast<uint8_t>((seed * 53 + 80) & 0xFF),
            static_cast<uint8_t>((seed * 71 + 120) & 0xFF),
            255);
    return cv::Mat(h, w, CV_8UC4, cv::Scalar(px[0], px[1], px[2], px[3]));
}

// Distinct RGBA pixels that intentionally share the same OpenCV grayscale luma (approx 100).
cv::Mat makeSameLumaNonUniformRgba(int w, int h) {
    cv::Mat m(h, w, CV_8UC4);
    for (int y = 0; y < h; ++y) {
        auto* row = m.ptr<cv::Vec4b>(y);
        for (int x = 0; x < w; ++x) {
            if ((x + y) % 2 == 0) {
                row[x] = cv::Vec4b(100, 100, 100, 255);
            } else {
                // Verify grayscale matches (100,100,100) using cv::cvtColor below in test.
                row[x] = cv::Vec4b(128, 92, 100, 255);
            }
        }
    }
    // Force every pixel to exact identical luma via OpenCV adjustment.
    cv::Mat gray;
    cv::cvtColor(m, gray, cv::COLOR_RGBA2GRAY);
    const uint8_t targetLuma = gray.at<uint8_t>(0, 0);
    for (int y = 0; y < h; ++y) {
        auto* row = m.ptr<cv::Vec4b>(y);
        for (int x = 0; x < w; ++x) {
            if ((x + y) % 2 == 0) {
                row[x] = cv::Vec4b(targetLuma, targetLuma, targetLuma, 255);
            } else {
                // Search nearby R/G keeping same gray value.
                for (int r = targetLuma; r <= 255; ++r) {
                    bool found = false;
                    for (int g = targetLuma; g >= 0; --g) {
                        cv::Mat p(1, 1, CV_8UC4, cv::Scalar(r, g, targetLuma, 255));
                        cv::Mat pg;
                        cv::cvtColor(p, pg, cv::COLOR_RGBA2GRAY);
                        if (pg.at<uint8_t>(0, 0) == targetLuma && (r != targetLuma || g != targetLuma)) {
                            row[x] = cv::Vec4b(static_cast<uint8_t>(r), static_cast<uint8_t>(g), targetLuma, 255);
                            found = true;
                            break;
                        }
                    }
                    if (found) break;
                }
            }
        }
    }
    return m;
}

cv::Mat makeScreenWithEmbed(const cv::Mat& embed, int posX, int posY, int seed) {
    cv::Mat screen = makeTexturedRgba(kScreenW, kScreenH, seed + 1000);
    if (!embed.empty() && posX >= 0 && posY >= 0 &&
        posX + embed.cols <= kScreenW && posY + embed.rows <= kScreenH) {
        embed.copyTo(screen(cv::Rect(posX, posY, embed.cols, embed.rows)));
    }
    return screen;
}

cv::Mat makeTemplateForWorkload(const std::string& workload, int idx, int srcW, int srcH) {
    if (workload == "nonflat") return makeTexturedRgba(srcW, srcH, idx);
    if (workload == "flat") return makeUniformRgba(srcW, srcH, idx);
    if (workload == "mixed") {
        // 32 non-flat + 8 uniform flat
        return (idx % 5 == 0) ? makeUniformRgba(srcW, srcH, idx) : makeTexturedRgba(srcW, srcH, idx);
    }
    std::cerr << "Unknown workload: " << workload << "\n";
    std::exit(2);
}

void assertHsvMeanClose(const cv::Scalar& a, const cv::Scalar& b, const char* label) {
    for (int c = 0; c < 3; ++c) {
        const double diff = std::abs(a[c] - b[c]);
        if (diff > 1e-9) {
            std::cerr << "HSV mean mismatch (" << label << ") ch=" << c
                      << " baseline=" << a[c] << " compact=" << b[c] << " diff=" << diff << "\n";
            std::exit(1);
        }
    }
}

void runCorrectnessTests() {
    ScreenImage screen;
    TemplateMatcher matcher;
    ConditionImage condBase;
    ConditionImage condCompact;

    // 1. Non-flat textured template parity (exact size & resized).
    for (const auto& dims : std::vector<std::pair<int, int>>{{400, 400}, {400, 233}, {100, 100}}) {
        const int srcW = dims.first;
        const int targetW = dims.second;
        cv::Mat tpl = makeTexturedRgba(srcW, srcW, 42);
        cv::Mat resized;
        if (srcW != targetW) {
            cv::resize(tpl, resized, cv::Size(targetW, targetW), 0, 0, cv::INTER_AREA);
        } else {
            resized = tpl;
        }
        cv::Mat screenMat = makeScreenWithEmbed(resized, 100, 200, 1);
        screen.processNewData(std::make_unique<cv::Mat>(screenMat), "test");

        auto pBase = ConditionImage::prepareFromMat(tpl, targetW, targetW);
        auto pCompact = ConditionImage::prepareFromMatCompact(tpl, targetW, targetW);
        assert(!pCompact.uniformRgba);
        assert(!pCompact.flatTemplate);
        assert(pCompact.colorMat.empty());
        assert(pCompact.byteSize == static_cast<size_t>(targetW) * targetW + sizeof(PreparedConditionData));
        assertHsvMeanClose(pBase.hsvMean, pCompact.hsvMean, "nonflat");

        condBase.loadPrepared(pBase);
        matcher.reset();
        matcher.matchTemplate(screen, condBase, cv::Rect(0, 0, kScreenW, kScreenH), 10);
        const bool bDet = matcher.getMatchingResults()->isDetected();
        const cv::Rect bArea = matcher.getMatchingResults()->getResultArea();
        const double bConf = matcher.getMatchingResults()->getResultConfidence();

        condCompact.loadPrepared(pCompact);
        matcher.reset();
        matcher.matchTemplate(screen, condCompact, cv::Rect(0, 0, kScreenW, kScreenH), 10);
        const bool cDet = matcher.getMatchingResults()->isDetected();
        const cv::Rect cArea = matcher.getMatchingResults()->getResultArea();
        const double cConf = matcher.getMatchingResults()->getResultConfidence();

        assert(bDet && cDet);
        assert(bArea == cArea);
        assert(std::abs(bConf - cConf) < 1e-6);
    }

    // 2. Non-contiguous (strided) input buffer parity.
    {
        cv::Mat parent = makeTexturedRgba(200, 200, 77);
        cv::Mat sub = parent(cv::Rect(10, 15, 100, 80)); // non-contiguous stride
        assert(!sub.isContinuous());
        auto pBase = ConditionImage::prepareFromMat(sub, 100, 80);
        auto pCompact = ConditionImage::prepareFromMatCompact(sub, 100, 80);
        assertHsvMeanClose(pBase.hsvMean, pCompact.hsvMean, "strided");
        assert(pCompact.byteSize == static_cast<size_t>(100) * 80 + sizeof(PreparedConditionData));
    }

    // 3. Uniform-RGBA flat template parity (hit & miss & alpha mismatch).
    {
        cv::Mat tpl = makeUniformRgba(120, 120, 5);
        cv::Mat screenHit = makeScreenWithEmbed(tpl, 50, 90, 2);
        cv::Mat screenMiss = makeScreenWithEmbed(cv::Mat(), 0, 0, 9);

        auto pBase = ConditionImage::prepareFromMat(tpl, 120, 120);
        auto pCompact = ConditionImage::prepareFromMatCompact(tpl, 120, 120);
        assert(pCompact.flatTemplate);
        assert(pCompact.uniformRgba);
        assert(pCompact.grayMat.empty());
        assert(pCompact.colorMat.empty());
        assert(pCompact.byteSize == sizeof(PreparedConditionData));
        assertHsvMeanClose(pBase.hsvMean, pCompact.hsvMean, "uniform_flat");

        // Hit check
        screen.processNewData(std::make_unique<cv::Mat>(screenHit), "test");
        condBase.loadPrepared(pBase);
        matcher.reset();
        matcher.matchTemplate(screen, condBase, cv::Rect(0, 0, kScreenW, kScreenH), 10);
        const bool bHit = matcher.getMatchingResults()->isDetected();
        const cv::Rect bArea = matcher.getMatchingResults()->getResultArea();

        condCompact.loadPrepared(pCompact);
        matcher.reset();
        matcher.matchTemplate(screen, condCompact, cv::Rect(0, 0, kScreenW, kScreenH), 10);
        const bool cHit = matcher.getMatchingResults()->isDetected();
        const cv::Rect cArea = matcher.getMatchingResults()->getResultArea();
        assert(bHit && cHit);
        assert(bArea == cArea);

        // Miss check
        screen.processNewData(std::make_unique<cv::Mat>(screenMiss), "test");
        condBase.loadPrepared(pBase);
        matcher.reset();
        matcher.matchTemplate(screen, condBase, cv::Rect(0, 0, kScreenW, kScreenH), 5);
        const bool bMiss = matcher.getMatchingResults()->isDetected();
        condCompact.loadPrepared(pCompact);
        matcher.reset();
        matcher.matchTemplate(screen, condCompact, cv::Rect(0, 0, kScreenW, kScreenH), 5);
        const bool cMiss = matcher.getMatchingResults()->isDetected();
        assert(bMiss == cMiss);

        // Alpha-mismatch check: same RGB with different alpha (128 vs 255).
        cv::Mat alphaScreen = makeScreenWithEmbed(cv::Mat(), 0, 0, 9);
        cv::Mat diffAlpha = tpl.clone();
        for (int y = 0; y < diffAlpha.rows; ++y) {
            auto* row = diffAlpha.ptr<cv::Vec4b>(y);
            for (int x = 0; x < diffAlpha.cols; ++x) row[x][3] = 128;
        }
        diffAlpha.copyTo(alphaScreen(cv::Rect(40, 40, diffAlpha.cols, diffAlpha.rows)));
        screen.processNewData(std::make_unique<cv::Mat>(alphaScreen), "test");
        condBase.loadPrepared(pBase);
        matcher.reset();
        matcher.matchTemplate(screen, condBase, cv::Rect(0, 0, kScreenW, kScreenH), 1);
        const bool bAlpha = matcher.getMatchingResults()->isDetected();
        const cv::Rect bAlphaArea = matcher.getMatchingResults()->getResultArea();
        condCompact.loadPrepared(pCompact);
        matcher.reset();
        matcher.matchTemplate(screen, condCompact, cv::Rect(0, 0, kScreenW, kScreenH), 1);
        const bool cAlpha = matcher.getMatchingResults()->isDetected();
        const cv::Rect cAlphaArea = matcher.getMatchingResults()->getResultArea();
        assert(bAlpha == cAlpha);
        assert(bAlphaArea == cAlphaArea);
    }

    // 4. Adversarial: same-luma non-uniform RGBA must NOT be collapsed to uniformRgba and must match OpenCV.
    {
        cv::Mat adv = makeSameLumaNonUniformRgba(64, 64);
        cv::Mat advGray;
        cv::cvtColor(adv, advGray, cv::COLOR_RGBA2GRAY);
        cv::Scalar mean, dev;
        cv::meanStdDev(advGray, mean, dev);
        assert(dev[0] == 0.0); // confirms grayscale really is flat

        auto pBase = ConditionImage::prepareFromMat(adv, 64, 64);
        auto pCompact = ConditionImage::prepareFromMatCompact(adv, 64, 64);
        assert(pCompact.flatTemplate);
        assert(!pCompact.uniformRgba);
        assert(!pCompact.colorMat.empty());
        assertHsvMeanClose(pBase.hsvMean, pCompact.hsvMean, "same_luma_nonuniform");

        cv::Mat advScreen = makeScreenWithEmbed(adv, 120, 160, 7);
        screen.processNewData(std::make_unique<cv::Mat>(advScreen), "test");
        condBase.loadPrepared(pBase);
        matcher.reset();
        matcher.matchTemplate(screen, condBase, cv::Rect(0, 0, kScreenW, kScreenH), 10);
        const bool bAdvDet = matcher.getMatchingResults()->isDetected();
        const cv::Rect bAdvArea = matcher.getMatchingResults()->getResultArea();
        const double bAdvConf = matcher.getMatchingResults()->getResultConfidence();

        condCompact.loadPrepared(pCompact);
        matcher.reset();
        matcher.matchTemplate(screen, condCompact, cv::Rect(0, 0, kScreenW, kScreenH), 10);
        const bool cAdvDet = matcher.getMatchingResults()->isDetected();
        const cv::Rect cAdvArea = matcher.getMatchingResults()->getResultArea();
        const double cAdvConf = matcher.getMatchingResults()->getResultConfidence();
        assert(bAdvDet && cAdvDet);
        assert(bAdvArea == cAdvArea);
        assert(std::abs(bAdvConf - cAdvConf) < 1e-6);
    }

    // 5. Cache semantics: miss, LRU eviction, MRU promotion, oversized reject, replace, remove, clear, failure/retry.
    {
        PreparedTemplateLru<PreparedConditionData> cache(0);
        auto tiny = ConditionImage::prepareFromMatCompact(makeTexturedRgba(16, 16, 1), 16, 16);
        assert(!cache.put("a", tiny, tiny.byteSize));
        assert(cache.size() == 0);

        // Oversized reject does not evict existing.
        const size_t entrySize = tiny.byteSize;
        cache.setMaxBytes(entrySize * 2);
        assert(cache.put("a", tiny, entrySize));
        assert(cache.put("b", tiny, entrySize));
        assert(!cache.put("huge", tiny, entrySize * 3));
        assert(cache.size() == 2);
        assert(cache.currentBytes() == entrySize * 2);

        // Access "a" -> MRU; inserting "c" evicts "b".
        assert(cache.get("a") != nullptr);
        assert(cache.put("c", tiny, entrySize));
        assert(cache.get("b") == nullptr);
        assert(cache.evictionCount() == 1);

        // Replacement updates byte accounting.
        auto uniform = ConditionImage::prepareFromMatCompact(makeUniformRgba(16, 16, 1), 16, 16);
        assert(cache.put("a", uniform, uniform.byteSize));
        assert(cache.currentBytes() == uniform.byteSize + entrySize);

        // Explicit removal frees bytes.
        assert(cache.remove("c"));
        assert(!cache.remove("does_not_exist"));
        assert(cache.currentBytes() == uniform.byteSize);
        assert(cache.size() == 1);

        // Lifecycle clear.
        cache.clear();
        assert(cache.size() == 0);
        assert(cache.currentBytes() == 0);

        // Empty/invalid prepare fails safely.
        auto bad = ConditionImage::prepareFromMatCompact(cv::Mat(), 10, 10);
        assert(!bad.uniformRgba && bad.grayMat.empty() && bad.byteSize == 0);
        auto badDim = ConditionImage::prepareFromMatCompact(makeTexturedRgba(16, 16, 1), 0, 10);
        assert(!badDim.uniformRgba && badDim.grayMat.empty() && badDim.byteSize == 0);
    }

    // 6. ConditionImage::reset() releases ref-counted Mat headers cleanly.
    {
        auto p = ConditionImage::prepareFromMatCompact(makeTexturedRgba(64, 64, 3), 64, 64);
        condCompact.loadPrepared(p);
        assert(!condCompact.getEffectiveRoi().empty());
        condCompact.reset();
        assert(!condCompact.hasPreparedMetadata());
        assert(condCompact.getEffectiveRoi().empty());
    }

    std::cout << "correctness: ALL PASSED (OpenCV " << CV_VERSION << ")\n";
}

void runSingleModeBenchmark(
        const std::string& mode,
        const std::string& workload,
        int srcSize,
        int targetSize
) {
    const bool singleTier = (mode == "single_tier");
    const int sampleSize = calculateInSampleSize(srcSize, srcSize, targetSize, targetSize);
    const int decodedSize = (srcSize + sampleSize - 1) / sampleSize;

    // Fresh screen image.
    ScreenImage screen;
    screen.processNewData(std::make_unique<cv::Mat>(makeScreenWithEmbed(cv::Mat(), 0, 0, 123)), "bench");
    const cv::Rect fullRoi(0, 0, kScreenW, kScreenH);

    // Budget generous enough to hold all 40 templates so we compare steady-state residency honestly.
    const size_t cacheCap = 256ULL * 1024ULL * 1024ULL;
    PreparedTemplateLru<PreparedConditionData> nativeCache(cacheCap);
    // Simulates JVM BitmapLRUCache retaining decoded 4 B/px ARGB_8888 bitmaps in baseline two-tier mode.
    std::vector<cv::Mat> retainedJvmBitmaps;
    if (!singleTier) retainedJvmBitmaps.reserve(kTemplateCount);

    ConditionImage condImg;
    TemplateMatcher matcher;

    const auto mallBefore = mallinfo2();
    const auto tCold0 = std::chrono::steady_clock::now();
    size_t accountedJvmBytes = 0;
    size_t accountedNativeBytes = 0;

    for (int i = 0; i < kTemplateCount; ++i) {
        cv::Mat decoded = makeTemplateForWorkload(workload, i, decodedSize, decodedSize);
        const std::string key = "Condition_" + std::to_string(i) + ".png|" +
                std::to_string(srcSize) + "x" + std::to_string(srcSize) + "|" +
                std::to_string(targetSize) + "x" + std::to_string(targetSize);

        PreparedConditionData prepared = singleTier
                ? ConditionImage::prepareFromMatCompact(decoded, targetSize, targetSize)
                : ConditionImage::prepareFromMat(decoded, targetSize, targetSize);
        condImg.loadPrepared(prepared);
        const size_t entryBytes = prepared.byteSize;
        const bool inserted = nativeCache.put(key, std::move(prepared), entryBytes);
        if (!inserted) {
            std::cerr << "Failed to insert template key=" << key << "\n";
            std::exit(1);
        }
        matcher.reset();
        matcher.matchTemplate(screen, condImg, fullRoi, 10);
        if (singleTier) {
            condImg.reset();
            // Single-tier mode recycles the decoded JVM bitmap immediately after native preparation.
            decoded.release();
        } else {
            // Baseline two-tier mode retains the decoded 4 B/px ARGB bitmap in BitmapLRUCache.
            accountedJvmBytes += decoded.total() * decoded.elemSize();
            retainedJvmBitmaps.push_back(std::move(decoded));
        }
    }
    const auto tCold1 = std::chrono::steady_clock::now();
    accountedNativeBytes = nativeCache.currentBytes();

    const auto mallSteady = mallinfo2();
    const ProcMem steadyMem = readProcMem();

    // Warm passes over changing frames (100% native cache hits, zero re-decodes).
    const auto tWarm0 = std::chrono::steady_clock::now();
    for (int f = 0; f < kWarmFrames; ++f) {
        screen.processNewData(std::make_unique<cv::Mat>(makeScreenWithEmbed(cv::Mat(), 0, 0, 200 + f)), "bench");
        for (int i = 0; i < kTemplateCount; ++i) {
            const std::string key = "Condition_" + std::to_string(i) + ".png|" +
                    std::to_string(srcSize) + "x" + std::to_string(srcSize) + "|" +
                    std::to_string(targetSize) + "x" + std::to_string(targetSize);
            const PreparedConditionData* cached = nativeCache.get(key);
            if (!cached) {
                std::cerr << "Unexpected cache miss key=" << key << "\n";
                std::exit(1);
            }
            condImg.loadPrepared(*cached);
            matcher.reset();
            matcher.matchTemplate(screen, condImg, fullRoi, 10);
            if (singleTier) condImg.reset();
        }
    }
    const auto tWarm1 = std::chrono::steady_clock::now();

    const double coldMs = std::chrono::duration<double, std::milli>(tCold1 - tCold0).count();
    const double warmMsPerFrame = std::chrono::duration<double, std::milli>(tWarm1 - tWarm0).count() / kWarmFrames;
    const size_t heapDeltaBytes = (mallSteady.uordblks >= mallBefore.uordblks)
            ? static_cast<size_t>(mallSteady.uordblks - mallBefore.uordblks)
            : 0;
    const size_t totalAccountedBytes = accountedJvmBytes + accountedNativeBytes;

    std::cout << "RESULT"
              << " mode=" << mode
              << " workload=" << workload
              << " src=" << srcSize
              << " target=" << targetSize
              << " decoded=" << decodedSize
              << " count=" << kTemplateCount
              << " jvmBytes=" << accountedJvmBytes
              << " nativeBytes=" << accountedNativeBytes
              << " totalBytes=" << totalAccountedBytes
              << " heapDeltaBytes=" << heapDeltaBytes
              << " vmHwmKb=" << steadyMem.vmHwmKb
              << " vmRssKb=" << steadyMem.vmRssKb
              << " pssKb=" << steadyMem.pssKb
              << " coldMs=" << std::fixed << std::setprecision(2) << coldMs
              << " warmMs=" << std::fixed << std::setprecision(2) << warmMsPerFrame
              << " hits=" << nativeCache.hitCount()
              << " evictions=" << nativeCache.evictionCount()
              << "\n";

    nativeCache.clear();
    condImg.reset();
    retainedJvmBitmaps.clear();
}

} // namespace

int main(int argc, char** argv) {
    if (argc == 2 && std::string(argv[1]) == "--test") {
        runCorrectnessTests();
        return 0;
    }

    std::string mode, workload;
    int srcSize = 0, targetSize = 0;
    for (int i = 1; i + 1 < argc; i += 2) {
        const std::string flag = argv[i];
        if (flag == "--mode") mode = argv[i + 1];
        else if (flag == "--workload") workload = argv[i + 1];
        else if (flag == "--size") srcSize = std::atoi(argv[i + 1]);
        else if (flag == "--target") targetSize = std::atoi(argv[i + 1]);
    }
    if (mode.empty() || workload.empty() || srcSize <= 0 || targetSize <= 0) {
        std::cerr << "Usage: " << argv[0] << " --test | --mode <baseline|single_tier> --workload <nonflat|flat|mixed> --size <N> --target <T>\n";
        return 2;
    }

    runSingleModeBenchmark(mode, workload, srcSize, targetSize);
    return 0;
}
