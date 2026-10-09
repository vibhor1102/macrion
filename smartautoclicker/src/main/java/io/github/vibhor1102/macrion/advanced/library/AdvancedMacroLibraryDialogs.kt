/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R

@Composable
internal fun AdvancedMacroLibraryDialogs(
    viewModel: AdvancedMacroLibraryViewModel,
    canDelete: (String) -> Boolean,
) {
    viewModel.nameDraft?.let { draft ->
        AdvancedMacroNameDialog(draft, viewModel.working, viewModel.error, viewModel.status,
            viewModel::changeName, viewModel::submitName, viewModel::dismissName)
    }
    viewModel.deleteDraft?.let { draft ->
        val allowed = canDelete(draft.id)
        AlertDialog(
            onDismissRequest = viewModel::dismissDelete,
            title = { Text(stringResource(R.string.advanced_library_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.advanced_library_delete_message, draft.name))
                    if (!allowed) Text(stringResource(R.string.advanced_library_close_before_delete))
                    viewModel.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.confirmDelete(canDelete) }, enabled = !viewModel.busy && allowed) {
                    Text(stringResource(R.string.advanced_library_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissDelete, enabled = !viewModel.working) {
                    Text(stringResource(R.string.advanced_library_cancel))
                }
            },
        )
    }
}

@Composable
internal fun AdvancedMacroNameDialog(
    draft: AdvancedMacroNameDraft,
    busy: Boolean,
    error: String?,
    status: String?,
    onChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val trimmed = draft.name.trim()
    val tooLong = trimmed.length > AdvancedMacroLibraryViewModel.MAX_NAME_LENGTH
    val valid = trimmed.isNotEmpty() && !tooLong
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (draft.duplicateId == null) R.string.advanced_library_create_title else R.string.advanced_library_duplicate_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = onChange,
                    label = { Text(stringResource(R.string.advanced_library_name)) },
                    enabled = !busy,
                    singleLine = true,
                    isError = tooLong,
                    supportingText = {
                        if (tooLong) Text(stringResource(R.string.advanced_library_name_limit, AdvancedMacroLibraryViewModel.MAX_NAME_LENGTH))
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid && !busy) onSubmit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                status?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = onSubmit, enabled = valid && !busy) {
                Text(stringResource(if (draft.duplicateId == null) R.string.advanced_library_create else R.string.advanced_library_duplicate))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.advanced_library_cancel)) }
        },
    )
}
