package io.github.vibhor1102.macrion.feature.tutorial.ui.game

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.Tutorial
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.step.TutorialStep
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class TutorialGameViewModelTest {
    @Test fun completionDialogRequiresBothTheCompletedStepAndAGameWin() = runTest {
        val gameWon = MutableStateFlow(false)
        val started = TutorialState.Started(
            tutorial = mock<Tutorial>(),
            isCompleted = false,
            isCurrentStepStarted = true,
            currentStep = TutorialStep.EndStep(completed = false),
        )
        val tutorialState = MutableStateFlow<TutorialState>(started)
        val tutorials = mock<TutorialRepository>()
        whenever(tutorials.tutorialState).thenReturn(tutorialState)
        val processing = mock<SmartProcessingRepository>()
        whenever(processing.scenarioId).thenReturn(MutableStateFlow<Identifier?>(null))
        val game = object : TutorialGameViewModel(tutorials, processing) {
            override val shouldDisplayCompletionDialog = completionDialogFor(gameWon) { it }
        }

        assertFalse(game.shouldDisplayCompletionDialog.first())
        gameWon.value = true
        assertFalse(game.shouldDisplayCompletionDialog.first())

        tutorialState.value = started.copy(isCompleted = true, currentStep = TutorialStep.EndStep(completed = true))
        assertTrue(game.shouldDisplayCompletionDialog.first())

        gameWon.value = false
        assertFalse(game.shouldDisplayCompletionDialog.first())
    }
}
