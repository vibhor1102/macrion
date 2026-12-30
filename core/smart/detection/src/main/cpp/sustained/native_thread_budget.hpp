#pragma once

#include <algorithm>
#include <cstdint>

namespace macrion::sustained {

enum class ThermalLevel : uint8_t {
    NONE = 0,
    LIGHT = 1,
    MODERATE = 2,
    SEVERE = 3,
    CRITICAL = 4,
};

enum class MemoryPressureLevel : uint8_t {
    NORMAL = 0,
    MODERATE = 1,
    LOW = 2,
    CRITICAL = 3,
};

enum class WorkloadKind : uint8_t {
    TINY_COLOR = 0,
    TEMPLATE_SMALL = 1,
    TEMPLATE_LARGE = 2,
    OCR_DETECT = 3,
    OCR_RECOGNIZE = 4,
};

struct ThreadBudgetDecision {
    int32_t openCvThreads = 1;
    int32_t ncnnThreads = 1;
    uint32_t suggestedFrameIntervalMs = 16;
    bool trimCaches = false;
    bool cooperateYield = false;
    ThermalLevel effectiveThermal = ThermalLevel::NONE;
};

struct ThreadBudgetStats {
    uint64_t evaluations = 0;
    uint64_t threadTransitions = 0;
    uint64_t hysteresisHolds = 0;
    int32_t currentOpenCvThreads = 1;
    int32_t currentNcnnThreads = 1;
};

/**
 * Dynamic native CPU thread budget governor for sustained mobile performance.
 *
 * Prevents OpenCV/NCNN from waking all logical cores for tiny workloads or
 * burning big.LITTLE clusters under sustained thermal pressure. Includes
 * hysteresis and recovery cooldown so oscillating thermal reports never cause
 * thread-pool thrashing.
 */
class NativeThreadBudgetController {
public:
    struct Config {
        int32_t totalCores = 8;
        int32_t bigCoreCount = 2;
        int32_t maxSustainedThreads = 4;
        uint64_t recoveryCooldownMs = 4000;
        uint32_t baseFrameIntervalMs = 16;
    };

    explicit NativeThreadBudgetController(Config config)
        : config_(normalize(config)) {}

    NativeThreadBudgetController() = delete;

    ThreadBudgetDecision evaluate(
        ThermalLevel rawThermal,
        MemoryPressureLevel memoryPressure,
        WorkloadKind workload,
        uint64_t nowMs
    ) noexcept {
        ++stats_.evaluations;
        updateThermalWithHysteresis(rawThermal, nowMs);

        const ThermalLevel thermal = effectiveThermal_;
        int32_t openCv = computeThreads(workload, thermal, memoryPressure);
        int32_t ncnn = computeNcnnThreads(workload, thermal, memoryPressure);

        if (openCv != stats_.currentOpenCvThreads || ncnn != stats_.currentNcnnThreads) {
            ++stats_.threadTransitions;
            stats_.currentOpenCvThreads = openCv;
            stats_.currentNcnnThreads = ncnn;
        }

        uint32_t intervalMs = config_.baseFrameIntervalMs;
        bool trimCaches = memoryPressure >= MemoryPressureLevel::LOW;
        bool yield = false;

        switch (thermal) {
            case ThermalLevel::NONE:
                intervalMs = config_.baseFrameIntervalMs;
                break;
            case ThermalLevel::LIGHT:
                intervalMs = std::max<uint32_t>(config_.baseFrameIntervalMs, 24);
                break;
            case ThermalLevel::MODERATE:
                intervalMs = std::max<uint32_t>(config_.baseFrameIntervalMs, 40);
                trimCaches = trimCaches || (memoryPressure >= MemoryPressureLevel::MODERATE);
                break;
            case ThermalLevel::SEVERE:
                intervalMs = std::max<uint32_t>(config_.baseFrameIntervalMs, 80);
                trimCaches = true;
                yield = true;
                break;
            case ThermalLevel::CRITICAL:
                intervalMs = std::max<uint32_t>(config_.baseFrameIntervalMs, 150);
                trimCaches = true;
                yield = true;
                break;
        }

        return {openCv, ncnn, intervalMs, trimCaches, yield, thermal};
    }

