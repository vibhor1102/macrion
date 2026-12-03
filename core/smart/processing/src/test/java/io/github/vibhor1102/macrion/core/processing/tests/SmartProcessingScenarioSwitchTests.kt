/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.tests

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.DetectorState
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepositoryImpl
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmartProcessingScenarioSwitchTests {
    private val conditionImageWrites = ConditionImageWrites()

    @Test
    fun playbackAvailabilityDoesNotReuseThePreviousScenariosEvents() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        val scenarios = mockk<IRepository>()
        val first = MutableStateFlow<Boolean?>(true)
        val second = MutableStateFlow<Boolean?>(null)
        every { scenarios.observeHasEnabledStartEvent(1) } returns first.filterNotNull()
        every { scenarios.observeHasEnabledStartEvent(2) } returns second.filterNotNull()
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        val availability = mutableListOf<Boolean>()
        backgroundScope.launch { repository.canStartDetection.collect { availability.add(it) } }

        repository.setScenarioId(Identifier(databaseId = 1))
        testScheduler.runCurrent()
        assertEquals(true, availability.last())

        repository.setScenarioId(Identifier(databaseId = 2))
        testScheduler.runCurrent()
        assertEquals(false, availability.last())

        second.value = true
        testScheduler.runCurrent()
        assertEquals(true, availability.last())

        repository.stopScreenRecord()
        testScheduler.runCurrent()
        assertEquals(false, availability.last())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun availabilityRecoversAfterAFailedReadForTheSameScenario() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        val scenarios = mockk<IRepository>()
        val failRead = CompletableDeferred<Unit>()
        every { scenarios.observeHasEnabledStartEvent(1) } returnsMany listOf(
            flow {
                emit(true)
                failRead.await()
                error("Test Room read failure")
            },
            flowOf(true),
        )
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        val availability = mutableListOf<Boolean>()
        backgroundScope.launch { repository.canStartDetection.collect { availability.add(it) } }

        repository.setScenarioId(Identifier(databaseId = 1))
        testScheduler.runCurrent()
        assertTrue(availability.last())

        failRead.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(availability.last())

        testScheduler.advanceTimeBy(5_000L)
        testScheduler.runCurrent()
        assertTrue(availability.last())
    }

    @Test
    fun failedPlaybackAndPreviewReadsAllowAnotherAttempt() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        every { detector.startDetection(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true
        val scenarios = mockk<IRepository>()
        val scenario = Scenario(Identifier(databaseId = 1), "Test", 600)
        val content = ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
        coEvery { scenarios.getScenarioContent(1) } throws IllegalStateException("Scenario read failed") andThen content
        coEvery { scenarios.getCounters(1) } throws IllegalStateException("Counter read failed")
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        repository.setScenarioId(scenario.id)

        assertFalse(repository.startDetection(context, liveDebugging = false, generateReport = false))
        assertNull(repository.tryAction(context, scenario, mockk<Action>()))
        verify(exactly = 0) { detector.startDetection(any(), any(), any(), any(), any(), any(), any(), any(), any()) }

        assertTrue(repository.startDetection(context, liveDebugging = false, generateReport = false))
        verify(exactly = 1) { detector.startDetection(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun stoppingDuringCounterLookupPreventsTheActionFromStarting() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        val scenarios = mockk<IRepository>()
        val scenario = Scenario(Identifier(databaseId = 1), "Test", 600)
        val lookupStarted = CompletableDeferred<Unit>()
        val finishLookup = CompletableDeferred<Unit>()
        coEvery { scenarios.getCounters(1) } coAnswers {
            lookupStarted.complete(Unit)
            finishLookup.await()
            emptyList()
        }
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        repository.setScenarioId(scenario.id)

        val pending = async { repository.tryAction(context, scenario, mockk<Action>()) }
        lookupStarted.await()
        repository.stopDetection()
        finishLookup.complete(Unit)
        pending.await()

        verify(exactly = 0) { detector.startDetection(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun previewCanOnlyStopItsOwnActiveDetection() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        val state = MutableStateFlow(DetectorState.RECORDING)
        every { detector.state } returns state
        every { detector.startDetection(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            state.value = DetectorState.DETECTING
            true
        }
        every { detector.stopDetection() } answers { state.value = DetectorState.RECORDING }
        val scenarios = mockk<IRepository>()
        val scenario = Scenario(Identifier(databaseId = 1), "Test", 600)
        coEvery { scenarios.getCounters(1) } returns emptyList()
        coEvery { scenarios.getScenarioContent(1) } returns ScenarioContent(scenario, emptyList(), emptyList(), emptyList())
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        repository.setScenarioId(scenario.id)

        val preview = checkNotNull(repository.tryAction(context, scenario, mockk<Action>()))
        assertTrue(preview.stop())

        val completedPreview = checkNotNull(repository.tryAction(context, scenario, mockk<Action>()))
        state.value = DetectorState.RECORDING // Detection finished without an explicit stop.
        assertFalse(completedPreview.stop())
        assertTrue(repository.startDetection(context, liveDebugging = false, generateReport = false))
        assertFalse(completedPreview.stop())
        verify(exactly = 1) { detector.stopDetection() }
    }

    @Test
    fun oldPlayCannotStartAReopenedScenarioWithTheSameId() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        every { detector.detectionStopSequence } returns MutableStateFlow(0L)
        every { detector.needsEntireScreenCapture } returns MutableStateFlow(false)
        val scenarios = mockk<IRepository>(relaxed = true)
        val selectedId = Identifier(databaseId = 1)
        val started = CompletableDeferred<Unit>()
        val releaseRead = CompletableDeferred<Unit>()
        coEvery { scenarios.getScenarioContent(selectedId.databaseId) } coAnswers {
            started.complete(Unit)
            releaseRead.await()
            ScenarioContent(mockk<Scenario>(), emptyList(), emptyList(), emptyList())
        }
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        repository.setScenarioId(selectedId)

        val pending = async { repository.startDetection(context, liveDebugging = false, generateReport = false) }
        started.await()
        repository.stopScreenRecord()
        repository.setScenarioId(selectedId)
        releaseRead.complete(Unit)

        assertFalse(pending.await())
        verify(exactly = 0) { detector.startDetection(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun acceptedSwitchPersistsAfterStopWithoutReplacingTheNewSession() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        val state = MutableStateFlow(DetectorState.RECORDING)
        every { detector.state } returns state
        every { detector.detectionStopSequence } returns MutableStateFlow(0L)
        every { detector.needsEntireScreenCapture } returns MutableStateFlow(false)
        every { detector.stopScreenRecord() } answers { state.value = DetectorState.CREATED }
        every { detector.withPausedRecording(any()) } answers {
            firstArg<() -> Unit>().invoke()
            true
        }

        val writes = mockk<IRepository>(relaxed = true)
        val started = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val old = Identifier(databaseId = 1)
        val target = Identifier(databaseId = 2)
        coEvery { writes.markAsUsed(target) } coAnswers {
            started.complete(Unit)
            releaseWrite.await()
        }
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), writes, detector, conditionImageWrites)
        repository.setScenarioId(old)

        val pending = async { repository.setScenarioIdAndMarkAsUsed(old, target) }
        started.await()
        assertEquals(target, repository.scenarioId.value)
        repository.stopScreenRecord()
        assertNull(repository.scenarioId.value)

        // A new recording can select the same original ID before the old write returns.
        repository.setScenarioId(old)
        state.value = DetectorState.RECORDING
        releaseWrite.complete(Unit)

        assertTrue(pending.await())
        assertEquals(old, repository.scenarioId.value)
        coVerify(exactly = 1) { writes.markAsUsed(target) }
    }

    @Test
    fun rejectedSwitchDoesNotRecordUsage() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.CREATED)
        every { detector.withPausedRecording(any()) } returns false
        val scenarios = mockk<IRepository>(relaxed = true)
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        val old = Identifier(databaseId = 1)
        val target = Identifier(databaseId = 2)
        repository.setScenarioId(old)

        assertFalse(repository.setScenarioIdAndMarkAsUsed(old, target))
        assertEquals(old, repository.scenarioId.value)
        coVerify(exactly = 0) { scenarios.markAsUsed(any()) }
    }

    @Test
    fun failedBackgroundUsageWriteKeepsTheSelectedScenario() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        val scenarios = mockk<IRepository>(relaxed = true)
        val selected = Identifier(databaseId = 1)
        coEvery { scenarios.markAsUsed(selected) } throws IllegalStateException("Database unavailable")
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)

        repository.setScenarioId(selected, markAsUsed = true)
        testScheduler.runCurrent()

        coVerify(exactly = 1) { scenarios.markAsUsed(selected) }
        assertEquals(selected, repository.scenarioId.value)
    }

    @Test
    fun failedScreenOnSettingReadAllowsTheNextDetectionToManageTheWakeLock() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        val state = MutableStateFlow(DetectorState.RECORDING)
        every { detector.state } returns state
        val scenarios = mockk<IRepository>(relaxed = true)
        val selected = Identifier(databaseId = 1)
        coEvery { scenarios.getKeepScreenOn(selected.databaseId) } throws IllegalStateException("Database unavailable")
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        repository.setScenarioId(selected)
        state.value = DetectorState.DETECTING
        testScheduler.runCurrent()
        assertFalse(wakeLock.isHeld)

        state.value = DetectorState.RECORDING
        testScheduler.runCurrent()
        coEvery { scenarios.getKeepScreenOn(selected.databaseId) } returns true
        state.value = DetectorState.DETECTING
        testScheduler.runCurrent()
        assertTrue(wakeLock.isHeld)

        state.value = DetectorState.RECORDING
        testScheduler.runCurrent()
        assertFalse(wakeLock.isHeld)
    }

    @Test
    fun pausingCancelsAnUnfinishedScreenOnSettingLookup() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        val state = MutableStateFlow(DetectorState.RECORDING)
        every { detector.state } returns state
        val scenarios = mockk<IRepository>()
        val selected = Identifier(databaseId = 1)
        var lookupCancelled = false
        coEvery { scenarios.getKeepScreenOn(selected.databaseId) } coAnswers {
            try {
                awaitCancellation()
            } finally {
                lookupCancelled = true
            }
        }
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        val wakeLock = ShadowPowerManager.getLatestWakeLock()
        repository.setScenarioId(selected)
        state.value = DetectorState.DETECTING
        testScheduler.runCurrent()
        coVerify(exactly = 1) { scenarios.getKeepScreenOn(selected.databaseId) }

        state.value = DetectorState.STOPPING_DETECTION
        testScheduler.runCurrent()
        assertTrue(lookupCancelled)
        assertFalse(wakeLock.isHeld)
    }

    @Test
    fun failedUsageWriteRestoresTheOriginalScenario() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val detector = mockk<DetectorEngine>(relaxed = true)
        every { detector.state } returns MutableStateFlow(DetectorState.RECORDING)
        every { detector.withPausedRecording(any()) } answers {
            firstArg<() -> Unit>().invoke()
            true
        }
        val scenarios = mockk<IRepository>(relaxed = true)
        val repository = SmartProcessingRepositoryImpl(context, StandardTestDispatcher(testScheduler), scenarios, detector, conditionImageWrites)
        val old = Identifier(databaseId = 1)
        val target = Identifier(databaseId = 2)
        val failure = IllegalStateException("database")
        coEvery { scenarios.markAsUsed(target) } throws failure
        repository.setScenarioId(old)

        val error = runCatching { repository.setScenarioIdAndMarkAsUsed(old, target) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(failure.message, error?.message)
        assertEquals(old, repository.scenarioId.value)
    }
}
