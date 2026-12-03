package io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu

import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainMenuModelStateTest {

    @Test
    fun `detecting always keeps pause available`() {
        assertTrue(
            canUsePlayPauseButton(
                state = UiState.Detecting,
                canStartDetection = false,
                isSynchronized = false,
                isProjectionStarted = true,
            )
        )
    }

    @Test
    fun `idle still observes normal start requirements`() {
        assertFalse(canUsePlayPauseButton(UiState.Idle, false, true, true))
        assertFalse(canUsePlayPauseButton(UiState.Idle, true, false, true))
        assertTrue(canUsePlayPauseButton(UiState.Idle, true, true, true))
    }

    @Test
    fun `switcher requires an idle toolbar and a ready capture`() {
        val ready = toolbarLayoutState(false, DetectionPhase.RECORDING, switcherEnabled = true, isTutorial = false)
        assertEquals(UiState.Idle, ready.playback)
        assertTrue(ready.showScenarioSwitcher)

        val requested = toolbarLayoutState(true, DetectionPhase.RECORDING, switcherEnabled = true, isTutorial = false)
        assertEquals(UiState.Detecting, requested.playback)
        assertFalse(requested.showScenarioSwitcher)

        for (phase in DetectionPhase.entries.filterNot { it == DetectionPhase.RECORDING }) {
            assertFalse(phase.name, toolbarLayoutState(false, phase, switcherEnabled = true, isTutorial = false).showScenarioSwitcher)
        }
    }

    @Test
    fun `switcher respects the current preference and is hidden in tutorials`() {
        val disabled = toolbarLayoutState(false, DetectionPhase.RECORDING, switcherEnabled = false, isTutorial = false)
        val tutorial = toolbarLayoutState(false, DetectionPhase.RECORDING, switcherEnabled = true, isTutorial = true)
        assertFalse(disabled.showScenarioSwitcher)
        assertFalse(tutorial.showScenarioSwitcher)
    }
}
