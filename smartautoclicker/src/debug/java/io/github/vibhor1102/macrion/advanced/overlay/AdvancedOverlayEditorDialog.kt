/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Dialog
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorSession
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorScreen
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorUiState
import io.github.vibhor1102.macrion.advanced.source.PythonSourceAnalyzer
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** The same native editor over the underlying app, within the loaded capture's ownership. */
internal class AdvancedOverlayEditorDialog(
    private val session: AdvancedMacroEditorSession,
    private val onRequestDismiss: () -> Unit,
    private val onRun: () -> Unit,
    private val onCapture: () -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {
    private var requestBack: (() -> Unit)? = null
    private val uiState = AdvancedMacroEditorUiState()
    private val analysisService by lazy { PythonSourceAnalyzer(context.applicationContext) }

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            MacrionTheme {
                val density = LocalDensity.current
                val config = LocalConfiguration.current
                val topInset = WindowInsets.systemBars.getTop(density)
                val bottomInset = maxOf(WindowInsets.systemBars.getBottom(density), WindowInsets.ime.getBottom(density))
                val availableHeight = (config.screenHeightDp.dp - with(density) {
                    (topInset + bottomInset).toDp()
                }).coerceAtLeast(160.dp)
                Surface(shape = OverlayDialogShape) {
                    Box(Modifier.fillMaxWidth().height(availableHeight)) {
                        AdvancedMacroEditorScreen(session, analysisService,
                            onClose = onRequestDismiss,
                            onRun = { onRun() },
                            onCapture = { onCapture() },
                            registerBackHandler = { requestBack = it }, uiState = uiState)
                    }
                }
            }
        }
    }

    override fun onDialogCreated(dialog: Dialog) {
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
    }

    override fun back() { requestBack?.invoke() }
}
