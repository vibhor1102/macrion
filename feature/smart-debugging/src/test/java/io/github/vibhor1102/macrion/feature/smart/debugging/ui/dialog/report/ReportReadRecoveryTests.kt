/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ReportReadRecoveryTests {

    @Test
    fun aFailedLookupClearsStaleContentsAndRetriesTheSameRecording() = runTest {
        val recording = MutableStateFlow<String?>("report")
        val contents = mutableListOf<String>()
        var reads = 0
        backgroundScope.launch {
            recording.observeReportContents("unavailable") {
                flow {
                    if (++reads == 1) {
                        emit("original")
                        throw IllegalStateException("Database unavailable")
                    }
                    emit("recovered")
                }
            }.toList(contents)
        }
        runCurrent()
        assertEquals(listOf("original", "unavailable"), contents)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("original", "unavailable", "recovered"), contents)
    }

    @Test
    fun aReplacementOrDiscardCancelsThePreviousRecordingLookup() = runTest {
        val recording = MutableStateFlow<String?>("old")
        val contents = mutableListOf<String>()
        var oldReads = 0
        backgroundScope.launch {
            recording.observeReportContents("unavailable") { current ->
                if (current == "old") {
                    oldReads++
                    throw IllegalStateException("Scenario query could not start")
                }
                flowOf(current)
            }.toList(contents)
        }
        runCurrent()
        assertEquals(listOf("unavailable"), contents)

        recording.value = "replacement"
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, oldReads)
        assertEquals(listOf("unavailable", "replacement"), contents)

        recording.value = null
        runCurrent()
        assertEquals(listOf("unavailable", "replacement", "unavailable"), contents)
    }

    @Test
    fun aFailedReportSourceShowsUnavailable() = runTest {
        val source = flow<String?> { throw IllegalStateException("Saved reports unavailable") }
        assertEquals(listOf("unavailable"), source.observeReportContents("unavailable") { flowOf(it) }.toList())
    }

    @Test
    fun cancellationStillClosesTheReportReadWithoutPublishingUnavailable() = runTest {
        val cancelled = CancellationException("Report closed")
        val emitted = mutableListOf<Boolean>()
        val result = runCatching {
            flow<Boolean?> { throw cancelled }.observeReportContents(false) { flowOf(it) }.toList(emitted)
        }

        val failure = result.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancelled.message, failure?.message)
        assertEquals(emptyList<Boolean>(), emitted)
    }
}
