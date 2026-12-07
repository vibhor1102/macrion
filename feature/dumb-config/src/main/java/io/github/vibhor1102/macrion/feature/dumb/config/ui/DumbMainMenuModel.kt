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
package io.github.vibhor1102.macrion.feature.dumb.config.ui

import android.util.Log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.feature.dumb.config.domain.DumbEditionRepository
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

internal data class SimpleToolbarPlayback(val isPlaying: Boolean, val playPauseEnabled: Boolean)

class DumbMainMenuModel @Inject constructor(
    private val dumbEditionRepository: DumbEditionRepository,
    private val dumbEngine: DumbEngine,
    tutorialRepository: TutorialRepository,
    settingsRepository: SettingsRepository,
) : ViewModel() {

    private var editionJob: Job? = null

    val isPlaying: StateFlow<Boolean> = dumbEngine.isRunning
    val toolbarAutoHideSettings = settingsRepository.toolbarAutoHideSettings

    internal val toolbarPlayback: Flow<SimpleToolbarPlayback> = combine(
        isPlaying, dumbEditionRepository.isEditionSynchronized, dumbEngine.canStartScenario,
    ) { playing, editionSynchronized, canStart ->
        SimpleToolbarPlayback(playing, playPauseEnabled = playing || (editionSynchronized && canStart))
    }.distinctUntilChanged()

    val shouldShowStopWithVolumeDownTip: StateFlow<Boolean> = tutorialRepository
        .shouldShowTip(Tip.STOP_WITH_VOLUME_DOWN)
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun startEdition(
        dumbScenarioId: Identifier,
        isToolbarCurrent: () -> Boolean = { true },
        onFailed: () -> Unit = {},
        onStarted: () -> Unit,
    ) {
        if (editionJob?.isActive == true) return
        editionJob = viewModelScope.launch(Dispatchers.Main) {
            val opened = dumbEditionRepository.startEdition(dumbScenarioId.databaseId, isToolbarCurrent)
            ensureActive()
            if (!isToolbarCurrent()) return@launch
            if (opened) onStarted() else onFailed()
        }
    }

    fun saveEditions(onFailed: () -> Unit) {
        if (editionJob?.isActive == true) return
        editionJob = viewModelScope.launch(Dispatchers.Main) {
            try {
                dumbEditionRepository.saveEditions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                Log.e(TAG, "Unable to save Simple scenario", error)
                onFailed()
            }
        }
    }

    fun stopEdition() {
        if (editionJob?.isActive == true) return
        editionJob = viewModelScope.launch { dumbEditionRepository.stopEdition() }
    }

    fun onToolbarDestroyed() {
        editionJob?.cancel()
        dumbEditionRepository.closeOnToolbarDestroyed()
    }

    fun toggleScenarioPlay() {
        viewModelScope.launch {
            if (isPlaying.value) dumbEngine.stopDumbScenario()
            else dumbEngine.startDumbScenario()
        }
    }

    fun startScenarioPlay() = dumbEngine.startDumbScenario()

    fun stopScenarioPlay(): Boolean {
        if (!isPlaying.value) return false

        viewModelScope.launch {
            dumbEngine.stopDumbScenario()
        }
        return true
    }

    fun shouldShowStopVolumeDownTutorialDialog(): Boolean =
        !isPlaying.value && shouldShowStopWithVolumeDownTip.value

}

private const val TAG = "DumbMainMenuModel"
