/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain

import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionTimings
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.engine.DebugEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DebuggingRepositoryActivityTests {

    @Test
    fun activeReadersShareOneReportReadAndReceiveItsReplacement() = runTest {
        val revision = MutableStateFlow(0L)
        val original = mockk<DebugReportActivity>()
        val replacement = mockk<DebugReportActivity>()
        val storage = mockk<DebugReportLocalDataSource> {
            every { isReportAvailable } returns MutableStateFlow(true)
            every { reportRevision } returns revision
            coEvery { readActivity() } returns original
        }
        val engine = mockk<DebugEngine> {
            every { isDebuggingSession } returns MutableStateFlow(false)
            every { lastEventProcessed } returns MutableStateFlow(null)
        }
        val repository = DebuggingRepositoryImpl(StandardTestDispatcher(testScheduler), engine, mockk(), storage)
        val overview = mutableListOf<DebugReportActivity?>()
        val timeline = mutableListOf<DebugReportActivity?>()

        val overviewReader = backgroundScope.launch { repository.getLastReportActivity().collect(overview::add) }
        runCurrent()
        val timelineReader = backgroundScope.launch { repository.getLastReportActivity().collect(timeline::add) }
        runCurrent()

        coVerify(exactly = 1) { storage.readActivity() }
        assertEquals(listOf(original), overview)
        assertEquals(listOf(original), timeline)

        coEvery { storage.readActivity() } returns replacement
        revision.value++
        runCurrent()

        coVerify(exactly = 2) { storage.readActivity() }
        assertEquals(listOf(original, replacement), overview)
        assertEquals(listOf(original, replacement), timeline)

        overviewReader.cancel()
        timelineReader.cancel()
        runCurrent()
        backgroundScope.launch { repository.getLastReportActivity().collect {} }
        runCurrent()

        coVerify(exactly = 3) { storage.readActivity() }
    }

    @Test
    fun overviewAndConditionsDiscardAnOldReadAndFollowThePublishedReport() = runTest {
        val revision = MutableStateFlow(0L)
        val originalOverview = mockk<DebugReportOverview>()
        val nextOverview = mockk<DebugReportOverview>()
        val originalTimings = mockk<DebugReportConditionTimings>()
        val nextTimings = mockk<DebugReportConditionTimings>()
        val oldTimingRead = CompletableDeferred<DebugReportConditionTimings>()
        val storage = mockk<DebugReportLocalDataSource> {
            every { isReportAvailable } returns MutableStateFlow(true)
            every { reportRevision } returns revision
            coEvery { readOverview() } returns originalOverview
            coEvery { readConditionTimings() } coAnswers { oldTimingRead.await() }
        }
        val engine = mockk<DebugEngine> {
            every { isDebuggingSession } returns MutableStateFlow(false)
            every { lastEventProcessed } returns MutableStateFlow(null)
        }
        val repository = DebuggingRepositoryImpl(StandardTestDispatcher(testScheduler), engine, mockk(), storage)
        val overviews = mutableListOf<DebugReportOverview?>()
        val timings = mutableListOf<DebugReportConditionTimings?>()

        backgroundScope.launch { repository.getLastReportOverview().collect(overviews::add) }
        backgroundScope.launch { repository.getLastReportConditionTimings().collect(timings::add) }
        runCurrent()
        assertEquals(listOf(originalOverview), overviews)
        coVerify(exactly = 1) { storage.readConditionTimings() }
        assertEquals(emptyList<DebugReportConditionTimings?>(), timings)

        coEvery { storage.readOverview() } returns nextOverview
        coEvery { storage.readConditionTimings() } returns nextTimings
        revision.value++
        runCurrent()
        oldTimingRead.complete(originalTimings)
        runCurrent()
        assertEquals(listOf(originalOverview, nextOverview), overviews)
        assertEquals(listOf(nextTimings), timings)

        coEvery { storage.readOverview() } returns null
        coEvery { storage.readConditionTimings() } returns null
        revision.value++
        runCurrent()
        assertEquals(listOf(originalOverview, nextOverview, null), overviews)
        assertEquals(listOf(nextTimings, null), timings)
    }
}
