/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingInputText
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingType

/** Internal authoring form. Changing a declaration never silently edits references in Python. */
@Composable
internal fun SettingDeclarationProofDialog(
    declaration: AdvancedSettingDeclaration?,
    busy: Boolean,
    error: String?,
    onSave: (String, String, AdvancedSettingType, String) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    var key by rememberSaveable { mutableStateOf(declaration?.key.orEmpty()) }
    var name by rememberSaveable { mutableStateOf(declaration?.name.orEmpty()) }
    var typeName by rememberSaveable {
        mutableStateOf(declaration?.defaultValue?.let(::advancedSettingType)?.name ?: AdvancedSettingType.BOOLEAN.name)
    }
    var defaultText by rememberSaveable {
        mutableStateOf(declaration?.defaultValue?.let(::advancedSettingInputText) ?: "false")
    }
    val type = AdvancedSettingType.valueOf(typeName)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(if (declaration == null)
            R.string.saved_macro_proof_add_setting else R.string.saved_macro_proof_edit_setting)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.saved_macro_proof_declaration_save_notice))
                OutlinedTextField(
                    value = key, onValueChange = { key = it },
                    label = { Text(stringResource(R.string.saved_macro_proof_setting_key)) },
                    supportingText = { Text(stringResource(if (declaration == null)
                        R.string.saved_macro_proof_setting_key_hint else R.string.saved_macro_proof_setting_key_fixed)) },
                    enabled = !busy && declaration == null,
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.saved_macro_proof_setting_name)) },
                    enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AdvancedSettingType.entries.forEach { candidate ->
                        FilterChip(
                            selected = type == candidate,
                            onClick = {
                                if (type != candidate) {
                                    typeName = candidate.name
                                    defaultText = advancedSettingInputText(candidate.defaultValue())
                                }
                            },
                            enabled = !busy,
                            label = { Text(stringResource(candidate.labelResource())) },
                        )
                    }
                }
                if (type == AdvancedSettingType.BOOLEAN) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.saved_macro_proof_setting_default), modifier = Modifier.weight(1f))
                        Switch(
                            checked = defaultText == "true", enabled = !busy,
                            onCheckedChange = { defaultText = it.toString() },
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = defaultText, onValueChange = { defaultText = it },
                        label = { Text(stringResource(R.string.saved_macro_proof_setting_default)) },
                        supportingText = { Text(stringResource(when (type) {
                            AdvancedSettingType.INTEGER -> R.string.overlay_macro_proof_integer_input
                            AdvancedSettingType.DECIMAL -> R.string.overlay_macro_proof_decimal_input
                            else -> R.string.overlay_macro_proof_text_input
                        })) },
                        enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        singleLine = type != AdvancedSettingType.TEXT,
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (declaration != null) {
                    Text(stringResource(R.string.saved_macro_proof_declaration_remove_notice), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onRemove, enabled = !busy) {
                        Text(stringResource(R.string.saved_macro_proof_remove_setting), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(key, name, type, defaultText) }, enabled = !busy) {
                Text(stringResource(if (busy) R.string.overlay_macro_proof_saving_settings else R.string.saved_macro_proof_save_declaration))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.source_editor_proof_cancel))
            }
        },
    )
}

internal fun AdvancedSettingType.labelResource(): Int = when (this) {
    AdvancedSettingType.BOOLEAN -> R.string.saved_macro_proof_type_toggle
    AdvancedSettingType.INTEGER -> R.string.saved_macro_proof_type_integer
    AdvancedSettingType.DECIMAL -> R.string.saved_macro_proof_type_decimal
    AdvancedSettingType.TEXT -> R.string.saved_macro_proof_type_text
}
