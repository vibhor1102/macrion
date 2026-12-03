/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.localservice

import android.content.Context
import android.content.Intent

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.processing.domain.model.ScenarioSwitchResult

import io.mockk.mockk

import java.io.PrintWriter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SmartScenarioSwitcherTest {

    private val currentScenarioId = Identifier(databaseId = 1L)
    private val targetScenario = scenario(2L, "Target")
    private lateinit var processingRepository: TestProcessingRepository
    private lateinit var scenarioRepository: TestScenarioRepository
    private lateinit var switcher: SmartScenarioSwitcher
    private lateinit var transitionMutex: Mutex
    private var serviceAvailable = true
    private var serviceSessionId = 1L
    private val changedScenarios = mutableListOf<Scenario>()
    private var onScenarioChanged: (Scenario) -> Unit = changedScenarios::add

    @Before
    fun setUp() {
        serviceAvailable = true
        serviceSessionId = 1L
        changedScenarios.clear()
        onScenarioChanged = changedScenarios::add
        processingRepository = TestProcessingRepository(currentScenarioId)
        scenarioRepository = TestScenarioRepository(listOf(targetScenario))

        transitionMutex = Mutex()
        switcher = SmartScenarioSwitcher(
            smartProcessingRepository = processingRepository,
            smartRepository = scenarioRepository,
            activeSmartSessionId = { serviceSessionId.takeIf { serviceAvailable } },
            scenarioTransitionMutex = transitionMutex,
            onScenarioChanged = { onScenarioChanged(it) },
        )
    }

    @Test
    fun `paused switch marks target used exactly once and notifies once`() = runTest {
        assertEquals(ScenarioSwitchResult.Success, switcher.switchTo(targetScenario))

        assertEquals(listOf(targetScenario.id), processingRepository.markedAsUsed)
        assertEquals(listOf(targetScenario), changedScenarios)
        assertEquals(0, processingRepository.stopScreenRecordCalls)
        assertEquals(0, processingRepository.startScreenRecordCalls)
    }

    @Test
    fun `a switch requested during detection waits for the pause while holding the transition lock`() = runTest {
        processingRepository.detectionStateValue.value = DetectionState.DETECTING
        val paused = CompletableDeferred<Boolean>()
        val request = async { switcher.switchTo(targetScenario) { paused.await() } }
        runCurrent()

        assertTrue(transitionMutex.isLocked)
        assertFalse(request.isCompleted)
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)

        processingRepository.detectionStateValue.value = DetectionState.RECORDING
        paused.complete(true)
        assertEquals(ScenarioSwitchResult.Success, request.await())
        assertEquals(targetScenario.id, processingRepository.scenarioId.value)
        assertFalse(transitionMutex.isLocked)
    }

    @Test
    fun `a failed pause does not install the target`() = runTest {
        val outcome = switcher.switchTo(targetScenario) { false }

        assertEquals(ScenarioSwitchResult.InvalidProcessingState, outcome)
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)
        assertEquals(emptyList<Identifier>(), processingRepository.markedAsUsed)
    }

    @Test
    fun `a deleted target leaves detection running`() = runTest {
        processingRepository.detectionStateValue.value = DetectionState.DETECTING

        val outcome = switcher.switchTo(scenario(3L, "Deleted")) {
            error("A missing target should never pause playback")
        }

        assertEquals(ScenarioSwitchResult.ScenarioUnavailable, outcome)
        assertEquals(DetectionState.DETECTING, processingRepository.detectionStateValue.value)
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)
    }

    @Test
    fun `duplicate switch requests are serialized and mark target once`() = runTest {
        val setStarted = CompletableDeferred<Unit>()
        val releaseSet = CompletableDeferred<Unit>()
        processingRepository.onMarkAsUsed = {
            setStarted.complete(Unit)
            releaseSet.await()
        }

        val firstRequest = async { switcher.switchTo(targetScenario) }
        setStarted.await()
        val secondRequest = async { switcher.switchTo(targetScenario) }
        runCurrent()

        assertFalse(secondRequest.isCompleted)
        releaseSet.complete(Unit)
        val results = listOf(firstRequest.await(), secondRequest.await())

        assertEquals(1, results.count { it == ScenarioSwitchResult.Success })
        assertEquals(1, results.count { it == ScenarioSwitchResult.CurrentScenario })
        assertEquals(listOf(targetScenario.id), processingRepository.markedAsUsed)
    }

    @Test
    fun `a queued switch cannot act on the replacement service session`() = runTest {
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        scenarioRepository.onGetScenario = {
            lookupStarted.complete(Unit)
            releaseLookup.await()
            targetScenario
        }

        val firstRequest = async { switcher.switchTo(targetScenario) }
        lookupStarted.await()
        val queuedRequest = async { switcher.switchTo(targetScenario) }
        runCurrent()
        assertFalse(queuedRequest.isCompleted)

        serviceSessionId++
        releaseLookup.complete(Unit)

        assertEquals(ScenarioSwitchResult.ServiceUnavailable, firstRequest.await())
        assertEquals(ScenarioSwitchResult.ServiceUnavailable, queuedRequest.await())
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)
        assertEquals(emptyList<Identifier>(), processingRepository.markedAsUsed)
    }

    @Test
    fun `current stale and invalid targets never mark usage`() = runTest {
        assertEquals(ScenarioSwitchResult.CurrentScenario, switcher.switchTo(scenario(1L, "Current")))

        assertEquals(ScenarioSwitchResult.ScenarioUnavailable, switcher.switchTo(scenario(3L, "Deleted")))

        processingRepository.detectionStateValue.value = DetectionState.DETECTING
        assertEquals(ScenarioSwitchResult.InvalidProcessingState, switcher.switchTo(targetScenario))

        assertEquals(emptyList<Identifier>(), processingRepository.markedAsUsed)
    }

    @Test
    fun `projection loss is reported without changing the loaded scenario`() = runTest {
        processingRepository.detectionStateValue.value = DetectionState.INACTIVE

        assertEquals(ScenarioSwitchResult.ProjectionUnavailable, switcher.switchTo(targetScenario))
        assertEquals(emptyList<Identifier>(), processingRepository.markedAsUsed)
    }

    @Test
    fun `projection loss during scenario lookup prevents a late switch`() = runTest {
        scenarioRepository.onGetScenario = {
            processingRepository.detectionStateValue.value = DetectionState.INACTIVE
            targetScenario
        }

        assertEquals(ScenarioSwitchResult.ProjectionUnavailable, switcher.switchTo(targetScenario))
        assertEquals(emptyList<Identifier>(), processingRepository.markedAsUsed)
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)
    }

    @Test
    fun `usage persistence failure does not change the loaded scenario`() = runTest {
        processingRepository.onMarkAsUsed = { throw IllegalStateException("database") }

        assertEquals(ScenarioSwitchResult.PersistenceFailure, switcher.switchTo(targetScenario))
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)
        assertEquals(emptyList<Scenario>(), changedScenarios)
    }

    @Test
    fun `service stop after switch acceptance skips the callback`() = runTest {
        processingRepository.onMarkAsUsed = {
            serviceAvailable = false
            processingRepository.stopScreenRecord()
        }

        assertEquals(ScenarioSwitchResult.Success, switcher.switchTo(targetScenario))
        assertEquals(null, processingRepository.scenarioId.value)
        assertEquals(emptyList<Scenario>(), changedScenarios)
    }

    @Test
    fun `service restart during scenario lookup prevents a stale switch`() = runTest {
        scenarioRepository.onGetScenario = {
            serviceSessionId++
            targetScenario
        }

        assertEquals(ScenarioSwitchResult.ServiceUnavailable, switcher.switchTo(targetScenario))
        assertEquals(emptyList<Identifier>(), processingRepository.markedAsUsed)
        assertEquals(currentScenarioId, processingRepository.scenarioId.value)
    }

    @Test
    fun `post switch callback failure does not turn a completed switch into a failure`() = runTest {
        onScenarioChanged = { throw IllegalStateException("notification") }

        assertEquals(ScenarioSwitchResult.Success, switcher.switchTo(targetScenario))
        assertEquals(targetScenario.id, processingRepository.scenarioId.value)
    }

    private fun scenario(id: Long, name: String) = Scenario(
        id = Identifier(databaseId = id),
        name = name,
        detectionQuality = 0,
    )
}

