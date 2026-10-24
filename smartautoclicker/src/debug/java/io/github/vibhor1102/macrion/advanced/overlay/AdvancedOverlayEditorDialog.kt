/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.advanced.source.AdvancedDraftScreenTools
import io.github.vibhor1102.macrion.advanced.source.AdvancedScreenTool
import io.github.vibhor1102.macrion.advanced.source.LocalAdvancedScreenTools
import android.app.Dialog
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.advanced.source.AdvancedEditorPresentation
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorSession
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorScreen
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorUiState
import io.github.vibhor1102.macrion.advanced.source.LocalAdvancedEditorDialogWindowType
import io.github.vibhor1102.macrion.advanced.source.PythonSourceAnalyzer
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** The same native editor over the underlying app, within the loaded capture's ownership. */
internal class AdvancedOverlayEditorDialog(
    private val session: AdvancedMacroEditorSession,
    private val onRequestDismiss: () -> Unit,
    private val onCapture: () -> Unit,
    private val onScreenTool: (AdvancedScreenTool) -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {
    private var requestBack: (() -> Unit)? = null
    private val uiState = AdvancedMacroEditorUiState()
    private val analysisService by lazy { PythonSourceAnalyzer(context.applicationContext) }

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            CompositionLocalProvider(
                LocalAdvancedEditorDialogWindowType provides OverlayManager.OVERLAY_WINDOW_TYPE,
                LocalAdvancedScreenTools provides onScreenTool,
                io.github.vibhor1102.macrion.advanced.source.LocalAdvancedDisplaySize provides displayConfigManager.displayConfig.sizePx,
            ) {
                MacrionTheme {
                    val childOpen = uiState.child != null
                    val maximumHeight = LocalConfiguration.current.screenHeightDp.dp
                    LaunchedEffect(childOpen) { updateWindowSize(childOpen) }
                    Surface(shape = OverlayDialogShape,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                        // Root navigation gets the available window, as Smart's NavBarDialog does.
                        // Focused children size to their contents and keep the underlying app visible.
                        Box(if (childOpen) Modifier.fillMaxWidth().heightIn(max = maximumHeight)
                            else Modifier.fillMaxSize()) {
                            AdvancedDraftScreenTools(draft = { checkNotNull(session.state.value.draft) },
                                update = { updated -> session.updateDraft(session.state.value.generation) { updated } }) {
                            AdvancedMacroEditorScreen(session, analysisService,
                                onClose = onRequestDismiss,
                                onCapture = { onCapture() },
                                registerBackHandler = { requestBack = it }, uiState = uiState,
                                presentation = AdvancedEditorPresentation.OVERLAY)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDialogCreated(dialog: Dialog) {
        // OverlayDialog supplies the shared bottom anchoring, dimming and IME resize behavior.
        updateWindowSize(uiState.child != null)
    }

    private fun updateWindowSize(childOpen: Boolean) {
        dialog?.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
            if (childOpen) WindowManager.LayoutParams.WRAP_CONTENT else WindowManager.LayoutParams.MATCH_PARENT)
    }

    override fun back() { requestBack?.invoke() }
}
