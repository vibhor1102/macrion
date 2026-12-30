/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <cassert>
#include <cmath>
#include <cstdio>
#include <limits>

#include "../../main/cpp/detector/matching/text/detection/ocr_backend_policy.hpp"

using namespace smartautoclicker;

namespace {

OcrGpuDeviceCaps makeHardwareGpu(bool fp16Storage = true, int64_t memBytes = 53LL * 1024 * 1024) {
    OcrGpuDeviceCaps caps;
    caps.available = true;
    caps.isSoftwareDevice = false;
    caps.supportsFp16Storage = fp16Storage;
    caps.estimatedMemoryBytes = memBytes;
    caps.computeQueueCount = 1;
    return caps;
}

void testCpuDefaultAndOptIn() {
    OcrAdaptiveDispatcher d;
    d.setGpuCaps(makeHardwareGpu());
    auto dec = d.selectBackend(1024, 1024);
    assert(dec.backend == OcrBackend::Cpu);
    assert(dec.reason == OcrDispatchReason::DisabledByConfig);
}

void testRejectsSoftwareGpu() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    OcrAdaptiveDispatcher d(cfg);
    auto sw = makeHardwareGpu();
    sw.isSoftwareDevice = true; // e.g. llvmpipe / SwiftShader
    d.setGpuCaps(sw);
    d.markGpuContextWarm(true, 16LL * 1024 * 1024);
    auto dec = d.selectBackend(1024, 1024);
    assert(dec.backend == OcrBackend::Cpu);
    assert(dec.reason == OcrDispatchReason::UnavailableOrSoftwareGpu);
}

void testMemoryBudgetAndBackpressure() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.maxVulkanMemoryBudgetBytes = 64LL * 1024 * 1024;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu(true, 80LL * 1024 * 1024));
    d.markGpuContextWarm(true, 80LL * 1024 * 1024);
    auto memDec = d.selectBackend(1024, 608);
    assert(memDec.backend == OcrBackend::Cpu);
    assert(memDec.reason == OcrDispatchReason::MemoryBudgetExceeded);

    d.markGpuContextWarm(true, 48LL * 1024 * 1024);
    auto bpDec = d.selectBackend(1024, 608, /*inFlightGpuWork=*/true);
    assert(bpDec.backend == OcrBackend::Cpu);
    assert(bpDec.reason == OcrDispatchReason::GpuBackpressure);

    auto okDec = d.selectBackend(1024, 608, /*inFlightGpuWork=*/false);
    assert(okDec.backend == OcrBackend::Vulkan);
    assert(okDec.precision == OcrPrecision::Fp32); // allowFp16Storage defaults false
}

void testInvalidDimensionsAndRoiBreakEven() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.minPaddedPixelsForGpu = 262144;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu());
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    assert(d.selectBackend(0, 608).reason == OcrDispatchReason::InvalidDimensions);
    assert(d.selectBackend(1024, -1).reason == OcrDispatchReason::InvalidDimensions);
    assert(d.selectBackend(192, 128).reason == OcrDispatchReason::BelowRoiThreshold);
    assert(d.selectBackend(576, 256).reason == OcrDispatchReason::BelowRoiThreshold); // 147456 < 262144
    assert(d.selectBackend(1024, 608).backend == OcrBackend::Vulkan);
}

void testColdContextRepeatedWorkloadGate() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.minRepeatedLargeRois = 3;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu());

    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::ColdContextWarmup);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::ColdContextWarmup);
    assert(d.selectBackend(1024, 608).backend == OcrBackend::Vulkan);
}

void testCostGateAndMargin() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.gpuAdvantageThreshold = 0.92;
    cfg.emaAlpha = 1.0;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu());
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    // Measured on Intel UHD 620: CPU-4t 145ms vs VK-FP32 165ms at 1024x608 -> stay on CPU.
    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 1024, 608, 145000, true);
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 165000, true);
    auto dec = d.selectBackend(1024, 608);
    assert(dec.backend == OcrBackend::Cpu);
    assert(dec.reason == OcrDispatchReason::CostGatePrefersCpu);

    // VK-FP16-storage 116ms vs CPU-4t 145ms (~0.80 <= 0.92) -> route to Vulkan.
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp16Storage, 1024, 608, 116000, true);
    dec = d.selectBackend(1024, 608);
    assert(dec.backend == OcrBackend::Vulkan);
}

