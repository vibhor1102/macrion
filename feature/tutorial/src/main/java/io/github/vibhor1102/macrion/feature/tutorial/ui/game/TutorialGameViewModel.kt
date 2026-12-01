/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.tutorial.ui.game

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.step.TutorialStep
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlin.time.Duration.Companion.seconds

internal abstract class TutorialGameViewModel(
    protected val tutorialRepository: TutorialRepository,
    private val smartProcessingRepository: SmartProcessingRepository,
) : ViewModel() {

    private val startedState = tutorialRepository.tutorialState.filterIsInstance<TutorialState.Started>()

    @OptIn(FlowPreview::class)
    val shouldStopGame: Flow<Boolean> = smartProcessingRepository.scenarioId
        .map { id -> id == null }
        .debounce(1.seconds)

    val shouldDisplayStepOverlay: Flow<Boolean> = startedState
        .map { state ->
            state.currentStep is TutorialStep.TutorialOverlay && state.isCurrentStepStarted && !state.isCompleted
        }

    val shouldDisplayFloatingUi: StateFlow<Boolean> = startedState
        .mapNotNull { state ->
            val step = state.currentStep
            if (state.isCurrentStepStarted && step is TutorialStep.ChangeFloatingUiVisibility) step.newVisibility
            else null
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3_000), true)

    abstract val shouldDisplayCompletionDialog: Flow<Boolean>

    protected fun <T> completionDialogFor(gameState: Flow<T>, isWon: (T) -> Boolean): Flow<Boolean> =
        startedState.combine(gameState) { tutorialState, game ->
            val endStep = tutorialState.currentStep as? TutorialStep.EndStep ?: return@combine false
            endStep.completed && isWon(game)
        }

    fun stopDetection() {
        smartProcessingRepository.stopDetection()
    }

    fun stopTutorial() {
        tutorialRepository.stopTutorial()
    }
}
