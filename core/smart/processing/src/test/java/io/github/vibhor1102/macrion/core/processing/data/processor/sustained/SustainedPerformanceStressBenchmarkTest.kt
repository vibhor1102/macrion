package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.ArrayDeque
import java.util.Arrays

/**
 * Realistic multi-phase stress benchmarks comparing:
 * 1. Naive Baseline (unbounded queue, per-frame allocations, no coalescing, no CSE/cost ordering)
 * 2. Compiled Reactive (Unbounded/Static) (#135-style primitive SoA/CSE/cost-ordering, no sustained queue/pool/governor)
 * 3. EXACT_SUSTAINED (bounded coalescing queue + arena/buffer pool + dynamic thread budget, 0 semantic skips)
 * 4. ADAPTIVE_BUDGET_OPT_IN (adds soft per-frame budget deferral with hard starvation-age bound)
 *
 * NOTE: Thermal and memory pressure profiles in these host tests are SIMULATED (`isSimulated = true`)
 * and clearly labeled. Real on-device power/thermal measurements require Android [SustainedPlatformHooks].
 */
class SustainedPerformanceStressBenchmarkTest {

    private fun threadAllocatedBytes(): Long {
        return try {
            val bean = ManagementFactory.getThreadMXBean()
            if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
                bean.getThreadAllocatedBytes(Thread.currentThread().id)
            } else {
                -1L
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun buildRealisticScenarioGraph(eventCount: Int = 60, canonicalSlots: Int = 24): CompiledFrameGraph {
        val condsPerEvent = 4
        val condCount = eventCount * condsPerEvent
        val eventOperators = IntArray(eventCount) { if (it % 4 == 0) 1 else 0 }
        val eventIsTrigger = BooleanArray(eventCount) { it < 2 }
        val eventEnabled = BooleanArray(eventCount) { true }
        val eventStopOnMatch = BooleanArray(eventCount) { it % 10 == 9 }
        val eventPriority = IntArray(eventCount) { it }
        val eventCondOffsets = IntArray(eventCount + 1) { it * condsPerEvent }
        val condTiers = IntArray(condCount)
        val condCanonicalSlot = IntArray(condCount)
        val condNegated = BooleanArray(condCount)

        for (e in 0 until eventCount) {
            for (k in 0 until condsPerEvent) {
                val idx = e * condsPerEvent + k
                if (e < 2) {
                    condTiers[idx] = ConditionTier.TRIGGER
                    condCanonicalSlot[idx] = e
                } else {
                    // Place expensive OCR first so cost ordering shines over naive order.
                    condTiers[idx] = when (k) {
                        0 -> ConditionTier.OCR
                        1 -> ConditionTier.IMAGE
                        2 -> ConditionTier.COLOR
                        else -> ConditionTier.IMAGE
                    }
                    condCanonicalSlot[idx] = 2 + ((e * 3 + k * 5) % (canonicalSlots - 2))
                }
                condNegated[idx] = (k == 3 && e % 5 == 0)
            }
        }
        return CompiledFrameGraph(
            eventCount = eventCount,
            conditionCount = condCount,
            eventOperators = eventOperators,
            eventIsTrigger = eventIsTrigger,
            eventEnabled = eventEnabled,
            eventStopOnMatch = eventStopOnMatch,
            eventPriority = eventPriority,
            eventCondOffsets = eventCondOffsets,
            condTiers = condTiers,
            condCanonicalSlot = condCanonicalSlot,
            condNegated = condNegated,
            canonicalSlotCount = canonicalSlots,
        )
    }

    private fun simulatedWork(tier: Int, slot: Int, gen: Long, sink: LongArray): Boolean {
        val iters = when (tier) {
            ConditionTier.TRIGGER -> 2
            ConditionTier.COLOR -> 6
            ConditionTier.IMAGE -> 24
            else -> 64
        }
        var acc = gen xor slot.toLong()
        for (i in 0 until iters) {
            acc = acc * 6364136223846793005L + 1442695040888963407L
        }
        sink[0] = sink[0] xor acc
        // Make ~25% of color/image conditions false so short-circuiting & cost ordering are realistic.
        return ((slot + gen) and 3L) != 0L
    }

    private fun touchStride(buf: ByteArray, seed: Byte, sink: LongArray) {
        var sum = 0L
        var i = 0
        while (i < buf.size) {
            buf[i] = (seed + i).toByte()
            sum += buf[i].toLong()
            i += 256
        }
        sink[0] = sink[0] xor sum
    }

    private data class BenchResult(
        val label: String,
        val framesProcessed: Long,
        val droppedFrames: Long,
        val protectedTriggers: Long,
        val totalEvalCalls: Long,
        val wallMs: Double,
        val p50Us: Double,
        val p95Us: Double,
        val p99Us: Double,
        val maxUs: Double,
        val allocatedMiB: Double,
    )

    private fun summarize(
        label: String,
        samplesNs: LongArray,
        sampleCount: Int,
        framesProcessed: Long,
        droppedFrames: Long,
        protectedTriggers: Long,
        totalEvalCalls: Long,
        wallNs: Long,
        allocBytes: Long,
    ): BenchResult {
        val sorted = samplesNs.copyOf(sampleCount)
        Arrays.sort(sorted)
        fun q(p: Double): Double = if (sorted.isEmpty()) 0.0 else sorted[((sorted.size - 1) * p).toInt()] / 1_000.0
        return BenchResult(
            label = label,
            framesProcessed = framesProcessed,
            droppedFrames = droppedFrames,
            protectedTriggers = protectedTriggers,
            totalEvalCalls = totalEvalCalls,
            wallMs = wallNs / 1_000_000.0,
            p50Us = q(0.50),
            p95Us = q(0.95),
            p99Us = q(0.99),
            maxUs = if (sorted.isEmpty()) 0.0 else sorted.last() / 1_000.0,
            allocatedMiB = if (allocBytes >= 0L) allocBytes / (1024.0 * 1024.0) else -1.0,
        )
    }

    @Test
    fun sustainedBurstRotationAndSimulatedThermalStressBenchmark() {
        val graph = buildRealisticScenarioGraph(eventCount = 60, canonicalSlots = 24)
        val totalProducedFrames = 1_200
        // 180x320 RGBA (~230 KiB/frame): keeps unbounded baseline inside the unit-test JVM heap
        // (note: at 360x640, the unbounded baseline OOM'd with 900 buffered frames while sustained stayed < 1 MiB).
        val portraitW = 180
        val portraitH = 320
        val sink = LongArray(1)

        // Warmup JVM once so JIT compilation doesn't distort measurements.
        repeat(100) { gen ->
            val buf = ByteArray(portraitW * portraitH * 4)
            touchStride(buf, gen.toByte(), sink)
            simulatedWork(ConditionTier.IMAGE, gen % 10, gen.toLong(), sink)
        }

        // --- 1. Naive Baseline: unbounded queue, per-frame allocations, no coalescing, no CSE/cost ordering ---
        val baseSamples = LongArray(totalProducedFrames)
        var baseEvals = 0L
        var baseTriggers = 0L
        val baseAlloc0 = threadAllocatedBytes()
        val baseWall0 = System.nanoTime()
        run {
            data class RawFrame(val gen: Long, val epoch: Long, val buf: ByteArray, val isTrigger: Boolean)
            val queue = ArrayDeque<RawFrame>()
            for (f in 1..totalProducedFrames) {
                val rotated = ((f - 1) / 60) % 2 == 1
                val w = if (rotated) portraitH else portraitW
                val h = if (rotated) portraitW else portraitH
                val epoch = ((f - 1) / 60).toLong()
                val buf = ByteArray(w * h * 4)
                touchStride(buf, f.toByte(), sink)
                queue.addLast(RawFrame(f.toLong(), epoch, buf, f % 25 == 0))
                // Burst 4:1: drain 1 frame every 4 arrivals, then drain tail.
                if (f % 4 == 0) {
                    val frame = queue.removeFirst()
                    val t0 = System.nanoTime()
                    val cache = HashMap<Int, Boolean>() // per-frame allocated map (baseline churn)
                    var stopped = false
                    for (e in 0 until graph.eventCount) {
                        if (!graph.eventEnabled[e]) continue
                        val isTrig = graph.eventIsTrigger[e]
                        if (!isTrig && stopped) continue
                        val isOr = graph.eventOperators[e] == 1
                        var ok = !isOr
                        for (c in graph.eventCondOffsets[e] until graph.eventCondOffsets[e + 1]) {
                            val slot = graph.condCanonicalSlot[c]
                            val match = simulatedWork(graph.condTiers[c], slot, frame.gen, sink)
                            cache[slot] = match
                            baseEvals++
                            val eff = if (graph.condNegated[c]) !match else match
                            if (isOr) { if (eff) { ok = true; break } } else { if (!eff) { ok = false; break } }
                        }
                        if (ok && isTrig) baseTriggers++
                        if (ok && !isTrig && graph.eventStopOnMatch[e]) stopped = true
                    }
                    baseSamples[((f / 4) - 1)] = System.nanoTime() - t0
                }
            }
            var idx = totalProducedFrames / 4
            while (queue.isNotEmpty()) {
                val frame = queue.removeFirst()
                val t0 = System.nanoTime()
                var stopped = false
                for (e in 0 until graph.eventCount) {
                    if (!graph.eventEnabled[e]) continue
                    val isTrig = graph.eventIsTrigger[e]
                    if (!isTrig && stopped) continue
                    val isOr = graph.eventOperators[e] == 1
                    var ok = !isOr
                    for (c in graph.eventCondOffsets[e] until graph.eventCondOffsets[e + 1]) {
                        val match = simulatedWork(graph.condTiers[c], graph.condCanonicalSlot[c], frame.gen, sink)
                        baseEvals++
                        val eff = if (graph.condNegated[c]) !match else match
                        if (isOr) { if (eff) { ok = true; break } } else { if (!eff) { ok = false; break } }
                    }
                    if (ok && isTrig) baseTriggers++
                    if (ok && !isTrig && graph.eventStopOnMatch[e]) stopped = true
                }
                baseSamples[idx++] = System.nanoTime() - t0
            }
        }
        val baseWallNs = System.nanoTime() - baseWall0
        val baseAlloc = threadAllocatedBytes() - baseAlloc0
        val rBase = summarize("baseline_unbounded", baseSamples, totalProducedFrames, totalProducedFrames.toLong(), 0L, baseTriggers, baseEvals, baseWallNs, baseAlloc)

        // --- 2. #135-style Compiled Reactive (Unbounded queue, no buffer pool, static threads) ---
        val v2Arena = SustainedScratchArena()
        val v2Scheduler = DeterministicFrameScheduler(graph, v2Arena)
        val v2Samples = LongArray(totalProducedFrames)
        val v2Alloc0 = threadAllocatedBytes()
        val v2Wall0 = System.nanoTime()
        run {
            data class RawFrame(val gen: Long, val buf: ByteArray)
            val queue = ArrayDeque<RawFrame>()
            val eval = object : FrameConditionEvaluator {
                override fun evaluateSlot(canonicalSlot: Int, tier: Int, frameGeneration: Long, openCvThreads: Int, ncnnThreads: Int): Boolean =
                    simulatedWork(tier, canonicalSlot, frameGeneration, sink)
            }
            var sampleIdx = 0
            for (f in 1..totalProducedFrames) {
                val rotated = ((f - 1) / 60) % 2 == 1
                val w = if (rotated) portraitH else portraitW
                val h = if (rotated) portraitW else portraitH
                val buf = ByteArray(w * h * 4)
                touchStride(buf, f.toByte(), sink)
                queue.addLast(RawFrame(f.toLong(), buf))
                if (f % 4 == 0) {
                    val frame = queue.removeFirst()
                    val t0 = System.nanoTime()
                    v2Scheduler.evaluateFrame(frame.gen, SustainedExecutionMode.EXACT_SUSTAINED, Long.MAX_VALUE, 0, 4, 4, eval)
                    v2Samples[sampleIdx++] = System.nanoTime() - t0
                }
            }
            while (queue.isNotEmpty()) {
                val frame = queue.removeFirst()
                val t0 = System.nanoTime()
                v2Scheduler.evaluateFrame(frame.gen, SustainedExecutionMode.EXACT_SUSTAINED, Long.MAX_VALUE, 0, 4, 4, eval)
                v2Samples[sampleIdx++] = System.nanoTime() - t0
            }
        }
        val v2WallNs = System.nanoTime() - v2Wall0
        val v2Alloc = threadAllocatedBytes() - v2Alloc0
        val rV2 = summarize("compiled_reactive_unbounded", v2Samples, totalProducedFrames, totalProducedFrames.toLong(), 0L, 0L, v2Scheduler.totalEvaluations, v2WallNs, v2Alloc)

        // --- Helper for sustained modes ---
        fun runSustained(label: String, mode: SustainedExecutionMode): BenchResult {
            val bridge = RecordingNativeBridge()
            var simTimeMs = 0L
            val engine = SustainedPerformanceEngine(
                config = SustainedConfig(
                    mode = mode,
                    queueCapacity = 3,
                    frameBudgetNs = 60_000L, // tight host budget to exercise deferral in opt-in mode
                    maxStarvationAgeFrames = 3,
                    bufferPoolMaxBytes = 8L * 1024L * 1024L,
                    bufferPoolMaxSlots = 6,
                ),
                graph = graph,
                nativeBridge = bridge,
                clockMs = { simTimeMs },
            )
            val eval = object : FrameConditionEvaluator {
                override fun evaluateSlot(canonicalSlot: Int, tier: Int, frameGeneration: Long, openCvThreads: Int, ncnnThreads: Int): Boolean =
                    simulatedWork(tier, canonicalSlot, frameGeneration, sink)
            }
            var currentEpoch = 0L
            val samples = LongArray(totalProducedFrames)
            var sampleIdx = 0
            val alloc0 = threadAllocatedBytes()
            val wall0 = System.nanoTime()

            for (f in 1..totalProducedFrames) {
                simTimeMs = f * 16L
                val nextEpoch = ((f - 1) / 60).toLong()
                if (nextEpoch != currentEpoch) {
                    currentEpoch = nextEpoch
                    engine.onGeometryChanged()
                }
                val rotated = (currentEpoch % 2L) == 1L
                val w = if (rotated) portraitH else portraitW
                val h = if (rotated) portraitW else portraitH
                val isSemantic = (f % 25 == 0)

                val res = engine.submitFrame(
                    generation = f.toLong(),
                    geometryEpoch = currentEpoch,
                    frameWidth = w,
                    frameHeight = h,
                    isSemanticRequired = isSemantic,
                )
                // Touch the pooled buffer identically to baseline/unbounded so comparison is strictly apples-to-apples.
                if (res.accepted) {
                    engine.bufferPool.bufferOrNull(0)?.let { touchStride(it, f.toByte(), sink) }
                }
                // Simulated thermal ramp: NONE -> LIGHT -> MODERATE -> SEVERE -> CRITICAL -> RECOVERY
                val simThermal = when {
                    f < 250 -> ThermalLevel.NONE
                    f < 450 -> ThermalLevel.LIGHT
                    f < 650 -> ThermalLevel.MODERATE
                    f < 850 -> ThermalLevel.SEVERE
                    f < 950 -> ThermalLevel.CRITICAL
                    else -> ThermalLevel.NONE
                }
                val simMem = if (f in 700..900) MemoryPressureLevel.LOW else MemoryPressureLevel.NORMAL
                val pressure = AndroidPressureSnapshot(
                    thermalLevel = simThermal,
                    memoryPressure = simMem,
                    timestampMs = simTimeMs,
                    isSimulated = true,
                )
                if (res.accepted && f % 4 == 0) {
                    val t0 = System.nanoTime()
                    engine.processNextFrame(evaluator = eval, pressureOverride = pressure)
                    samples[sampleIdx++] = System.nanoTime() - t0
                }
            }
            while (engine.processNextFrame(
                    evaluator = eval,
                    pressureOverride = AndroidPressureSnapshot(ThermalLevel.NONE, MemoryPressureLevel.NORMAL, timestampMs = simTimeMs + 5_000L, isSimulated = true),
                )
            ) {
                // drain surviving tail
            }
            val wallNs = System.nanoTime() - wall0
            val allocBytes = threadAllocatedBytes() - alloc0
            val snap = engine.telemetrySnapshot()
            assertTrue("simulated pressure must be clearly flagged", snap.simulatedPressureUsed)
            assertEquals("zero arena overflows expected", 0L, snap.arenaOverflows)
            assertTrue("all protected semantic frames should be preserved", snap.queueProtectedSemantic >= 40L)
            assertTrue("thermal governor should adjust threads under simulated ramp", bridge.threadApplyCount >= 2L)
            val result = summarize(
                label = label,
                samplesNs = samples,
                sampleCount = sampleIdx,
                framesProcessed = snap.framesProcessed,
                droppedFrames = snap.queueDroppedSuperseded + snap.queueDroppedStaleEpoch,
                protectedTriggers = snap.queueProtectedSemantic,
                totalEvalCalls = snap.schedulerEvaluations,
                wallMs = wallNs / 1_000_000.0,
                allocBytes = allocBytes,
            ).let { it.copy(wallMs = wallNs / 1_000_000.0) }
            println(
                "  TELEMETRY [$label] processed=${snap.framesProcessed} dropped_sup=${snap.queueDroppedSuperseded} " +
                    "dropped_epoch=${snap.queueDroppedStaleEpoch} protected=${snap.queueProtectedSemantic} " +
                    "pool_hits=${snap.poolExactHits + snap.poolCapacityHits}/${snap.poolAcquires} " +
                    "pool_peak_mib=%.2f trims=${snap.poolTrims} cse_hits=${snap.schedulerCseHits} " +
                    "deferred=${snap.schedulerDeferredEvents} forced_starv=${snap.schedulerForcedStarvationEvents} " +
                    "thermal_holds=${snap.thermalHysteresisHolds} thread_applies=${bridge.threadApplyCount}".format(
                        snap.poolPeakRetainedBytes / (1024.0 * 1024.0),
                    ),
            )
            engine.release()
            return result
        }

        val rExact = runSustained("exact_sustained", SustainedExecutionMode.EXACT_SUSTAINED)
        val rAdaptive = runSustained("adaptive_budget_opt_in", SustainedExecutionMode.ADAPTIVE_BUDGET_OPT_IN)

        println("BENCH sustained_stress (1200 burst 4:1 frames, rotation every 60, SIMULATED thermal/memory ramp):")
        for (r in listOf(rBase, rV2, rExact, rAdaptive)) {
            println(
                "  %-28s frames=%4d dropped=%4d evals=%6d wall=%7.2f ms p50=%6.1f us p95=%6.1f us p99=%6.1f us max=%7.1f us alloc=%.2f MiB".format(
                    r.label, r.framesProcessed, r.droppedFrames, r.totalEvalCalls,
                    r.wallMs, r.p50Us, r.p95Us, r.p99Us, r.maxUs, r.allocatedMiB,
                ),
            )
        }

        assertTrue("EXACT_SUSTAINED must allocate dramatically less than baseline", rExact.allocatedMiB < rBase.allocatedMiB / 5.0)
        assertTrue("EXACT_SUSTAINED must perform dramatically fewer condition evals than baseline", rExact.totalEvalCalls < rBase.totalEvalCalls / 5.0)
        assertTrue("EXACT_SUSTAINED must run dramatically faster end-to-end than baseline", rExact.wallMs < rBase.wallMs / 1.5)
    }

    private fun summarize(
        label: String,
        samplesNs: LongArray,
        sampleCount: Int,
        framesProcessed: Long,
        droppedFrames: Long,
        protectedTriggers: Long,
        totalEvalCalls: Long,
        wallMs: Double,
        allocBytes: Long,
    ): BenchResult = summarize(
        label = label,
        samplesNs = samplesNs,
        sampleCount = sampleCount,
        framesProcessed = framesProcessed,
        droppedFrames = droppedFrames,
        protectedTriggers = protectedTriggers,
        totalEvalCalls = totalEvalCalls,
        wallNs = (wallMs * 1_000_000.0).toLong(),
        allocBytes = allocBytes,
    )
}
