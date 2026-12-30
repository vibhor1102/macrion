package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

import kotlin.math.max
import kotlin.math.min

/**
 * Execution mode for the experimental sustained-performance engine.
 *
 * Production default remains [BASELINE] (completely untouched).
 */
enum class SustainedExecutionMode(val id: Int) {
    /** Existing baseline behavior — no sustained engine controls. */
    BASELINE(0),

    /**
     * Exact sustained mode:
     * - Bounded coalescing queue (drops only unstarted superseded frames / stale geometry epochs)
     * - Shared scratch arena and reusable frame buffers
     * - Dynamic native CPU thread budgets & memory-pressure pool trimming
     * - Cost-ordered tier waves (TRIGGER -> COLOR -> IMAGE -> OCR)
     * - ZERO semantic skipping: every enabled eligible condition is evaluated on every processed frame.
     */
    EXACT_SUSTAINED(1),

    /**
     * Opt-in adaptive budget mode:
     * Everything in [EXACT_SUSTAINED], plus deterministic per-frame soft budget deferral
     * for non-critical screen conditions (IMAGE/OCR) when over budget or under severe thermal pressure.
     *
     * Mandatory triggers, timing guarantees, and exact starvation-age bounds are ALWAYS preserved:
     * no enabled event can be deferred past [SustainedConfig.maxStarvationAgeFrames].
     */
    ADAPTIVE_BUDGET_OPT_IN(2),
}

/** Mirrors Android PowerManager THERMAL_STATUS_* tiers without requiring Android framework in unit tests. */
enum class ThermalLevel(val severity: Int) {
    NONE(0),
    LIGHT(1),
    MODERATE(2),
    SEVERE(3),
    CRITICAL(4),
}

/** Mirrors Android ComponentCallbacks2 TRIM_MEMORY_* / ActivityManager.MemoryInfo pressure tiers. */
enum class MemoryPressureLevel(val severity: Int) {
    NORMAL(0),
    MODERATE(1),
    LOW(2),
    CRITICAL(3),
}

enum class WorkloadKind(val id: Int) {
    TINY_COLOR(0),
    TEMPLATE_SMALL(1),
    TEMPLATE_LARGE(2),
    OCR_DETECT(3),
    OCR_RECOGNIZE(4),
}

/**
 * Snapshot of device pressure signals.
 *
 * On Android devices, populate from [SustainedPlatformHooks] (PowerManager, ComponentCallbacks2,
 * ActivityManager, BatteryManager). In host benchmarks, [isSimulated] MUST be set to `true` so
 * simulated thermal/pressure ramps are always labeled honestly.
 */
data class AndroidPressureSnapshot(
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    val memoryPressure: MemoryPressureLevel = MemoryPressureLevel.NORMAL,
    val availableMemoryBytes: Long = -1L,
    val batteryCurrentMicroAmps: Long = Long.MIN_VALUE,
    val batteryTempTenthsC: Int = Int.MIN_VALUE,
    val thermalHeadroom: Float = Float.NaN,
    val timestampMs: Long = 0L,
    val isSimulated: Boolean = false,
)

/**
 * Android instrumentation hook contract for real on-device thermal, memory, and power telemetry.
 *
 * Intentionally decoupled from processing logic so real Android bindings
 * (`PowerManager.OnThermalStatusChangedListener`, `ComponentCallbacks2.onTrimMemory`,
 * `ActivityManager.getMemoryInfo`, `BatteryManager.getLongProperty`) can be plugged in later
 * without fabricating savings on host benchmarks.
 */
interface SustainedPlatformHooks {
    fun currentPressureSnapshot(): AndroidPressureSnapshot
    fun registerListener(onChanged: (AndroidPressureSnapshot) -> Unit)
    fun unregisterListener()
}

/** No-op default hooks for host execution and uninstrumented sessions. */
object NoOpPlatformHooks : SustainedPlatformHooks {
    private val defaultSnapshot = AndroidPressureSnapshot(isSimulated = false)
    override fun currentPressureSnapshot(): AndroidPressureSnapshot = defaultSnapshot
    override fun registerListener(onChanged: (AndroidPressureSnapshot) -> Unit) = Unit
    override fun unregisterListener() = Unit
}

/**
 * Native bridge contract mapping directly to `native_thread_budget.hpp` + OpenCV/NCNN controls
 * (`cv::setNumThreads`, `ncnn::Option::num_threads`, arena/pool trim).
 */
interface SustainedNativeBridge {
    fun applyThreadBudget(openCvThreads: Int, ncnnThreads: Int)
    fun trimNativePools(targetBytes: Long)
}