private class TestProcessingRepository(initialScenarioId: Identifier) : SmartProcessingRepository {
    private val scenarioIdValue = MutableStateFlow<Identifier?>(initialScenarioId)
    val detectionStateValue = MutableStateFlow(DetectionState.RECORDING)
    val markedAsUsed = mutableListOf<Identifier>()
    var onMarkAsUsed: suspend () -> Unit = {}
    var startScreenRecordCalls = 0
    var stopScreenRecordCalls = 0

    override val scenarioId: StateFlow<Identifier?> = scenarioIdValue
    override val canStartDetection: Flow<Boolean> = emptyFlow()
    override val detectionState: Flow<DetectionState> = detectionStateValue
    override val detectionPhase = flowOf(io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase.RECORDING)
    override val detectionStopSequence = MutableStateFlow(0L)
    override val needsEntireScreenCapture = MutableStateFlow(false)
    override val screenshotRateLimitError: Flow<Int> = emptyFlow()

    override fun isRunning() = detectionStateValue.value == DetectionState.DETECTING
    override fun isDetectionActive() = isRunning()
    override fun isScreenRecordActive() = true
    override fun canRequestDetection() = isScreenRecordActive()
    override fun isFullyStopped() = detectionStateValue.value == DetectionState.INACTIVE
    override fun setScenarioId(identifier: Identifier, markAsUsed: Boolean) { scenarioIdValue.value = identifier }
    override suspend fun setScenarioIdAndMarkAsUsed(expectedScenario: Identifier, identifier: Identifier): Boolean {
        if (!scenarioIdValue.compareAndSet(expectedScenario, identifier)) return false
        try {
            onMarkAsUsed()
        } catch (error: Exception) {
            scenarioIdValue.compareAndSet(identifier, expectedScenario)
            throw error
        }
        markedAsUsed += identifier
        return true
    }
    override fun startScreenRecord(resultCode: Int, data: Intent) { startScreenRecordCalls++ }
    override suspend fun startDetection(context: Context, liveDebugging: Boolean, generateReport: Boolean) = true
    override fun stopDetection() = Unit
    override fun stopScreenRecord() {
        stopScreenRecordCalls++
        scenarioIdValue.value = null
    }
    override suspend fun tryEvent(context: Context, scenario: Scenario, event: ScreenEvent) = null
    override suspend fun tryScreenCondition(context: Context, scenario: Scenario, condition: ScreenCondition) = null
    override suspend fun tryAction(context: Context, scenario: Scenario, action: Action) = null
    override fun dump(writer: PrintWriter, prefix: CharSequence) = Unit
}

private class TestScenarioRepository(initialScenarios: List<Scenario>) : IRepository by mockk(relaxed = true) {
    private val scenariosValue = MutableStateFlow(initialScenarios)
    var onGetScenario: suspend (Long) -> Scenario? = { scenarioId ->
        scenariosValue.value.firstOrNull { it.id.databaseId == scenarioId }
    }

    override val scenarios: Flow<List<Scenario>> = scenariosValue
    override val allScreenEvents: Flow<List<ScreenEvent>> = emptyFlow()
    override val allTriggerEvents: Flow<List<TriggerEvent>> = emptyFlow()
    override val allConditions: Flow<List<Condition>> = emptyFlow()
    override val allActions: Flow<List<Action>> = emptyFlow()
    override val screenEventsCount: Flow<Int> = emptyFlow()
    override val triggerEventsCount: Flow<Int> = emptyFlow()
    override val screenConditionsCount: Flow<Int> = emptyFlow()
    override val triggerConditionsCount: Flow<Int> = emptyFlow()
    override val actionsCount: Flow<Int> = emptyFlow()
    override val legacyConditionsCount: Flow<Int> = emptyFlow()

    override suspend fun getScenario(scenarioId: Long) = onGetScenario(scenarioId)
}
