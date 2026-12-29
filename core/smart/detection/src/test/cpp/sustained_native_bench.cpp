#include "sustained/native_thread_budget.hpp"
#include "sustained/sustained_arena.hpp"

#include <algorithm>
#include <atomic>
#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <vector>

// Global counting operator new/delete to measure actual heap allocations in host bench.
namespace {
std::atomic<uint64_t> g_allocCount{0};
std::atomic<uint64_t> g_allocBytes{0};
std::atomic<int64_t> g_liveBytes{0};
std::atomic<int64_t> g_peakLiveBytes{0};

void recordAlloc(size_t size) noexcept {
    g_allocCount.fetch_add(1, std::memory_order_relaxed);
    g_allocBytes.fetch_add(size, std::memory_order_relaxed);
    const int64_t live = g_liveBytes.fetch_add(static_cast<int64_t>(size), std::memory_order_relaxed) +
                         static_cast<int64_t>(size);
    int64_t peak = g_peakLiveBytes.load(std::memory_order_relaxed);
    while (live > peak && !g_peakLiveBytes.compare_exchange_weak(peak, live, std::memory_order_relaxed)) {
    }
}

void recordFree(size_t size) noexcept {
    g_liveBytes.fetch_sub(static_cast<int64_t>(size), std::memory_order_relaxed);
}

void resetAllocCounters() noexcept {
    g_allocCount.store(0, std::memory_order_relaxed);
    g_allocBytes.store(0, std::memory_order_relaxed);
    g_liveBytes.store(0, std::memory_order_relaxed);
    g_peakLiveBytes.store(0, std::memory_order_relaxed);
}

struct LatencySummary {
    double p50Us = 0;
    double p95Us = 0;
    double p99Us = 0;
    double maxUs = 0;
    double totalMs = 0;
};

LatencySummary summarize(std::vector<double>& samplesUs) {
    LatencySummary s{};
    if (samplesUs.empty()) return s;
    std::sort(samplesUs.begin(), samplesUs.end());
    double totalUs = 0;
    for (double v : samplesUs) totalUs += v;
    const auto idx = [&](double q) -> size_t {
        return std::min(samplesUs.size() - 1, static_cast<size_t>(q * static_cast<double>(samplesUs.size() - 1)));
    };
    s.p50Us = samplesUs[idx(0.50)];
    s.p95Us = samplesUs[idx(0.95)];
    s.p99Us = samplesUs[idx(0.99)];
    s.maxUs = samplesUs.back();
    s.totalMs = totalUs / 1000.0;
    return s;
}

volatile uint64_t g_sink = 0;

void touchBuffer(uint8_t* ptr, size_t bytes, uint8_t seed) {
    // Stride-64 touch mimics real image-plane/cache-line traffic without distorting malloc overhead.
    uint64_t sum = 0;
    for (size_t i = 0; i < bytes; i += 64) {
        ptr[i] = static_cast<uint8_t>(seed ^ (i & 0xFF));
        sum += ptr[i];
    }
    g_sink ^= sum;
}

} // namespace

void* operator new(size_t size) {
    if (size == 0) size = 1;
    void* p = std::malloc(size);
    if (!p) throw std::bad_alloc();
    recordAlloc(size);
    return p;
}

void operator delete(void* p) noexcept {
    std::free(p);
}

void operator delete(void* p, size_t size) noexcept {
    recordFree(size);
    std::free(p);
}

