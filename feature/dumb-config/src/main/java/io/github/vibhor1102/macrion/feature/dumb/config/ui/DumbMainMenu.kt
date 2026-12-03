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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.StopPlaybackKeyHandler
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.TutorialNavigator
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.getTutorialNavigator
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.awaitCurrentOverlay
import io.github.vibhor1102.macrion.core.common.overlays.dialog.showAsOwnedOverlay
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.AnimatedPlayPauseIcon
import io.github.vibhor1102.macrion.feature.dumb.config.R
import io.github.vibhor1102.macrion.feature.dumb.config.di.DumbConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.dumb.config.ui.brief.DumbScenarioBriefMenu
import io.github.vibhor1102.macrion.feature.dumb.config.ui.scenario.DumbScenarioDialog

import io.github.vibhor1102.macrion.core.ui.compose.createMacrionMessageDialog

import kotlinx.coroutines.launch

class DumbMainMenu(
    private val dumbScenarioId: Identifier,
    private val shouldConfirmStop: suspend () -> Boolean,
    private val onStopClicked: () -> Unit,
) : OverlayMenu(theme = R.style.AppTheme) {

    override val isDragToDismissEnabled: Boolean = true

    override fun onTuckedDismiss() {
        onStopClicked()
    }

    /** The view model for this menu. */
    private val viewModel: DumbMainMenuModel by viewModels(
        entryPoint = DumbConfigViewModelsEntryPoint::class.java,
        creator = { dumbMainMenuModel() },
    )

    private val tutorialNavigator: TutorialNavigator by lazy {
        context.getTutorialNavigator()
    }

    private lateinit var menuView: ViewGroup
    private val playButton get() = menuView.findOverlayView<View>(R.id.btn_play)
    private val stopButton get() = menuView.findOverlayView<View>(R.id.btn_stop)
    private val showActionsButton get() = menuView.findOverlayView<View>(R.id.btn_show_actions)
    private val actionListButton get() = menuView.findOverlayView<View>(R.id.btn_action_list)
    private var isPlaying by mutableStateOf(false)

    /**
     * Tells if this service has handled onKeyEvent with ACTION_DOWN for a key in order to return
     * the correct value when ACTION_UP is received.
     */
    private val stopPlaybackKeyHandler = StopPlaybackKeyHandler()

    override fun onCreate() {
        super.onCreate()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.isPlaying.collect(::updateMenuPlayingState) }
                launch { viewModel.canPlay.collect(::updatePlayPauseButtonEnabledState) }
            }
        }
    }

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup {
        val buttons = listOf(
            OverlayMenuButton(R.id.btn_play, R.drawable.ic_play_arrow, R.string.content_desc_play_pause_scenario),
            OverlayMenuButton(R.id.btn_stop, R.drawable.ic_stop, R.string.content_desc_stop_clicker),
            OverlayMenuButton(R.id.btn_show_actions, R.drawable.ic_show_path, R.string.content_desc_show_actions),
            OverlayMenuButton(R.id.btn_action_list, R.drawable.ic_settings_filled, R.string.content_desc_open_action_list),
            OverlayMenuButton(R.id.btn_move, R.drawable.ic_move, R.string.content_desc_move_menu),
        )
        menuView = createOverlayMenuLayout(context, buttons, buttonContent = { button ->
            MacrionTheme {
                if (button.id == R.id.btn_play) {
                    AnimatedPlayPauseIcon(isPlaying)
                } else {
                    Icon(
                        painterResource(button.icon), null, Modifier.size(40.dp),
                        tint = colorResource(io.github.vibhor1102.macrion.core.ui.R.color.overlayMenuButtons),
                    )
                }
            }
        })

        return menuView
    }



    override fun onDestroy() {
        viewModel.onToolbarDestroyed()
        super.onDestroy()
    }

    override fun onKeyEvent(keyEvent: KeyEvent): Boolean =
        stopPlaybackKeyHandler.handle(keyEvent) { viewModel.stopScenarioPlay() }

    /** Refresh the play menu item according to the scenario state. */
    private fun updatePlayPauseButtonEnabledState(canStartDetection: Boolean) {
        setMenuItemViewEnabled(playButton, canStartDetection)
    }

    private fun updateMenuPlayingState(isPlaying: Boolean) {
        val currentState = playButton.tag
        if (currentState == isPlaying) return

        playButton.tag = isPlaying
        this.isPlaying = isPlaying
        if (isPlaying) {
            if (currentState == null) {
                setMenuItemVisibility(stopButton, false)
                setMenuItemVisibility(showActionsButton, false)
                setMenuItemVisibility(actionListButton, false)
            } else {
                animateLayoutChanges {
                    setMenuItemVisibility(stopButton, false)
                    setMenuItemVisibility(showActionsButton, false)
                    setMenuItemVisibility(actionListButton, false)
                }
            }
        } else {
            if (currentState != null) {
                animateLayoutChanges {
                    setMenuItemVisibility(stopButton, true)
                    setMenuItemVisibility(showActionsButton, true)
                    setMenuItemVisibility(actionListButton, true)
                }
            }
        }
    }

    override fun onMenuItemClicked(viewId: Int) {
        when (viewId) {
            R.id.btn_play -> onPlayPauseClicked()
            R.id.btn_stop -> onStopButtonClicked()
            R.id.btn_show_actions -> onShowBriefClicked()
            R.id.btn_action_list -> onDumbScenarioConfigClicked()
        }
    }

    private fun onStopButtonClicked() {
        lifecycleScope.launch {
            val confirmStop = shouldConfirmStop()
            if (lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
            if (!confirmStop) {
                onStopClicked()
                return@launch
            }

            context.createMacrionMessageDialog(
                title = R.string.dialog_stop_confirmation_title,
                message = R.string.dialog_stop_confirmation_message,
                confirmLabel = R.string.dialog_stop_confirmation_stop,
                cancelLabel = android.R.string.cancel,
                onConfirm = { onStopClicked() },
            ).showAsOwnedOverlay(lifecycle)
        }
    }

    private fun onPlayPauseClicked() {
        if (viewModel.shouldShowStopVolumeDownTutorialDialog()) {
            showStopVolumeDownTutorialDialog()
            return
        }

        viewModel.toggleScenarioPlay()
    }

    private fun onShowBriefClicked() {
        viewModel.startEdition(
            dumbScenarioId,
            isToolbarCurrent = { overlayManager.isCurrentOverlay(this) },
            onFailed = ::showEditorOpenError,
            onStarted = ::showBriefEditor,
        )
    }

    private fun onDumbScenarioConfigClicked() {
        viewModel.startEdition(
            dumbScenarioId,
            isToolbarCurrent = { overlayManager.isCurrentOverlay(this) },
            onFailed = ::showEditorOpenError,
            onStarted = ::showConfigEditor,
        )
    }

    private fun showEditorOpenError() {
        Toast.makeText(
            context,
            io.github.vibhor1102.macrion.core.ui.R.string.toast_scenario_editor_open_failed,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun showBriefEditor() {
        overlayManager.navigateTo(
            context = context,
            newOverlay = DumbScenarioBriefMenu(
                onConfigSaved = { saveScenarioChanges(::showBriefEditor) },
            ),
            hideCurrent = true,
        )
    }

    private fun showConfigEditor() {
        overlayManager.navigateTo(
            context = context,
            newOverlay = DumbScenarioDialog(
                onConfigSaved = { saveScenarioChanges(::showConfigEditor) },
                onConfigDiscarded = viewModel::stopEdition,
            ),
            hideCurrent = true,
        )
    }

    private fun saveScenarioChanges(reopenEditor: () -> Unit) {
        viewModel.saveEditions {
            lifecycleScope.launch {
                awaitCurrentOverlay()
                val errorDialog = context.createMacrionMessageDialog(
                    title = io.github.vibhor1102.macrion.core.ui.R.string.dialog_overlay_title_warning,
                    message = io.github.vibhor1102.macrion.core.ui.R.string.error_dialog_message_scenario_saving,
                    confirmLabel = R.string.split_keep_editing,
                    cancelLabel = R.string.split_discard_confirm,
                    onConfirm = { if (overlayManager.isCurrentOverlay(this@DumbMainMenu)) reopenEditor() },
                    onCancel = { if (overlayManager.isCurrentOverlay(this@DumbMainMenu)) viewModel.stopEdition() },
                )
                errorDialog.showAsOwnedOverlay(lifecycle, onShowFailed = {
                    if (overlayManager.isCurrentOverlay(this@DumbMainMenu)) reopenEditor()
                })
            }
        }
    }

    private fun showStopVolumeDownTutorialDialog() {
        tutorialNavigator.showTipDialog(context, lifecycle, Tip.STOP_WITH_VOLUME_DOWN) {
            if (overlayManager.isCurrentOverlay(this)) viewModel.startScenarioPlay()
        }
    }
}
