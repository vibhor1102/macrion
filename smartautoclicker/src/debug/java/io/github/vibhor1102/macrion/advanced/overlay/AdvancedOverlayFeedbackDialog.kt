/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Dialog
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.base.isStopScenarioKey
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import kotlinx.coroutines.flow.StateFlow
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Viewing feedback has no effect on the run; explicit Stop and Close keep their host semantics. */
internal class AdvancedOverlayFeedbackDialog(
    private val state: StateFlow<OverlayMacroProofState>,
    private val onStopRun: () -> Unit,
    private val onClose: () -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {

    private var stopKeyHandled = false

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { FeedbackContent() } }
    }

    override fun onDialogCreated(dialog: Dialog) {
        dialog.window?.apply {
            // Keep colors and gestures outside this panel unchanged while detection continues.
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
    }

    @Composable
    private fun FeedbackContent() {
        val current by state.collectAsStateWithLifecycle()
        val maximumHeight = minOf(380.dp, LocalConfiguration.current.screenHeightDp.dp * 0.75f)
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(max = maximumHeight),
            shape = OverlayDialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.overlay_macro_proof_feedback), style = MaterialTheme.typography.titleLarge)
                if (current.macroName.isNotBlank()) {
                    Text(current.macroName, style = MaterialTheme.typography.titleSmall)
                }
                Text(
                    stringResource(R.string.overlay_macro_proof_phase, current.phase.name, current.run.status.name),
                    style = MaterialTheme.typography.bodySmall,
                )
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FeedbackEvents(R.string.overlay_macro_proof_feedback_run_events, current.run.events)
                    FeedbackEvents(R.string.overlay_macro_proof_feedback_host_events, current.events)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { if (state.value.isRunning) onStopRun() }, enabled = current.isRunning) {
                        Text(stringResource(R.string.overlay_macro_proof_stop))
                    }
                    TextButton(
                        onClick = onClose,
                        enabled = current.phase != OverlayMacroProofPhase.EMPTY,
                    ) {
                        Text(stringResource(R.string.overlay_macro_proof_close))
                    }
                }
                TextButton(onClick = ::back) {
                    Text(stringResource(R.string.overlay_macro_proof_feedback_dismiss))
                }
            }
        }
    }

    @Composable
    private fun FeedbackEvents(title: Int, events: List<String>) {
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
        SelectionContainer {
            Text(
                if (events.isEmpty()) stringResource(R.string.overlay_macro_proof_feedback_no_events)
                else events.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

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
