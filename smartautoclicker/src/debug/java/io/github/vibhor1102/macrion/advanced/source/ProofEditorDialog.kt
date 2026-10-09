/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Overlay forms use the already attached window; activity forms retain Material dialogs. */
internal val LocalProofEditorInlineDialogs = staticCompositionLocalOf { false }

/** The overlay body supplies its current available height, including keyboard changes. */
internal val LocalProofEditorMaximumHeight = staticCompositionLocalOf { Dp.Unspecified }

/** Register the current inline form's cancel action for the overlay's Back handling. */
internal val LocalProofEditorDismissHandler = staticCompositionLocalOf<((() -> Unit)?) -> Unit> { {} }

/** Body content must not add another vertical scroll container; this host owns its scroll. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProofEditorDialog(
    onDismissRequest: () -> Unit,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
) {
    if (!LocalProofEditorInlineDialogs.current) {
        AlertDialog(
            properties = advancedEditorDialogProperties(),
            onDismissRequest = onDismissRequest,
            title = title,
            text = text?.let { content ->
                { Box(Modifier.verticalScroll(rememberScrollState())) { content() } }
            },
            confirmButton = confirmButton,
            dismissButton = dismissButton,
        )
        return
    }

    val latestDismiss by rememberUpdatedState(onDismissRequest)
    val registerDismiss = LocalProofEditorDismissHandler.current
    val availableHeight = LocalProofEditorMaximumHeight.current.let {
        if (it.value.isFinite() && it > 0.dp) it else 560.dp
    }
    DisposableEffect(registerDismiss) {
        registerDismiss { latestDismiss() }
        onDispose { registerDismiss(null) }
    }

    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(max = availableHeight).semantics { isTraversalGroup = true },
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            title?.let { ProvideTextStyle(MaterialTheme.typography.headlineSmall) { it() } }
            text?.let { content ->
                Box(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())) {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { content() }
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                dismissButton?.invoke()
                confirmButton()
            }
        }
    }
}
