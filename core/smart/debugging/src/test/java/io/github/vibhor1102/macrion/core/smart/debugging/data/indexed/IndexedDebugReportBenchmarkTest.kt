/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import android.os.Build
import io.github.vibhor1102.macrion.core.smart.debugging.ConditionProfileMessageKt.conditionProfileEntry
import io.github.vibhor1102.macrion.core.smart.debugging.CountersInitMessageKt.counterInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.conditionProfileMessage
import io.github.vibhor1102.macrion.core.smart.debugging.countersInitMessage
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.debugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import kotlinx.coroutines.test.runTest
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
class IndexedDebugReportBenchmarkTest {
    @get:Rule val tempDir = TemporaryFolder()

    @Test
    fun benchmarkLegacyProtoVsIndexedV2() = runTest {
        val occurrenceCount = 20_000
        val counterNames = listOf(
            "enemy_hp_percent",
            "retry_attempt_count",
            "loot_gold_total",
            "combo_streak_length",
            "stamina_remaining_ratio",
            "quest_stage_index",
            "popup_dismiss_count",
            "session_error_counter",
        )
        val initialEvents = List(24) { i ->
            DebugInitialEvent(
                id = 100L + i,
                name = "Event_$i",
                screenPriority = if (i < 18) i else null,
                enabledOnStart = i % 2 == 0,
            )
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
            relativeTimestampMs = 0L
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
        val occurrences = List(occurrenceCount) { i ->
            val ts = i * 20L
            val eventId = 100L + (i % 24)
            val counterChanges = if (i % 2 == 0) {
                listOf(
                    DebugReportActionResult.CounterChange(
                        counterName = counterNames[i % counterNames.size],
                        previousValue = (i / 2).toDouble(),
                        newValue = (i / 2 + 1).toDouble(),
                    ),
                )
            } else emptyList()
            val eventStateChanges = if (i % 5 == 0) {
                listOf(
                    DebugReportActionResult.EventStateChange(
                        eventId = 100L + ((i + 3) % 24),
                        newValue = (i / 5) % 2 == 0,
                    ),
                )
            } else emptyList()

            if (i % 4 == 0) {
                DebugReportEventOccurrence.TriggerEvent(
                    eventId = eventId,
                    relativeTimestampMs = ts,
                    detectedAtNs = ts * 1_000_000L,
                    actionsCompletedAtNs = ts * 1_000_000L + 500_000L,
                    conditionsResults = List(2) { c ->
                        DebugReportConditionResult.TriggerCondition(2_000L + c, c == 0)
                    },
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
                        DebugReportConditionResult.ScreenCondition(
                            conditionId = 1_000L + (i % 64),
                            isFulFilled = true,
                            detectionDurationMs = (c + 1L) * 2L,
                            confidenceRate = 92.5 + c,
                        )
                    },
                    counterChanges = counterChanges,
                    eventStateChanges = eventStateChanges,
                    frameNumber = i.toLong() + 1L,
                )
            }
        }

        val legacyDir = tempDir.newFolder("bench-legacy")
        val v2Dir = tempDir.newFolder("bench-v2")
        val legacy = DebugReportLocalDataSource(legacyDir, DebugReportStorageMode.LEGACY_PROTO)
        val v2 = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2)

        val legacyWriteNs = measureNanoTime {
            assertTrue(legacy.startReportWrite())
            assertTrue(legacy.writeMessageToReport(countersInit))
            occurrences.forEach { legacy.writeEventOccurrenceToReport(it) }
            assertTrue(legacy.writeMessageToReport(conditionProfile))
            legacy.stopReportWrite(overview)
        }
        val v2WriteNs = measureNanoTime {
            assertTrue(v2.startReportWrite())
            assertTrue(v2.writeMessageToReport(countersInit))
            occurrences.forEach { v2.writeEventOccurrenceToReport(it) }
            assertTrue(v2.writeMessageToReport(conditionProfile))
            v2.stopReportWrite(overview)
        }

        val legacyBytes = legacyDir.resolve("DebugReportMessages.pb").length()
        val v2Bytes = v2Dir.resolve("DebugReportMessages.midr").length()

