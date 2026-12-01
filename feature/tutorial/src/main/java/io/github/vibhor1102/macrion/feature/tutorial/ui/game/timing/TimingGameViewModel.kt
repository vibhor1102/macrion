/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.tutorial.ui.game.timing

import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialSubjectController
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialSubjectState
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository

import io.github.vibhor1102.macrion.feature.tutorial.ui.game.TutorialGameViewModel

import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
internal class TimingGameViewModel @Inject constructor(
    tutorialRepository: TutorialRepository,
    smartProcessingRepository: SmartProcessingRepository,
) : TutorialGameViewModel(tutorialRepository, smartProcessingRepository) {

    private val timingGameState: Flow<TutorialSubjectState.TimingGame> = tutorialRepository.tutorialSubjectController
        .flatMapLatest { controller -> controller?.state ?: emptyFlow() }
        .filterIsInstance<TutorialSubjectState.TimingGame>()

    override val shouldDisplayCompletionDialog: Flow<Boolean> =
        completionDialogFor(timingGameState) { it.isWon == true }

    val uiState: StateFlow<TimingGameUiState?> = timingGameState
        .map { game -> game.toUiState() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3_000), null)

    fun resetGame() {
        getGameController()?.stop()
    }

    fun onTimingButtonHit() {
        val controller = getGameController() ?: return
        if (uiState.value?.isStarted == false) controller.start()
        else controller.onGameTimingButtonHit()
    }

    private fun getGameController(): TutorialSubjectController.TimingGame? =
        tutorialRepository.tutorialSubjectController.value as? TutorialSubjectController.TimingGame

    private fun TutorialSubjectState.TimingGame.toUiState(): TimingGameUiState =
        TimingGameUiState(
            instructionsResId = subject.instructionsResId,
            isStarted = isStarted,
            isWon = isWon,
            clickCount = clickCount,
            targetClickCount = subject.clickCount,
            targetTotalDiffMs = subject.targetTotalDiffMs,
            cumulativeTimeDiffMs = cumulativeTimeDiffMs,
            lastTimeDiffMs = lastTimeDiffMs,
        )
}
