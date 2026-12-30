package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

import java.util.Arrays

/**
 * Zero-allocation ring buffer storing per-frame durations for honest p50/p95/p99/max reporting.
 */
class LatencyRingBuffer(capacity: Int) {
    private val samples = LongArray(capacity)
    private var cursor = 0
    private var filled = 0

    fun record(durationNs: Long) {
        samples[cursor] = durationNs.coerceAtLeast(0L)
        cursor = (cursor + 1) % samples.size
        if (filled < samples.size) filled++
    }

    fun snapshot(): LatencyStats {
        if (filled == 0) return LatencyStats(0, 0L, 0L, 0L, 0L, 0L)
        val copy = samples.copyOf(filled)
        Arrays.sort(copy)
        var sum = 0L
        for (v in copy) sum += v
        fun q(p: Double): Long = copy[((copy.size - 1) * p).toInt().coerceIn(0, copy.size - 1)]
        return LatencyStats(
            sampleCount = filled,
            p50Ns = q(0.50),
            p95Ns = q(0.95),
            p99Ns = q(0.99),
            maxNs = copy[copy.size - 1],
            totalNs = sum,
        )
    }

    fun clear() {
        cursor = 0
        filled = 0
    }
}

data class LatencyStats(
    val sampleCount: Int,
    val p50Ns: Long,
    val p95Ns: Long,
    val p99Ns: Long,
    val maxNs: Long,
    val totalNs: Long,
)

data class SustainedTelemetrySnapshot(
    val mode: SustainedExecutionMode,
    val framesProcessed: Long,
    val totalMatches: Long,
    val latency: LatencyStats,
    val queueEnqueued: Long,
    val queueDequeued: Long,
    val queueDroppedSuperseded: Long,
    val queueDroppedStaleEpoch: Long,
    val queueProtectedSemantic: Long,
    val queueMaxDepth: Int,
    val schedulerEvaluations: Long,
    val schedulerCseHits: Long,
    val schedulerDeferredEvents: Long,
    val schedulerForcedStarvationEvents: Long,
    val schedulerBudgetOverruns: Long,
    val poolAcquires: Long,
    val poolExactHits: Long,
    val poolCapacityHits: Long,
    val poolMisses: Long,
    val poolEvictions: Long,
    val poolTrims: Long,
    val poolPeakRetainedBytes: Long,
    val arenaResets: Long,
    val arenaOverflows: Long,
    val thermalEvaluations: Long,
    val thermalTransitions: Long,
    val thermalHysteresisHolds: Long,
    val lastOpenCvThreads: Int,
    val lastNcnnThreads: Int,
    val lastSuggestedIntervalMs: Long,
    val simulatedPressureUsed: Boolean,
)

/**
 * Integrated sustained-performance engine combining:
 * 1. [BoundedFrameQueue] — adaptive bounded coalescing queue with generation & geometry-epoch fencing
 * 2. [SustainedScratchArena] + [ReusableFrameBufferPool] — zero-churn frame/scratch reuse & pressure trim
 * 3. [ThermalPacingController] + [SustainedNativeBridge] — hysteresis-stabilized native CPU thread budgets
 * 4. [DeterministicFrameScheduler] — latency-aware cost-ordered tier evaluation with exact vs opt-in budget mode
 * 5. [LatencyRingBuffer] — zero-allocation tail-latency instrumentation
 *
 * Designed to compose cleanly with #130/#135's compiled reactive runtime without duplicating
 * #120 (wakeup channels), #125 (gesture lane), or #126 (startup/IPC fixes).
 */
