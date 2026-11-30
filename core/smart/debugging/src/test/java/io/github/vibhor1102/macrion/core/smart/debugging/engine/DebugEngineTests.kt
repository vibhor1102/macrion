/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.engine

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.EventType
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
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
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
        val engine = DebugEngine(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            debugReportLocalDataSource = dataSource,
            overviewRecorder = DebugReportOverviewRecorder(),
            eventOccurrencesRecorder = EventOccurrencesRecorder(),
            screenConditionOccurrenceRecorder = ScreenConditionOccurrenceRecorder(),
            counterValuesRecorder = CounterValuesRecorder(),
            eventStateRecorder = EventStateRecorder(),
            conditionProfileRecorder = ConditionProfileRecorder(),
            processingTimingRecorder = ProcessingTimingRecorder(),
        )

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
}
