/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DebugReportLocalDataSourceTests {
    @get:Rule val cache = TemporaryFolder()

    private val overview = DebugReportOverview(
        scenarioId = 17,
        duration = 20.milliseconds,
        frameCount = 2,
        averageFrameProcessingDuration = 5.milliseconds,
        imageEventFulfilledCount = 1,
        triggerEventFulfilledCount = 0,
        counterNames = setOf("Count"),
    )

    private fun store(): DebugReportLocalDataSource {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        return DebugReportLocalDataSource(object : ContextWrapper(appContext) {
            override fun getCacheDir(): File = cache.root
        })
    }

    @Test
    fun legacyEmptyOverviewIsNotACompletedReport() = runTest {
        cache.newFile("DebugReportOverview.pb")
        cache.newFile("DebugReportMessages.pb")
        val store = store()

        assertFalse(store.isReportAvailable.value)
        assertNull(store.readOverview())
    }

    @Test
    fun completedReportCanBeReadAfterReopeningTheStore() = runTest {
        val store = store()
        store.startReportWrite()
        store.writeMessageToReport(DebugReportMessage.getDefaultInstance())

        assertFalse(store.isReportAvailable.value)
        assertFalse(cache.root.resolve("DebugReportOverview.pb").exists())

        store.stopReportWrite(overview)
        val reopened = store()
        assertTrue(store.isReportAvailable.value)
        assertTrue(reopened.isReportAvailable.value)
        assertEquals(overview, reopened.readOverview())
    }

    @Test
    fun replacingAndDiscardingAReportAdvancesItsRevision() = runTest {
        val store = store()
        val initialRevision = store.reportRevision.value
        store.startReportWrite()
        store.stopReportWrite(overview)
        val completedRevision = store.reportRevision.value
        assertTrue(completedRevision > initialRevision)

        store.startReportWrite()
        assertFalse(store.isReportAvailable.value)
        assertTrue(store.reportRevision.value > completedRevision)
        store.stopReportWrite(overview)
        val replacementRevision = store.reportRevision.value
        assertTrue(replacementRevision > completedRevision)

        store.deleteReport()
        assertFalse(store.isReportAvailable.value)
        assertTrue(store.reportRevision.value > replacementRevision)
    }

    @Test
    fun recordedEventOrderAndInitialValuesSurviveReopeningTheStore() = runTest {
        val snapshot = overview.copy(initialEvents = listOf(
            DebugInitialEvent(1, "Screen", screenPriority = 0, enabledOnStart = false),
            DebugInitialEvent(2, "Trigger", screenPriority = null, enabledOnStart = true),
        ))
        val store = store()
        store.startReportWrite()
        store.stopReportWrite(snapshot)

        assertEquals(snapshot, store().readOverview())
    }

    @Test
    fun finishingAReportPublishesTheBufferedOccurrences() = runTest {
        val store = store()
        val occurrences = (1L..20L).map { timestamp ->
            DebugReportEventOccurrence.TriggerEvent(
                eventId = 30,
                relativeTimestampMs = timestamp,
                conditionsResults = emptyList(),
                counterChanges = emptyList(),
                eventStateChanges = emptyList(),
            )
        }

        store.startReportWrite()
        occurrences.forEach { store.writeEventOccurrenceToReport(it) }

        assertEquals(0L, cache.root.resolve("DebugReportMessages.pb").length())
        assertNull(store.readActivity())

        store.stopReportWrite(overview)

        assertEquals(occurrences, store().readActivity()?.occurrences)
    }

    @Test
    fun reportsKeepTheirOwnOverviewAndOccurrencesWhenReplaced() = runTest {
        val store = store()
        val occurrence = DebugReportEventOccurrence.TriggerEvent(
            eventId = 30,
            relativeTimestampMs = 5,
            conditionsResults = emptyList(),
            counterChanges = emptyList(),
            eventStateChanges = emptyList(),
        )
        store.startReportWrite()
        store.writeEventOccurrenceToReport(occurrence)
        assertNull(store.readActivity())
        store.stopReportWrite(overview)
        val original = requireNotNull(store.readActivity())

        store.startReportWrite()
        store.writeEventOccurrenceToReport(occurrence.copy(eventId = 40))
        assertNull(store.readConditionTimings())
        val nextOverview = overview.copy(scenarioId = 18)
        store.stopReportWrite(nextOverview)
        val next = requireNotNull(store.readActivity())
        val legacyTimings = requireNotNull(store.readConditionTimings())

        assertEquals(overview, original.overview)
        assertEquals(listOf(occurrence), original.occurrences)
        assertEquals(nextOverview, next.overview)
        assertEquals(listOf(occurrence.copy(eventId = 40)), next.occurrences)
        assertEquals(nextOverview, legacyTimings.overview)
        assertTrue(legacyTimings.profiles.isEmpty())
    }

    @Test
    fun evictingTheMessagesInvalidatesAnAvailableReport() = runTest {
        val store = store()
        store.startReportWrite()
        store.stopReportWrite(overview)
        assertTrue(store.isReportAvailable.value)

        assertTrue(cache.root.resolve("DebugReportMessages.pb").delete())

        assertNull(store.readOverview())
        assertFalse(store.isReportAvailable.value)
    }

    @Test
    fun aMalformedMessageDoesNotReturnPartialActivityOrEmptyTimings() = runTest {
        val store = store()
        store.startReportWrite()
        store.writeMessageToReport(DebugReportMessage.getDefaultInstance())
        store.stopReportWrite(overview)
        // An unterminated message-length varint after an otherwise readable message.
        cache.root.resolve("DebugReportMessages.pb").appendBytes(byteArrayOf(0x80.toByte()))

        assertNull(store.readActivity())
        assertFalse(store.isReportAvailable.value)
        val reopened = store()
        assertNull(reopened.readConditionTimings())
        assertFalse(reopened.isReportAvailable.value)
    }

    @Test
    fun failedMessageFileOpenCannotPublishAReport() = runTest {
        cache.newFolder("DebugReportMessages.pb")
        val store = store()

        assertFalse(store.startReportWrite())
        assertFalse(store.writeMessageToReport(DebugReportMessage.getDefaultInstance()))
        store.stopReportWrite(overview)

        assertFalse(store.isReportAvailable.value)
        assertFalse(cache.root.resolve("DebugReportOverview.pb").exists())
    }

    @Test
    fun discardingAnActiveReportPreventsItsLateCompletion() = runTest {
        val store = store()
        store.startReportWrite()
        store.deleteReport()
        store.stopReportWrite(overview)

        assertFalse(store.isReportAvailable.value)
        assertFalse(cache.root.resolve("DebugReportMessages.pb").exists())
        assertFalse(cache.root.resolve("DebugReportOverview.pb").exists())

        store.startReportWrite()
        store.stopReportWrite(overview)
        assertEquals(overview, store.readOverview())
    }
}