/** Recording JVM bridge for tests, benchmarks, and non-JNI verification. */
class RecordingNativeBridge : SustainedNativeBridge {
    var lastOpenCvThreads: Int = -1
        private set
    var lastNcnnThreads: Int = -1
        private set
    var threadApplyCount: Long = 0L
        private set
    var lastTrimTargetBytes: Long = -1L
        private set
    var trimCount: Long = 0L
        private set

    override fun applyThreadBudget(openCvThreads: Int, ncnnThreads: Int) {
        if (openCvThreads != lastOpenCvThreads || ncnnThreads != lastNcnnThreads) {
            lastOpenCvThreads = openCvThreads
            lastNcnnThreads = ncnnThreads
            threadApplyCount++
        }
    }

    override fun trimNativePools(targetBytes: Long) {
        lastTrimTargetBytes = targetBytes
        trimCount++
    }
}

data class SustainedConfig(
    val mode: SustainedExecutionMode = SustainedExecutionMode.BASELINE,
    val queueCapacity: Int = 2,
    val totalCores: Int = 8,
    val bigCoreCount: Int = 2,
    val maxSustainedThreads: Int = 4,
    val baseFrameIntervalMs: Long = 16L,
    val frameBudgetNs: Long = 12_000_000L, // 12 ms soft target per frame on mid-range phones
    val maxStarvationAgeFrames: Int = 4,   // Hard upper bound in ADAPTIVE_BUDGET_OPT_IN mode
    val recoveryCooldownMs: Long = 4_000L,
    val bufferPoolMaxBytes: Long = 16L * 1024L * 1024L,
    val bufferPoolMaxSlots: Int = 12,
    val arenaIntCapacity: Int = 4096,
    val arenaLongCapacity: Int = 1024,
    val arenaFloatCapacity: Int = 2048,
    val arenaByteCapacity: Int = 128 * 1024,
    val telemetryRingSize: Int = 4096,
) {
    init {
        require(queueCapacity >= 1) { "queueCapacity must be >= 1" }
        require(totalCores >= 1) { "totalCores must be >= 1" }
        require(bigCoreCount in 1..totalCores) { "bigCoreCount must be in 1..totalCores" }
        require(maxSustainedThreads in 1..totalCores) { "maxSustainedThreads must be in 1..totalCores" }
        require(frameBudgetNs > 0L) { "frameBudgetNs must be > 0" }
        require(maxStarvationAgeFrames >= 1) { "maxStarvationAgeFrames must be >= 1" }
        require(bufferPoolMaxBytes >= 0L) { "bufferPoolMaxBytes must be >= 0" }
        require(bufferPoolMaxSlots >= 1) { "bufferPoolMaxSlots must be >= 1" }
        require(telemetryRingSize >= 16) { "telemetryRingSize must be >= 16" }
    }
}

data class ThermalPacingDecision(
    val effectiveThermal: ThermalLevel,
    val openCvThreads: Int,
    val ncnnThreads: Int,
    val targetFrameIntervalMs: Long,
    val effectiveFrameBudgetNs: Long,
    val poolTargetBytes: Long,
    val shouldTrimCaches: Boolean,
    val maxDeferralFrames: Int,
)

/**
 * Hysteresis-stabilized thermal & memory pressure governor.
 *
 * Mirrors the C++ `NativeThreadBudgetController` policy so JVM scheduling and native
 * OpenCV/NCNN thread budgets stay synchronized with zero oscillation on noisy sensors.
 */
class ThermalPacingController(private val config: SustainedConfig) {
    var effectiveThermal: ThermalLevel = ThermalLevel.NONE
        private set
    private var lastEscalationMs: Long = 0L
    var evaluationCount: Long = 0L
        private set
    var transitionCount: Long = 0L
        private set
    var hysteresisHoldCount: Long = 0L
        private set
    private var lastOpenCvThreads: Int = -1
    private var lastNcnnThreads: Int = -1