int main() {
    using namespace macrion::sustained;
    using Clock = std::chrono::steady_clock;

    constexpr int kFrames = 1200;
    const ImageBufferDesc kPortrait{540, 960, 4, 1};   // ~2.07 MB RGBA scaled frame
    const ImageBufferDesc kLandscape{960, 540, 4, 1};  // rotated same byte count
    const ImageBufferDesc kGray{540, 960, 1, 1};       // ~518 KB gray plane
    const ImageBufferDesc kRoi{320, 128, 4, 1};        // ~163 KB OCR crop

    // --- 1. Baseline: naive per-frame heap allocation ---
    resetAllocCounters();
    std::vector<double> baselineUs;
    baselineUs.reserve(kFrames);
    for (int f = 0; f < kFrames; ++f) {
        const auto t0 = Clock::now();
        const bool rotated = (f / 80) % 2 == 1;
        const auto& desc = rotated ? kLandscape : kPortrait;

        std::vector<uint8_t> screen(desc.byteSize());
        std::vector<uint8_t> gray(kGray.byteSize());
        std::vector<uint8_t> roiA(kRoi.byteSize());
        std::vector<uint8_t> roiB(kRoi.byteSize());
        std::vector<float> scores(1024);

        touchBuffer(screen.data(), screen.size(), static_cast<uint8_t>(f));
        touchBuffer(gray.data(), gray.size(), static_cast<uint8_t>(f + 1));
        touchBuffer(roiA.data(), roiA.size(), static_cast<uint8_t>(f + 2));
        touchBuffer(roiB.data(), roiB.size(), static_cast<uint8_t>(f + 3));
        scores[f & 1023] = static_cast<float>(f) * 0.25f;
        g_sink ^= static_cast<uint64_t>(scores[f & 1023]);

        const auto t1 = Clock::now();
        baselineUs.push_back(std::chrono::duration<double, std::micro>(t1 - t0).count());
    }
    const uint64_t baseAllocs = g_allocCount.load();
    const uint64_t baseBytes = g_allocBytes.load();
    const int64_t basePeak = g_peakLiveBytes.load();
    const auto baseLat = summarize(baselineUs);

    // --- 2. Sustained: ScratchArena + ReusableImagePool ---
    ScratchArena arena(2 * 1024 * 1024);
    ReusableImagePool pool(16 * 1024 * 1024, 8);
    // Warm up once before measuring steady-state hours-long loop.
    resetAllocCounters();
    std::vector<double> sustainedUs;
    sustainedUs.reserve(kFrames);
    for (int f = 0; f < kFrames; ++f) {
        const auto t0 = Clock::now();
        arena.reset();
        const bool rotated = (f / 80) % 2 == 1;
        const auto& desc = rotated ? kLandscape : kPortrait;

        auto screen = pool.acquire(desc);
        auto gray = pool.acquire(kGray);
        uint8_t* roiA = arena.allocateArray<uint8_t>(kRoi.byteSize());
        uint8_t* roiB = arena.allocateArray<uint8_t>(kRoi.byteSize());
        float* scores = arena.allocateArray<float>(1024);

        touchBuffer(screen.data, desc.byteSize(), static_cast<uint8_t>(f));
        touchBuffer(gray.data, kGray.byteSize(), static_cast<uint8_t>(f + 1));
        touchBuffer(roiA, kRoi.byteSize(), static_cast<uint8_t>(f + 2));
        touchBuffer(roiB, kRoi.byteSize(), static_cast<uint8_t>(f + 3));
        scores[f & 1023] = static_cast<float>(f) * 0.25f;
        g_sink ^= static_cast<uint64_t>(scores[f & 1023]);

        pool.release(gray);
        pool.release(screen);

        // Simulate periodic Android memory-pressure trim halfway through.
        if (f == kFrames / 2) {
            pool.trimToBytes(4 * 1024 * 1024);
        }

        const auto t1 = Clock::now();
        sustainedUs.push_back(std::chrono::duration<double, std::micro>(t1 - t0).count());
    }
    const uint64_t susAllocs = g_allocCount.load();
    const uint64_t susBytes = g_allocBytes.load();
    const auto susLat = summarize(sustainedUs);

    std::printf(
        "BENCH native_alloc_churn (%d frames, rotation every 80, mid-run trim):\n"
        "  baseline : total=%.2f ms  p50=%.1f us  p95=%.1f us  p99=%.1f us  max=%.1f us  allocs=%llu  alloc_mib=%.2f  peak_live_mib=%.2f\n"
        "  sustained: total=%.2f ms  p50=%.1f us  p95=%.1f us  p99=%.1f us  max=%.1f us  allocs=%llu  alloc_mib=%.2f  pool_hits=%llu/%llu  arena_hits=%llu/%llu  arena_hwm_kib=%.1f  pool_peak_mib=%.2f\n",
        kFrames,
        baseLat.totalMs, baseLat.p50Us, baseLat.p95Us, baseLat.p99Us, baseLat.maxUs,
        static_cast<unsigned long long>(baseAllocs),
        static_cast<double>(baseBytes) / (1024.0 * 1024.0),
        static_cast<double>(basePeak) / (1024.0 * 1024.0),
        susLat.totalMs, susLat.p50Us, susLat.p95Us, susLat.p99Us, susLat.maxUs,
        static_cast<unsigned long long>(susAllocs),
        static_cast<double>(susBytes) / (1024.0 * 1024.0),
        static_cast<unsigned long long>(pool.stats().exactHits + pool.stats().capacityReuseHits),
        static_cast<unsigned long long>(pool.stats().acquires),
        static_cast<unsigned long long>(arena.stats().arenaHits),
        static_cast<unsigned long long>(arena.stats().allocations),
        static_cast<double>(arena.stats().highWaterBytes) / 1024.0,
        static_cast<double>(pool.stats().peakRetainedBytes) / (1024.0 * 1024.0)
    );

    assert(arena.stats().overflowAllocs == 0);
    assert(pool.stats().exactHits + pool.stats().capacityReuseHits > static_cast<uint64_t>(kFrames * 2 - 10));
    assert(pool.stats().trims == 1);

    // --- 3. NativeThreadBudgetController correctness & hysteresis ---
    NativeThreadBudgetController governor({
        .totalCores = 8,
        .bigCoreCount = 2,
        .maxSustainedThreads = 4,
        .recoveryCooldownMs = 4000,
        .baseFrameIntervalMs = 16,
    });

    auto dTiny = governor.evaluate(ThermalLevel::NONE, MemoryPressureLevel::NORMAL, WorkloadKind::TINY_COLOR, 0);
    assert(dTiny.openCvThreads == 1 && dTiny.ncnnThreads == 1);

    auto dLargeNone = governor.evaluate(ThermalLevel::NONE, MemoryPressureLevel::NORMAL, WorkloadKind::TEMPLATE_LARGE, 100);
    assert(dLargeNone.openCvThreads >= 2 && dLargeNone.openCvThreads <= 4);

    // Immediate escalation on SEVERE.
    auto dSevere = governor.evaluate(ThermalLevel::SEVERE, MemoryPressureLevel::NORMAL, WorkloadKind::TEMPLATE_LARGE, 200);
    assert(dSevere.openCvThreads == 1 && dSevere.ncnnThreads == 1 && dSevere.trimCaches && dSevere.cooperateYield);

    // Hysteresis holds SEVERE if recovery cooldown hasn't elapsed.
    auto dHold = governor.evaluate(ThermalLevel::NONE, MemoryPressureLevel::NORMAL, WorkloadKind::TEMPLATE_LARGE, 1500);
    assert(dHold.effectiveThermal == ThermalLevel::SEVERE);
    assert(governor.stats().hysteresisHolds >= 1);

    // After cooldown elapses, steps down exactly one level (SEVERE -> MODERATE).
    auto dStep = governor.evaluate(ThermalLevel::NONE, MemoryPressureLevel::NORMAL, WorkloadKind::TEMPLATE_LARGE, 4300);
    assert(dStep.effectiveThermal == ThermalLevel::MODERATE);
    assert(dStep.openCvThreads <= 2);

    std::printf(
        "PASS native_thread_budget: evals=%llu transitions=%llu hysteresis_holds=%llu\n",
        static_cast<unsigned long long>(governor.stats().evaluations),
        static_cast<unsigned long long>(governor.stats().threadTransitions),
        static_cast<unsigned long long>(governor.stats().hysteresisHolds)
    );

    return 0;
}
