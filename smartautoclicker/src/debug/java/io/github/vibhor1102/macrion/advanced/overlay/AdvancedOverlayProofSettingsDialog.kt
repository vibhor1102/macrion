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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingInputChanges
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingInputText
import io.github.vibhor1102.macrion.advanced.storage.parseAdvancedSettingInput
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.core.base.isStopScenarioKey
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import kotlinx.coroutines.flow.StateFlow
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Typed drafts become live values only on Save; opening or dismissing does not stop a run. */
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
        var inputs by remember(current.macroId, current.settings) { mutableStateOf(emptyMap<String, String>()) }
        val changes = advancedSettingInputChanges(current.settings, current.chosenValues, inputs)
        val canUpdate = current.isLoaded && !current.settingsSaving && current.run.status != PythonWorkerProofStatus.STARTING
        LaunchedEffect(current.chosenValues, current.settingsSaving) {
            // A successful save clears matching drafts. Failed saves and unrelated
            // updates leave unfinished input in place for correction or retry.
            if (!current.settingsSaving) inputs = inputs.filter { (key, text) ->
                val declaration = current.settings.firstOrNull { it.key == key }
                declaration != null && parseAdvancedSettingInput(declaration.defaultValue, text) !=
                    (current.chosenValues[key] ?: declaration.defaultValue)
            }
        }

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
                Text(stringResource(R.string.overlay_macro_proof_live_read), style = MaterialTheme.typography.bodySmall)
                if (current.settings.isEmpty()) Text(stringResource(R.string.overlay_macro_proof_no_settings))
                current.settings.forEach { declaration ->
                    val value = current.chosenValues[declaration.key] ?: declaration.defaultValue
                    val input = inputs[declaration.key] ?: advancedSettingInputText(value)
                    when (declaration.defaultValue) {
                        is AdvancedSettingValue.BooleanValue -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(declaration.name, modifier = Modifier.weight(1f))
                            Switch(checked = input == "true", enabled = canUpdate,
                                onCheckedChange = { inputs = inputs + (declaration.key to it.toString()) })
                        }
                        else -> OutlinedTextField(
                            value = input,
                            onValueChange = { inputs = inputs + (declaration.key to it) },
                            label = { Text(declaration.name) },
                            enabled = canUpdate,
                            isError = parseAdvancedSettingInput(declaration.defaultValue, input) == null,
                            supportingText = {
                                Text(stringResource(when (declaration.defaultValue) {
                                    is AdvancedSettingValue.IntegerValue -> R.string.overlay_macro_proof_integer_input
                                    is AdvancedSettingValue.DecimalValue -> R.string.overlay_macro_proof_decimal_input
                                    else -> R.string.overlay_macro_proof_text_input
                                }))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = declaration.defaultValue !is AdvancedSettingValue.TextValue,
                        )
                    }
                }
                current.settingsError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Button(onClick = { changes?.takeIf { it.isNotEmpty() }?.let(onSettingsUpdated) },
                    enabled = canUpdate && changes?.isNotEmpty() == true) {
                    Text(stringResource(if (current.settingsSaving)
                        R.string.overlay_macro_proof_saving_settings else R.string.overlay_macro_proof_save_settings))
                }
                TextButton(onClick = ::back) { Text(stringResource(R.string.overlay_macro_proof_close_settings)) }
            }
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
