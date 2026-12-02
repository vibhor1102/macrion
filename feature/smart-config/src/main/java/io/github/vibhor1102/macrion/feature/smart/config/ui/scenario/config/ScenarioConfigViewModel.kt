/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.config

import android.content.Context
import android.graphics.Point
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.core.processing.domain.DETECTION_QUALITY_MIN
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateEditor
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateLimitUiState
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateUnitDropdownItem

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject


/** View model for the [ScenarioConfigContent]. */
class ScenarioConfigViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val displayConfigManager: DisplayConfigManager,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    /** Currently configured scenario. */
    private val configuredScenario = editionRepository.editionState.scenarioState
        .mapNotNull { it.value }

    private val computeRateEditor = ComputeRateEditor(editionRepository.editionState.getScenario()?.computeRate)

    val uiState: StateFlow<ScenarioConfigUiState?> = configuredScenario
        .combine(computeRateEditor.unit) { scenario, userUnit ->
            scenario.toUiState(
                context = context,
                displaySize = displayConfigManager.displayConfig.sizePx,
                computeRateState = computeRateEditor.toUiState(scenario.computeRate, userUnit),
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)


    /** Set a new name for the scenario. */
    fun setScenarioName(name: String) {
        updateScenario { it.copy(name = name) }
    }

    /** Toggle the randomization value. */
    fun toggleRandomization() {
        updateScenario { it.copy(randomize = !it.randomize) }
    }

    /** Toggle the keep screen on value. */
    fun toggleKeepScreenOn() {
        updateScenario { it.copy(keepScreenOn = !it.keepScreenOn) }
    }

    fun toggleFpsLimiter() {
        updateScenario { it.copy(computeRate = computeRateEditor.toggleRate(it.computeRate)) }
    }

    fun setComputeRateUnit(unit: ComputeRateUnitDropdownItem) = computeRateEditor.selectUnit(unit)

    fun setComputeRate(value: Double) {
        val newRate = computeRateEditor.rateFromInput(value) ?: return
        updateScenario { it.copy(computeRate = newRate) }
    }

    /** Remove one to the detection quality */
    fun decreaseDetectionQuality() {
        editionRepository.editionState.getScenario()?.let { scenario ->
            setDetectionQuality(scenario.detectionQuality - 1)
        }
    }

    /** Add one to the detection quality */
    fun increaseDetectionQuality() {
        editionRepository.editionState.getScenario()?.let { scenario ->
            setDetectionQuality(scenario.detectionQuality + 1)
        }
    }

    /**
     * Set the detection quality for the scenario.
     * @param quality the value from the seekbar.
     */
    fun setDetectionQuality(quality: Int) {
        val maxVal = displayConfigManager.getMaxDetectionQuality()
        val newQuality = quality.coerceIn(DETECTION_QUALITY_MIN.toInt(), maxVal)

        updateScenario { it.copy(detectionQuality = newQuality) }
    }

    private fun updateScenario(update: (Scenario) -> Scenario) {
        val current = editionRepository.editionState.getScenario() ?: return
        editionRepository.updateEditedScenario(update(current))
    }
}


private fun Scenario.toUiState(
    context: Context,
    displaySize: Point,
    computeRateState: ComputeRateLimitUiState,
): ScenarioConfigUiState =
    ScenarioConfigUiState(
        name = name,
        randomizeChecked = randomize,
        keepScreenOnChecked = keepScreenOn,
        computeRateState = computeRateState,
        qualityUiState = toDetectionQualityUiState(context, displaySize),
    )

private fun Scenario.toDetectionQualityUiState(context: Context, displaySize: Point): DetectionQualityUiState {
    val maxVal = maxOf(displaySize.x, displaySize.y, 1).toFloat()
    val minVal = minOf(displaySize.x, displaySize.y).toFloat()
    val quality = detectionQuality.toFloat().coerceIn(DETECTION_QUALITY_MIN.toFloat(), maxVal)

    return DetectionQualityUiState(
        displayText = context.getString(
            R.string.field_scenario_quality_resolution,
            quality.toInt(),
            (minVal * (quality / maxVal)).toInt(),
        ),
        qualityValue = quality,
        min = DETECTION_QUALITY_MIN.toFloat(),
        max = maxVal,
    )
}


private fun DisplayConfigManager.getMaxDetectionQuality(): Int =
    maxOf(displayConfig.sizePx.x, displayConfig.sizePx.y, 1)
