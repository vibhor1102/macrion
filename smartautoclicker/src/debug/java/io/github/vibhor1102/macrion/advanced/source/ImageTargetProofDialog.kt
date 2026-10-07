/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget

@Composable
internal fun ImageTargetProofDialog(
    target: AdvancedImageTarget,
    busy: Boolean,
    error: String?,
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(target.name) }
    var threshold by rememberSaveable { mutableStateOf(target.threshold.toString()) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.saved_macro_proof_edit_target)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.saved_macro_proof_target_id, target.id))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.saved_macro_proof_target_name)) },
                    enabled = !busy, singleLine = true,
                )
                OutlinedTextField(
                    value = threshold, onValueChange = { threshold = it },
                    label = { Text(stringResource(R.string.saved_macro_proof_target_threshold)) },
                    enabled = !busy, singleLine = true,
                )
                Text(stringResource(R.string.saved_macro_proof_target_threshold_notice))
                Text(stringResource(R.string.saved_macro_proof_target_save_notice), style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, threshold) }, enabled = !busy) {
                Text(stringResource(R.string.saved_macro_proof_save_target))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.source_editor_proof_cancel)) }
        },
    )
}