void testNonFiniteDowngradesThenLatches() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.allowFp16Storage = true;
    cfg.failureCooldownCalls = 2;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu(true));
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    auto first = d.selectBackend(1024, 608);
    assert(first.backend == OcrBackend::Vulkan);
    assert(first.precision == OcrPrecision::Fp16Storage);

    // First NaN under FP16 storage disables FP16 storage and enters cooldown.
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp16Storage, 1024, 608, 80000, true, /*hasNonFinite=*/true);
    assert(d.telemetry().fp16StorageDisabled);
    assert(!d.telemetry().vulkanLatchedOff);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::CooldownActive);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::CooldownActive);

    // After cooldown, probes FP32 instead.
    auto downgraded = d.selectBackend(1024, 608);
    assert(downgraded.backend == OcrBackend::Vulkan);
    assert(downgraded.precision == OcrPrecision::Fp32);

    // NaN under FP32 latches Vulkan off for the session.
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 165000, true, /*hasNonFinite=*/true);
    assert(d.telemetry().vulkanLatchedOff);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::LatchedFallback);
}

void testTransientFailureCooldownAndPermanentLatch() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.failureCooldownCalls = 2;
    cfg.maxConsecutiveFailures = 2;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu());
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 5000, false);
    assert(!d.telemetry().vulkanLatchedOff);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::CooldownActive);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::CooldownActive);
    assert(d.selectBackend(1024, 608).backend == OcrBackend::Vulkan);

    // Second consecutive failure latches permanently.
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 5000, false);
    assert(d.telemetry().vulkanLatchedOff);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::LatchedFallback);
}

void testTailSpikeTriggersBackpressureCooldown() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.maxContentionRatio = 1.35;
    cfg.failureCooldownCalls = 3;
    cfg.emaAlpha = 0.5;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu());
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 1024, 608, 150000, true);
    // Simulated contention tail spike (285ms vs 150ms CPU baseline = 1.90x > 1.35x)
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 285000, true);
    assert(d.telemetry().tailSpikeEvents == 1);
    assert(d.selectBackend(1024, 608).reason == OcrDispatchReason::CooldownActive);
}

void testSanitizeNonFiniteConfigAndPreLoadMemoryBudget() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.gpuAdvantageThreshold = std::numeric_limits<double>::quiet_NaN();
    cfg.maxContentionRatio = std::numeric_limits<double>::infinity();
    cfg.emaAlpha = std::numeric_limits<double>::quiet_NaN();
    cfg.maxVulkanMemoryBudgetBytes = 64LL * 1024 * 1024;
    cfg.estimatedVulkanContextBytes = 88LL * 1024 * 1024;
    OcrAdaptiveDispatcher d(cfg);

    assert(std::isfinite(d.config().gpuAdvantageThreshold));
    assert(std::isfinite(d.config().maxContentionRatio));
    assert(std::isfinite(d.config().emaAlpha));

    d.setGpuCaps(makeHardwareGpu(true, 0));
    auto dec = d.selectBackend(1024, 608);
    assert(dec.backend == OcrBackend::Cpu);
    assert(dec.reason == OcrDispatchReason::MemoryBudgetExceeded);

    // Negative duration is ignored and does not poison EMA.
    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 1024, 608, -500, true);
    assert(d.telemetry().cpuEmaUsPerMpx == 0.0);
    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 1024, 608, 100000, true);
    assert(d.telemetry().cpuEmaUsPerMpx > 0.0);
}