    fun evaluate(
        pressure: AndroidPressureSnapshot,
        workload: WorkloadKind,
        nowMs: Long = pressure.timestampMs,
    ): ThermalPacingDecision {
        evaluationCount++
        updateThermalWithHysteresis(pressure.thermalLevel, nowMs)

        val thermal = effectiveThermal
        val mem = pressure.memoryPressure
        val openCv = computeOpenCvThreads(workload, thermal, mem)
        val ncnn = computeNcnnThreads(workload, thermal, mem)

        if (openCv != lastOpenCvThreads || ncnn != lastNcnnThreads) {
            transitionCount++
            lastOpenCvThreads = openCv
            lastNcnnThreads = ncnn
        }

        val intervalMs: Long
        val budgetScale: Double
        val poolFraction: Double
        val maxDeferral: Int
        var trim = mem >= MemoryPressureLevel.LOW

        when (thermal) {
            ThermalLevel.NONE -> {
                intervalMs = config.baseFrameIntervalMs
                budgetScale = 1.0
                poolFraction = 1.0
                maxDeferral = min(config.maxStarvationAgeFrames, 2)
            }
            ThermalLevel.LIGHT -> {
                intervalMs = max(config.baseFrameIntervalMs, 24L)
                budgetScale = 0.85
                poolFraction = 0.85
                maxDeferral = min(config.maxStarvationAgeFrames, 3)
            }
            ThermalLevel.MODERATE -> {
                intervalMs = max(config.baseFrameIntervalMs, 40L)
                budgetScale = 0.65
                poolFraction = 0.60
                trim = trim || mem >= MemoryPressureLevel.MODERATE
                maxDeferral = config.maxStarvationAgeFrames
            }
            ThermalLevel.SEVERE -> {
                intervalMs = max(config.baseFrameIntervalMs, 80L)
                budgetScale = 0.45
                poolFraction = 0.35
                trim = true
                maxDeferral = config.maxStarvationAgeFrames
            }
            ThermalLevel.CRITICAL -> {
                intervalMs = max(config.baseFrameIntervalMs, 150L)
                budgetScale = 0.30
                poolFraction = 0.20
                trim = true
                maxDeferral = config.maxStarvationAgeFrames
            }
        }

        val memCapFraction = when (mem) {
            MemoryPressureLevel.NORMAL -> 1.0
            MemoryPressureLevel.MODERATE -> 0.75
            MemoryPressureLevel.LOW -> 0.40
            MemoryPressureLevel.CRITICAL -> 0.15
        }
        val poolTarget = (config.bufferPoolMaxBytes * min(poolFraction, memCapFraction)).toLong().coerceAtLeast(0L)
        val effectiveBudget = (config.frameBudgetNs * budgetScale).toLong().coerceAtLeast(1_000_000L)

        return ThermalPacingDecision(
            effectiveThermal = thermal,
            openCvThreads = openCv,
            ncnnThreads = ncnn,
            targetFrameIntervalMs = intervalMs,
            effectiveFrameBudgetNs = effectiveBudget,
            poolTargetBytes = poolTarget,
            shouldTrimCaches = trim,
            maxDeferralFrames = maxDeferral,
        )
    }

    fun reset() {
        effectiveThermal = ThermalLevel.NONE
        lastEscalationMs = 0L
        evaluationCount = 0L
        transitionCount = 0L
        hysteresisHoldCount = 0L
        lastOpenCvThreads = -1
        lastNcnnThreads = -1
    }

    private fun updateThermalWithHysteresis(raw: ThermalLevel, nowMs: Long) {
        if (raw.severity > effectiveThermal.severity) {
            effectiveThermal = raw
            lastEscalationMs = nowMs
            return
        }
        if (raw.severity < effectiveThermal.severity) {
            if (nowMs >= lastEscalationMs && (nowMs - lastEscalationMs) >= config.recoveryCooldownMs) {
                effectiveThermal = ThermalLevel.entries[effectiveThermal.severity - 1]
                lastEscalationMs = nowMs
            } else {
                hysteresisHoldCount++
            }
        }
    }

    private fun computeOpenCvThreads(workload: WorkloadKind, thermal: ThermalLevel, mem: MemoryPressureLevel): Int {
        if (workload == WorkloadKind.TINY_COLOR || workload == WorkloadKind.TEMPLATE_SMALL) return 1
        if (thermal >= ThermalLevel.SEVERE || mem >= MemoryPressureLevel.CRITICAL) return 1
        if (thermal == ThermalLevel.MODERATE || mem == MemoryPressureLevel.LOW) {
            return min(2, config.maxSustainedThreads)
        }
        if (thermal == ThermalLevel.LIGHT) {
            return config.bigCoreCount.coerceIn(1, min(3, config.maxSustainedThreads))
        }
        return max(config.bigCoreCount, 2).coerceIn(1, config.maxSustainedThreads)
    }

    private fun computeNcnnThreads(workload: WorkloadKind, thermal: ThermalLevel, mem: MemoryPressureLevel): Int {
        if (workload == WorkloadKind.OCR_RECOGNIZE) return 1
        if (workload == WorkloadKind.OCR_DETECT) {
            if (thermal >= ThermalLevel.SEVERE || mem >= MemoryPressureLevel.CRITICAL) return 1
            if (thermal == ThermalLevel.MODERATE) return min(2, config.maxSustainedThreads)
            return config.bigCoreCount.coerceIn(1, min(3, config.maxSustainedThreads))
        }
        return 1
    }
}
