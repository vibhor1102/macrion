/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.engine

import android.graphics.Rect
import android.os.Build
import com.sun.management.ThreadMXBean
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.EventOccurrenceTiming
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugConfigurationLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ConditionProfileRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.CounterValuesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.DebugReportOverviewRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventOccurrencesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventStateRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ProcessingTimingRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ScreenConditionOccurrenceRecorder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DebugEngineBenchmarkTest {

    private data class BenchFixture(
        val scenario: Scenario,
        val events: List<ScreenEvent>,
        val resultsByEvent: List<List<ProcessedConditionResult.Screen>>,
        val counters: List<Counter>,
        val conditionIds: LongArray,
    )

    private fun buildFixture(eventCount: Int = 15, conditionsPerEvent: Int = 4): BenchFixture {
        val scenario = Scenario(Identifier(databaseId = 1), "Bench", 600)
        var nextId = 100L
        val events = mutableListOf<ScreenEvent>()
        val resultsByEvent = mutableListOf<List<ProcessedConditionResult.Screen>>()
        val conditionIds = LongArray(eventCount * conditionsPerEvent)
        var condIdx = 0

        repeat(eventCount) { eIdx ->
            val eventId = Identifier(databaseId = nextId++)
            val conditions = List(conditionsPerEvent) { cIdx ->
                val cId = nextId++
                conditionIds[condIdx++] = cId
                ScreenCondition.Image(
                    id = Identifier(databaseId = cId),
                    eventId = eventId,
                    name = "Cond-$eIdx-$cIdx",
                    threshold = 4,
                    shouldBeDetected = true,
                    priority = cIdx,
                    path = "img_$cId",
                    area = Rect(0, 0, 24, 24),
                    detectionType = EXACT,
                )
            }
            val event = ScreenEvent(
                id = eventId,
                scenarioId = scenario.id,
                name = "Event-$eIdx",
                conditionOperator = AND,
                conditions = conditions,
                priority = eIdx,
                keepDetecting = false,
                cooldownMs = 0,
            )
            events += event
            resultsByEvent += conditions.map { cond ->
                ProcessedConditionResult.Screen(
                    isFulfilled = false,
                    haveBeenDetected = false,
                    condition = cond,
                    confidenceRate = 0.42,
                    position = null,
                    size = null,
                )
            }
        }
        return BenchFixture(scenario, events, resultsByEvent, emptyList(), conditionIds)
    }

    private fun threadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            bean.getThreadAllocatedBytes(Thread.currentThread().id)
        } else {
            -1L
        }
    }

    @Test
    fun benchmarkReportOnlyThroughputAndAllocations() = runThroughputBenchmark(
        label = "BENCH_REPORT_ONLY",
        liveEvents = false,
    )

    @Test
    fun benchmarkReportPlusLiveThroughputAndAllocations() = runThroughputBenchmark(
        label = "BENCH_REPORT_PLUS_LIVE",
        liveEvents = true,
    )

    private fun runThroughputBenchmark(label: String, liveEvents: Boolean) = runTest {
        val fixture = buildFixture(eventCount = 15, conditionsPerEvent = 4)
        val writtenOccurrences = AtomicInteger(0)
        var lastOverview: DebugReportOverview? = null
        val dataSource = mockk<DebugReportLocalDataSource>(relaxed = true) {
            coEvery { startReportWrite() } returns true
            coEvery { writeMessageToReport(any()) } returns true
            coEvery { writeEventOccurrenceToReport(any()) } coAnswers {
                writtenOccurrences.incrementAndGet()
                true
            }
            coEvery { stopReportWrite(any()) } coAnswers {
                lastOverview = firstArg<DebugReportOverview>()
            }
        }
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns true
        }
        val engine = newEngine(StandardTestDispatcher(testScheduler), dataSource, config)

        // Warmup
        runWorkload(engine, fixture, frames = 50, matchEveryNFrames = 10, liveEvents = liveEvents)
        advanceUntilIdle()
        writtenOccurrences.set(0)

        val frames = 1_000
        val expectedMatches = frames / 10
        val allocBefore = threadAllocatedBytes()
        val t0 = System.nanoTime()
        runWorkload(engine, fixture, frames = frames, matchEveryNFrames = 10, liveEvents = liveEvents)
        val tSubmit = System.nanoTime()
        val allocSubmit = threadAllocatedBytes() - allocBefore

        advanceUntilIdle()
        val tDone = System.nanoTime()
        val allocTotal = threadAllocatedBytes() - allocBefore

        println(
            "$label frames=$frames events=15 conds=4 matches=$expectedMatches " +
                "submitMs=${"%.2f".format((tSubmit - t0) / 1_000_000.0)} " +
                "totalMs=${"%.2f".format((tDone - t0) / 1_000_000.0)} " +
                "submitNsPerFrame=${"%.1f".format((tSubmit - t0).toDouble() / frames)} " +
                "totalNsPerFrame=${"%.1f".format((tDone - t0).toDouble() / frames)} " +
                "submitBytesPerFrame=${"%.0f".format(allocSubmit.toDouble() / frames)} " +
                "totalBytesPerFrame=${"%.0f".format(allocTotal.toDouble() / frames)}"
        )

        assertEquals(frames.toLong(), lastOverview?.frameCount)
        assertEquals(expectedMatches, writtenOccurrences.get())
    }

    @Test
    fun benchmarkConditionProfileRecorderLookup() {
        val recorder = ConditionProfileRecorder()
        val count = 128
        val ids = LongArray(count) { 10_000L + it * 17L }
        recorder.start(ids)

        repeat(50_000) { i ->
            recorder.record(ids[i % count], 1_000L + (i and 255), (i and 7) == 0)
        }

        val iterations = 1_000_000
        val allocBefore = threadAllocatedBytes()
        val t0 = System.nanoTime()
        var i = 0
        while (i < iterations) {
            recorder.record(ids[i % count], 1_000L + (i and 255), (i and 7) == 0)
            i++
        }
        val elapsedNs = System.nanoTime() - t0
        val alloc = threadAllocatedBytes() - allocBefore

        println(
            "BENCH_CONDITION_PROFILE count=$count iterations=$iterations " +
                "totalMs=${"%.2f".format(elapsedNs / 1_000_000.0)} " +
                "nsPerRecord=${"%.1f".format(elapsedNs.toDouble() / iterations)} " +
                "allocBytes=$alloc"
        )
        assertEquals(count, recorder.snapshot().size)
    }

    @Test
    fun benchmarkDisabledCancelFastPath() = runTest {
        val dataSource = mockk<DebugReportLocalDataSource>(relaxed = true)
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns false
        }
        val engine = newEngine(StandardTestDispatcher(testScheduler), dataSource, config)

        repeat(1_000) { engine.onEventsProcessingCancelled() }
        advanceUntilIdle()

        val iterations = 50_000
        val allocBefore = threadAllocatedBytes()
        val t0 = System.nanoTime()
        repeat(iterations) { engine.onEventsProcessingCancelled() }
        val tSubmit = System.nanoTime()
        val allocSubmit = threadAllocatedBytes() - allocBefore
        advanceUntilIdle()
        val tDone = System.nanoTime()

        println(
            "BENCH_DISABLED_CANCEL iterations=$iterations " +
                "submitMs=${"%.2f".format((tSubmit - t0) / 1_000_000.0)} " +
                "totalMs=${"%.2f".format((tDone - t0) / 1_000_000.0)} " +
                "submitNsPerOp=${"%.1f".format((tSubmit - t0).toDouble() / iterations)} " +
                "submitBytesPerOp=${"%.0f".format(allocSubmit.toDouble() / iterations)}"
        )
        assertTrue("Expected <1 byte/op (measurement noise only), got $allocSubmit bytes", allocSubmit < iterations)
    }

    private fun runWorkload(
        engine: DebugEngine,
        fixture: BenchFixture,
        frames: Int,
        matchEveryNFrames: Int,
        liveEvents: Boolean,
    ) {
        engine.onSessionStarted(
            scenario = fixture.scenario,
            counters = fixture.counters,
            generateLiveEvents = liveEvents,
            generateReport = true,
            events = fixture.events,
        )
        for (frame in 0 until frames) {
            val shouldMatch = (frame % matchEveryNFrames) == (matchEveryNFrames - 1)
            engine.onFrameProcessingStarted()
            for (eIdx in fixture.events.indices) {
                val event = fixture.events[eIdx]
                val results = fixture.resultsByEvent[eIdx]
                val fulfilled = shouldMatch && eIdx == fixture.events.lastIndex
                engine.onEventProcessingStarted(event)
                for (cIdx in results.indices) {
                    val res = results[cIdx]
                    engine.onScreenConditionProcessingStarted()
                    engine.onScreenConditionProcessingCompleted(res)
                    engine.onConditionChecked(res.condition.getValidId(), 150_000L, fulfilled)
                }
                engine.onEventProcessingCompleted(event, fulfilled, results)
                if (fulfilled) {
                    engine.onEventActionsExecuted(
                        event = event,
                        results = results,
                        timing = EventOccurrenceTiming(
                            detectedAtNs = frame * 16_000_000L,
                            actionsCompletedAtNs = frame * 16_000_000L + 500_000L,
                        ),
                    )
                }
            }
            engine.onFrameProcessingCompleted()
            engine.onDetectionLoopProcessed(12_000_000L)
        }
        engine.onReportSessionEnded(frames * 16_000_000L)
        engine.onSessionEnded()
    }

    private fun newEngine(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        dataSource: DebugReportLocalDataSource,
        config: DebugConfigurationLocalDataSource,
    ) = DebugEngine(
        ioDispatcher = dispatcher,
        debugReportLocalDataSource = dataSource,
        debugConfigurationDataSource = config,
        overviewRecorder = DebugReportOverviewRecorder(),
        eventOccurrencesRecorder = EventOccurrencesRecorder(),
        screenConditionOccurrenceRecorder = ScreenConditionOccurrenceRecorder(),
        counterValuesRecorder = CounterValuesRecorder(),
        eventStateRecorder = EventStateRecorder(),
        conditionProfileRecorder = ConditionProfileRecorder(),
        processingTimingRecorder = ProcessingTimingRecorder(),
    )
}
