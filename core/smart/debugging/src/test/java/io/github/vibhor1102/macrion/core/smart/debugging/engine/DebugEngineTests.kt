/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.engine

import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugConfigurationLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepositoryImpl
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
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
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DebugEngineTests {
    @Test
    fun aSlowReportWriterPausesNewFramesWithoutDroppingQueuedRecords() = runTest {
        val writer = CompletableDeferred<Boolean>()
        val storage = reportStorage()
        coEvery { storage.startReportWrite() } coAnswers { writer.await() }
        val reports = mutableListOf<DebugReportOverview>()
        coEvery { storage.stopReportWrite(any()) } coAnswers {
            reports += firstArg<DebugReportOverview>()
        }
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns true
        }
        val engine = engine(StandardTestDispatcher(testScheduler), storage, config)
        engine.onSessionStarted(Scenario(Identifier(databaseId = 1), "Slow writer", 600), emptyList(), false, true, emptyList())
        val frameCount = MAX_PENDING_DEBUG_OPERATIONS / 2
        repeat(frameCount) {
            engine.onFrameProcessingStarted()
            engine.onFrameProcessingCompleted()
        }

        val nextFrame = async { engine.awaitNextFrameCapacity() }
        runCurrent()
        assertFalse(nextFrame.isCompleted)

        writer.complete(true)
        nextFrame.await()
        engine.onSessionEnded()
        runCurrent()

        assertEquals(frameCount.toLong(), reports.single().frameCount)
    }

    @Test
    fun aDelayedReportWriteCannotResetTheNextSessionsRecorders() = runTest {
        val firstWriteReached = CompletableDeferred<Unit>()
        val finishFirstWrite = CompletableDeferred<Unit>()
        val completedReports = mutableListOf<DebugReportOverview>()
        val dataSource = reportStorage()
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
        engine.onFrameProcessingStarted()
        engine.onFrameProcessingCompleted()
        engine.onSessionEnded()
        runCurrent()
        assertTrue(firstWriteReached.isCompleted)

        try {
            engine.onSessionStarted(Scenario(Identifier(databaseId = 2), "Second", 600), emptyList(), true, true, emptyList())
            repeat(2) {
                engine.onFrameProcessingStarted()
                engine.onFrameProcessingCompleted()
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
        val dataSource = reportStorage()
        val storageOperations = mutableListOf<String>()
        coEvery { dataSource.startReportWrite() } coAnswers {
            storageOperations += "start"
            true
        }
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
        val dataSource = reportStorage()
        val config = mockk<DebugConfigurationLocalDataSource>()
        every { config.isDebugReportEnabled() } returnsMany listOf(true, false)
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)

        engine.onSessionStarted(Scenario(Identifier(databaseId = 1), "First", 600), emptyList(), false, true, emptyList())
        engine.onSessionEnded()
        runCurrent()

        coVerify(exactly = 0) { dataSource.startReportWrite() }
        coVerify(exactly = 0) { dataSource.stopReportWrite(any()) }
    }

    @Test
    fun failedReportWritesLeaveLiveDebuggingAndLaterRecordingsAvailable() = runTest {
        val dataSource = reportStorage()
        coEvery { dataSource.startReportWrite() } returnsMany listOf(false, true, true)
        coEvery { dataSource.writeEventOccurrenceToReport(any()) } returnsMany listOf(false, true)
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns true
        }
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)
        val scenario = Scenario(Identifier(databaseId = 1), "Match test", 600)
        val event = ScreenEvent(
            id = Identifier(databaseId = 2), scenarioId = scenario.id, name = "Match", conditionOperator = AND,
            priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        fun recordMatch() {
            engine.onEventProcessingStarted(event)
            engine.onEventProcessingCompleted(event, true, emptyList())
            engine.onEventActionsExecuted(event, emptyList())
        }

        engine.onSessionStarted(scenario, emptyList(), true, true, listOf(event))
        recordMatch()
        runCurrent()
        assertEquals(1, checkNotNull(engine.lastEventProcessed.value).fulfilledCount)
        engine.onSessionEnded()
        runCurrent()
        coVerify(exactly = 0) { dataSource.writeMessageToReport(any()) }
        coVerify(exactly = 0) { dataSource.writeEventOccurrenceToReport(any()) }

        engine.onSessionStarted(scenario, emptyList(), true, true, listOf(event))
        recordMatch()
        recordMatch()
        runCurrent()
        assertEquals(2, checkNotNull(engine.lastEventProcessed.value).fulfilledCount)
        engine.onSessionEnded()
        runCurrent()
        coVerify(exactly = 1) { dataSource.writeMessageToReport(any()) }
        coVerify(exactly = 1) { dataSource.writeEventOccurrenceToReport(any()) }
        coVerify(exactly = 0) { dataSource.stopReportWrite(any()) }

        engine.onSessionStarted(scenario, emptyList(), true, true, listOf(event))
        recordMatch()
        engine.onSessionEnded()
        runCurrent()
        coVerify(exactly = 3) { dataSource.writeMessageToReport(any()) }
        coVerify(exactly = 2) { dataSource.writeEventOccurrenceToReport(any()) }
        coVerify(exactly = 1) { dataSource.stopReportWrite(any()) }
    }

    @Test
    fun recordsProcessingTimeEvenWhenTheWriterHandlesTheWholeFrameLater() = runTest {
        val dataSource = reportStorage()
        val occurrences = mutableListOf<DebugReportEventOccurrence>()
        coEvery { dataSource.writeEventOccurrenceToReport(any()) } coAnswers {
            occurrences += firstArg<DebugReportEventOccurrence>()
            true
        }
        val reports = mutableListOf<DebugReportOverview>()
        coEvery { dataSource.stopReportWrite(any()) } coAnswers {
            reports += firstArg<DebugReportOverview>()
        }
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns true
        }
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)
        val scenario = Scenario(Identifier(databaseId = 1), "Timed", 600)
        val eventId = Identifier(databaseId = 2)
        val condition = ScreenCondition.Image(
            id = Identifier(databaseId = 3), eventId = eventId, name = "Image", threshold = 4,
            shouldBeDetected = true, priority = 0, path = "image", area = Rect(0, 0, 20, 20),
            detectionType = EXACT,
        )
        val event = ScreenEvent(
            id = eventId, scenarioId = scenario.id, name = "Match", conditionOperator = AND,
            conditions = listOf(condition), priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        val result = ProcessedConditionResult.Screen(true, true, condition, 100.0, null, null)

        engine.onSessionStarted(scenario, emptyList(), true, true, listOf(event))
        engine.onFrameProcessingStarted()
        engine.onEventProcessingStarted(event)
        engine.onScreenConditionProcessingStarted()
        ShadowSystemClock.advanceBy(Duration.ofMillis(23))
        engine.onScreenConditionProcessingCompleted(result)
        engine.onEventProcessingCompleted(event, fulfilled = true, listOf(result))
        engine.onEventActionsExecuted(event, listOf(result))

        engine.onEventProcessingStarted(event)
        ShadowSystemClock.advanceBy(Duration.ofMillis(31))
        engine.onEventProcessingCompleted(event, fulfilled = false, emptyList())
        engine.onFrameProcessingCompleted()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        runCurrent()

        val liveResult = checkNotNull(engine.lastEventProcessed.value)
        assertFalse(liveResult.fulfilled)
        assertEquals(31L, liveResult.processingDurationMs)
        assertEquals(1, liveResult.fulfilledCount)
        val occurrence = occurrences.single() as DebugReportEventOccurrence.ScreenEvent
        val conditionResult = occurrence.conditionsResults.single() as DebugReportConditionResult.ScreenCondition
        assertEquals(23L, occurrence.relativeTimestampMs)
        assertEquals(23L, conditionResult.detectionDurationMs)

        engine.onSessionEnded()
        runCurrent()
        val report = reports.single()
        assertEquals(1L, report.frameCount)
        assertEquals(54L, report.averageFrameProcessingDuration.inWholeMilliseconds)
        assertEquals(event.name, report.initialEvents?.single()?.name)
    }

    @Test
    fun captureChangeClearsThePreviousMatchWithLiveDebugOnly() = runTest {
        val dataSource = reportStorage()
        val config = mockk<DebugConfigurationLocalDataSource>()
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)
        val scenario = Scenario(Identifier(databaseId = 1), "Rotate", 600)
        val event = ScreenEvent(
            id = Identifier(databaseId = 2), scenarioId = scenario.id, name = "Match", conditionOperator = AND,
            priority = 0, keepDetecting = false, cooldownMs = 0,
        )

        engine.onSessionStarted(scenario, emptyList(), true, false, emptyList())
        engine.onEventProcessingStarted(event)
        engine.onEventProcessingCompleted(event, true, emptyList())
        runCurrent()
        assertNotNull(engine.lastEventProcessed.value)

        engine.onEventsProcessingCancelled()
        runCurrent()

        assertNull(engine.lastEventProcessed.value)
        coVerify(exactly = 0) { dataSource.startReportWrite() }
    }

    @Test
    fun captureChangeClearsTheMatchButKeepsTheSessionCountDuringReportRecording() = runTest {
        val dataSource = reportStorage()
        val config = mockk<DebugConfigurationLocalDataSource> {
            every { isDebugReportEnabled() } returns true
        }
        val engine = engine(StandardTestDispatcher(testScheduler), dataSource, config)
        val scenario = Scenario(Identifier(databaseId = 1), "Rotate", 600)
        val event = ScreenEvent(
            id = Identifier(databaseId = 2), scenarioId = scenario.id, name = "Match", conditionOperator = AND,
            priority = 0, keepDetecting = false, cooldownMs = 0,
        )
        engine.onSessionStarted(scenario, emptyList(), true, true, emptyList())
        engine.onEventProcessingStarted(event)
        engine.onEventProcessingCompleted(event, true, emptyList())
        runCurrent()
        assertEquals(1, checkNotNull(engine.lastEventProcessed.value).fulfilledCount)

        engine.onEventsProcessingCancelled()
        runCurrent()
        assertNull(engine.lastEventProcessed.value)

        engine.onEventProcessingStarted(event)
        engine.onEventProcessingCompleted(event, true, emptyList())
        runCurrent()
        assertEquals(2, checkNotNull(engine.lastEventProcessed.value).fulfilledCount)

        engine.onSessionEnded()
        runCurrent()
        engine.onSessionStarted(scenario, emptyList(), true, true, emptyList())
        engine.onEventProcessingStarted(event)
        engine.onEventProcessingCompleted(event, true, emptyList())
        runCurrent()
        assertEquals(1, checkNotNull(engine.lastEventProcessed.value).fulfilledCount)
    }

    private fun reportStorage(): DebugReportLocalDataSource = mockk(relaxed = true) {
        coEvery { startReportWrite() } returns true
        coEvery { writeMessageToReport(any()) } returns true
        coEvery { writeEventOccurrenceToReport(any()) } returns true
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
