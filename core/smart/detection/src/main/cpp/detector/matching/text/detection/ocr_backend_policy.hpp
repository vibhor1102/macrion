/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_OCR_BACKEND_POLICY_HPP
#define MACRION_OCR_BACKEND_POLICY_HPP

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace smartautoclicker {

enum class OcrBackend {
    Cpu,
    Vulkan,
};

enum class OcrPrecision {
    Fp32,
    /**
     * Enables ncnn's use_fp16_storage only (FP32 compute accumulation).
     * use_fp16_arithmetic is intentionally never enabled here because
     * production DBNet produced widespread NaN outputs under full FP16
     * arithmetic on Intel UHD Graphics 620 (Mesa 26.3.3, ncnn-20260113).
     */
    Fp16Storage,
};

enum class OcrDispatchReason {
    DisabledByConfig,
    LatchedFallback,
    UnavailableOrSoftwareGpu,
    MemoryBudgetExceeded,
    GpuBackpressure,
    CooldownActive,
    InvalidDimensions,
    BelowRoiThreshold,
    ColdContextWarmup,
    CostGatePrefersCpu,
    SelectedVulkanFp32,
    SelectedVulkanFp16Storage,
};

struct OcrGpuDeviceCaps {
    bool available = false;
    /** True for CPU-backed Vulkan ICDs such as llvmpipe or SwiftShader. */
    bool isSoftwareDevice = false;
    bool supportsFp16Storage = false;
    int64_t estimatedMemoryBytes = 0;
    int computeQueueCount = 0;
};

struct OcrBackendConfig {
    /** Explicit opt-in. Shipping default stays on CPU. */
    bool vulkanOptIn = false;
    /** Separately opt in to FP16 storage (still FP32 arithmetic). */
    bool allowFp16Storage = false;
    /** Never route to software Vulkan devices (VkPhysicalDeviceType::CPU). */
    bool rejectSoftwareGpu = true;
    /**
     * Minimum padded canvas area (width * height) before Vulkan is considered.
     * Tuned from Intel UHD 620 host break-even against single-threaded CPU
     * (~230k-557k px); mobile GPUs should override with measured calibration.
     */
    int64_t minPaddedPixelsForGpu = 262144;
    /**
     * Require this many large-ROI calls before accepting a cold GPU context,
     * avoiding multi-second shader compilation on one-shot scans.
     */
    int minRepeatedLargeRois = 3;
    /** Soft RSS/device budget for the Vulkan OCR context (bytes). */
    int64_t maxVulkanMemoryBudgetBytes = 96LL * 1024LL * 1024LL;
    /**
     * Conservative pre-load memory estimate (bytes) checked before allocating
     * a Vulkan detector. Default reflects measured host Intel UHD 620 RSS
     * (~36 MB create_gpu_instance + ~52 MB VK-FP32 model = ~88 MB).
     */
    int64_t estimatedVulkanContextBytes = 88LL * 1024LL * 1024LL;
    /**
     * Require GPU EMA (us/Mpx) to be at most this fraction of CPU EMA (us/Mpx)
     * before preferring Vulkan, avoiding marginal GPU contention.
     */
    double gpuAdvantageThreshold = 0.92;
    /**
     * If a Vulkan call exceeds cpuBaselineUs * maxContentionRatio, enter
     * cooldown to reduce tail-latency contention with foreground rendering.
     */
    double maxContentionRatio = 1.35;
    /** Calls to stay on CPU after a transient error or tail-latency spike. */
    int failureCooldownCalls = 8;
    /** Latch Vulkan off for the session after this many consecutive failures. */
    int maxConsecutiveFailures = 2;
    /** EMA smoothing factor for normalized latency (us / Mpx). */
    double emaAlpha = 0.25;
};

struct OcrBackendDecision {
    OcrBackend backend = OcrBackend::Cpu;
    OcrPrecision precision = OcrPrecision::Fp32;
    OcrDispatchReason reason = OcrDispatchReason::DisabledByConfig;
};

struct OcrBackendTelemetry {
    int64_t cpuCalls = 0;
    int64_t vulkanCalls = 0;
    int64_t vulkanFailures = 0;
    int64_t nonFiniteEvents = 0;
    int64_t tailSpikeEvents = 0;
    int64_t repeatedLargeRois = 0;
    double cpuEmaUsPerMpx = 0.0;
    double gpuEmaUsPerMpx = 0.0;
    bool gpuContextWarm = false;
    bool fp16StorageDisabled = false;
    bool vulkanLatchedOff = false;
    int cooldownRemaining = 0;
    int consecutiveFailures = 0;
};

/**
 * Low-overhead, allocation-free adaptive backend router for neural OCR.
 *
 * Callers own synchronization (typically one TextDetector per worker thread).
 */
class OcrAdaptiveDispatcher {
public:
    explicit OcrAdaptiveDispatcher(const OcrBackendConfig& config = {})
        : config_(sanitizeConfig(config)) {}

    void setConfig(const OcrBackendConfig& config) {
        config_ = sanitizeConfig(config);
    }

    const OcrBackendConfig& config() const { return config_; }

    void setGpuCaps(const OcrGpuDeviceCaps& caps) {
        gpuCaps_ = caps;
    }

    const OcrGpuDeviceCaps& gpuCaps() const { return gpuCaps_; }

    void markGpuContextWarm(bool warm, int64_t estimatedMemoryBytes = 0) {
        telemetry_.gpuContextWarm = warm;
        if (estimatedMemoryBytes >= 0) {
            gpuCaps_.estimatedMemoryBytes = estimatedMemoryBytes;
        }
    }

    void resetTelemetry() {
        telemetry_ = {};
    }

    const OcrBackendTelemetry& telemetry() const { return telemetry_; }

    /**
     * Decide whether the current padded DBNet canvas should run on CPU or Vulkan.
     * Decrements failure/backpressure cooldown on skipped calls so probing can
     * resume after transient contention subsides.
     */
    OcrBackendDecision selectBackend(
            int paddedWidth,
            int paddedHeight,
            bool inFlightGpuWork = false) {
        if (!config_.vulkanOptIn) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::DisabledByConfig};
        }
        if (telemetry_.vulkanLatchedOff) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::LatchedFallback};
        }
        if (!gpuCaps_.available || (config_.rejectSoftwareGpu && gpuCaps_.isSoftwareDevice)) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::UnavailableOrSoftwareGpu};
        }
        if (gpuCaps_.estimatedMemoryBytes > config_.maxVulkanMemoryBudgetBytes) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::MemoryBudgetExceeded};
        }
        if (!telemetry_.gpuContextWarm &&
                config_.estimatedVulkanContextBytes > config_.maxVulkanMemoryBudgetBytes) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::MemoryBudgetExceeded};
        }
        if (paddedWidth <= 0 || paddedHeight <= 0) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::InvalidDimensions};
        }
        if (inFlightGpuWork) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::GpuBackpressure};
        }
        if (telemetry_.cooldownRemaining > 0) {
            telemetry_.cooldownRemaining--;
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::CooldownActive};
        }

        const int64_t paddedPixels =
                static_cast<int64_t>(paddedWidth) * static_cast<int64_t>(paddedHeight);
        if (paddedPixels < config_.minPaddedPixelsForGpu) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::BelowRoiThreshold};
        }

        // Count qualifying large-ROI calls so one-shot scans do not pay cold
        // Vulkan shader compilation latency.
        if (telemetry_.repeatedLargeRois < 1000000000LL) {
            telemetry_.repeatedLargeRois++;
        }
        if (!telemetry_.gpuContextWarm &&
                telemetry_.repeatedLargeRois < config_.minRepeatedLargeRois) {
            return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::ColdContextWarmup};
        }

        // Once both backends have measured normalized throughput, gate Vulkan
        // on a clear margin over CPU.
        if (telemetry_.cpuEmaUsPerMpx > 0.0 && telemetry_.gpuEmaUsPerMpx > 0.0) {
            if (telemetry_.gpuEmaUsPerMpx > telemetry_.cpuEmaUsPerMpx * config_.gpuAdvantageThreshold) {
                return {OcrBackend::Cpu, OcrPrecision::Fp32, OcrDispatchReason::CostGatePrefersCpu};
            }
        }

        const bool useFp16Storage =
                config_.allowFp16Storage &&
                gpuCaps_.supportsFp16Storage &&
                !telemetry_.fp16StorageDisabled;
        if (useFp16Storage) {
            return {OcrBackend::Vulkan, OcrPrecision::Fp16Storage, OcrDispatchReason::SelectedVulkanFp16Storage};
        }
        return {OcrBackend::Vulkan, OcrPrecision::Fp32, OcrDispatchReason::SelectedVulkanFp32};
    }

    /**
     * Feed observed inference latency and health back into the router.
     *
     * Non-finite output under FP16 storage immediately downgrades precision to
     * FP32; non-finite output under FP32 latches Vulkan off for the session.
     */
    void recordOutcome(
            OcrBackend backend,
            OcrPrecision precision,
            int paddedWidth,
            int paddedHeight,
            int64_t durationUs,
            bool ok,
            bool hasNonFinite = false) {
        const int64_t paddedPixels = (paddedWidth > 0 && paddedHeight > 0)
                ? static_cast<int64_t>(paddedWidth) * static_cast<int64_t>(paddedHeight)
                : 0;
        const double mpx = paddedPixels > 0
                ? static_cast<double>(paddedPixels) / 1000000.0
                : 0.0;
        const bool validTiming = durationUs >= 0 && mpx > 0.0;
        const double usPerMpx = validTiming ? (static_cast<double>(durationUs) / mpx) : 0.0;

        if (backend == OcrBackend::Cpu) {
            telemetry_.cpuCalls++;
            // Only feed ROIs at or above the GPU threshold into the comparative
            // CPU EMA so small-ROI fixed overhead does not skew GPU routing.
            if (ok && validTiming && paddedPixels >= config_.minPaddedPixelsForGpu) {
                telemetry_.cpuEmaUsPerMpx = updateEma(telemetry_.cpuEmaUsPerMpx, usPerMpx);
            }
            return;
        }

        telemetry_.vulkanCalls++;

        if (hasNonFinite) {
            telemetry_.nonFiniteEvents++;
            if (precision == OcrPrecision::Fp16Storage && !telemetry_.fp16StorageDisabled) {
                telemetry_.fp16StorageDisabled = true;
                // Clear stale FP16 latency so downgraded FP32 is re-measured.
                telemetry_.gpuEmaUsPerMpx = 0.0;
                telemetry_.cooldownRemaining = std::max(telemetry_.cooldownRemaining, config_.failureCooldownCalls);
            } else {
                telemetry_.vulkanLatchedOff = true;
            }
            return;
        }

        if (!ok) {
            telemetry_.vulkanFailures++;
            telemetry_.consecutiveFailures++;
            if (telemetry_.consecutiveFailures >= config_.maxConsecutiveFailures) {
                telemetry_.vulkanLatchedOff = true;
            } else {
                telemetry_.cooldownRemaining = std::max(telemetry_.cooldownRemaining, config_.failureCooldownCalls);
            }
            return;
        }

        telemetry_.consecutiveFailures = 0;

        if (validTiming) {
            const bool isTailSpike = telemetry_.cpuEmaUsPerMpx > 0.0 &&
                    usPerMpx > telemetry_.cpuEmaUsPerMpx * config_.maxContentionRatio;
            telemetry_.gpuEmaUsPerMpx = updateEma(telemetry_.gpuEmaUsPerMpx, usPerMpx);
            if (isTailSpike) {
                telemetry_.tailSpikeEvents++;
                telemetry_.cooldownRemaining = std::max(telemetry_.cooldownRemaining, config_.failureCooldownCalls);
            }
        }
    }

