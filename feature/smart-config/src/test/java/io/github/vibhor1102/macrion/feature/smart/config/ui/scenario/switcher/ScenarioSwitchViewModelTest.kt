/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.switcher

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

import io.github.vibhor1102.macrion.core.base.ScenarioStats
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
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType

import io.mockk.mockk

import java.io.PrintWriter

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class ScenarioSwitchViewModelTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `state identifies the current scenario and follows shared sort settings`() = runTest {
        val currentId = Identifier(databaseId = 1L)
        val scenarios = MutableStateFlow(
            listOf(
                scenario(1L, "Current", lastStart = 100L),
                scenario(2L, "Recent", lastStart = 300L),
                scenario(3L, "Old", lastStart = 200L),
            ),
        )
        val processingRepository = TestProcessingRepository(
            scenarioId = MutableStateFlow(currentId),
            detectionState = MutableStateFlow(DetectionState.RECORDING),
        )
        val settingsRepository = TestSettingsRepository(
            ScenarioSortSettings(
                type = ScenarioSortType.RECENT,
                inverted = false,
                showSmartScenario = false,
                showDumbScenario = false,
            ),
        )

        val viewModel = ScenarioSwitchViewModel(
            smartRepository = TestScenarioRepository(scenarios),
            smartProcessingRepository = processingRepository,
            settingsRepository = settingsRepository,
        )

        val state = viewModel.uiState.filterIsInstance<ScenarioSwitchUiState.Ready>().first()

        assertEquals("Current", state.currentScenario?.name)
        assertEquals(listOf(2L, 3L, 1L), state.scenarios.map { it.id.databaseId })
        assertEquals(true, state.isPaused)
    }

    @Test
    fun `missing current scenario produces no switch targets`() = runTest {
        val scenarios = MutableStateFlow(listOf(scenario(2L, "Target", lastStart = 300L)))
        val viewModel = ScenarioSwitchViewModel(
            smartRepository = TestScenarioRepository(scenarios),
            smartProcessingRepository = TestProcessingRepository(
                scenarioId = MutableStateFlow(null),
                detectionState = MutableStateFlow(DetectionState.RECORDING),
            ),
            settingsRepository = TestSettingsRepository(
                ScenarioSortSettings(
                    type = ScenarioSortType.NAME,
                    inverted = false,
                    showSmartScenario = true,
                    showDumbScenario = true,
                ),
            ),
        )

        val state = viewModel.uiState.filterIsInstance<ScenarioSwitchUiState.Ready>().first()

        assertEquals(null, state.currentScenario)
        assertEquals(emptyList<Scenario>(), state.scenarios)
        assertEquals(false, state.isPaused)
    }

    @Test
    fun `a failed scenario read removes stale options and recovers while the dialog is open`() = runTest {
        val initial = listOf(scenario(1L, "Active", lastStart = 10L), scenario(2L, "Removed", lastStart = 0L))
        val rows = MutableStateFlow<List<Scenario>?>(initial)
        val repository = TestScenarioRepository(flow {
            rows.collect { scenarios -> emit(checkNotNull(scenarios) { "Database unavailable" }) }
        })
        val processing = TestProcessingRepository(
            scenarioId = MutableStateFlow(Identifier(databaseId = 1)),
            detectionState = MutableStateFlow(DetectionState.RECORDING),
        )
        val settings = TestSettingsRepository(ScenarioSortSettings(
            type = ScenarioSortType.NAME, inverted = false, showSmartScenario = true, showDumbScenario = true,
        ))
        val store = ViewModelStore()
        try {
            val factory = viewModelFactory { initializer { ScenarioSwitchViewModel(repository, processing, settings) } }
            val viewModel = ViewModelProvider.create(store, factory)[ScenarioSwitchViewModel::class]
            val collector = backgroundScope.launch { viewModel.uiState.collect {} }
            runCurrent()
            assertEquals(initial, (viewModel.uiState.value as ScenarioSwitchUiState.Ready).scenarios)

            rows.value = null
            runCurrent()
            assertEquals(ScenarioSwitchUiState.Unavailable, viewModel.uiState.value)

            rows.value = listOf(initial.first(), scenario(3L, "New", lastStart = 0L))
            advanceTimeBy(5_000)
            runCurrent()
            val recovered = viewModel.uiState.value as ScenarioSwitchUiState.Ready
            assertEquals(listOf(1L, 3L), recovered.scenarios.map { it.id.databaseId })
            assertEquals(true, recovered.isPaused)
            collector.cancel()
        } finally {
            store.clear()
            runCurrent()
        }
    }

    private fun scenario(id: Long, name: String, lastStart: Long) = Scenario(
        id = Identifier(databaseId = id),
        name = name,
        detectionQuality = 0,
        stats = ScenarioStats(lastStartTimestampMs = lastStart, startCount = 0),
    )
}

private class TestSettingsRepository(
    settings: ScenarioSortSettings,
) : SettingsRepository by mockk(relaxed = true) {
    override val scenarioSortSettings: Flow<ScenarioSortSettings> = MutableStateFlow(settings)
}

private class TestProcessingRepository(
    override val scenarioId: StateFlow<Identifier?>,
    override val detectionState: Flow<DetectionState>,
) : SmartProcessingRepository {
    override val canStartDetection: Flow<Boolean> = emptyFlow()
    override val detectionPhase = flowOf(io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase.RECORDING)
    override val detectionStopSequence = MutableStateFlow(0L)
    override val needsEntireScreenCapture = MutableStateFlow(false)
    override val screenshotRateLimitError: Flow<Int> = emptyFlow()
    override fun isRunning() = false
    override fun isDetectionActive() = false
    override fun isScreenRecordActive() = false
    override fun canRequestDetection() = isScreenRecordActive()
    override fun isFullyStopped() = true
    override fun setScenarioId(identifier: Identifier, markAsUsed: Boolean) = Unit
    override suspend fun setScenarioIdAndMarkAsUsed(expectedScenario: Identifier, identifier: Identifier) = true
    override fun startScreenRecord(resultCode: Int, data: Intent) = Unit
    override suspend fun startDetection(context: Context, liveDebugging: Boolean, generateReport: Boolean) = true
    override fun stopDetection() = Unit
    override fun stopScreenRecord() = Unit
    override suspend fun tryEvent(context: Context, scenario: Scenario, event: ScreenEvent) = null
    override suspend fun tryScreenCondition(context: Context, scenario: Scenario, condition: ScreenCondition) = null
    override suspend fun tryAction(context: Context, scenario: Scenario, action: Action) = null
    override fun dump(writer: PrintWriter, prefix: CharSequence) = Unit
}

private class TestScenarioRepository(
    override val scenarios: Flow<List<Scenario>>,
) : IRepository by mockk(relaxed = true) {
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

    override suspend fun getScenario(scenarioId: Long) = scenarios.first().firstOrNull { it.id.databaseId == scenarioId }
}