    const ThreadBudgetStats& stats() const noexcept { return stats_; }
    ThermalLevel effectiveThermal() const noexcept { return effectiveThermal_; }

private:
    static Config normalize(Config cfg) noexcept {
        cfg.totalCores = std::max<int32_t>(1, cfg.totalCores);
        cfg.bigCoreCount = std::clamp<int32_t>(cfg.bigCoreCount, 1, cfg.totalCores);
        cfg.maxSustainedThreads = std::clamp<int32_t>(cfg.maxSustainedThreads, 1, cfg.totalCores);
        cfg.baseFrameIntervalMs = std::max<uint32_t>(1, cfg.baseFrameIntervalMs);
        return cfg;
    }

    void updateThermalWithHysteresis(ThermalLevel rawThermal, uint64_t nowMs) noexcept {
        if (rawThermal > effectiveThermal_) {
            // Escalate immediately to protect thermals and tail latency.
            effectiveThermal_ = rawThermal;
            lastEscalationMs_ = nowMs;
            return;
        }
        if (rawThermal < effectiveThermal_) {
            // De-escalate only after cooldown has elapsed (one step at a time).
            if (nowMs >= lastEscalationMs_ && (nowMs - lastEscalationMs_) >= config_.recoveryCooldownMs) {
                effectiveThermal_ = static_cast<ThermalLevel>(static_cast<uint8_t>(effectiveThermal_) - 1);
                lastEscalationMs_ = nowMs;
            } else {
                ++stats_.hysteresisHolds;
            }
        }
    }

    int32_t computeThreads(WorkloadKind workload, ThermalLevel thermal, MemoryPressureLevel mem) const noexcept {
        // Tiny/small ops are always faster and cooler single-threaded (no barrier/wakeup overhead).
        if (workload == WorkloadKind::TINY_COLOR || workload == WorkloadKind::TEMPLATE_SMALL) {
            return 1;
        }
        if (thermal >= ThermalLevel::SEVERE || mem >= MemoryPressureLevel::CRITICAL) {
            return 1;
        }
        if (thermal == ThermalLevel::MODERATE || mem == MemoryPressureLevel::LOW) {
            return std::min<int32_t>(2, config_.maxSustainedThreads);
        }
        if (thermal == ThermalLevel::LIGHT) {
            return std::clamp<int32_t>(config_.bigCoreCount, 1, std::min<int32_t>(3, config_.maxSustainedThreads));
        }
        return std::clamp<int32_t>(std::max<int32_t>(config_.bigCoreCount, 2), 1, config_.maxSustainedThreads);
    }

    int32_t computeNcnnThreads(WorkloadKind workload, ThermalLevel thermal, MemoryPressureLevel mem) const noexcept {
        if (workload == WorkloadKind::OCR_RECOGNIZE) {
            // Single-line SVTR crops are latency-bound and contention-sensitive.
            return 1;
        }
        if (workload == WorkloadKind::OCR_DETECT) {
            if (thermal >= ThermalLevel::SEVERE || mem >= MemoryPressureLevel::CRITICAL) {
                return 1;
            }
            if (thermal == ThermalLevel::MODERATE) {
                return std::min<int32_t>(2, config_.maxSustainedThreads);
            }
            return std::clamp<int32_t>(config_.bigCoreCount, 1, std::min<int32_t>(3, config_.maxSustainedThreads));
        }
        return 1;
    }

    Config config_;
    ThermalLevel effectiveThermal_ = ThermalLevel::NONE;
    uint64_t lastEscalationMs_ = 0;
    ThreadBudgetStats stats_{};
};

} // namespace macrion::sustained
