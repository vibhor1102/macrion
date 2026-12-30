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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
    fun benchmarkEndToEnd20kAnd100k() = runBlocking {
        runScaleBenchmark(occurrenceCount = 20_000, runRepoUseCases = true)
        runScaleBenchmark(occurrenceCount = 100_000, runRepoUseCases = false)
    }

    private suspend fun runScaleBenchmark(occurrenceCount: Int, runRepoUseCases: Boolean) {
        val counterNames = List(8) { "counter_${it}_metric_name" }
        val initialEvents = List(24) { i ->
            DebugInitialEvent(100L + i, "Event_$i", if (i < 18) i else null, i % 2 == 0)
        }
        val overview = DebugReportOverview(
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

        val legacyDir = tempDir.newFolder("e2e-legacy-$occurrenceCount")
        val v2Dir = tempDir.newFolder("e2e-v2-$occurrenceCount")
        val legacy = DebugReportLocalDataSource(legacyDir, DebugReportStorageMode.LEGACY_PROTO)
        val v2Cold = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2, maxCachedChunks = 0)

        // Stream-generate occurrences so the benchmark itself doesn't hold all 100k inputs twice.
        val heapBeforeLegacyWrite = settledUsedBytes()
        val legacyWriteNs = measureNanoTime {
            assertTrue(legacy.startReportWrite())
            assertTrue(legacy.writeMessageToReport(countersInit))
            for (i in 0 until occurrenceCount) {
                legacy.writeEventOccurrenceToReport(makeOccurrence(i, counterNames))
            }
            assertTrue(legacy.writeMessageToReport(conditionProfile))
            legacy.stopReportWrite(overview)
        }
        val heapAfterLegacyWrite = settledUsedBytes()

        val heapBeforeV2Write = settledUsedBytes()
        val v2WriteNs = measureNanoTime {
            assertTrue(v2Cold.startReportWrite())
            assertTrue(v2Cold.writeMessageToReport(countersInit))
            for (i in 0 until occurrenceCount) {
                v2Cold.writeEventOccurrenceToReport(makeOccurrence(i, counterNames))
            }
            assertTrue(v2Cold.writeMessageToReport(conditionProfile))
            v2Cold.stopReportWrite(overview)
        }
        val heapAfterV2Write = settledUsedBytes()

        // Measure retained heap of full activity vs bounded paged session.
        val retainedLegacyActivity = requireNotNull(legacy.readActivity())
        val heapLegacyActivityBytes = (settledUsedBytes() - heapAfterV2Write).coerceAtLeast(0L)
        @Suppress("UNUSED_VARIABLE")
        val keepLegacyAlive = retainedLegacyActivity.occurrences.size

        // Reopen a fresh cached session against the completed v2 report.
        val v2Cached = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2, maxCachedChunks = 4)

        // Trigger v2 cached session page read (holds <= 4 decoded chunks).
        val v2PageIndex = (occurrenceCount * 9) / 10
        val v2ProbeIdx = occurrenceCount - 500
        val v2Filter = DebugReportOccurrenceFilter(minTimestampMs = (occurrenceCount - occurrenceCount / 10) * 20L)

        // Equal-work parity check
        assertEquals(legacy.readOccurrenceWindow(v2PageIndex, 50), v2Cached.readOccurrenceWindow(v2PageIndex, 50))
        assertEquals(legacy.queryCounterStateAt(v2ProbeIdx), v2Cached.queryCounterStateAt(v2ProbeIdx))
        assertEquals(legacy.queryEventStateAt(v2ProbeIdx, initialEvents), v2Cached.queryEventStateAt(v2ProbeIdx, initialEvents))

        val legacyBytes = legacyDir.resolve("DebugReportMessages.pb").length()
        val v2Bytes = v2Dir.resolve("DebugReportMessages.midr").length()

        val runs = if (occurrenceCount >= 100_000) 3 else 5
        val warmup = 1

        val legacyTimingsNs = medianNs(warmup, runs) { legacy.readConditionTimings() }
        val v2ColdTimingsNs = medianNs(warmup, runs) { v2Cold.readConditionTimings() }
        val v2CachedTimingsNs = medianNs(warmup, runs) { v2Cached.readConditionTimings() }

        val legacySummariesNs = medianNs(warmup, runs) { legacy.readEventSummaries() }
        val v2ColdSummariesNs = medianNs(warmup, runs) { v2Cold.readEventSummaries() }
        val v2CachedSummariesNs = medianNs(warmup, runs) { v2Cached.readEventSummaries() }

        val legacyWindowNs = medianNs(warmup, runs) { legacy.readOccurrenceWindow(v2PageIndex, 50) }
        val v2ColdWindowNs = medianNs(warmup, runs) { v2Cold.readOccurrenceWindow(v2PageIndex, 50) }
        val v2CachedWindowNs = medianNs(warmup, runs) { v2Cached.readOccurrenceWindow(v2PageIndex, 50) }
        val v2SummaryWinNs = medianNs(warmup, runs) { v2Cached.readOccurrenceSummaryWindow(v2PageIndex, 50) }

        val legacyFilterNs = medianNs(warmup, runs) { legacy.readFilteredWindow(v2Filter, 0, 50) }
        val v2ColdFilterNs = medianNs(warmup, runs) { v2Cold.readFilteredWindow(v2Filter, 0, 50) }
        val v2CachedFilterNs = medianNs(warmup, runs) { v2Cached.readFilteredWindow(v2Filter, 0, 50) }

        val legacyCounterNs = medianNs(warmup, runs) { legacy.queryCounterStateAt(v2ProbeIdx) }
        val v2ColdCounterNs = medianNs(warmup, runs) { v2Cold.queryCounterStateAt(v2ProbeIdx) }
        val v2CachedCounterNs = medianNs(warmup, runs) { v2Cached.queryCounterStateAt(v2ProbeIdx) }

        val legacyEventNs = medianNs(warmup, runs) { legacy.queryEventStateAt(v2ProbeIdx, initialEvents) }
        val v2ColdEventNs = medianNs(warmup, runs) { v2Cold.queryEventStateAt(v2ProbeIdx, initialEvents) }
        val v2CachedEventNs = medianNs(warmup, runs) { v2Cached.queryEventStateAt(v2ProbeIdx, initialEvents) }

        println("=== MIDR v2 End-to-End Benchmark (N=$occurrenceCount, warm FS cache; cold=uncached reader session) ===")
        println(String.format(Locale.US, "Disk size:            legacy=%d B  v2=%d B (%.2fx smaller)", legacyBytes, v2Bytes, legacyBytes.toDouble() / v2Bytes))
        println(String.format(Locale.US, "Write + publish:      legacy=%.2f ms  v2=%.2f ms (%.2fx faster)", legacyWriteNs / 1e6, v2WriteNs / 1e6, legacyWriteNs.toDouble() / v2WriteNs))
        println(String.format(Locale.US, "Write heap delta:     legacy=%+.2f MiB  v2=%+.2f MiB", (heapAfterLegacyWrite - heapBeforeLegacyWrite) / 1048576.0, (heapAfterV2Write - heapBeforeV2Write) / 1048576.0))
        println(String.format(Locale.US, "Full activity heap:   legacy≈%.2f MiB (retained %d rows)", heapLegacyActivityBytes / 1048576.0, keepLegacyAlive))
        printRow("readConditionTimings", legacyTimingsNs, v2ColdTimingsNs, v2CachedTimingsNs)
        printRow("readEventSummaries", legacySummariesNs, v2ColdSummariesNs, v2CachedSummariesNs)
        printRow("readOccurrenceWindow", legacyWindowNs, v2ColdWindowNs, v2CachedWindowNs)
        println(String.format(Locale.US, "%-22s v2-summary-win=%8.4f ms (no sublist allocs)", "summaryWindow(50)", v2SummaryWinNs / 1e6))
        printRow("readFilteredWin(50)", legacyFilterNs, v2ColdFilterNs, v2CachedFilterNs)
        printRow("queryCounterStateAt", legacyCounterNs, v2ColdCounterNs, v2CachedCounterNs)
        printRow("queryEventStateAt", legacyEventNs, v2ColdEventNs, v2CachedEventNs)

        if (runRepoUseCases) {
            val engine = mockk<DebugEngine> {
                every { isDebuggingSession } returns MutableStateFlow(false)
                every { lastEventProcessed } returns MutableStateFlow(null)
            }
            val legacyRepo = DebuggingRepositoryImpl(Dispatchers.IO, engine, mockk(relaxed = true), legacy)
            val counterUseCase = GetDebugOccurrenceAllCounterStateUseCase(legacyRepo)
            val eventUseCase = GetDebugOccurrenceAllEventStateUseCase(mockk(relaxed = true), legacyRepo)
            val selection = DebugReportOccurrenceSelection(
                scenarioId = overview.scenarioId,
                index = v2ProbeIdx,
                occurrence = retainedLegacyActivity.occurrences[v2ProbeIdx],
                reportRevision = legacy.reportRevision.value,
            )
            // Measure real repository + use-case linear replay (warm in-memory cache!) vs v2 cached session.
            val legacyUcCounterNs = medianNs(warmup, runs) { counterUseCase(selection).first() }
            val legacyUcEventNs = medianNs(warmup, runs) { eventUseCase(selection).first() }
            println(String.format(Locale.US, "UseCase counter (mem) legacy=%.3f ms  v2-cached=%.4f ms (%.1fx)", legacyUcCounterNs / 1e6, v2CachedCounterNs / 1e6, legacyUcCounterNs.toDouble() / v2CachedCounterNs))
            println(String.format(Locale.US, "UseCase event   (mem) legacy=%.3f ms  v2-cached=%.4f ms (%.1fx)", legacyUcEventNs / 1e6, v2CachedEventNs / 1e6, legacyUcEventNs.toDouble() / v2CachedEventNs))
        }

        v2Cached.closeSession()
    }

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

    private fun printRow(label: String, legacyNs: Long, v2ColdNs: Long, v2CachedNs: Long) {
        println(
            String.format(
                Locale.US,
                "%-22s legacy=%7.2f ms  v2-cold=%7.3f ms (%6.1fx)  v2-cached=%7.4f ms (%7.1fx)",
                label,
                legacyNs / 1e6,
                v2ColdNs / 1e6,
                legacyNs.toDouble() / v2ColdNs.coerceAtLeast(1L),
                v2CachedNs / 1e6,
                legacyNs.toDouble() / v2CachedNs.coerceAtLeast(1L),
            ),
        )
    }
}
