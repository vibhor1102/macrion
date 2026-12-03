package io.github.vibhor1102.macrion.core.dumb.engine

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DumbEngineStartTest {
    private val action = DumbAction.DumbPause(Identifier(databaseId = 2), Identifier(databaseId = 1), "Pause", pauseDurationMs = 100)
    private val scenario = DumbScenario(Identifier(databaseId = 1), "Test", listOf(action), 1, false, 1, true, false)

    @Test fun playbackReadinessRecoversAndValidatesTheCurrentScenario() = runTest {
        val repository = mock<IDumbRepository>()
        val temporarilyUnavailable = scenario.copy(id = Identifier(databaseId = 2))
        val replacement = scenario.copy(id = Identifier(databaseId = 3))
        val replacementContent = MutableStateFlow<DumbScenario?>(replacement.copy(dumbActions = emptyList()))
        val finishRead = CompletableDeferred<Unit>()
        whenever(repository.getDumbScenarioFlow(1)).thenReturn(flowOf(scenario))
        whenever(repository.getDumbScenarioFlow(2)).thenReturn(flow {
            finishRead.await()
            error("Test Room observation failure")
        }).thenReturn(flowOf(temporarilyUnavailable))
        whenever(repository.getDumbScenarioFlow(3)).thenReturn(replacementContent)
        val engine = DumbEngine(
            repository, mock<DumbActionExecutor>(), mock<SettingsRepository>(), StandardTestDispatcher(testScheduler),
        )
        val readiness = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { engine.canStartScenario.collect { readiness.add(it) } }
        try {
            engine.init(scenario.id.databaseId)
            runCurrent()
            assertTrue(readiness.last())

            engine.init(temporarilyUnavailable.id.databaseId)
            runCurrent()
            assertFalse(readiness.last())
            finishRead.complete(Unit)
            runCurrent()
            assertFalse(readiness.last())

            advanceTimeBy(5_000L)
            runCurrent()
            assertTrue(readiness.last())

            engine.init(replacement.id.databaseId)
            runCurrent()
            assertFalse(readiness.last())

            replacementContent.value = replacement
            runCurrent()
            assertTrue(readiness.last())

            replacementContent.value = null
            runCurrent()
            assertFalse(readiness.last())
        } finally {
            engine.release()
        }
    }

    @Test fun stopWhileLoadingPreventsLaterExecution() = runTest {
        val repository = mock<IDumbRepository>()
        val executor = mock<DumbActionExecutor>()
        val loaded = CompletableDeferred<DumbScenario?>()
        whenever(repository.getDumbScenario(1)).doSuspendableAnswer { loaded.await() }
        val engine = DumbEngine(repository, executor, mock<SettingsRepository>(), StandardTestDispatcher(testScheduler))
        engine.init(scenario.id.databaseId)
        engine.startDumbScenario()
        assertTrue(engine.isRunning.value)
        runCurrent()
        engine.stopDumbScenario()
        assertFalse(engine.isRunning.value)
        loaded.complete(scenario)
        runCurrent()
        verify(executor, never()).executeDumbAction(any(), any())
        engine.release()
    }

    @Test fun repeatedPlayWhileLoadingPerformsOnlyOneLookup() = runTest {
        val repository = mock<IDumbRepository>()
        val loaded = CompletableDeferred<DumbScenario?>()
        whenever(repository.getDumbScenario(1)).doSuspendableAnswer { loaded.await() }
        val engine = DumbEngine(repository, mock<DumbActionExecutor>(), mock<SettingsRepository>(), StandardTestDispatcher(testScheduler))
        engine.init(scenario.id.databaseId)
        engine.startDumbScenario()
        engine.startDumbScenario()
        runCurrent()
        verify(repository, times(1)).getDumbScenario(1)
        engine.release()
        loaded.complete(scenario)
        runCurrent()
        assertFalse(engine.isRunning.value)
    }

    @Test fun freshPlayWorksAfterCancellingPendingStart() = runTest {
        val repository = mock<IDumbRepository>()
        val loaded = CompletableDeferred<DumbScenario?>()
        var reads = 0
        whenever(repository.getDumbScenario(1)).doSuspendableAnswer {
            if (++reads == 1) loaded.await() else scenario
        }
        val executor = mock<DumbActionExecutor>()
        val engine = DumbEngine(repository, executor, mock<SettingsRepository>(), StandardTestDispatcher(testScheduler))
        engine.init(scenario.id.databaseId)
        engine.startDumbScenario()
        runCurrent()
        engine.stopDumbScenario()
        engine.startDumbScenario()
        runCurrent()
        loaded.complete(scenario)
        runCurrent()
        verify(executor, times(1)).executeDumbAction(action, false)
        assertFalse(engine.isRunning.value)
        engine.release()
    }

    @Test fun missingScenarioReleasesStartingState() = runTest {
        val repository = mock<IDumbRepository>()
        val engine = DumbEngine(repository, mock<DumbActionExecutor>(), mock<SettingsRepository>(), StandardTestDispatcher(testScheduler))
        engine.init(scenario.id.databaseId)
        engine.startDumbScenario()
        runCurrent()
        assertFalse(engine.isRunning.value)
        engine.release()
    }

    @Test fun replayStartedByAnIdleObserverSurvivesThePreviousStop() = runTest {
        val repository = mock<IDumbRepository>()
        val initialLoad = CompletableDeferred<DumbScenario?>()
        var reads = 0
        whenever(repository.getDumbScenario(1)).doSuspendableAnswer {
            if (++reads == 1) initialLoad.await() else scenario
        }
        val executor = mock<DumbActionExecutor>()
        val engine = DumbEngine(repository, executor, mock<SettingsRepository>(), StandardTestDispatcher(testScheduler))
        engine.init(scenario.id.databaseId)
        engine.startDumbScenario()
        runCurrent()

        var retried = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.isRunning.collect { running ->
                if (!running && !retried) {
                    retried = true
                    engine.startDumbScenario()
                }
            }
        }
        try {
            engine.stopDumbScenario()
            runCurrent()

            assertTrue(retried)
            verify(executor).executeDumbAction(action, false)
            assertFalse(engine.isRunning.value)
        } finally {
            engine.release()
        }
    }

    @Test fun aRunningObserverCanPauseBeforeTheScenarioLookupStarts() = runTest {
        val repository = mock<IDumbRepository>()
        val engine = DumbEngine(
            repository, mock<DumbActionExecutor>(), mock<SettingsRepository>(), StandardTestDispatcher(testScheduler),
        )
        engine.init(scenario.id.databaseId)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.isRunning.collect { running -> if (running) engine.stopDumbScenario() }
        }
        try {
            engine.startDumbScenario()
            runCurrent()

            assertFalse(engine.isRunning.value)
            verify(repository, never()).getDumbScenario(1)
        } finally {
            engine.release()
        }
    }

    @Test fun aRunningObserverCanCancelTryBeforeTheActionStarts() = runTest {
        val executor = mock<DumbActionExecutor>()
        val engine = DumbEngine(
            mock<IDumbRepository>(), executor, mock<SettingsRepository>(), StandardTestDispatcher(testScheduler),
        )
        engine.init(scenario.id.databaseId)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.isRunning.collect { running -> if (running) engine.stopDumbScenario() }
        }
        try {
            var completions = 0
            assertNotNull(engine.tryDumbAction(action) { completions++ })
            runCurrent()

            verify(executor, never()).executeDumbAction(any(), any())
            assertEquals(1, completions)
            assertFalse(engine.isRunning.value)
        } finally {
            engine.release()
        }
    }

    @Test fun completedPreviewCannotStopScenarioPlayback() = runTest {
        val repository = mock<IDumbRepository>()
        val lookup = CompletableDeferred<DumbScenario?>()
        whenever(repository.getDumbScenario(1)).doSuspendableAnswer { lookup.await() }
        val engine = DumbEngine(
            repository, mock<DumbActionExecutor>(), mock<SettingsRepository>(), StandardTestDispatcher(testScheduler),
        )
        engine.init(scenario.id.databaseId)
        try {
            val preview = checkNotNull(engine.tryDumbAction(action) {})
            runCurrent()
            assertFalse(engine.isRunning.value)

            engine.startDumbScenario()
            assertFalse(preview.stop())
            assertTrue(engine.isRunning.value)
        } finally {
            engine.release()
        }
    }

    @Test fun usageLookupAndActionFailuresAllowAnotherPlay() = runTest {
        val repository = mock<IDumbRepository>()
        whenever(repository.markAsUsed(scenario.id)).thenThrow(IllegalStateException("Test usage write failure"))
        whenever(repository.getDumbScenario(1))
            .thenThrow(IllegalStateException("Test scenario read failure"))
            .thenReturn(scenario)
        val executor = mock<DumbActionExecutor>()
        whenever(executor.executeDumbAction(action, false))
            .thenThrow(IllegalStateException("Test action failure"))
            .thenReturn(Unit)
        val engine = DumbEngine(repository, executor, mock<SettingsRepository>(), StandardTestDispatcher(testScheduler))
        try {
            engine.init(scenario.id.databaseId)
            repeat(3) {
                engine.startDumbScenario()
                assertTrue(engine.isRunning.value)
                runCurrent()
                assertFalse(engine.isRunning.value)
            }
            verify(executor, times(2)).executeDumbAction(action, false)
            verify(executor).onScenarioLoopFinished()
        } finally {
            engine.release()
        }
    }
}
