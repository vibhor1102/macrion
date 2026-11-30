/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.engine

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.EventType
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugConfigurationLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepositoryImpl
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ConditionProfileRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.CounterValuesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.DebugReportOverviewRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventOccurrencesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventStateRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ProcessingTimingRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ScreenConditionOccurrenceRecorder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DebugEngineTests {
    @Test
    fun aDelayedReportWriteCannotResetTheNextSessionsRecorders() = runTest {
        val firstWriteReached = CompletableDeferred<Unit>()
        val finishFirstWrite = CompletableDeferred<Unit>()
        val completedReports = mutableListOf<DebugReportOverview>()
        val dataSource = mockk<DebugReportLocalDataSource>(relaxed = true)
        coEvery { dataSource.stopReportWrite(any()) } coAnswers {
            val overview = firstArg<DebugReportOverview>()
            if (overview.scenarioId == 1L) {
                firstWriteReached.complete(Unit)
                finishFirstWrite.await()
            }
            completedReports += overview
        }
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns true
        }
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)

        engine.onSessionStarted(Scenario(Identifier(databaseId = 1), "First", 600), emptyList(), true, true, emptyList())
        engine.onEventsListProcessingStarted(EventType.Screen)
        engine.onEventsProcessingCompleted(EventType.Screen)
        engine.onSessionEnded()
        runCurrent()
        assertTrue(firstWriteReached.isCompleted)

        try {
            engine.onSessionStarted(Scenario(Identifier(databaseId = 2), "Second", 600), emptyList(), true, true, emptyList())
            repeat(2) {
                engine.onEventsListProcessingStarted(EventType.Screen)
                engine.onEventsProcessingCompleted(EventType.Screen)
            }
            runCurrent()
            coVerify(exactly = 1) { dataSource.startReportWrite() }
        } finally {
            finishFirstWrite.complete(Unit)
        }

        engine.onSessionEnded()
        runCurrent()
        assertEquals(listOf(1L to 1L, 2L to 2L), completedReports.map { it.scenarioId to it.frameCount })
    }

    @Test
    fun disablingReportsDiscardsTheOldWriteBeforeTheNextRecordingStarts() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val dataSource = mockk<DebugReportLocalDataSource>(relaxed = true)
        val storageOperations = mutableListOf<String>()
        coEvery { dataSource.startReportWrite() } coAnswers { storageOperations += "start" }
        coEvery { dataSource.deleteReport() } coAnswers { storageOperations += "discard" }
        coEvery { dataSource.stopReportWrite(any()) } coAnswers {
            storageOperations += "finish ${firstArg<DebugReportOverview>().scenarioId}"
        }
        var reportingEnabled = true
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } answers { reportingEnabled }
            every { setDebuggingConfig(any(), any()) } answers { reportingEnabled = secondArg() }
        }
        val engine = engine(ioDispatcher, dataSource, config)
        val repository = DebuggingRepositoryImpl(ioDispatcher, engine, config, dataSource)

        engine.onSessionStarted(Scenario(Identifier(databaseId = 1), "First", 600), emptyList(), false, true, emptyList())
        runCurrent()
        repository.setDebuggingConfig(debugView = false, debugReport = false)
        assertFalse(repository.isDebugReportEnabled())
        repository.setDebuggingConfig(debugView = false, debugReport = true)
        assertTrue(repository.isDebugReportEnabled())

        engine.onSessionEnded()
        engine.onSessionStarted(Scenario(Identifier(databaseId = 2), "Second", 600), emptyList(), false, true, emptyList())
        engine.onSessionEnded()
        runCurrent()

        assertEquals(listOf("start", "discard", "start", "finish 2"), storageOperations)
    }

    @Test
    fun aQueuedStartChecksTheSettingBeforeOpeningAReport() = runTest {
        val dataSource = mockk<DebugReportLocalDataSource>(relaxed = true)
        val config = mockk<DebugConfigurationLocalDataSource>()
        every { config.isDebugReportEnabled() } returnsMany listOf(true, false)
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)

        engine.onSessionStarted(Scenario(Identifier(databaseId = 1), "First", 600), emptyList(), false, true, emptyList())
        engine.onSessionEnded()
        runCurrent()

        coVerify(exactly = 0) { dataSource.startReportWrite() }
        coVerify(exactly = 0) { dataSource.stopReportWrite(any()) }
    }

    private fun engine(
        dispatcher: CoroutineDispatcher,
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
