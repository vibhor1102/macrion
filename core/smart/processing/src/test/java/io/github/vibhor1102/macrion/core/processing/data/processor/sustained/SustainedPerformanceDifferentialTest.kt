package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SustainedPerformanceDifferentialTest {

    private fun buildMixedGraph(): CompiledFrameGraph {
        // 6 events:
        //  0: Screen AND [OCR(slot 2), COLOR(slot 0)] (expensive OCR placed FIRST intentionally)
        //  1: Screen OR  [IMAGE(slot 1), COLOR(slot 0)] (shares slot 0 with event 0)
        //  2: Screen AND [negated COLOR(slot 3), IMAGE(slot 4)] stopOnMatch=true
        //  3: Trigger AND [TRIGGER(slot 5)] (must ALWAYS run first, never skipped)
        //  4: Screen AND [OCR(slot 6), IMAGE(slot 4)] (shares slot 4 with event 2)
        //  5: Disabled screen event [OCR(slot 7)]
        return CompiledFrameGraph(
            eventCount = 6,
            conditionCount = 10,
            eventOperators = intArrayOf(0, 1, 0, 0, 0, 0),
            eventIsTrigger = booleanArrayOf(false, false, false, true, false, false),
            eventEnabled = booleanArrayOf(true, true, true, true, true, false),
            eventStopOnMatch = booleanArrayOf(false, false, true, false, false, false),
            eventPriority = intArrayOf(10, 20, 30, 0, 40, 50),
            eventCondOffsets = intArrayOf(0, 2, 4, 6, 7, 9, 10),
            condTiers = intArrayOf(
                ConditionTier.OCR, ConditionTier.COLOR,
                ConditionTier.IMAGE, ConditionTier.COLOR,
                ConditionTier.COLOR, ConditionTier.IMAGE,
                ConditionTier.TRIGGER,
                ConditionTier.OCR, ConditionTier.IMAGE,
                ConditionTier.OCR,
            ),
            condCanonicalSlot = intArrayOf(2, 0, 1, 0, 3, 4, 5, 6, 4, 7),
            condNegated = booleanArrayOf(false, false, false, false, true, false, false, false, false, false),
            canonicalSlotCount = 8,
        )
    }

    /** Naive reference evaluator preserving original event & condition order without CSE or cost ordering. */
    private fun referenceEvaluateFrame(
        graph: CompiledFrameGraph,
        slotTruth: (slot: Int, gen: Long) -> Boolean,
        gen: Long,
    ): List<Int> {
        val matched = mutableListOf<Int>()
        // Triggers first, then screen events in priority order.
        val order = (0 until graph.eventCount).sortedWith(
            compareBy({ if (graph.eventIsTrigger[it]) 0 else 1 }, { graph.eventPriority[it] }, { it }),
        )
        var stoppedScreen = false
        for (e in order) {
            if (!graph.eventEnabled[e]) continue
            val isTrig = graph.eventIsTrigger[e]
            if (!isTrig && stoppedScreen) continue
            val isOr = graph.eventOperators[e] == 1
            var fulfilled = !isOr
            for (c in graph.eventCondOffsets[e] until graph.eventCondOffsets[e + 1]) {
                val raw = slotTruth(graph.condCanonicalSlot[c], gen)
                val eff = if (graph.condNegated[c]) !raw else raw
                if (isOr) {
                    if (eff) { fulfilled = true; break }
                } else {
                    if (!eff) { fulfilled = false; break }
                }
            }
            if (fulfilled) {
                matched.add(e)
                if (!isTrig && graph.eventStopOnMatch[e]) stoppedScreen = true
            }
        }
        return matched
    }

    @Test
    fun exactSustainedMatchesReferenceAcross40FramesWithCseAndCostOrdering() {
        val graph = buildMixedGraph()
        val bridge = RecordingNativeBridge()
        val engine = SustainedPerformanceEngine(
            config = SustainedConfig(mode = SustainedExecutionMode.EXACT_SUSTAINED, queueCapacity = 4),
            graph = graph,
            nativeBridge = bridge,
        )

        val slotTruth: (Int, Long) -> Boolean = { slot, gen ->
            when (slot) {
                0 -> (gen % 2L) == 0L
                1 -> (gen % 5L) == 0L
                2 -> (gen % 4L) == 0L
                3 -> (gen % 3L) != 0L // negated in event 2
                4 -> (gen % 6L) == 0L
                5 -> (gen % 7L) == 0L // trigger
                6 -> (gen % 8L) == 0L
                else -> false
            }
        }

        for (gen in 1L..40L) {
            val expected = referenceEvaluateFrame(graph, slotTruth, gen)
            val actual = mutableListOf<Int>()
            val submitted = engine.submitFrame(
                generation = gen,
                geometryEpoch = 0L,
                frameWidth = 540,
                frameHeight = 960,
                isSemanticRequired = true,
            )
            assertTrue("frame $gen must be accepted", submitted.accepted)

            val processed = engine.processNextFrame(
                evaluator = object : FrameConditionEvaluator {
                    override fun evaluateSlot(canonicalSlot: Int, tier: Int, frameGeneration: Long, openCvThreads: Int, ncnnThreads: Int): Boolean {
                        assertFalse("disabled event's OCR slot 7 must never run", canonicalSlot == 7)
                        return slotTruth(canonicalSlot, frameGeneration)
                    }

                    override fun onEventMatched(eventIndex: Int, frameGeneration: Long): Boolean {
                        actual.add(eventIndex)
                        return false
                    }
                },
            )
            assertTrue(processed)
            assertEquals("mismatch on frame $gen", expected, actual)
        }

        val snap = engine.telemetrySnapshot()
        assertEquals(40L, snap.framesProcessed)
        assertTrue("expected CSE slot reuse hits", snap.schedulerCseHits > 0L)
        assertEquals(0L, snap.schedulerDeferredEvents)
        assertEquals(0L, snap.arenaOverflows)
        assertEquals(1L, snap.poolMisses) // single 540x960 RGBA buffer reused for all 40 frames
        assertEquals(39L, snap.poolExactHits)
        engine.release()
    }

    @Test
    fun boundedQueueDropsSupersededFramesButProtectsSemanticRequiredFrames() {
        val pool = ReusableFrameBufferPool(maxBytes = 4L * 1024L * 1024L, maxSlots = 8)
        val queue = BoundedFrameQueue(capacity = 3)
        var releasedCount = 0
        val onRelease: (Int) -> Unit = { h -> pool.release(h); releasedCount++ }

        // Submit non-semantic frame 1, then semantic-required frame 2, then non-semantic frames 3..10.
        assertTrue(queue.enqueue(1L, 0L, 100L, isSemanticRequired = false, bufferHandle = pool.acquire(64, 64), onReleaseBuffer = onRelease).accepted)
        assertTrue(queue.enqueue(2L, 0L, 200L, isSemanticRequired = true, bufferHandle = pool.acquire(64, 64), onReleaseBuffer = onRelease).accepted)
        for (gen in 3L..10L) {
            queue.enqueue(gen, 0L, gen * 100L, isSemanticRequired = false, bufferHandle = pool.acquire(64, 64), onReleaseBuffer = onRelease)
        }

        // Frame 2 (semanticRequired) AND the newest frame (10) MUST survive; stale non-semantic frames dropped.
        val out = BoundedFrameQueue.FrameEnvelope()
        val surviving = mutableListOf<Long>()
        while (queue.dequeueInto(out, onRelease)) {
            surviving.add(out.generation)
            onRelease(out.bufferHandle)
        }
        assertEquals(listOf(2L, 10L), surviving)
        assertTrue("stale non-semantic frames must be dropped", queue.droppedSupersededCount >= 8L)
        assertEquals(1L, queue.protectedSemanticCount)
    }

    @Test
    fun rotationEpochAdvancementDropsStaleFramesAndRecyclesBuffers() {
        val graph = buildMixedGraph()
        val engine = SustainedPerformanceEngine(
            config = SustainedConfig(mode = SustainedExecutionMode.EXACT_SUSTAINED, queueCapacity = 4),
            graph = graph,
        )
        assertTrue(engine.submitFrame(1L, geometryEpoch = 0L, frameWidth = 540, frameHeight = 960, isSemanticRequired = true).accepted)
        assertTrue(engine.submitFrame(2L, geometryEpoch = 0L, frameWidth = 540, frameHeight = 960, isSemanticRequired = true).accepted)

        val dropped = engine.onGeometryChanged()
        assertEquals(2, dropped)

        // Late arrival with old epoch 0 is rejected immediately.
        val stale = engine.submitFrame(3L, geometryEpoch = 0L, frameWidth = 540, frameHeight = 960, isSemanticRequired = true)
        assertFalse(stale.accepted)
        assertEquals(1, stale.droppedStaleEpoch)

        // Frame with new epoch 1 (rotated 960x540) reuses the SAME byte-size buffer via capacity hit!
        val fresh = engine.submitFrame(4L, geometryEpoch = 1L, frameWidth = 960, frameHeight = 540, isSemanticRequired = true)
        assertTrue(fresh.accepted)
        val snap = engine.telemetrySnapshot()
        assertEquals(3L, snap.queueDroppedStaleEpoch)
        assertTrue("rotated same-size buffer should reuse existing slot", snap.poolCapacityHits >= 1L)
        engine.release()
    }

    @Test
    fun adaptiveBudgetDefersWhenOverBudgetButNeverStarvesEventsOrTriggers() {
        val graph = buildMixedGraph()
        var fakeNowNs = 0L
        val engine = SustainedPerformanceEngine(
            config = SustainedConfig(
                mode = SustainedExecutionMode.ADAPTIVE_BUDGET_OPT_IN,
                queueCapacity = 2,
                frameBudgetNs = 1_000_000L, // 1 ms budget
                maxStarvationAgeFrames = 2,
            ),
            graph = graph,
            clockNs = { fakeNowNs },
            clockMs = { fakeNowNs / 1_000_000L },
        )

        val triggerEvalFrames = mutableListOf<Long>()
        val event4EvalFrames = mutableListOf<Long>()
        val evaluator = object : FrameConditionEvaluator {
            override fun evaluateSlot(canonicalSlot: Int, tier: Int, frameGeneration: Long, openCvThreads: Int, ncnnThreads: Int): Boolean {
                // Simulate each expensive evaluation consuming 800 us so budget trips mid-frame.
                fakeNowNs += if (tier == ConditionTier.TRIGGER) 100_000L else 800_000L
                if (canonicalSlot == 5) triggerEvalFrames.add(frameGeneration)
                if (canonicalSlot == 6) event4EvalFrames.add(frameGeneration)
                // Make slot 3 true (so Event 2's negated slot 3 is false and doesn't stopOnMatch)
                // and slot 4 true (so Event 4 proceeds past IMAGE to OCR slot 6).
                return canonicalSlot == 3 || canonicalSlot == 4
            }
        }

        for (gen in 1L..10L) {
            engine.submitFrame(gen, geometryEpoch = 0L, frameWidth = 540, frameHeight = 960, isSemanticRequired = true)
            engine.processNextFrame(evaluator = evaluator)
        }

        val snap = engine.telemetrySnapshot()
        assertEquals("trigger MUST run on every single frame", (1L..10L).toList(), triggerEvalFrames)
        assertTrue("expected some non-critical deferrals under tight budget", snap.schedulerDeferredEvents > 0L)
        assertTrue("expected starvation safeguard to force evaluation", snap.schedulerForcedStarvationEvents > 0L)
        assertTrue("max observed starvation age must stay bounded", engine.scheduler.maxObservedStarvationAge() <= 2)
        assertTrue("event 4 must still be evaluated periodically", event4EvalFrames.size >= 3)
        engine.release()
    }

    @Test
    fun thermalGovernorUsesHysteresisAndMemoryTrimWithoutThrashing() {
        val cfg = SustainedConfig(
            mode = SustainedExecutionMode.EXACT_SUSTAINED,
            totalCores = 8,
            bigCoreCount = 2,
            maxSustainedThreads = 4,
            recoveryCooldownMs = 4_000L,
        )
        val controller = ThermalPacingController(cfg)

        val dNone = controller.evaluate(
            AndroidPressureSnapshot(ThermalLevel.NONE, MemoryPressureLevel.NORMAL, timestampMs = 0L, isSimulated = true),
            WorkloadKind.TEMPLATE_LARGE,
        )
        assertEquals(2, dNone.openCvThreads)

        // Tiny color work stays single-threaded even when cool.
        val dTiny = controller.evaluate(
            AndroidPressureSnapshot(ThermalLevel.NONE, MemoryPressureLevel.NORMAL, timestampMs = 100L, isSimulated = true),
            WorkloadKind.TINY_COLOR,
        )
        assertEquals(1, dTiny.openCvThreads)

        // Escalate immediately on SEVERE.
        val dSevere = controller.evaluate(
            AndroidPressureSnapshot(ThermalLevel.SEVERE, MemoryPressureLevel.NORMAL, timestampMs = 200L, isSimulated = true),
            WorkloadKind.TEMPLATE_LARGE,
        )
        assertEquals(ThermalLevel.SEVERE, dSevere.effectiveThermal)
        assertEquals(1, dSevere.openCvThreads)
        assertTrue(dSevere.shouldTrimCaches)

        // Oscillating cool reading inside cooldown MUST hold SEVERE.
        val dHold = controller.evaluate(
            AndroidPressureSnapshot(ThermalLevel.NONE, MemoryPressureLevel.NORMAL, timestampMs = 1_500L, isSimulated = true),
            WorkloadKind.TEMPLATE_LARGE,
        )
        assertEquals(ThermalLevel.SEVERE, dHold.effectiveThermal)
        assertTrue(controller.hysteresisHoldCount >= 1L)

        // After cooldown elapses, steps down one notch (SEVERE -> MODERATE).
        val dStep = controller.evaluate(
            AndroidPressureSnapshot(ThermalLevel.NONE, MemoryPressureLevel.NORMAL, timestampMs = 4_300L, isSimulated = true),
            WorkloadKind.TEMPLATE_LARGE,
        )
        assertEquals(ThermalLevel.MODERATE, dStep.effectiveThermal)
        assertTrue(dStep.openCvThreads <= 2)
    }

    @Test
    fun cancellationStopsFrameEvaluationAndReleasesBuffer() {
        val graph = buildMixedGraph()
        val engine = SustainedPerformanceEngine(
            config = SustainedConfig(mode = SustainedExecutionMode.EXACT_SUSTAINED),
            graph = graph,
        )
        engine.submitFrame(1L, geometryEpoch = 0L, frameWidth = 256, frameHeight = 256, isSemanticRequired = true)
        var calls = 0
        val processed = engine.processNextFrame(
            evaluator = object : FrameConditionEvaluator {
                override fun evaluateSlot(canonicalSlot: Int, tier: Int, frameGeneration: Long, openCvThreads: Int, ncnnThreads: Int): Boolean {
                    calls++
                    return false
                }
            },
            isCancelled = { calls >= 1 },
        )
        assertTrue(processed)
        assertEquals("should stop immediately once cancelled", 1, calls)
        // Re-acquiring same shape must hit the released buffer.
        engine.submitFrame(2L, geometryEpoch = 0L, frameWidth = 256, frameHeight = 256, isSemanticRequired = true)
        assertEquals(1L, engine.telemetrySnapshot().poolExactHits)
        engine.release()
    }
}
