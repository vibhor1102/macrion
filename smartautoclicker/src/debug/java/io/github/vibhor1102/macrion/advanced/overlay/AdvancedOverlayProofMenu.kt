/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.overlay

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.base.isStopScenarioKey
import io.github.vibhor1102.macrion.core.common.overlays.menu.LoadedMacroMenu
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButtonView
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.overlays.menu.mainOverlayMenuButtons
import io.github.vibhor1102.macrion.core.ui.compose.AnimatedPlayStopIcon
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.material3.Icon
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.colorResource
import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import dagger.hilt.EntryPoints
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Advanced run controls floating over the underlying app. */
internal class AdvancedOverlayProofMenu(
    private val state: StateFlow<OverlayMacroProofState>,
    private val onPlay: () -> Unit,
    private val onStopRun: () -> Unit,
    private val onSettingsUpdated: (Map<String, AdvancedSettingValue>) -> Unit,
    private val onClose: () -> Unit,
    private val onAttached: (Boolean) -> Unit = {},
    private val onDisposed: () -> Unit = {},
    private val onEditMacro: () -> Unit = {},
    private val onSwitchMacro: () -> Unit = {},
    private val onOpenHome: () -> Unit = {},
) : LoadedMacroMenu(theme = UiR.style.AppTheme) {

    private val runButtonId = View.generateViewId()
    private val inputsButtonId = View.generateViewId()
    private val feedbackButtonId = View.generateViewId()
    private val editorButtonId = View.generateViewId()
    private val switchButtonId = View.generateViewId()
    private val closeButtonId = View.generateViewId()
    private val homeButtonId = View.generateViewId()
    private lateinit var menuView: ViewGroup
    private var showMore = false
    private var showSwitcher = false
    private var showHome = false
    private val preferences by lazy { EntryPoints.get(context.applicationContext, OverlaysEntryPoint::class.java).settingsRepository() }
    private var stopKeyHandled = false
    private val attachmentHandler = Handler(Looper.getMainLooper())
    private var disposed = false
    private var attachmentReported = false
    private val attachmentCheck = Runnable { reportAttachment(menuView.isAttachedToWindow) }
    private val attachmentListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            attachmentHandler.post { if (!disposed) reportAttachment(true) }
        }

        override fun onViewDetachedFromWindow(view: View) {
            attachmentHandler.post { if (!disposed) reportAttachment(false) }
        }
    }

    override val isDragToDismissEnabled: Boolean = true

    override fun onTuckedDismiss() = onClose()

    // Play, Stop and Close already reject duplicate requests in the host. A rapid Stop must
    // reach it even if Play (or another toolbar control) just consumed the shared debounce.
    override fun shouldDebounceMenuItemClick(viewId: Int): Boolean =
        viewId != runButtonId && viewId != closeButtonId

    override fun onCreate() {
        super.onCreate()
        updateControls(state.value)
        lifecycleScope.launch { preferences.isAdvancedMoreEnabledFlow.collect { showMore = it; updateControls(state.value) } }
        lifecycleScope.launch { preferences.isScenarioSwitcherEnabledFlow.collect { showSwitcher = it; updateControls(state.value) } }
        lifecycleScope.launch { preferences.isHomeButtonEnabledFlow.collect { showHome = it; updateControls(state.value) } }
        // View.post never runs for a menu whose WindowManager.addView failed.
        attachmentHandler.postDelayed(attachmentCheck, 1_000L)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                state.collect(::updateControls)
            }
        }
    }

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup =
        createOverlayMenuLayout(
            context = context,
            buttons = mainOverlayMenuButtons(
                run = OverlayMenuButton(runButtonId, UiR.drawable.ic_play_arrow),
                settings = OverlayMenuButton(editorButtonId, UiR.drawable.ic_settings_filled, R.string.advanced_overlay_editor_open),
                switcher = OverlayMenuButton(switchButtonId, UiR.drawable.ic_swap_horiz, R.string.advanced_switch_macro),
                extras = listOf(
                    OverlayMenuButton(inputsButtonId, R.drawable.ic_advanced_inputs, R.string.advanced_overlay_inputs),
                    OverlayMenuButton(feedbackButtonId, UiR.drawable.ic_more, R.string.overlay_macro_proof_feedback),
                ),
                home = OverlayMenuButton(homeButtonId, UiR.drawable.ic_home, UiR.string.content_desc_open_home),
                close = OverlayMenuButton(closeButtonId, UiR.drawable.ic_cancel),
                move = OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, R.string.overlay_macro_proof_move),
            ),
            buttonContent = { button -> MacrionTheme {
                if (button.id == runButtonId) {
                    val current by state.collectAsState()
                    AnimatedPlayStopIcon(current.isRunning)
                } else Icon(painterResource(button.icon), null, Modifier.size(40.dp),
                    tint = colorResource(UiR.color.overlayMenuButtons))
            } },
        ).also {
            menuView = it
            it.addOnAttachStateChangeListener(attachmentListener)
        }

    private fun reportAttachment(attached: Boolean) {
        if (disposed || attached && attachmentReported) return
        attachmentReported = attached
        if (attached) attachmentHandler.removeCallbacks(attachmentCheck)
        onAttached(attached)
    }

    override fun onDestroy() {
        disposed = true
        attachmentHandler.removeCallbacksAndMessages(null)
        menuView.removeOnAttachStateChangeListener(attachmentListener)
        super.onDestroy()
        onDisposed()
    }

    private fun updateControls(current: OverlayMacroProofState) {
        setRunActive(current.isRunning)
        setMenuItemsVisibility(mapOf(
            menuView.findOverlayView<View>(editorButtonId) to !current.isRunning,
            menuView.findOverlayView<View>(closeButtonId) to !current.isRunning,
            menuView.findOverlayView<View>(homeButtonId) to (!current.isRunning && current.generalOverlay && showHome),
            menuView.findOverlayView<View>(switchButtonId) to (!current.isRunning && current.generalOverlay && showSwitcher),
            menuView.findOverlayView<View>(inputsButtonId) to (current.showInputs && current.settings.isNotEmpty()),
            menuView.findOverlayView<View>(feedbackButtonId) to (showMore || current.phase == OverlayMacroProofPhase.CLOSING),
        ))
        val runButton = menuView.findOverlayView<OverlayMenuButtonView>(runButtonId)
        runButton.setImageResource(if (current.isRunning) UiR.drawable.ic_stop else UiR.drawable.ic_play_arrow)
        runButton.contentDescription = context.getString(
            if (current.isRunning) UiR.string.content_desc_stop_macro_run else UiR.string.content_desc_start_macro_run,
        )
        setMenuItemViewEnabled(
            runButton,
            current.isLoaded && (current.canPlay || current.isRunning),
        )
        setMenuItemViewEnabled(menuView.findOverlayView(inputsButtonId), current.isLoaded && !current.imageCaptureBusy && !current.editorOpen)
        setMenuItemViewEnabled(menuView.findOverlayView(switchButtonId), current.canEditMacro)
        setMenuItemViewEnabled(menuView.findOverlayView(editorButtonId), current.canEditMacro)
        setMenuItemViewEnabled(menuView.findOverlayView(feedbackButtonId), canShowFeedback(current))
        setMenuItemViewEnabled(
            menuView.findOverlayView(closeButtonId),
            current.phase != OverlayMacroProofPhase.EMPTY,
        )
    }

    override fun onMenuItemClicked(viewId: Int) {
        val current = state.value
        when (viewId) {
            runButtonId -> if (current.isLoaded) {
                if (current.isRunning) onStopRun() else if (current.canPlay) onPlay()
            }
            inputsButtonId -> if (current.isLoaded && !current.imageCaptureBusy && !current.editorOpen) {
                overlayManager.navigateTo(
                    context,
                    AdvancedOverlayProofSettingsDialog(state, onSettingsUpdated, onStopRun),
                )
            }
            switchButtonId -> if (current.canEditMacro) onSwitchMacro()
            editorButtonId -> if (current.canEditMacro) onEditMacro()
            feedbackButtonId -> if (canShowFeedback(current)) {
                overlayManager.navigateTo(
                    context,
                    AdvancedOverlayFeedbackDialog(state, onStopRun, onClose),
                )
            }
            homeButtonId -> if (!current.isRunning) onOpenHome()
            closeButtonId -> onClose()
        }
    }

    // Failed cleanup retains ownership and its toolbar in CLOSING. Keep the explanation and
    // the dialog's Close retry reachable until the session has actually been released.
    private fun canShowFeedback(current: OverlayMacroProofState): Boolean =
        !current.imageCaptureBusy && !current.editorOpen &&
            (current.isLoaded || current.phase == OverlayMacroProofPhase.CLOSING)

    override fun onKeyEvent(keyEvent: KeyEvent): Boolean {
        if (!keyEvent.isStopScenarioKey()) return false
        when (keyEvent.action) {
            KeyEvent.ACTION_DOWN -> if (state.value.isRunning) {
                stopKeyHandled = true
                onStopRun()
                return true
            }
            KeyEvent.ACTION_UP -> if (stopKeyHandled) {
                stopKeyHandled = false
                return true
            }
        }
        return false
    }
}
