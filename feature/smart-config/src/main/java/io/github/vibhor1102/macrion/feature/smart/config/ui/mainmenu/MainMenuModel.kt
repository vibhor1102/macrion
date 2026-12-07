/*
 * Copyright (C) 2025 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu

import android.app.Application

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.alphabet.AreRequiredAlphabetModelsInstalledUseCase
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

import javax.inject.Inject

/** View model for the [MainMenu]. */
class MainMenuModel @Inject constructor(
    private val application: Application,
    private val smartProcessingRepository: SmartProcessingRepository,
    settingsRepository: SettingsRepository,
    private val editionRepository: EditionRepository,
    private val tutorialRepository: TutorialRepository,
    private val debuggingRepository: DebuggingRepository,
    areRequiredAlphabetModelsInstalledUseCase: AreRequiredAlphabetModelsInstalledUseCase,
) : ViewModel() {

    private val scenarioDbId: StateFlow<Long?> = smartProcessingRepository.scenarioId
        .map { it?.databaseId }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    private var editionUpdateJob: Job? = null
    private var startScenarioId: Identifier? = null

    val shouldShowStopWithVolumeDownTip: StateFlow<Boolean> = tutorialRepository
        .shouldShowTip(Tip.STOP_WITH_VOLUME_DOWN)
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** The current of the detection. */
    val detectionState: StateFlow<UiState> = smartProcessingRepository.detectionState
        .map { if (it == DetectionState.DETECTING) UiState.Detecting else UiState.Idle }
        .distinctUntilChanged()
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            UiState.Idle,
        )

    val needsEntireScreenCapture = smartProcessingRepository.needsEntireScreenCapture

    val isMediaProjectionStarted: StateFlow<Boolean> = smartProcessingRepository.detectionState
        .map { it == DetectionState.RECORDING || it == DetectionState.DETECTING }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    private val enginePhase: StateFlow<DetectionPhase> = smartProcessingRepository.detectionPhase
        .stateIn(viewModelScope, SharingStarted.Eagerly, when {
            smartProcessingRepository.isRunning() -> DetectionPhase.DETECTING
            smartProcessingRepository.isScreenRecordActive() -> DetectionPhase.RECORDING
            else -> DetectionPhase.INACTIVE
        })

    private val detectionIntent = DetectionIntentCoordinator(
        scope = viewModelScope,
        phases = enginePhase,
        stopSequence = smartProcessingRepository.detectionStopSequence,
        initiallyRunning = smartProcessingRepository.isRunning(),
        start = {
            if (startScenarioId == null ||
                smartProcessingRepository.scenarioId.value != startScenarioId) false
            else smartProcessingRepository.startDetection(
                context = application,
                liveDebugging = debuggingRepository.isDebugViewEnabled(),
                generateReport = debuggingRepository.isDebugReportEnabled(),
            )
        },
        stop = smartProcessingRepository::stopDetection,
    )

    /** The latest button choice, independent of detector setup and cleanup. */
    val requestedDetectionRunning: StateFlow<Boolean> = detectionIntent.requestedRunning

    val isTutorial: Boolean
        get() = tutorialRepository.isTutorialStarted()

    private val switcherEnabled = settingsRepository.isScenarioSwitcherEnabledFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    internal val toolbarLayout: StateFlow<ToolbarLayoutState> = combine(
        requestedDetectionRunning,
        enginePhase,
        switcherEnabled,
        tutorialRepository.tutorialState,
    ) { requested, phase, enabled, _ ->
        toolbarLayoutState(requested, phase, enabled, isTutorial)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        toolbarLayoutState(requestedDetectionRunning.value, enginePhase.value, switcherEnabled.value, isTutorial),
    )

    val toolbarAutoHideSettings = settingsRepository.toolbarAutoHideSettings

    /** The condition being configured by the user. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val allModelsInstalled: StateFlow<Boolean> = scenarioDbId
        .flatMapLatest { identifier ->
            identifier?.let { dbId -> areRequiredAlphabetModelsInstalledUseCase(dbId) } ?: flowOf(true)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** Tells if the scenario can be started. Edited scenario must be synchronized and engine should allow it. */
    private val canStartNormally: Flow<Boolean> = combine(
        smartProcessingRepository.canStartDetection,
        editionRepository.isEditionSynchronized,
        isMediaProjectionStarted,
        detectionState,
    ) { canStartDetection, isSynchronized, isProjectionStarted, state ->
        canUsePlayPauseButton(state, canStartDetection, isSynchronized, isProjectionStarted)
    }

    val isStartButtonEnabled: Flow<Boolean> = combine(
        canStartNormally, requestedDetectionRunning, enginePhase,
    ) { canStart, requested, phase ->
        canStart || requested || phase == DetectionPhase.STARTING ||
            phase == DetectionPhase.DETECTING || phase == DetectionPhase.STOPPING
    }.distinctUntilChanged()

    /** Tells if the detector can't work due to a native library load error. */
    val nativeLibError: Flow<Boolean> = smartProcessingRepository.detectionState
        .map { it == DetectionState.ERROR_NO_NATIVE_LIB }
        .distinctUntilChanged()

    /** Tells if the device's GPU driver can't expose screen capture buffers for CPU access. */
    val screenCaptureError: Flow<Boolean> = smartProcessingRepository.detectionState
        .map { it == DetectionState.ERROR_SCREEN_IMAGE_CAPTURE_FAILED }
        .distinctUntilChanged()

    val screenshotRateLimitError: Flow<Int> = smartProcessingRepository.screenshotRateLimitError

    /** Start or stop detection in response to the toolbar button. */
    fun toggleDetection() {
        if (!pauseIfRequested()) requestStart()
    }

    /** A second button tap may request Play while the previous Pause is still cleaning up. */
    fun pauseIfRequested(): Boolean = requestedDetectionRunning.value && stopDetection()

    fun stopDetection(): Boolean = detectionIntent.requestStop()

    private fun requestStart() {
        if (editionUpdateJob?.isActive == true) return
        startScenarioId = smartProcessingRepository.scenarioId.value
        detectionIntent.toggle()
    }

    fun startScenarioEdition(
        isToolbarCurrent: () -> Boolean,
        onFailed: () -> Unit,
        onEditionStarted: () -> Unit,
    ) {
        // The toolbar owns one draft transition at a time, including opening the editor.
        if (editionUpdateJob?.isActive == true || requestedDetectionRunning.value ||
            smartProcessingRepository.isDetectionActive()) return

        val scenarioId = smartProcessingRepository.scenarioId.value ?: return
        editionUpdateJob = viewModelScope.launch {
            val isRequestCurrent = {
                smartProcessingRepository.scenarioId.value == scenarioId && isToolbarCurrent() &&
                    !requestedDetectionRunning.value && !smartProcessingRepository.isDetectionActive()
            }
            val started = editionRepository.startEdition(scenarioId.databaseId, isRequestCurrent)
            ensureActive()
            if (!isRequestCurrent()) return@launch
            if (started) onEditionStarted() else onFailed()
        }
    }

    /** Save the configured scenario in the database. */
    fun saveScenarioChanges(onCompleted: (success: Boolean) -> Unit) {
        editionUpdateJob = viewModelScope.launch {
            val saved = editionRepository.saveEditions()
            ensureActive()
            onCompleted(saved)
        }
    }

    /** Cancel all changes made by the user. */
    fun cancelScenarioChanges() {
        editionUpdateJob = viewModelScope.launch {
            editionRepository.stopEdition()
        }
    }

    fun onToolbarDestroyed() {
        editionUpdateJob?.cancel()
        editionRepository.closeOnToolbarDestroyed()
    }

    fun shouldDownloadModels(): Boolean =
        !allModelsInstalled.value

    fun isScreenCaptureReady(): Boolean = smartProcessingRepository.isScreenRecordActive()

    fun canRequestDetection(): Boolean = smartProcessingRepository.canRequestDetection()

    fun shouldRestartMediaProjection(): Boolean = smartProcessingRepository.isFullyStopped()

    fun shouldShowStopVolumeDownTutorialDialog(): Boolean =
        detectionState.value == UiState.Idle && shouldShowStopWithVolumeDownTip.value
}

sealed class UiState {
    data object Detecting: UiState()
    data object Idle: UiState()
}

internal data class ToolbarLayoutState(
    val playback: UiState,
    val showScenarioSwitcher: Boolean,
    val isTutorial: Boolean,
)

internal fun toolbarLayoutState(
    requestedRunning: Boolean,
    phase: DetectionPhase,
    switcherEnabled: Boolean,
    isTutorial: Boolean,
): ToolbarLayoutState {
    val playing = requestedRunning || phase == DetectionPhase.STARTING ||
        phase == DetectionPhase.DETECTING || phase == DetectionPhase.STOPPING
    return ToolbarLayoutState(
        playback = if (playing) UiState.Detecting else UiState.Idle,
        showScenarioSwitcher = !playing && phase == DetectionPhase.RECORDING && switcherEnabled && !isTutorial,
        isTutorial = isTutorial,
    )
}

internal fun canUsePlayPauseButton(
    state: UiState,
    canStartDetection: Boolean,
    isSynchronized: Boolean,
    isProjectionStarted: Boolean,
): Boolean = state == UiState.Detecting || (canStartDetection || !isProjectionStarted) && isSynchronized
