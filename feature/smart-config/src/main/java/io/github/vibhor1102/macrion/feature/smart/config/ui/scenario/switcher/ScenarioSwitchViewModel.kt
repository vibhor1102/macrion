/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.switcher

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortItem
import io.github.vibhor1102.macrion.core.settings.domain.model.sortedByScenarioSortSettings

import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

import javax.inject.Inject

sealed interface ScenarioSwitchUiState {
    data object Loading : ScenarioSwitchUiState
    data object Unavailable : ScenarioSwitchUiState

    data class Ready(
        val currentScenario: Scenario?,
        val scenarios: List<Scenario>,
        val isPaused: Boolean,
    ) : ScenarioSwitchUiState
}

class ScenarioSwitchViewModel @Inject constructor(
    smartRepository: IRepository,
    smartProcessingRepository: SmartProcessingRepository,
    settingsRepository: SettingsRepository,
) : ViewModel() {

    val uiState: StateFlow<ScenarioSwitchUiState> = combine(
        smartRepository.scenarios.retryFailedRead { error ->
            Log.w(TAG, "Could not load scenarios for switching", error)
        },
        smartProcessingRepository.scenarioId,
        smartProcessingRepository.detectionState,
        settingsRepository.scenarioSortSettings.retryFailedRead { error ->
            Log.w(TAG, "Could not read scenario sorting preferences", error)
        },
    ) { scenarios, currentScenarioId, detectionState, sortSettings ->
        if (scenarios == null || sortSettings == null) return@combine ScenarioSwitchUiState.Unavailable
        val currentScenario = scenarios.firstOrNull { it.id == currentScenarioId }
        val sortedScenarios = currentScenario?.let {
            scenarios
                .sortedByScenarioSortSettings(sortSettings) { scenario ->
                    ScenarioSortItem(
                        id = scenario.id.databaseId,
                        name = scenario.name,
                        lastStartTimestamp = scenario.stats?.lastStartTimestampMs ?: 0L,
                        startCount = scenario.stats?.startCount ?: 0L,
                    )
                }
        } ?: emptyList()

        ScenarioSwitchUiState.Ready(
            currentScenario = currentScenario,
            scenarios = sortedScenarios,
            isPaused = currentScenario != null && detectionState == DetectionState.RECORDING,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0),
        initialValue = ScenarioSwitchUiState.Loading,
    )
}

private const val TAG = "ScenarioSwitch"