private:
    OcrBackendConfig config_;
    OcrGpuDeviceCaps gpuCaps_;
    OcrBackendTelemetry telemetry_;

    double updateEma(double current, double sample) const {
        if (!std::isfinite(sample) || sample < 0.0) return current;
        if (current <= 0.0) return sample;
        return current * (1.0 - config_.emaAlpha) + sample * config_.emaAlpha;
    }

    static OcrBackendConfig sanitizeConfig(OcrBackendConfig c) {
        c.minPaddedPixelsForGpu = std::max<int64_t>(0, c.minPaddedPixelsForGpu);
        c.minRepeatedLargeRois = std::max(1, c.minRepeatedLargeRois);
        c.maxVulkanMemoryBudgetBytes = std::max<int64_t>(0, c.maxVulkanMemoryBudgetBytes);
        c.estimatedVulkanContextBytes = std::max<int64_t>(0, c.estimatedVulkanContextBytes);
        c.gpuAdvantageThreshold = std::isfinite(c.gpuAdvantageThreshold)
                ? std::clamp(c.gpuAdvantageThreshold, 0.1, 1.5)
                : 0.92;
        c.maxContentionRatio = std::isfinite(c.maxContentionRatio)
                ? std::max(1.0, c.maxContentionRatio)
                : 1.35;
        c.failureCooldownCalls = std::max(0, c.failureCooldownCalls);
        c.maxConsecutiveFailures = std::max(1, c.maxConsecutiveFailures);
        c.emaAlpha = std::isfinite(c.emaAlpha)
                ? std::clamp(c.emaAlpha, 0.01, 1.0)
                : 0.25;
        return c;
    }
};

} // namespace smartautoclicker

#endif // MACRION_OCR_BACKEND_POLICY_HPP
