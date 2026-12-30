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

import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView

import android.view.KeyEvent
import android.view.View
import android.widget.Toast

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.StopPlaybackKeyHandler
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.TutorialNavigator
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.getTutorialNavigator
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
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
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

class DumbMainMenu(
    private val dumbScenarioId: Identifier,
    private val shouldConfirmStop: suspend () -> Boolean,
    private val onStopClicked: () -> Unit,
) : OverlayMenu(theme = UiR.style.AppTheme) {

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

    private lateinit var menuView: ComposeOverlayMenuHost
    private val playButton get() = menuView.findOverlayView<View>(R.id.btn_play)
    private val stopButton get() = menuView.findOverlayView<View>(R.id.btn_stop)
    private val showActionsButton get() = menuView.findOverlayView<View>(R.id.btn_show_actions)
    private val actionListButton get() = menuView.findOverlayView<View>(R.id.btn_action_list)
    private var isPlaying by mutableStateOf(false)
    private var autoHideSettings = ToolbarAutoHideSettings()
    private var autoHideJob: Job? = null
    private var stopRequest: Job? = null
    private var stopConfirmationOpen = false

    /**
     * Tells if this service has handled onKeyEvent with ACTION_DOWN for a key in order to return
     * the correct value when ACTION_UP is received.
     */
    private val stopPlaybackKeyHandler = StopPlaybackKeyHandler()

    override fun onCreate() {
        super.onCreate()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.toolbarPlayback.collect(::updateToolbarPlayback) }
                launch {
                    viewModel.toolbarAutoHideSettings.collect { settings ->
                        if (settings != autoHideSettings) {
                            autoHideSettings = settings
                            resetAutoHideTimer()
                        }
                    }
                }
            }
        }
    }

    override fun onCreateMenu(): ComposeOverlayMenuHost {
        isPlaying = viewModel.isPlaying.value
        val buttons = listOf(
            OverlayMenuButton(R.id.btn_play, UiR.drawable.ic_play_arrow, UiR.string.content_desc_play_pause_scenario),
            OverlayMenuButton(R.id.btn_stop, UiR.drawable.ic_stop, UiR.string.content_desc_stop_clicker),
            OverlayMenuButton(R.id.btn_show_actions, R.drawable.ic_show_path, R.string.content_desc_show_actions),
            OverlayMenuButton(R.id.btn_action_list, UiR.drawable.ic_settings_filled, R.string.content_desc_open_action_list),
            OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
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

        setMenuItemViewEnabled(playButton, isPlaying)
        idleItemVisibility(isPlaying).forEach { (view, visible) -> view.isVisible = visible }
        return menuView
    }

    override fun onDestroy() {
        viewModel.onToolbarDestroyed()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        resetAutoHideTimer()
    }

    override fun onStop() {
        autoHideJob?.cancel()
        super.onStop()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        resetAutoHideTimer()
    }

    override fun onMenuTuckedChanged(isTucked: Boolean) {
        resetAutoHideTimer()
    }

    private fun resetAutoHideTimer() {
        autoHideJob?.cancel()
        if (isPlaying || isMenuTucked || !autoHideSettings.enabled) return
        autoHideJob = lifecycleScope.launch {
            delay(autoHideSettings.delaySeconds * 1000L)
            if (!isPlaying && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) tuckMenu()
        }
    }

    override fun onKeyEvent(keyEvent: KeyEvent): Boolean =
        stopPlaybackKeyHandler.handle(keyEvent) { viewModel.stopScenarioPlay() }

    private fun idleItemVisibility(isPlaying: Boolean): Map<View, Boolean> = mapOf(
        stopButton to !isPlaying,
        showActionsButton to !isPlaying,
        actionListButton to !isPlaying,
    )

    private fun updateToolbarPlayback(state: SimpleToolbarPlayback) {
        val playbackChanged = isPlaying != state.isPlaying
        isPlaying = state.isPlaying
        if (playbackChanged && isPlaying && isMenuTucked) untuckMenu()
        if (playbackChanged) resetAutoHideTimer()
        setMenuItemViewEnabled(playButton, state.playPauseEnabled)
        setMenuItemsVisibility(idleItemVisibility(state.isPlaying))
    }

    override fun shouldDebounceMenuItemClick(viewId: Int): Boolean =
        viewId != R.id.btn_play && viewId != R.id.btn_stop

    override fun onMenuItemClicked(viewId: Int) {
        when (viewId) {
            R.id.btn_play -> onPlayPauseClicked()
            R.id.btn_stop -> onStopButtonClicked()
            R.id.btn_show_actions -> onShowBriefClicked()
            R.id.btn_action_list -> onDumbScenarioConfigClicked()
        }
    }

    private fun onStopButtonClicked() {
        if (stopRequest?.isActive == true || stopConfirmationOpen) return
        stopRequest = lifecycleScope.launch {
            val confirmStop = shouldConfirmStop()
            if (lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
            if (!confirmStop) {
                onStopClicked()
                return@launch
            }

            stopConfirmationOpen = true
            context.createMacrionMessageDialog(
                title = R.string.dialog_stop_confirmation_title,
                message = R.string.dialog_stop_confirmation_message,
                confirmLabel = R.string.dialog_stop_confirmation_stop,
                cancelLabel = android.R.string.cancel,
                onConfirm = { onStopClicked() },
            ).showAsOwnedOverlay(
                lifecycle,
                onShowFailed = { stopConfirmationOpen = false },
                onDismissed = { stopConfirmationOpen = false },
            )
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
                overlayManager.awaitCurrentOverlay(this@DumbMainMenu)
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
