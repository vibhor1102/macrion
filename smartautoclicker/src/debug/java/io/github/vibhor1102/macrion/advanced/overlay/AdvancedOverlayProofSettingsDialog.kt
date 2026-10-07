/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.base.isStopScenarioKey
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import kotlinx.coroutines.flow.StateFlow
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Saves the exposed value immediately; opening or dismissing this dialog does not stop a run. */
internal class AdvancedOverlayProofSettingsDialog(
    private val state: StateFlow<OverlayMacroProofState>,
    private val onSettingsUpdated: (Map<String, AdvancedSettingValue>) -> Unit,
    private val onStopRun: () -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {

    private var stopKeyHandled = false

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { SettingsContent() } }
    }

    override fun onDialogCreated(dialog: Dialog) {
        // Dimming would alter the captured target colors while the Python routine continues.
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            // Gestures outside this small settings panel still reach the controlled target.
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
    }

    @Composable
    private fun SettingsContent() {
        val current by state.collectAsStateWithLifecycle()
        val declaration = current.settings.firstOrNull { it.key == SETTLE_SECONDS }
        val chosenValue = current.chosenValues[SETTLE_SECONDS] ?: declaration?.defaultValue
        val seconds = when (chosenValue) {
            is AdvancedSettingValue.IntegerValue -> chosenValue.value.toString()
            is AdvancedSettingValue.DecimalValue -> chosenValue.value.toString()
            else -> null
        }
        val canUpdate = current.isLoaded && (
            declaration?.defaultValue is AdvancedSettingValue.IntegerValue ||
                declaration?.defaultValue is AdvancedSettingValue.DecimalValue
        )

        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
            shape = OverlayDialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.overlay_macro_proof_settings), style = MaterialTheme.typography.titleLarge)
                Text(
                    if (seconds == null) stringResource(R.string.overlay_macro_proof_setting_missing)
                    else stringResource(R.string.overlay_macro_proof_setting_value, seconds),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(stringResource(R.string.overlay_macro_proof_live_read), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { setSeconds(0L) }, enabled = canUpdate) {
                        Text(stringResource(R.string.overlay_macro_proof_use_zero))
                    }
                    Button(onClick = { setSeconds(4L) }, enabled = canUpdate) {
                        Text(stringResource(R.string.overlay_macro_proof_use_four))
                    }
                }
                TextButton(onClick = ::back) { Text(stringResource(android.R.string.ok)) }
            }
        }
    }

    private fun setSeconds(seconds: Long) {
        val current = state.value
        if (!current.isLoaded) return
        val value = when (current.settings.firstOrNull { it.key == SETTLE_SECONDS }?.defaultValue) {
            is AdvancedSettingValue.IntegerValue -> AdvancedSettingValue.IntegerValue(seconds)
            is AdvancedSettingValue.DecimalValue -> AdvancedSettingValue.DecimalValue(seconds.toDouble())
            else -> return
        }
        onSettingsUpdated(current.chosenValues + (SETTLE_SECONDS to value))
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

    private companion object {
        const val SETTLE_SECONDS = "settle_seconds"
    }
}
