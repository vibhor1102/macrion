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
import io.github.vibhor1102.macrion.core.base.isStopScenarioKey
import io.github.vibhor1102.macrion.core.common.navigation.TutorialNavigator
import io.github.vibhor1102.macrion.core.common.navigation.getTutorialNavigator
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager.Companion.showAsOverlay
import io.github.vibhor1102.macrion.core.common.overlays.menu.LoadedMacroMenu
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.overlays.menu.mainOverlayMenuButtons
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.AnimatedPlayStopIcon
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
) : LoadedMacroMenu(theme = R.style.AppTheme) {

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
    private var keyDownHandled: Boolean = false

    override fun onCreate() {
        super.onCreate()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.isPlaying.collect(::updateMenuPlayingState) }
                launch { viewModel.canPlay.collect(::updateRunButtonEnabledState) }
            }
        }
    }

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup {
        val buttons = mainOverlayMenuButtons(
            run = OverlayMenuButton(R.id.btn_play, R.drawable.ic_play_arrow),
            settings = OverlayMenuButton(R.id.btn_action_list, R.drawable.ic_settings_filled, R.string.content_desc_open_action_list),
            extras = listOf(OverlayMenuButton(R.id.btn_show_actions, R.drawable.ic_show_path, R.string.content_desc_show_actions)),
            close = OverlayMenuButton(R.id.btn_stop, R.drawable.ic_cancel),
            move = OverlayMenuButton(R.id.btn_move, R.drawable.ic_move, R.string.content_desc_move_menu),
        )
        menuView = createOverlayMenuLayout(context, buttons, buttonContent = { button ->
            MacrionTheme {
                if (button.id == R.id.btn_play) {
                    AnimatedPlayStopIcon(isPlaying)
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
        super.onDestroy()
        viewModel.stopEdition()
    }

    override fun onKeyEvent(keyEvent: KeyEvent): Boolean {
        if (!keyEvent.isStopScenarioKey()) return false

        when (keyEvent.action) {
            KeyEvent.ACTION_DOWN -> {
                if (viewModel.stopScenarioPlay()) {
                    keyDownHandled = true
                    return true
                }
            }

            KeyEvent.ACTION_UP -> {
                if (keyDownHandled) {
                    keyDownHandled = false
                    return true
                }
            }
        }

        return false
    }

    /** Refresh the play menu item according to the scenario state. */
    private fun updateRunButtonEnabledState(canStartDetection: Boolean) {
        setMenuItemViewEnabled(playButton, canStartDetection)
    }

    private fun updateMenuPlayingState(isPlaying: Boolean) {
        val currentState = playButton.tag
        if (currentState == isPlaying) return

        playButton.tag = isPlaying
        this.isPlaying = isPlaying
        setRunActive(isPlaying)
        playButton.contentDescription = context.getString(
            if (isPlaying) R.string.content_desc_stop_macro_run else R.string.content_desc_start_macro_run)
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

    override fun shouldDebounceMenuItemClick(viewId: Int): Boolean =
        viewId != R.id.btn_play && viewId != R.id.btn_stop

    override fun onMenuItemClicked(viewId: Int) {
        when (viewId) {
            R.id.btn_play -> onPlayStopClicked()
            R.id.btn_stop -> onCloseButtonClicked()
            R.id.btn_show_actions -> onShowBriefClicked()
            R.id.btn_action_list -> onDumbScenarioConfigClicked()
        }
    }

    private fun onCloseButtonClicked() {
        lifecycleScope.launch {
            if (!shouldConfirmStop()) {
                onStopClicked()
                return@launch
            }

            context.createMacrionMessageDialog(
                title = R.string.dialog_close_macro_title,
                message = R.string.dialog_close_macro_message,
                confirmLabel = R.string.dialog_close_macro_confirm,
                cancelLabel = android.R.string.cancel,
                onConfirm = { onStopClicked() },
            ).showAsOverlay()
        }
    }

    private fun onPlayStopClicked() {
        if (viewModel.stopScenarioPlay()) return
        if (viewModel.shouldShowStopVolumeDownTutorialDialog()) {
            showStopVolumeDownTutorialDialog()
            return
        }

        viewModel.toggleScenarioPlay()
    }

    private fun onShowBriefClicked() {
        viewModel.startEdition(dumbScenarioId) {
            overlayManager.navigateTo(
                context = context,
                newOverlay = DumbScenarioBriefMenu(
                    onConfigSaved = viewModel::saveEditions
                ),
                hideCurrent = true,
            )
        }
    }

    private fun onDumbScenarioConfigClicked() {
        viewModel.startEdition(dumbScenarioId) {
            overlayManager.navigateTo(
                context = context,
                newOverlay = DumbScenarioDialog(
                    onConfigSaved = viewModel::saveEditions,
                    onConfigDiscarded = viewModel::stopEdition,
                ),
                hideCurrent = true,
            )
        }
    }

    private fun showStopVolumeDownTutorialDialog() {
        tutorialNavigator.showTipDialog(context, Tip.STOP_WITH_VOLUME_DOWN) {
            viewModel.toggleScenarioPlay()
        }
    }
}
