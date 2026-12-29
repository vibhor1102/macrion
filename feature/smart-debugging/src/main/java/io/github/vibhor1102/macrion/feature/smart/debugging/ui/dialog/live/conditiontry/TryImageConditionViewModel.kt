/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.conditiontry

import android.content.Context

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.PlaybackPreview
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase.GetDebugLiveDetectionResultUseCase
import io.github.vibhor1102.macrion.core.smart.debugging.utils.formatDebugConfidenceRate
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.mapping.toConditionUiState

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

import javax.inject.Inject
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class TryImageConditionViewModel @Inject constructor(
    detectionResultUseCase: GetDebugLiveDetectionResultUseCase,
    private val smartProcessingRepository: SmartProcessingRepository,
    settingsRepository: SettingsRepository,
    debuggingRepository: DebuggingRepository,
) : ViewModel() {

    val maxThreshold: StateFlow<Float> = settingsRepository.maxToleratedDifferenceFlow
        .map { it.toFloat() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 20f)

    private var tryStartJob: Job? = null
    private var activePreview: PlaybackPreview? = null

    private val isPlaying: Flow<Boolean> = smartProcessingRepository.detectionState
        .map { state -> state == DetectionState.DETECTING }
        .distinctUntilChanged()

    private var lastReportedThreshold = 0
    private var minThreshold = 0
    private val userThreshold: MutableStateFlow<Int> = MutableStateFlow(0)
    private val useUserThreshold: MutableStateFlow<Boolean> = MutableStateFlow(true)
    private val isTextCondition: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val _showOcrBoxes: MutableStateFlow<Boolean> = MutableStateFlow(debuggingRepository.isDebugViewEnabled())
    val showOcrBoxes: StateFlow<Boolean> = _showOcrBoxes

    private val detectionResult: Flow<ScreenConditionResultUiState?> = detectionResultUseCase(filterNotFulfilled = false)
        .combine(isPlaying) { results, playing -> if (playing) results else null }
        .map { results ->
            (results?.conditionsResults?.firstOrNull() as? DebugLiveEventConditionResult.Screen)?.toConditionUiState()
        }

    val displayResults: Flow<ScreenConditionResultUiState?> =
        combine(userThreshold, useUserThreshold, isTextCondition, detectionResult) { userThreshold, useUserThreshold, isText, result ->
            result?.copy(
                positive = if (useUserThreshold) {
                    val minConfidence = 1.0 - (userThreshold / 100.0)
                    if (isText) {
                        result.confidenceRate > 0.0 && result.confidenceRate >= minConfidence - 1e-6
                    } else {
                        minConfidence < result.confidenceRate
                    }
                } else {
                    result.positive
                }
            )
        }

    val thresholdText: Flow<String> =
        userThreshold.map { threshold -> (1 - (threshold / 100.0)).formatDebugConfidenceRate() }


    fun setThreshold(newThreshold: Int) {
        userThreshold.value = newThreshold.coerceAtLeast(minThreshold)
    }

    fun toggleShowOcrBoxes() {
        _showOcrBoxes.value = !_showOcrBoxes.value
    }

    fun initializePreview(condition: ScreenCondition) {
        useUserThreshold.value = condition !is ScreenCondition.Number
        isTextCondition.value = condition is ScreenCondition.Text
        minThreshold = if (condition is ScreenCondition.Image) ScreenCondition.Image.MIN_TOLERANCE else 0
        lastReportedThreshold = condition.threshold.coerceAtLeast(minThreshold)
        userThreshold.value = lastReportedThreshold
    }

    fun startTry(context: Context, scenario: Scenario, screenCondition: ScreenCondition) {
        tryStartJob?.cancel()
        tryStartJob = viewModelScope.launch {
            delay(500.milliseconds)
            val previewCondition = if (screenCondition is ScreenCondition.Text) {
                screenCondition.copy(
                    threshold = maxThreshold.value.roundToInt().coerceAtLeast(screenCondition.threshold),
                )
            } else {
                screenCondition
            }
            val preview = smartProcessingRepository.tryScreenCondition(context, scenario, previewCondition) ?: return@launch
            if (isActive) activePreview = preview else preview.stop()
        }
    }

    fun stopTry() {
        tryStartJob?.cancel()
        tryStartJob = null
        val preview = activePreview
        activePreview = null
        preview?.stop()
    }

    override fun onCleared() {
        stopTry()
        super.onCleared()
    }

    val selectedThreshold: StateFlow<Int> = userThreshold

    fun getSelectedThreshold(): Int = userThreshold.value

    fun takeThresholdChange(): Int? {
        val selected = getSelectedThreshold()
        if (selected == lastReportedThreshold) return null
        lastReportedThreshold = selected
        return selected
    }
}

/** The minimum threshold value selectable by the user. */
internal const val MIN_THRESHOLD = 0f
/** The maximum threshold value selectable by the user. */
internal const val MAX_THRESHOLD = 20f
