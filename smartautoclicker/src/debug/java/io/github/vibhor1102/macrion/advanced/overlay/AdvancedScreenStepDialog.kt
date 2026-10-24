/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.R
import androidx.compose.ui.res.stringResource
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import io.github.vibhor1102.macrion.advanced.source.*
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal class AdvancedScreenStepDialog(
    private val request: AdvancedStepRequest,
    private val draft: AdvancedMacroDraft,
    private val tools: (AdvancedScreenTool) -> Unit,
    private val onConfirm: (AdvancedMacroDraft) -> Boolean,
) : OverlayDialog(UiR.style.AppTheme) {
    private val uiState = AdvancedStepEditorUiState()
    private var childBack: (() -> Unit)? = null
    private val analyzer by lazy { PythonSourceAnalyzer(context.applicationContext) }
    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { CompositionLocalProvider(
            LocalAdvancedEditorDialogWindowType provides OverlayManager.OVERLAY_WINDOW_TYPE,
            LocalAdvancedScreenTools provides tools,
            LocalAdvancedDisplaySize provides displayConfigManager.displayConfig.sizePx,
        ) { MacrionTheme {
            AdvancedTransactionalStepEditor(request, draft, analyzer, uiState,
                onApply = { updated, _, _ -> onConfirm(updated) },
                onDismiss = { overlayManager.navigateUp(context) },
                onOpenPython = { android.widget.Toast.makeText(context,
                    "Open the Python destination for this edit", android.widget.Toast.LENGTH_LONG).show() },
                registerBackHandler = { childBack = it })
        } } }
    }
    override fun back() { childBack?.invoke() ?: super.back() }
}

internal class AdvancedBranchChoiceDialog(
    private val statement: PythonSourceStatement,
    private val onEdit: () -> Unit,
    private val onBranch: (PythonSourceBlock) -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {
    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme {
            AdvancedEditorChildPanel(stringResource(R.string.advanced_step_edit), onBack = { back() }) {
                Column {
                    ListItem(headlineContent = { Text(stringResource(R.string.advanced_step_options)) }, modifier = Modifier.clickable {
                        overlayManager.navigateUp(context); onEdit()
                    })
                    statement.screenBranches().forEach { block -> ListItem(headlineContent = { Text(block.label) },
                        modifier = Modifier.clickable { overlayManager.navigateUp(context); onBranch(block) }) }
                }
            }
        } }
    }
}
