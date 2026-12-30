/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.core.app.ApplicationProvider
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class IndexedDebugReportCorrectnessTest {
    @get:Rule val tempDir = TemporaryFolder()

    private val initialEvents = listOf(
        DebugInitialEvent(101L, "Start", screenPriority = 1, enabledOnStart = true),
        DebugInitialEvent(102L, "Popup", screenPriority = 0, enabledOnStart = false),
        DebugInitialEvent(201L, "Timer", screenPriority = null, enabledOnStart = true),
    )

    private val overview = DebugReportOverview(
        scenarioId = 42L,
        duration = 12_345.milliseconds,
        frameCount = 500L,
        averageFrameProcessingDuration = 12.milliseconds,
        imageEventFulfilledCount = 150,
        triggerEventFulfilledCount = 50,
        counterNames = setOf("gold", "retries", "unicode_日本語", "unused_counter"),
        activeDetectionDuration = 9_000_000_000L.nanoseconds,
        executionLimiterWaitDuration = 3_345_000_000L.nanoseconds,
        initialEvents = initialEvents,
    )

    private val countersInit = debugReportMessage {
        relativeTimestampMs = 0L
        countersInitMessage = countersInitMessage {
            initialValues.addAll(
                listOf(
                    counterInitialValues { name = "gold"; initialValue = 10.5 },
                    counterInitialValues { name = "retries"; initialValue = -1.0 },
                ),
            )
        }
    }

    private val conditionProfile = debugReportMessage {
        relativeTimestampMs = 12_345L
        conditionProfileMessage = conditionProfileMessage {
            entries.addAll(
                listOf(
                    conditionProfileEntry {
                        conditionId = 1L
                        checkCount = 100L
                        fulfilledCount = 25L
                        totalDurationNs = 5_000_000L
                        minDurationNs = 10_000L
                        maxDurationNs = 200_000L
                    },
                    conditionProfileEntry {
                        conditionId = -7L
                        checkCount = 50L
                        fulfilledCount = 0L
                        totalDurationNs = 1_200_000L
                        minDurationNs = 5_000L
                        maxDurationNs = 100_000L
                    },
                ),
            )
        }
    }

    private fun buildFixtureOccurrences(count: Int = 200): List<DebugReportEventOccurrence> =
        List(count) { i ->
            val ts = i * 50L
            // Include >16 distinct event IDs so chunk event-ID bloom/list overflow is exercised.
            val eventId = if (i % 4 == 0) 200L + (i % 20) else 101L + (i % 2)
            val counterChanges = when {
                i % 3 == 0 -> listOf(
                    DebugReportActionResult.CounterChange("gold", i.toDouble(), i + 1.25),
                    // Duplicate counter change inside a single occurrence verifies putIfAbsent semantics.
                    DebugReportActionResult.CounterChange("gold", i + 1.25, i + 2.5),
                )
                i == 7 -> listOf(
                    DebugReportActionResult.CounterChange("dynamic_extra", -0.0, 42.0),
                )
                i == 13 -> listOf(
                    DebugReportActionResult.CounterChange("unicode_日本語", Double.NEGATIVE_INFINITY, 0.0),
                )
                else -> emptyList()
            }
            val eventStateChanges = when {
                i % 5 == 0 -> listOf(
                    DebugReportActionResult.EventStateChange(102L, i % 10 == 0),
                    // Unknown event ID should be ignored when replaying against initialEvents.
                    DebugReportActionResult.EventStateChange(999_999L, true),
                )
                i % 7 == 0 -> listOf(
                    DebugReportActionResult.EventStateChange(101L, false),
                    DebugReportActionResult.EventStateChange(101L, true),
                )
                else -> emptyList()
            }

            if (i % 4 == 0) {
                DebugReportEventOccurrence.TriggerEvent(
                    eventId = eventId,
                    relativeTimestampMs = ts,
                    detectedAtNs = if (i % 8 == 0) ts * 1_000_000L else null,
                    actionsCompletedAtNs = if (i % 8 == 0) ts * 1_000_000L + 500_000L else null,
                    conditionsResults = listOf(
                        DebugReportConditionResult.TriggerCondition(conditionId = 300L + (i % 3), isFulFilled = i % 2 == 0),
                    ),
                    counterChanges = counterChanges,
                    eventStateChanges = eventStateChanges,
                    completedActionCountBeforeInterruption = if (i == 16) 2 else null,
                    failedActionIndices = if (i == 20) listOf(0, 3) else emptyList(),
                )
            } else {
                DebugReportEventOccurrence.ScreenEvent(
                    eventId = eventId,
                    relativeTimestampMs = ts,
                    detectedAtNs = ts * 1_000_000L,
                    actionsCompletedAtNs = ts * 1_000_000L + 2_000_000L,
                    conditionsResults = listOf(
                        DebugReportConditionResult.ScreenCondition(
                            conditionId = 10L + (i % 4),
                            isFulFilled = true,
                            detectionDurationMs = (i % 15).toLong(),
                            confidenceRate = 85.0 + (i % 15),
                        ),
                    ),
                    counterChanges = counterChanges,
                    eventStateChanges = eventStateChanges,
                    frameNumber = i.toLong() + 1L,
                    completedActionCountBeforeInterruption = if (i == 33) 1 else null,
                    failedActionIndices = if (i == 37) listOf(1) else emptyList(),
                )
            }
        }

    private suspend fun populateStore(
        store: DebugReportLocalDataSource,
        occurrences: List<DebugReportEventOccurrence>,
    ) {
        assertTrue(store.startReportWrite())
        assertTrue(store.writeMessageToReport(countersInit))
        occurrences.forEach { assertTrue(store.writeEventOccurrenceToReport(it)) }
        assertTrue(store.writeMessageToReport(conditionProfile))
        store.stopReportWrite(overview)
    }

    @Test
    fun defaultConstructorUsesLegacyProtobufStorage() = runTest {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val cache = tempDir.newFolder("default-legacy")
        val store = DebugReportLocalDataSource(object : ContextWrapper(appContext) {
            override fun getCacheDir(): File = cache
        })
        populateStore(store, buildFixtureOccurrences(20))

        assertTrue(cache.resolve("DebugReportMessages.pb").isFile)
        assertFalse(cache.resolve("DebugReportMessages.midr").exists())
        assertEquals(20, store.readActivity()?.occurrences?.size)
    }

    @Test
    fun indexedV2MatchesLegacyParityAcrossAllQueries() = runTest {
        val legacyDir = tempDir.newFolder("legacy")
        val v2Dir = tempDir.newFolder("v2")
        val legacy = DebugReportLocalDataSource(legacyDir, DebugReportStorageMode.LEGACY_PROTO)
        val v2 = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2)
        val occurrences = buildFixtureOccurrences(205)

        populateStore(legacy, occurrences)
        populateStore(v2, occurrences)

        assertTrue(v2Dir.resolve("DebugReportMessages.midr").isFile)
        assertFalse(v2Dir.resolve("DebugReportMessages.pb").exists())

        // Overview, condition timings, full activity
        assertEquals(legacy.readOverview(), v2.readOverview())
        assertEquals(legacy.readConditionTimings(), v2.readConditionTimings())
        val legacyActivity = requireNotNull(legacy.readActivity())
        val v2Activity = requireNotNull(v2.readActivity())
        assertEquals(legacyActivity.overview, v2Activity.overview)
        assertEquals(legacyActivity.initialCounters, v2Activity.initialCounters)
        assertEquals(legacyActivity.occurrences, v2Activity.occurrences)

        // Pre-aggregated event summaries
        assertEquals(legacy.readEventSummaries(), v2.readEventSummaries())

        // Paginated windows including chunk boundaries (64) and out-of-bounds
        for ((offset, limit) in listOf(0 to 1, 0 to 64, 63 to 5, 64 to 64, 190 to 50, 205 to 10, -1 to 5, 10 to 0)) {
            assertEquals(
                "Window mismatch for offset=$offset limit=$limit",
                legacy.readOccurrenceWindow(offset, limit),
                v2.readOccurrenceWindow(offset, limit),
            )
        }

        // Filtered reads across time range, included/excluded event IDs, screen/trigger types
        val filters = listOf(
            DebugReportOccurrenceFilter(minTimestampMs = 1_000L, maxTimestampMs = 4_500L),
            DebugReportOccurrenceFilter(includedEventIds = setOf(101L, 204L)),
            DebugReportOccurrenceFilter(excludedEventIds = setOf(101L)),
            DebugReportOccurrenceFilter(includeScreenEvents = false),
            DebugReportOccurrenceFilter(includeTriggerEvents = false),
            DebugReportOccurrenceFilter(minTimestampMs = 3_000L, maxTimestampMs = 9_000L, includedEventIds = setOf(102L)),
        )
        for (filter in filters) {
            assertEquals("Filter mismatch for $filter", legacy.readFilteredOccurrences(filter), v2.readFilteredOccurrences(filter))
            assertEquals("Limited filter mismatch for $filter", legacy.readFilteredOccurrences(filter, limit = 7), v2.readFilteredOccurrences(filter, limit = 7))
        }

        // Checkpointed state reconstruction at boundaries and random indices
        val probeIndices = listOf(0, 1, 7, 13, 33, 63, 64, 65, 127, 128, 129, 192, 204)
        for (idx in probeIndices) {
            assertEquals(
                "Counter state mismatch at index=$idx",
                legacy.queryCounterStateAt(idx),
                v2.queryCounterStateAt(idx),
            )
            assertEquals(
                "Event state mismatch at index=$idx",
                legacy.queryEventStateAt(idx, initialEvents),
                v2.queryEventStateAt(idx, initialEvents),
            )
        }
        assertEquals(emptyList<Any>(), v2.queryCounterStateAt(-1))
        assertEquals(emptyList<Any>(), v2.queryCounterStateAt(999))
        assertEquals(emptyList<Any>(), v2.queryEventStateAt(-1, initialEvents))
        assertEquals(emptyList<Any>(), v2.queryEventStateAt(999, initialEvents))
    }

    @Test
    fun emptyIndexedReportRoundTripsCleanly() = runTest {
        val dir = tempDir.newFolder("empty")
        val v2 = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        val emptyOverview = overview.copy(
            frameCount = 0L,
            imageEventFulfilledCount = 0,
            triggerEventFulfilledCount = 0,
            counterNames = emptySet(),
            initialEvents = null,
        )
        assertTrue(v2.startReportWrite())
        v2.stopReportWrite(emptyOverview)

        assertEquals(emptyOverview, v2.readOverview())
        assertEquals(emptyList<Any>(), v2.readConditionTimings()?.profiles)
        assertEquals(emptyList<Any>(), v2.readActivity()?.occurrences)
        assertEquals(emptyList<Any>(), v2.readEventSummaries())
        assertEquals(emptyList<Any>(), v2.readOccurrenceWindow(0, 10))
        assertEquals(emptyList<Any>(), v2.readFilteredOccurrences(DebugReportOccurrenceFilter()))
    }

    @Test
    fun adversarialCorruptionIsRejectedAndInvalidatesReport() = runTest {
        val dir = tempDir.newFolder("corrupt")
        val v2 = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        populateStore(v2, buildFixtureOccurrences(70))
        val file = dir.resolve("DebugReportMessages.midr")
        val originalBytes = file.readBytes()

        // 1. Truncated file
        file.writeBytes(originalBytes.copyOf(originalBytes.size - 10))
        assertThrowsCorrupt(file)

        // 2. Flipped header magic byte
        val badHeader = originalBytes.copyOf().also { it[0] = 'X'.code.toByte() }
        file.writeBytes(badHeader)
        assertThrowsCorrupt(file)

        // 3. Unsupported version
        val badVersion = originalBytes.copyOf().also { it[9] = 99.toByte() }
        file.writeBytes(badVersion)
        assertThrowsCorrupt(file)

        // 4. Flipped trailer magic byte
        val badTrailer = originalBytes.copyOf().also { it[it.size - 1] = 'X'.code.toByte() }
        file.writeBytes(badTrailer)
        assertThrowsCorrupt(file)

        // 5. Flipped byte in footer body (CRC mismatch)
        val badFooterCrc = originalBytes.copyOf().also {
            val footerStart = it.size - IndexedDebugReportFormat.FOOTER_TOTAL_SIZE
            it[footerStart + 20] = (it[footerStart + 20].toInt() xor 0x01).toByte()
        }
        file.writeBytes(badFooterCrc)
        assertThrowsCorrupt(file)

        // 6. Flipped byte in chunk payload (per-chunk CRC mismatch)
        val badChunk = originalBytes.copyOf().also {
            it[IndexedDebugReportFormat.HEADER_SIZE + 5] = (it[IndexedDebugReportFormat.HEADER_SIZE + 5].toInt() xor 0xFF).toByte()
        }
        file.writeBytes(badChunk)
        IndexedDebugReportReader.open(file).use { reader ->
            // Footer-only reads still work cleanly while chunk reads reject corruption.
            assertNotNull(reader.readConditionTimings())
            try {
                reader.readActivity()
                fail("Expected CorruptIndexedReportException for corrupted chunk")
            } catch (_: CorruptIndexedReportException) {
                // expected
            }
        }

        // DataSource marks report unavailable on corruption
        assertNull(v2.readActivity())
        assertFalse(v2.isReportAvailable.value)
    }

    @Test
    fun chunkReaderHonorsCoroutineCancellation() = runTest {
        val dir = tempDir.newFolder("cancel")
        val v2 = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        populateStore(v2, buildFixtureOccurrences(200))
        val file = dir.resolve("DebugReportMessages.midr")
        val cancelledJob = Job().apply { cancel() }

        IndexedDebugReportReader.open(file).use { reader ->
            try {
                reader.readActivity(context = cancelledJob)
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // expected
            }
        }
    }

    @Test
    fun discardingActiveIndexedReportPreventsLatePublish() = runTest {
        val dir = tempDir.newFolder("discard")
        val v2 = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        assertTrue(v2.startReportWrite())
        v2.writeEventOccurrenceToReport(buildFixtureOccurrences(1).first())
        v2.deleteReport()
        v2.stopReportWrite(overview)

        assertFalse(v2.isReportAvailable.value)
        assertFalse(dir.resolve("DebugReportMessages.midr").exists())
        assertFalse(dir.resolve("DebugReportOverview.pb").exists())
    }

    @Test
    fun chunkIndexHandlesMoreThanSixteenDistinctEventIds() = runTest {
        val dir = tempDir.newFolder("overflow")
        val file = dir.resolve("overflow.midr")
        IndexedDebugReportWriter(file, chunkSize = 64, checkpointInterval = 64).use { writer ->
            repeat(40) { i ->
                writer.writeOccurrence(
                    DebugReportEventOccurrence.TriggerEvent(
                        eventId = 1_000L + i,
                        relativeTimestampMs = i * 10L,
                        conditionsResults = emptyList(),
                        counterChanges = emptyList(),
                        eventStateChanges = emptyList(),
                    ),
                )
            }
            writer.finish(overview)
        }
        IndexedDebugReportReader.open(file).use { reader ->
            val found = reader.readFilteredOccurrences(DebugReportOccurrenceFilter(includedEventIds = setOf(1_039L)))
            assertEquals(1, found.size)
            assertEquals(1_039L, found.first().eventId)
        }
    }

    @Test
    fun varintAndZigZagRejectMalformedInputs() {
        val truncated = IndexedDebugReportFormat.newReadBuffer(byteArrayOf(0x80.toByte()))
        try {
            IndexedDebugReportFormat.readVarInt32(truncated)
            fail("Expected CorruptIndexedReportException")
        } catch (_: CorruptIndexedReportException) {
            // expected
        }
        val samples = listOf(Long.MIN_VALUE, -1_000_000L, -1L, 0L, 1L, 1_000_000L, Long.MAX_VALUE)
        for (value in samples) {
            assertEquals(value, IndexedDebugReportFormat.decodeZigZag64(IndexedDebugReportFormat.encodeZigZag64(value)))
        }

        // writeVarInt32 rejects negative values instead of corrupting the chunk.
        try {
            IndexedDebugReportFormat.writeVarInt32(java.io.ByteArrayOutputStream(), -1)
            fail("Expected IllegalArgumentException for negative varint32")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun metadataSectionCorruptionIsDetectedByPerSectionCrc() = runTest {
        val dir = tempDir.newFolder("section-crc")
        val v2 = DebugReportLocalDataSource(dir, DebugReportStorageMode.INDEXED_V2)
        populateStore(v2, buildFixtureOccurrences(70))
        val file = dir.resolve("DebugReportMessages.midr")
        val original = file.readBytes()

        val conditionProfileRef = IndexedDebugReportReader.open(file).use { it.footer.conditionProfile }
        val tampered = original.copyOf().also {
            val idx = conditionProfileRef.offset.toInt()
            it[idx] = (it[idx].toInt() xor 0x01).toByte()
        }
        file.writeBytes(tampered)

        IndexedDebugReportReader.open(file).use { reader ->
            try {
                reader.readConditionTimings()
                fail("Expected CorruptIndexedReportException for corrupted conditionProfile section")
            } catch (_: CorruptIndexedReportException) {
                // expected
            }
        }
    }

    @Test
    fun negativeInterruptedCountAndExtraInitialCountersMatchLegacy() = runTest {
        val legacyDir = tempDir.newFolder("parity-edge-legacy")
        val v2Dir = tempDir.newFolder("parity-edge-v2")
        val legacy = DebugReportLocalDataSource(legacyDir, DebugReportStorageMode.LEGACY_PROTO)
        val v2 = DebugReportLocalDataSource(v2Dir, DebugReportStorageMode.INDEXED_V2)

        val extraInit = debugReportMessage {
            relativeTimestampMs = 0L
            countersInitMessage = countersInitMessage {
                initialValues.addAll(
                    listOf(
                        counterInitialValues { name = "gold"; initialValue = 10.0 },
                        counterInitialValues { name = "not_in_overview"; initialValue = 99.0 },
                    ),
                )
            }
        }
        val secondInit = debugReportMessage {
            relativeTimestampMs = 0L
            countersInitMessage = countersInitMessage {
                initialValues.add(counterInitialValues { name = "gold"; initialValue = 777.0 })
            }
        }
        val secondProfile = debugReportMessage {
            relativeTimestampMs = 999L
            conditionProfileMessage = conditionProfileMessage {
                entries.add(conditionProfileEntry { conditionId = 999L; checkCount = 999L })
            }
        }
        val edgeOccurrences = listOf(
            DebugReportEventOccurrence.TriggerEvent(
                eventId = 201L,
                relativeTimestampMs = 10L,
                conditionsResults = emptyList(),
                counterChanges = emptyList(),
                eventStateChanges = emptyList(),
                completedActionCountBeforeInterruption = -3,
                failedActionIndices = listOf(-1, 2),
            ),
        )

        for (store in listOf(legacy, v2)) {
            assertTrue(store.startReportWrite())
            assertTrue(store.writeMessageToReport(extraInit))
            assertTrue(store.writeMessageToReport(secondInit))
            edgeOccurrences.forEach { assertTrue(store.writeEventOccurrenceToReport(it)) }
            assertTrue(store.writeMessageToReport(conditionProfile))
            assertTrue(store.writeMessageToReport(secondProfile))
            store.stopReportWrite(overview)
        }

        assertEquals(legacy.readActivity()?.occurrences, v2.readActivity()?.occurrences)
        assertEquals(legacy.readActivity()?.initialCounters, v2.readActivity()?.initialCounters)
        assertEquals(legacy.readConditionTimings(), v2.readConditionTimings())
        assertEquals(legacy.readEventSummaries(), v2.readEventSummaries())
        assertEquals(legacy.queryCounterStateAt(0), v2.queryCounterStateAt(0))
    }

    @Test
    fun strictUtf8RejectsInvalidByteSequence() {
        val invalid = byteArrayOf(0x02, 0xC3.toByte(), 0x28)
        val buf = IndexedDebugReportFormat.newReadBuffer(invalid)
        try {
            IndexedDebugReportFormat.readUtf8String(buf)
            fail("Expected CorruptIndexedReportException for invalid UTF-8")
        } catch (_: CorruptIndexedReportException) {
            // expected
        }
    }

    private fun assertThrowsCorrupt(file: File) {
        try {
            IndexedDebugReportReader.open(file).use { }
            fail("Expected CorruptIndexedReportException for ${file.name}")
        } catch (_: CorruptIndexedReportException) {
            // expected
        }
    }
}
