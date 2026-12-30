/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import android.os.Build
import io.github.vibhor1102.macrion.core.smart.debugging.ConditionProfileMessageKt.conditionProfileEntry
import io.github.vibhor1102.macrion.core.smart.debugging.CountersInitMessageKt.counterInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.conditionProfileMessage
import io.github.vibhor1102.macrion.core.smart.debugging.countersInitMessage
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.debugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepositoryImpl
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase.GetDebugOccurrenceAllCounterStateUseCase
import io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase.GetDebugOccurrenceAllEventStateUseCase
import io.github.vibhor1102.macrion.core.smart.debugging.engine.DebugEngine
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.system.measureNanoTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class IndexedDebugReportEndToEndBenchmarkTest {
    @get:Rule val tempDir = TemporaryFolder()

    @Test
    fun benchmarkFairRepoEndToEnd20kAnd100k() = runBlocking {
        // Warm up both writers on a tiny fixture before measuring so classloading/JIT do not bias ordering.
        runWriteWarmup()
        runScaleBenchmark(occurrenceCount = 20_000)
        runScaleBenchmark(occurrenceCount = 100_000)
    }

    private suspend fun runWriteWarmup() {
        val counterNames = List(4) { "warm_c$it" }
        val overview = makeOverview(200, counterNames, emptyList())
        val initMsg = debugReportMessage {
            countersInitMessage = countersInitMessage {
                initialValues.add(counterInitialValues { name = counterNames[0]; initialValue = 1.0 })
            }
        }
        val profileMsg = debugReportMessage {
            conditionProfileMessage = conditionProfileMessage {
                entries.add(conditionProfileEntry { conditionId = 1L; checkCount = 1L })
            }
        }
        val legacy = DebugReportLocalDataSource(tempDir.newFolder("warm-legacy"), DebugReportStorageMode.LEGACY_PROTO)
        val v2 = DebugReportLocalDataSource(tempDir.newFolder("warm-v2"), DebugReportStorageMode.INDEXED_V2)
        for (store in listOf(legacy, v2)) {
            assertTrue(store.startReportWrite())
            assertTrue(store.writeMessageToReport(initMsg))
            for (i in 0 until 200) store.writeEventOccurrenceToReport(makeOccurrence(i, counterNames))
            assertTrue(store.writeMessageToReport(profileMsg))
            store.stopReportWrite(overview)
        }
        v2.closeSession()
    }

    private suspend fun runScaleBenchmark(occurrenceCount: Int) {
        val counterNames = List(8) { "counter_${it}_metric_name" }
        val initialEvents = List(24) { i ->
            DebugInitialEvent(100L + i, "Event_$i", if (i < 18) i else null, i % 2 == 0)
        }
        val overview = makeOverview(occurrenceCount, counterNames, initialEvents)
        val countersInit = debugReportMessage {
            countersInitMessage = countersInitMessage {
                initialValues.addAll(counterNames.mapIndexed { idx, name ->
                    counterInitialValues { this.name = name; initialValue = idx.toDouble() }
                })
            }
        }
        val conditionProfile = debugReportMessage {
            relativeTimestampMs = occurrenceCount * 20L
            conditionProfileMessage = conditionProfileMessage {
                entries.addAll(List(64) { i ->
                    conditionProfileEntry {
                        conditionId = 1_000L + i
                        checkCount = 50_000L + i
                        fulfilledCount = 1_000L + i
                        totalDurationNs = 200_000_000L + i * 1_000_000L
                        minDurationNs = 15_000L
                        maxDurationNs = 4_000_000L
                    }
                })
            }
        }

        val legacyDir = tempDir.newFolder("fair-legacy-$occurrenceCount")
        val v2Dir = tempDir.newFolder("fair-v2-$occurrenceCount")
        val legacy = DebugReportLocalDataSource(legacyDir, DebugReportStorageMode.LEGACY_PROTO)
        val v2Cold = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2, maxCachedChunks = 0)

        val v2WriteNs = measureNanoTime {
            assertTrue(v2Cold.startReportWrite())
            assertTrue(v2Cold.writeMessageToReport(countersInit))
            for (i in 0 until occurrenceCount) v2Cold.writeEventOccurrenceToReport(makeOccurrence(i, counterNames))
            assertTrue(v2Cold.writeMessageToReport(conditionProfile))
            v2Cold.stopReportWrite(overview)
        }
        val legacyWriteNs = measureNanoTime {
            assertTrue(legacy.startReportWrite())
            assertTrue(legacy.writeMessageToReport(countersInit))
            for (i in 0 until occurrenceCount) legacy.writeEventOccurrenceToReport(makeOccurrence(i, counterNames))
            assertTrue(legacy.writeMessageToReport(conditionProfile))
            legacy.stopReportWrite(overview)
        }

        val v2Session = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2, maxCachedChunks = 4)
        val v2PageIndex = (occurrenceCount * 9) / 10
        val v2ProbeIdx = occurrenceCount - 500
        val v2Filter = DebugReportOccurrenceFilter(minTimestampMs = (occurrenceCount - occurrenceCount / 10) * 20L)

        // Honest whole-report retained heap: legacy full DebugReportActivity vs v2 entire session
        // (including parsed stringDict, chunkIndex, checkpoints, overview, summaries, profiles, and 4 cached chunks).
        val baseHeapLegacy = settledUsedBytes()
        val retainedLegacyActivity = requireNotNull(legacy.readActivity())
        val legacyRetainedBytes = (settledUsedBytes() - baseHeapLegacy).coerceAtLeast(0L)
        @Suppress("UNUSED_VARIABLE")
        val keepLegacy = retainedLegacyActivity.occurrences.size

        val baseHeapV2 = settledUsedBytes()
        val v2Overview = v2Session.readOverview()
        val v2Timings = v2Session.readConditionTimings()
        val v2Summaries = v2Session.readEventSummaries()
        val v2Page = v2Session.readOccurrenceWindow(v2PageIndex, 50)
        val v2Counter = v2Session.queryCounterStateAt(v2ProbeIdx)
        val v2Event = v2Session.queryEventStateAt(v2ProbeIdx, initialEvents)
        val v2SessionRetainedBytes = (settledUsedBytes() - baseHeapV2).coerceAtLeast(0L)
        @Suppress("UNUSED_VARIABLE")
        val keepV2 = (v2Overview?.scenarioId ?: 0L) + (v2Timings?.profiles?.size ?: 0) +
            (v2Summaries?.size ?: 0) + (v2Page?.size ?: 0) + (v2Counter?.size ?: 0) + (v2Event?.size ?: 0)

        // Apples-to-apples repository + Flow + UseCase interface parity for BOTH formats.
        val engine = mockk<DebugEngine> {
            every { isDebuggingSession } returns MutableStateFlow(false)
            every { lastEventProcessed } returns MutableStateFlow(null)
        }
        val legacyRepo = DebuggingRepositoryImpl(Dispatchers.IO, engine, mockk(relaxed = true), legacy)
        val v2ColdRepo = DebuggingRepositoryImpl(Dispatchers.IO, engine, mockk(relaxed = true), v2Cold)
        val v2SessionRepo = DebuggingRepositoryImpl(Dispatchers.IO, engine, mockk(relaxed = true), v2Session)

        val legacyCounterUC = GetDebugOccurrenceAllCounterStateUseCase(legacyRepo)
        val legacyEventUC = GetDebugOccurrenceAllEventStateUseCase(mockk(relaxed = true), legacyRepo)
        val v2ColdCounterUC = GetDebugOccurrenceAllCounterStateUseCase(v2ColdRepo)
        val v2ColdEventUC = GetDebugOccurrenceAllEventStateUseCase(mockk(relaxed = true), v2ColdRepo)
        val v2SessionCounterUC = GetDebugOccurrenceAllCounterStateUseCase(v2SessionRepo)
        val v2SessionEventUC = GetDebugOccurrenceAllEventStateUseCase(mockk(relaxed = true), v2SessionRepo)

        val probeOccurrence = retainedLegacyActivity.occurrences[v2ProbeIdx]
        val legacySelection = DebugReportOccurrenceSelection(overview.scenarioId, v2ProbeIdx, probeOccurrence, legacy.reportRevision.value)
        val v2ColdSelection = DebugReportOccurrenceSelection(overview.scenarioId, v2ProbeIdx, probeOccurrence, v2Cold.reportRevision.value)
        val v2SessionSelection = DebugReportOccurrenceSelection(overview.scenarioId, v2ProbeIdx, probeOccurrence, v2Session.reportRevision.value)

        // Strict parity through the real UseCase APIs!
        assertEquals(legacyCounterUC(legacySelection).first(), v2ColdCounterUC(v2ColdSelection).first())
        assertEquals(legacyCounterUC(legacySelection).first(), v2SessionCounterUC(v2SessionSelection).first())
        assertEquals(legacyEventUC(legacySelection).first(), v2ColdEventUC(v2ColdSelection).first())
        assertEquals(legacyEventUC(legacySelection).first(), v2SessionEventUC(v2SessionSelection).first())

        val warmup = 2
        val runs = 5

        // Data-source queries (legacy cold disk vs v2 cold uncached vs v2 persistent session)
        val legacyTimingsNs = medianNs(warmup, runs) { legacy.readConditionTimings() }
        val v2ColdTimingsNs = medianNs(warmup, runs) { v2Cold.readConditionTimings() }
        val v2SessionTimingsNs = medianNs(warmup, runs) { v2Session.readConditionTimings() }

        val legacySummariesNs = medianNs(warmup, runs) { legacy.readEventSummaries() }
        val v2ColdSummariesNs = medianNs(warmup, runs) { v2Cold.readEventSummaries() }
        val v2SessionSummariesNs = medianNs(warmup, runs) { v2Session.readEventSummaries() }

        val legacyWindowNs = medianNs(warmup, runs) { legacy.readOccurrenceWindow(v2PageIndex, 50) }
        val v2ColdWindowNs = medianNs(warmup, runs) { v2Cold.readOccurrenceWindow(v2PageIndex, 50) }
        val v2SessionWindowNs = medianNs(warmup, runs) { v2Session.readOccurrenceWindow(v2PageIndex, 50) }

        val legacyFilterNs = medianNs(warmup, runs) { legacy.readFilteredWindow(v2Filter, 0, 50) }
        val v2ColdFilterNs = medianNs(warmup, runs) { v2Cold.readFilteredWindow(v2Filter, 0, 50) }
        val v2SessionFilterNs = medianNs(warmup, runs) { v2Session.readFilteredWindow(v2Filter, 0, 50) }

        // Apples-to-apples UseCase timings:
        // 1) legacy-cold-uc: standalone .first() (WhileSubscribed expires replay cache, re-reads from disk)
        val legacyColdCounterUcNs = medianNs(warmup, runs) { legacyCounterUC(legacySelection).first() }
        val legacyColdEventUcNs = medianNs(warmup, runs) { legacyEventUC(legacySelection).first() }

        // 2) legacy-warm-mem: live collector keeps DebugReportActivity cached in RAM inside DebuggingRepositoryImpl
        val (legacyWarmMemCounterUcNs, legacyWarmMemEventUcNs) = coroutineScope {
            val legacyKeepAlive = launch(Dispatchers.IO) { legacyRepo.getLastReportActivity().collect {} }
            legacyRepo.getLastReportActivity().first { it != null }
            val counterNs = medianNs(warmup, runs) { legacyCounterUC(legacySelection).first() }
            val eventNs = medianNs(warmup, runs) { legacyEventUC(legacySelection).first() }
            legacyKeepAlive.cancel()
            counterNs to eventNs
        }

        val v2ColdCounterUcNs = medianNs(warmup, runs) { v2ColdCounterUC(v2ColdSelection).first() }
        val v2SessionCounterUcNs = medianNs(warmup, runs) { v2SessionCounterUC(v2SessionSelection).first() }
        val v2ColdEventUcNs = medianNs(warmup, runs) { v2ColdEventUC(v2ColdSelection).first() }
        val v2SessionEventUcNs = medianNs(warmup, runs) { v2SessionEventUC(v2SessionSelection).first() }

        val legacyBytes = legacyDir.resolve("DebugReportMessages.pb").length()
        val v2Bytes = v2Dir.resolve("DebugReportMessages.midr").length()

        println("=== Fair Repo/UseCase Benchmark (N=$occurrenceCount, warmup=$warmup runs=$runs, warm OS page cache) ===")
        println(String.format(Locale.US, "Disk size:               legacy=%d B  v2=%d B (%.2fx smaller)", legacyBytes, v2Bytes, legacyBytes.toDouble() / v2Bytes))
        println(String.format(Locale.US, "Write+fsync+publish:     legacy=%.2f ms  v2=%.2f ms (%.2fx)", legacyWriteNs / 1e6, v2WriteNs / 1e6, legacyWriteNs.toDouble() / v2WriteNs))
        println(String.format(Locale.US, "Whole-report heap (approx): legacy=%.2f MiB  v2-session=%.2f MiB (incl. ALL indices/metadata/4 chunks)", legacyRetainedBytes / 1048576.0, v2SessionRetainedBytes / 1048576.0))
        printRow("readConditionTimings", legacyTimingsNs, v2ColdTimingsNs, v2SessionTimingsNs)
        printRow("readEventSummaries", legacySummariesNs, v2ColdSummariesNs, v2SessionSummariesNs)
        printRow("readOccurrenceWindow", legacyWindowNs, v2ColdWindowNs, v2SessionWindowNs)
        printRow("readFilteredWin(50)", legacyFilterNs, v2ColdFilterNs, v2SessionFilterNs)
        printRow("UseCase.counter(cold)", legacyColdCounterUcNs, v2ColdCounterUcNs, v2SessionCounterUcNs, legacyLabel = "legacy-cold-uc")
        printRow("UseCase.counter(warm)", legacyWarmMemCounterUcNs, v2ColdCounterUcNs, v2SessionCounterUcNs, legacyLabel = "legacy-warm-mem")
        printRow("UseCase.event(cold)", legacyColdEventUcNs, v2ColdEventUcNs, v2SessionEventUcNs, legacyLabel = "legacy-cold-uc")
        printRow("UseCase.event(warm)", legacyWarmMemEventUcNs, v2ColdEventUcNs, v2SessionEventUcNs, legacyLabel = "legacy-warm-mem")

        v2Session.closeSession()
    }

    private fun makeOverview(
        occurrenceCount: Int,
        counterNames: List<String>,
        initialEvents: List<DebugInitialEvent>,
    ): DebugReportOverview = DebugReportOverview(
        scenarioId = 1L,
        duration = (occurrenceCount * 20L).milliseconds,
        frameCount = occurrenceCount.toLong(),
        averageFrameProcessingDuration = 12.milliseconds,
        imageEventFulfilledCount = occurrenceCount * 3 / 4,
        triggerEventFulfilledCount = occurrenceCount / 4,
        counterNames = counterNames.toSet(),
        activeDetectionDuration = (occurrenceCount * 15_000_000L).nanoseconds,
        executionLimiterWaitDuration = (occurrenceCount * 5_000_000L).nanoseconds,
        initialEvents = initialEvents,
    )

    private fun makeOccurrence(i: Int, counterNames: List<String>): DebugReportEventOccurrence {
        val ts = i * 20L
        val eventId = 100L + (i % 24)
        val counterChanges = if (i % 2 == 0) {
            listOf(DebugReportActionResult.CounterChange(counterNames[i % counterNames.size], (i / 2).toDouble(), (i / 2 + 1).toDouble()))
        } else emptyList()
        val eventStateChanges = if (i % 5 == 0) {
            listOf(DebugReportActionResult.EventStateChange(100L + ((i + 3) % 24), (i / 5) % 2 == 0))
        } else emptyList()
        return if (i % 4 == 0) {
            DebugReportEventOccurrence.TriggerEvent(
                eventId = eventId,
                relativeTimestampMs = ts,
                detectedAtNs = ts * 1_000_000L,
                actionsCompletedAtNs = ts * 1_000_000L + 500_000L,
                conditionsResults = List(2) { c -> DebugReportConditionResult.TriggerCondition(2_000L + c, c == 0) },
                counterChanges = counterChanges,
                eventStateChanges = eventStateChanges,
            )
        } else {
            DebugReportEventOccurrence.ScreenEvent(
                eventId = eventId,
                relativeTimestampMs = ts,
                detectedAtNs = ts * 1_000_000L,
                actionsCompletedAtNs = ts * 1_000_000L + 2_000_000L,
                conditionsResults = List(3) { c ->
                    DebugReportConditionResult.ScreenCondition(1_000L + (i % 64), true, (c + 1L) * 2L, 92.5 + c)
                },
                counterChanges = counterChanges,
                eventStateChanges = eventStateChanges,
                frameNumber = i.toLong() + 1L,
            )
        }
    }

    private fun settledUsedBytes(): Long {
        System.gc()
        Thread.sleep(20)
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private suspend inline fun medianNs(warmup: Int, runs: Int, block: () -> Unit): Long {
        repeat(warmup) { block() }
        val samples = LongArray(runs) { measureNanoTime { block() } }
        samples.sort()
        return samples[runs / 2]
    }

    private fun printRow(
        label: String,
        legacyNs: Long,
        v2ColdNs: Long,
        v2SessionNs: Long,
        legacyLabel: String = "legacy",
    ) {
        println(
            String.format(
                Locale.US,
                "%-22s %s=%7.2f ms  v2-cold=%7.3f ms (%6.1fx)  v2-session=%7.3f ms (%7.1fx)",
                label,
                legacyLabel,
                legacyNs / 1e6,
                v2ColdNs / 1e6,
                legacyNs.toDouble() / v2ColdNs.coerceAtLeast(1L),
                v2SessionNs / 1e6,
                legacyNs.toDouble() / v2SessionNs.coerceAtLeast(1L),
            ),
        )
    }
}
