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

import android.graphics.Point
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.feature.tutorial.ui.dialogs.TutorialSuccessDialog
import io.github.vibhor1102.macrion.feature.tutorial.ui.overlay.TutorialFullscreenOverlay
import kotlinx.coroutines.launch

@Composable
internal fun TutorialGameHost(
    viewModel: TutorialGameViewModel,
    overlayManager: OverlayManager,
    onNavigateBack: () -> Unit,
    content: @Composable (showMenuPlaceholder: Boolean, onMenuPositioned: (IntOffset) -> Unit) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var showOverlayMenuPlaceholder by remember { mutableStateOf(true) }
    var overlayMenuPosition by remember { mutableStateOf<IntOffset?>(null) }
    var showCompletionDialog by remember { mutableStateOf(false) }
    val navigateBack by rememberUpdatedState(onNavigateBack)

    fun lockMenuPosition(position: IntOffset) {
        overlayManager.lockMenuPosition(Point(position.x, position.y))
    }

    fun releaseGameOverlay() {
        viewModel.stopDetection()
        if (viewModel.shouldDisplayFloatingUi.value) overlayManager.hideAll()
        overlayManager.removeTopOverlay()
        overlayManager.unlockMenuPosition()
    }

    DisposableEffect(lifecycleOwner, viewModel, overlayManager) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    overlayMenuPosition?.let(::lockMenuPosition)
                    if (viewModel.shouldDisplayFloatingUi.value && overlayManager.isOverlayStackHidden()) {
                        overlayManager.restoreVisibility()
                    }
                }

                Lifecycle.Event.ON_STOP -> releaseGameOverlay()

                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            showCompletionDialog = false
            releaseGameOverlay()
            viewModel.stopTutorial()
        }
    }

    LaunchedEffect(viewModel, lifecycleOwner, overlayManager) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                viewModel.shouldDisplayStepOverlay.collect { show ->
                    showOverlayMenuPlaceholder = !overlayManager.isOverlayStackVisible()
                    if (show) overlayManager.setTopOverlay(TutorialFullscreenOverlay())
                    else overlayManager.removeTopOverlay()
                }
            }
            launch {
                viewModel.shouldDisplayFloatingUi.collect { show ->
                    if (show) overlayManager.restoreVisibility()
                    else overlayManager.hideAll()
                }
            }
            launch {
                viewModel.shouldDisplayCompletionDialog.collect { show ->
                    if (show) showCompletionDialog = true
                }
            }
            launch {
                viewModel.shouldStopGame.collect { shouldStop ->
                    if (shouldStop) navigateBack()
                }
            }
        }
    }

    content(showOverlayMenuPlaceholder) { position ->
        overlayMenuPosition = position
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lockMenuPosition(position)
        }
    }

    if (showCompletionDialog) {
        TutorialSuccessDialog(
            onDismiss = { showCompletionDialog = false },
            onClose = {
                showCompletionDialog = false
                navigateBack()
            },
        )
    }
}
