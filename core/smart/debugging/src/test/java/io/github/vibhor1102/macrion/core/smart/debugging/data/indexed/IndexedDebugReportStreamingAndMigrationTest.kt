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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class IndexedDebugReportStreamingAndMigrationTest {
    @get:Rule val tempDir = TemporaryFolder()

    @Test
    fun detectOnDiskFormatAndTransparentLegacyFallbackWork() = runTest {
        val dir = tempDir.newFolder("mixed-format")
        val legacy = DebugReportLocalDataSource(dir, DebugReportStorageMode.LEGACY_PROTO)
        assertEquals(DebugReportDiskFormat.NONE, legacy.detectOnDiskFormat())

        val overview = baseOverview(emptyList())
        val occ = triggerOccurrence(1L, 100L)
        assertTrue(legacy.startReportWrite())
        assertTrue(legacy.writeEventOccurrenceToReport(occ))
        legacy.stopReportWrite(overview)
        assertEquals(DebugReportDiskFormat.LEGACY_PROTO, legacy.detectOnDiskFormat())

        // Opening in INDEXED_V2 mode transparently reads the existing legacy protobuf file.
        val v2Reader = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        assertTrue(v2Reader.isReportAvailable.value)
        assertEquals(overview, v2Reader.readOverview())
        assertEquals(listOf(occ), v2Reader.readActivity()?.occurrences)

        // Create a dummy indexed file to simulate MIXED state.
        dir.resolve("DebugReportMessages.midr").writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(DebugReportDiskFormat.MIXED, v2Reader.detectOnDiskFormat())
        v2Reader.closeSession()
    }

    @Test
    fun streamingMigrationProducesValidatedV2AndCleansUpTempFiles() = runTest {
        val dir = tempDir.newFolder("migrate-ok")
        val legacy = DebugReportLocalDataSource(dir, DebugReportStorageMode.LEGACY_PROTO)
        val initialEvents = listOf(
            DebugInitialEvent(10L, "A", screenPriority = 0, enabledOnStart = true),
            DebugInitialEvent(20L, "B", screenPriority = null, enabledOnStart = false),
        )
        val overview = baseOverview(initialEvents)
        val occurrences = List(180) { i ->
            if (i % 3 == 0) {
                DebugReportEventOccurrence.TriggerEvent(
                    eventId = 20L,
                    relativeTimestampMs = i * 10L,
                    conditionsResults = listOf(DebugReportConditionResult.TriggerCondition(1L, true)),
                    counterChanges = listOf(DebugReportActionResult.CounterChange("score", i.toDouble(), i + 1.0)),
                    eventStateChanges = listOf(DebugReportActionResult.EventStateChange(10L, i % 2 == 0)),
                )
            } else {
                DebugReportEventOccurrence.ScreenEvent(
                    eventId = 10L,
                    relativeTimestampMs = i * 10L,
                    frameNumber = i.toLong(),
                    conditionsResults = listOf(DebugReportConditionResult.ScreenCondition(2L, true, 3L, 95.5)),
                    counterChanges = emptyList(),
                    eventStateChanges = emptyList(),
                )
            }
        }
        assertTrue(legacy.startReportWrite())
        assertTrue(legacy.writeMessageToReport(debugReportMessage {
            countersInitMessage = countersInitMessage {
                initialValues.add(counterInitialValues { name = "score"; initialValue = 5.0 })
            }
        }))
        occurrences.forEach { assertTrue(legacy.writeEventOccurrenceToReport(it)) }
        assertTrue(legacy.writeMessageToReport(debugReportMessage {
            conditionProfileMessage = conditionProfileMessage {
                entries.add(conditionProfileEntry { conditionId = 2L; checkCount = 10L; fulfilledCount = 5L })
            }
        }))
        legacy.stopReportWrite(overview)

        val expectedActivity = requireNotNull(legacy.readActivity())
        val expectedTimings = requireNotNull(legacy.readConditionTimings())
        val expectedSummaries = requireNotNull(legacy.readEventSummaries())

        val v2 = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        assertTrue(v2.migrateLegacyToIndexedV2())
        assertEquals(DebugReportDiskFormat.INDEXED_V2, v2.detectOnDiskFormat())
        assertFalse(dir.resolve("DebugReportMessages.pb").exists())
        assertTrue(dir.resolve("DebugReportMessages.midr").isFile)
        assertNoTempFiles(dir)

        assertEquals(expectedActivity.occurrences, v2.readActivity()?.occurrences)
        assertEquals(expectedActivity.initialCounters, v2.readActivity()?.initialCounters)
        assertEquals(expectedTimings, v2.readConditionTimings())
        assertEquals(expectedSummaries, v2.readEventSummaries())
        v2.closeSession()
    }

    @Test
    fun cancelledOrFailedMigrationPreservesLegacyFile() = runTest {
        val dir = tempDir.newFolder("migrate-cancel")
        val legacy = DebugReportLocalDataSource(dir, DebugReportStorageMode.LEGACY_PROTO)
        assertTrue(legacy.startReportWrite())
        repeat(100) { i -> legacy.writeEventOccurrenceToReport(triggerOccurrence(1L, i.toLong())) }
        legacy.stopReportWrite(baseOverview(emptyList()))

        val legacyFile = dir.resolve("DebugReportMessages.pb")
        val targetFile = dir.resolve("DebugReportMessages.midr")
        val cancelledJob = Job().apply { cancel() }
        try {
            IndexedDebugReportMigrator.migrate(legacyFile, targetFile, baseOverview(emptyList()), cancelledJob)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertTrue(legacyFile.isFile)
        assertFalse(targetFile.exists())
        assertNoTempFiles(dir)
    }

    @Test
    fun injectedAtomicReplaceFailurePreservesLegacyAndPreExistingTargetAndAllowsRestart() = runTest {
        val dir = tempDir.newFolder("migrate-replace-fail")
        val legacy = DebugReportLocalDataSource(dir, DebugReportStorageMode.LEGACY_PROTO)
        val overview = baseOverview(emptyList())
        assertTrue(legacy.startReportWrite())
        repeat(80) { i -> legacy.writeEventOccurrenceToReport(triggerOccurrence(1L, i * 10L)) }
        legacy.stopReportWrite(overview)

        val legacyFile = dir.resolve("DebugReportMessages.pb")
        val targetFile = dir.resolve("DebugReportMessages.midr")
        val originalLegacyBytes = legacyFile.readBytes()
        val sentinelTargetBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        targetFile.writeBytes(sentinelTargetBytes)

        // Inject atomic replacement failure: neither legacyFile nor targetFile may be modified or deleted.
        try {
            IndexedDebugReportMigrator.migrate(
                legacyFile = legacyFile,
                targetFile = targetFile,
                overview = overview,
                atomicReplace = { _, _ -> false },
            )
            fail("Expected IOException on failed atomic replacement")
        } catch (_: java.io.IOException) {
            // expected
        }
        assertTrue(legacyFile.readBytes().contentEquals(originalLegacyBytes))
        assertTrue(targetFile.readBytes().contentEquals(sentinelTargetBytes))
        assertNoTempFiles(dir)

        // Restarting migration succeeds cleanly and replaces targetFile atomically.
        assertTrue(IndexedDebugReportMigrator.migrate(legacyFile, targetFile, overview))
        assertNoTempFiles(dir)
        IndexedDebugReportReader.open(targetFile).use { reader ->
            assertEquals(80, reader.totalOccurrences)
            assertEquals(overview, reader.readOverview())
        }
        // Source legacy file is untouched by migrator itself until caller deletes it after success.
        assertTrue(legacyFile.readBytes().contentEquals(originalLegacyBytes))
    }

    @Test
    fun writerCleansSidecarsAndReaderRespectsBoundedLruCache() = runTest {
        val dir = tempDir.newFolder("lru-cache")
        val file = dir.resolve("report.midr")
        IndexedDebugReportWriter(file, chunkSize = 16, checkpointInterval = 16).use { writer ->
            repeat(200) { i ->
                writer.writeOccurrence(triggerOccurrence(1L + (i % 5), i * 10L))
            }
            writer.finish(baseOverview(emptyList()))
        }
        assertNoTempFiles(dir)

        IndexedDebugReportReader.open(file, maxCachedChunks = 3).use { reader ->
            val all = reader.readFilteredWindow(DebugReportOccurrenceFilter(), offset = 0, limit = 200)
            assertEquals(200, all.size)
            assertTrue("LRU cache exceeded bound: ${reader.cachedChunkCount}", reader.cachedChunkCount <= 3)
        }
    }

    @Test
    fun randomizedParityCoversEqualAndNegativeTimestampsOverflowAndDuplicates() = runTest {
        val rng = Random(20261230L)
        val legacyDir = tempDir.newFolder("rand-legacy")
        val v2Dir = tempDir.newFolder("rand-v2")
        val legacy = DebugReportLocalDataSource(legacyDir, DebugReportStorageMode.LEGACY_PROTO)
        val v2 = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2, maxCachedChunks = 2)

        val counterNames = listOf("c0", "c1", "c2", "extra_ignored")
        val overviewCounters = setOf("c0", "c1", "c2")
        val initialEvents = List(10) { i ->
            DebugInitialEvent(
                id = 500L + i,
                name = "Ev$i",
                screenPriority = if (i < 6) i else null,
                enabledOnStart = rng.nextBoolean(),
            )
        }
        val overview = DebugReportOverview(
            scenarioId = 99L,
            duration = 5_000.milliseconds,
            frameCount = 400L,
            averageFrameProcessingDuration = 10.milliseconds,
            imageEventFulfilledCount = 200,
            triggerEventFulfilledCount = 200,
            counterNames = overviewCounters,
            activeDetectionDuration = 4_000_000_000L.nanoseconds,
            executionLimiterWaitDuration = 1_000_000_000L.nanoseconds,
            initialEvents = initialEvents,
        )

        var timestamp = 1_000L
        val occurrences = List(400) { i ->
            // Mix equal timestamps (0), negative deltas (-250..0), and forward jumps (+1..+200).
            val delta = when (rng.nextInt(5)) {
                0 -> 0L
                1 -> -rng.nextLong(1, 251)
                else -> rng.nextLong(1, 201)
            }
            timestamp += delta
            // Use >16 distinct event IDs occasionally to trigger chunk event-ID overflow.
            val eventId = if (i in 100..135) 500L + (i - 100) else 500L + rng.nextInt(10)
            val counterChanges = List(rng.nextInt(4)) {
                val name = counterNames[rng.nextInt(counterNames.size)]
                val prev = when (rng.nextInt(10)) {
                    0 -> -0.0
                    1 -> Double.NEGATIVE_INFINITY
                    else -> rng.nextInt(-100, 100).toDouble()
                }
                DebugReportActionResult.CounterChange(name, prev, rng.nextInt(-100, 100).toDouble())
            }
            val eventChanges = List(rng.nextInt(3)) {
                val evId = if (rng.nextInt(5) == 0) 99_999L else 500L + rng.nextInt(10)
                DebugReportActionResult.EventStateChange(evId, rng.nextBoolean())
            }
            val interrupted = when (rng.nextInt(8)) {
                0 -> -2
                1 -> rng.nextInt(0, 5)
                else -> null
            }
            val failedIndices = if (rng.nextInt(6) == 0) listOf(rng.nextInt(-2, 5), Int.MIN_VALUE / 2) else emptyList()

            if (rng.nextBoolean()) {
                DebugReportEventOccurrence.ScreenEvent(
                    eventId = eventId,
                    relativeTimestampMs = timestamp,
                    detectedAtNs = if (rng.nextBoolean()) timestamp * 1_000_000L else null,
                    actionsCompletedAtNs = if (rng.nextBoolean()) Long.MAX_VALUE / 2 else null,
                    frameNumber = i.toLong(),
                    conditionsResults = List(rng.nextInt(3)) {
                        DebugReportConditionResult.ScreenCondition(
                            conditionId = rng.nextLong(-50, 50),
                            isFulFilled = rng.nextBoolean(),
                            detectionDurationMs = rng.nextLong(-5, 50),
                            confidenceRate = if (rng.nextInt(8) == 0) Double.NaN else rng.nextDouble(0.0, 100.0),
                        )
                    },
                    counterChanges = counterChanges,
                    eventStateChanges = eventChanges,
                    completedActionCountBeforeInterruption = interrupted,
                    failedActionIndices = failedIndices,
                )
            } else {
                DebugReportEventOccurrence.TriggerEvent(
                    eventId = eventId,
                    relativeTimestampMs = timestamp,
                    detectedAtNs = null,
                    actionsCompletedAtNs = null,
                    conditionsResults = List(rng.nextInt(2)) {
                        DebugReportConditionResult.TriggerCondition(
                            conditionId = rng.nextLong(-50, 50),
                            isFulFilled = rng.nextBoolean(),
                        )
                    },
                    counterChanges = counterChanges,
                    eventStateChanges = eventChanges,
                    completedActionCountBeforeInterruption = interrupted,
                    failedActionIndices = failedIndices,
                )
            }
        }

        val initMsg = debugReportMessage {
            countersInitMessage = countersInitMessage {
                initialValues.addAll(counterNames.mapIndexed { idx, name ->
                    counterInitialValues { this.name = name; initialValue = idx * 3.5 }
                })
            }
        }
        for (store in listOf(legacy, v2)) {
            assertTrue(store.startReportWrite())
            assertTrue(store.writeMessageToReport(initMsg))
            occurrences.forEach { assertTrue(store.writeEventOccurrenceToReport(it)) }
            store.stopReportWrite(overview)
        }

        assertEquals(legacy.readActivity()?.occurrences, v2.readActivity()?.occurrences)
        assertEquals(legacy.readEventSummaries(), v2.readEventSummaries())
        assertEquals(legacy.readOccurrenceSummaryWindow(0, 400), v2.readOccurrenceSummaryWindow(0, 400))

        // Randomized checkpoint boundaries and interior indices
        val probeIndices = (listOf(0, 1, 63, 64, 65, 127, 128, 129, 399) + List(20) { rng.nextInt(400) }).distinct()
        for (idx in probeIndices) {
            assertEquals("counter parity idx=$idx", legacy.queryCounterStateAt(idx), v2.queryCounterStateAt(idx))
            assertEquals("event parity idx=$idx", legacy.queryEventStateAt(idx, initialEvents), v2.queryEventStateAt(idx, initialEvents))
        }

        // Randomized paginated filtered windows
        repeat(15) {
            val minTs = if (rng.nextBoolean()) rng.nextLong(-500, 3_000) else null
            val maxTs = if (rng.nextBoolean()) rng.nextLong(0, 4_000) else null
            val included = if (rng.nextBoolean()) setOf(500L + rng.nextInt(10), 500L + rng.nextInt(10)) else null
            val excluded = if (rng.nextBoolean()) setOf(500L + rng.nextInt(10)) else emptySet()
            val filter = DebugReportOccurrenceFilter(
                minTimestampMs = minTs,
                maxTimestampMs = maxTs,
                includedEventIds = included,
                excludedEventIds = excluded,
                includeScreenEvents = rng.nextBoolean(),
                includeTriggerEvents = rng.nextBoolean(),
            )
            val offset = rng.nextInt(0, 30)
            val limit = rng.nextInt(1, 25)
            assertEquals(
                "filtered window mismatch filter=$filter off=$offset lim=$limit",
                legacy.readFilteredWindow(filter, offset, limit),
                v2.readFilteredWindow(filter, offset, limit),
            )
        }
        v2.closeSession()
    }

    private fun baseOverview(initialEvents: List<DebugInitialEvent>): DebugReportOverview =
        DebugReportOverview(
            scenarioId = 7L,
            duration = 1_000.milliseconds,
            frameCount = 50L,
            averageFrameProcessingDuration = 10.milliseconds,
            imageEventFulfilledCount = 30,
            triggerEventFulfilledCount = 20,
            counterNames = setOf("score"),
            activeDetectionDuration = 800_000_000L.nanoseconds,
            executionLimiterWaitDuration = 200_000_000L.nanoseconds,
            initialEvents = initialEvents,
        )

    private fun triggerOccurrence(eventId: Long, ts: Long): DebugReportEventOccurrence.TriggerEvent =
        DebugReportEventOccurrence.TriggerEvent(
            eventId = eventId,
            relativeTimestampMs = ts,
            conditionsResults = emptyList(),
            counterChanges = emptyList(),
            eventStateChanges = emptyList(),
        )

    private fun assertNoTempFiles(dir: File) {
        val leftover = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("Expected no leftover temp files, found: $leftover", leftover.isEmpty())
    }
}
