/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain

import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.engine.DebugEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
}