class SustainedPerformanceEngine(
    val config: SustainedConfig,
    graph: CompiledFrameGraph,
    private val platformHooks: SustainedPlatformHooks = NoOpPlatformHooks,
    private val nativeBridge: SustainedNativeBridge = RecordingNativeBridge(),
    private val clockNs: () -> Long = System::nanoTime,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    val queue = BoundedFrameQueue(config.queueCapacity)
    val arena = SustainedScratchArena(
        intCapacity = config.arenaIntCapacity,
        longCapacity = config.arenaLongCapacity,
        floatCapacity = config.arenaFloatCapacity,
        byteCapacity = config.arenaByteCapacity,
    )
    val bufferPool = ReusableFrameBufferPool(
        maxBytes = config.bufferPoolMaxBytes,
        maxSlots = config.bufferPoolMaxSlots,
    )
    val thermalController = ThermalPacingController(config)
    val scheduler = DeterministicFrameScheduler(graph, arena, clockNs)
    private val latencyRing = LatencyRingBuffer(config.telemetryRingSize)
    private val reusableEnvelope = BoundedFrameQueue.FrameEnvelope()

    private var framesProcessed = 0L
    private var totalMatches = 0L
    private var lastOpenCvThreads = 1
    private var lastNcnnThreads = 1
    private var lastSuggestedIntervalMs = config.baseFrameIntervalMs
    private var sawSimulatedPressure = false

    fun submitFrame(
        generation: Long,
        geometryEpoch: Long,
        frameWidth: Int,
        frameHeight: Int,
        bytesPerPixel: Int = 4,
        isSemanticRequired: Boolean = false,
        payloadTag: Int = 0,
        coalescePendingNonSemantic: Boolean = true,
    ): BoundedFrameQueue.EnqueueResult {
        val handle = bufferPool.acquire(frameWidth, frameHeight, bytesPerPixel)
        return queue.enqueue(
            generation = generation,
            geometryEpoch = geometryEpoch,
            nowNs = clockNs(),
            isSemanticRequired = isSemanticRequired,
            bufferHandle = handle,
            payloadTag = payloadTag,
            coalescePendingNonSemantic = coalescePendingNonSemantic,
            onReleaseBuffer = bufferPool::release,
        )
    }

    /** Advance geometry epoch on rotation/resize, immediately dropping and recycling stale queued frames. */
    fun onGeometryChanged(): Int = queue.advanceGeometryEpoch(onReleaseBuffer = bufferPool::release)

    /**
     * Drain and process the next available frame from the bounded queue.
     *
     * Returns `true` if a frame was processed, `false` if no valid frame was available.
     */
    fun processNextFrame(
        dominantWorkload: WorkloadKind = WorkloadKind.TEMPLATE_LARGE,
        evaluator: FrameConditionEvaluator,
        pressureOverride: AndroidPressureSnapshot? = null,
        isCancelled: (() -> Boolean)? = null,
    ): Boolean {
        if (isCancelled?.invoke() == true) return false
        if (!queue.dequeueInto(reusableEnvelope, onReleaseBuffer = bufferPool::release)) return false

        val handle = reusableEnvelope.bufferHandle
        val frameGen = reusableEnvelope.generation
        try {
            val tStart = clockNs()
            val pressure = pressureOverride ?: platformHooks.currentPressureSnapshot()
            if (pressure.isSimulated) sawSimulatedPressure = true

            val decision = thermalController.evaluate(pressure, dominantWorkload, clockMs())
            lastOpenCvThreads = decision.openCvThreads
            lastNcnnThreads = decision.ncnnThreads
            lastSuggestedIntervalMs = decision.targetFrameIntervalMs
            nativeBridge.applyThreadBudget(decision.openCvThreads, decision.ncnnThreads)

            if (decision.shouldTrimCaches) {
                bufferPool.trimToBytes(decision.poolTargetBytes)
                nativeBridge.trimNativePools(decision.poolTargetBytes)
            }

            val matches = scheduler.evaluateFrame(
                frameGeneration = frameGen,
                mode = config.mode,
                effectiveBudgetNs = decision.effectiveFrameBudgetNs,
                maxDeferralFrames = decision.maxDeferralFrames,
                openCvThreads = decision.openCvThreads,
                ncnnThreads = decision.ncnnThreads,
                evaluator = evaluator,
                isCancelled = isCancelled,
            )
            val elapsedNs = clockNs() - tStart
            latencyRing.record(elapsedNs)
            framesProcessed++
            totalMatches += matches
            return true
        } finally {
            if (handle != ReusableFrameBufferPool.INVALID_HANDLE) {
                bufferPool.release(handle)
            }
            reusableEnvelope.clear()
        }
    }

    /** Process all currently queued valid frames (draining in FIFO order of surviving frames). */
    fun drainAll(
        dominantWorkload: WorkloadKind = WorkloadKind.TEMPLATE_LARGE,
        evaluator: FrameConditionEvaluator,
        pressureOverride: AndroidPressureSnapshot? = null,
        isCancelled: (() -> Boolean)? = null,
    ): Int {
        var processed = 0
        while (processNextFrame(dominantWorkload, evaluator, pressureOverride, isCancelled)) {
            processed++
        }
        return processed
    }

    fun release() {
        queue.clear(onReleaseBuffer = bufferPool::release)
        bufferPool.clear()
        arena.reset()
        platformHooks.unregisterListener()
    }

    fun telemetrySnapshot(): SustainedTelemetrySnapshot = SustainedTelemetrySnapshot(
        mode = config.mode,
        framesProcessed = framesProcessed,
        totalMatches = totalMatches,
        latency = latencyRing.snapshot(),
        queueEnqueued = queue.enqueuedCount,
        queueDequeued = queue.dequeuedCount,
        queueDroppedSuperseded = queue.droppedSupersededCount,
        queueDroppedStaleEpoch = queue.droppedStaleEpochCount,
        queueProtectedSemantic = queue.protectedSemanticCount,
        queueMaxDepth = queue.maxObservedDepth,
        schedulerEvaluations = scheduler.totalEvaluations,
        schedulerCseHits = scheduler.totalCseHits,
        schedulerDeferredEvents = scheduler.totalDeferredEvents,
        schedulerForcedStarvationEvents = scheduler.totalForcedStarvationEvents,
        schedulerBudgetOverruns = scheduler.totalBudgetOverruns,
        poolAcquires = bufferPool.acquires,
        poolExactHits = bufferPool.exactHits,
        poolCapacityHits = bufferPool.capacityHits,
        poolMisses = bufferPool.misses,
        poolEvictions = bufferPool.evictions,
        poolTrims = bufferPool.trims,
        poolPeakRetainedBytes = bufferPool.peakRetainedBytes,
        arenaResets = arena.resets,
        arenaOverflows = arena.overflowCount,
        thermalEvaluations = thermalController.evaluationCount,
        thermalTransitions = thermalController.transitionCount,
        thermalHysteresisHolds = thermalController.hysteresisHoldCount,
        lastOpenCvThreads = lastOpenCvThreads,
        lastNcnnThreads = lastNcnnThreads,
        lastSuggestedIntervalMs = lastSuggestedIntervalMs,
        simulatedPressureUsed = sawSimulatedPressure,
    )
}