void testDowngradeResetsGpuEmaAndSmallRoisDoNotSkewCpuEma() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.allowFp16Storage = true;
    cfg.minPaddedPixelsForGpu = 262144;
    cfg.failureCooldownCalls = 0;
    cfg.emaAlpha = 0.5;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu(true));
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    // Small ROI CPU call must not populate comparative CPU EMA.
    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 192, 128, 6000, true);
    assert(d.telemetry().cpuEmaUsPerMpx == 0.0);

    // Large ROI CPU call populates EMA; second call smooths with alpha=0.5.
    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 1000, 1000, 100000, true);
    d.recordOutcome(OcrBackend::Cpu, OcrPrecision::Fp32, 1000, 1000, 200000, true);
    assert(std::fabs(d.telemetry().cpuEmaUsPerMpx - 150000.0) < 1e-6);

    // Populate FP16 GPU EMA, then force NaN downgrade -> GPU EMA must reset.
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp16Storage, 1000, 1000, 80000, true);
    assert(d.telemetry().gpuEmaUsPerMpx > 0.0);
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp16Storage, 1000, 1000, 80000, true, true);
    assert(d.telemetry().fp16StorageDisabled);
    assert(d.telemetry().gpuEmaUsPerMpx == 0.0);
}

void testRecoveryResetsFailuresAndResetTelemetryClearsLatch() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.failureCooldownCalls = 0;
    cfg.maxConsecutiveFailures = 2;
    OcrAdaptiveDispatcher d(cfg);
    d.setGpuCaps(makeHardwareGpu());
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);

    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 1000, false);
    assert(d.telemetry().consecutiveFailures == 1);
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 100000, true);
    assert(d.telemetry().consecutiveFailures == 0);
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 1000, false);
    assert(!d.telemetry().vulkanLatchedOff);
    d.recordOutcome(OcrBackend::Vulkan, OcrPrecision::Fp32, 1024, 608, 1000, false);
    assert(d.telemetry().vulkanLatchedOff);

    d.resetTelemetry();
    assert(!d.telemetry().vulkanLatchedOff);
    assert(d.telemetry().consecutiveFailures == 0);
    assert(d.telemetry().cpuCalls == 0);
}

void testUnavailableAndAllowSoftwareGpuAndBoundaries() {
    OcrBackendConfig cfg;
    cfg.vulkanOptIn = true;
    cfg.rejectSoftwareGpu = false;
    cfg.minPaddedPixelsForGpu = 1024;
    cfg.maxVulkanMemoryBudgetBytes = 32LL * 1024 * 1024;
    cfg.estimatedVulkanContextBytes = 32LL * 1024 * 1024;
    OcrAdaptiveDispatcher d(cfg);

    OcrGpuDeviceCaps caps = makeHardwareGpu(false, 32LL * 1024 * 1024);
    caps.available = false;
    d.setGpuCaps(caps);
    assert(d.selectBackend(32, 32).reason == OcrDispatchReason::UnavailableOrSoftwareGpu);

    caps.available = true;
    caps.isSoftwareDevice = true;
    d.setGpuCaps(caps);
    d.markGpuContextWarm(true, 32LL * 1024 * 1024);
    // Exact ROI and memory boundaries are inclusive/allowed.
    auto dec = d.selectBackend(32, 32);
    assert(dec.backend == OcrBackend::Vulkan);
    assert(dec.precision == OcrPrecision::Fp32);
}

} // namespace

int main() {
    testCpuDefaultAndOptIn();
    testRejectsSoftwareGpu();
    testMemoryBudgetAndBackpressure();
    testInvalidDimensionsAndRoiBreakEven();
    testColdContextRepeatedWorkloadGate();
    testCostGateAndMargin();
    testNonFiniteDowngradesThenLatches();
    testTransientFailureCooldownAndPermanentLatch();
    testTailSpikeTriggersBackpressureCooldown();
    testSanitizeNonFiniteConfigAndPreLoadMemoryBudget();
    testDowngradeResetsGpuEmaAndSmallRoisDoNotSkewCpuEma();
    testRecoveryResetsFailuresAndResetTelemetryClearsLatch();
    testUnavailableAndAllowSoftwareGpuAndBoundaries();
    std::printf("PASS: ocr_backend_policy_tests (13/13)\n");
    return 0;
}