        // Equal-work parity assertions before timing reads
        assertEquals(legacy.readConditionTimings(), v2.readConditionTimings())
        assertEquals(legacy.readEventSummaries(), v2.readEventSummaries())
        assertEquals(legacy.readOccurrenceWindow(18_000, 50), v2.readOccurrenceWindow(18_000, 50))
        val timeFilter = DebugReportOccurrenceFilter(minTimestampMs = (occurrenceCount - 2_000) * 20L)
        assertEquals(legacy.readFilteredOccurrences(timeFilter), v2.readFilteredOccurrences(timeFilter))
        assertEquals(legacy.queryCounterStateAt(19_500), v2.queryCounterStateAt(19_500))
        assertEquals(legacy.queryEventStateAt(19_500, initialEvents), v2.queryEventStateAt(19_500, initialEvents))

        val legacyTimingsNs = medianNs(warmup = 2, runs = 5) { legacy.readConditionTimings() }
        val v2TimingsNs = medianNs(warmup = 2, runs = 5) { v2.readConditionTimings() }

        val legacySummariesNs = medianNs(warmup = 2, runs = 5) { legacy.readEventSummaries() }
        val v2SummariesNs = medianNs(warmup = 2, runs = 5) { v2.readEventSummaries() }

        val legacyWindowNs = medianNs(warmup = 2, runs = 5) { legacy.readOccurrenceWindow(18_000, 50) }
        val v2WindowNs = medianNs(warmup = 2, runs = 5) { v2.readOccurrenceWindow(18_000, 50) }

        val legacyFilterNs = medianNs(warmup = 2, runs = 5) { legacy.readFilteredOccurrences(timeFilter) }
        val v2FilterNs = medianNs(warmup = 2, runs = 5) { v2.readFilteredOccurrences(timeFilter) }

        val legacyCounterNs = medianNs(warmup = 2, runs = 5) { legacy.queryCounterStateAt(19_500) }
        val v2CounterNs = medianNs(warmup = 2, runs = 5) { v2.queryCounterStateAt(19_500) }

        val legacyEventNs = medianNs(warmup = 2, runs = 5) { legacy.queryEventStateAt(19_500, initialEvents) }
        val v2EventNs = medianNs(warmup = 2, runs = 5) { v2.queryEventStateAt(19_500, initialEvents) }

        val legacyFullReadNs = medianNs(warmup = 2, runs = 5) { legacy.readActivity() }
        val v2FullReadNs = medianNs(warmup = 2, runs = 5) { v2.readActivity() }

        println("=== MIDR v2 Benchmark (N=$occurrenceCount occurrences, cold disk reads, warmup=2 runs=5) ===")
        println(String.format(Locale.US, "Disk size:            legacy=%d bytes, v2=%d bytes (%.2fx smaller)", legacyBytes, v2Bytes, legacyBytes.toDouble() / v2Bytes))
        printRow("Write + publish", legacyWriteNs, v2WriteNs)
        printRow("readConditionTimings", legacyTimingsNs, v2TimingsNs)
        printRow("readEventSummaries", legacySummariesNs, v2SummariesNs)
        printRow("readOccurrenceWindow", legacyWindowNs, v2WindowNs)
        printRow("readFiltered(last10%)", legacyFilterNs, v2FilterNs)
        printRow("queryCounterStateAt", legacyCounterNs, v2CounterNs)
        printRow("queryEventStateAt", legacyEventNs, v2EventNs)
        printRow("readActivity (full)", legacyFullReadNs, v2FullReadNs)
    }

    private suspend inline fun medianNs(warmup: Int, runs: Int, block: () -> Unit): Long {
        repeat(warmup) { block() }
        val samples = LongArray(runs) { measureNanoTime { block() } }
        samples.sort()
        return samples[runs / 2]
    }

    private fun printRow(label: String, legacyNs: Long, v2Ns: Long) {
        val legacyMs = legacyNs / 1_000_000.0
        val v2Ms = v2Ns / 1_000_000.0
        val speedup = if (v2Ns > 0L) legacyNs.toDouble() / v2Ns.toDouble() else 0.0
        println(String.format(Locale.US, "%-22s legacy=%8.2f ms  v2=%8.3f ms  speedup=%7.1fx", label, legacyMs, v2Ms, speedup))
    }
}
