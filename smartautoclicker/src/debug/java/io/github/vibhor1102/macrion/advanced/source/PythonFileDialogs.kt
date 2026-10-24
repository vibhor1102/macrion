/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal sealed interface PythonFileAction {
    data object New : PythonFileAction
    data class Rename(val path: String) : PythonFileAction
    data class Delete(val path: String) : PythonFileAction
}

@Composable
internal fun PythonFileDialogs(state: AdvancedPythonEditorState, files: Map<String, String>, enabled: Boolean,
    onAdd: (String) -> Boolean, onRename: (String, String) -> Boolean, onDelete: (String) -> Boolean,
    fileError: () -> String?) {
    if (state.filesMenu) AlertDialog(onDismissRequest = { state.filesMenu = false },
        title = { Text(stringResource(R.string.advanced_code_files)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(listOf("program.py") + (files.keys - "program.py").sorted(), key = { it }) { path ->
                    ListItem(headlineContent = { Text(path, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        leadingContent = { Icon(painterResource(R.drawable.ic_advanced_code), null) },
                        trailingContent = if (path == state.path) ({ Icon(painterResource(UiR.drawable.ic_confirm), null) }) else null,
                        modifier = Modifier.clickable(enabled = enabled) { state.select(path); state.filesMenu = false })
                }
            }
        }, confirmButton = { TextButton(enabled = enabled, onClick = {
            state.filesMenu = false; state.fileAction = PythonFileAction.New
        }) { Text(stringResource(R.string.advanced_code_new_file)) } },
        dismissButton = { TextButton(onClick = { state.filesMenu = false }) { Text(stringResource(android.R.string.cancel)) } })

    val action = state.fileAction ?: return
    var name by remember(action) { mutableStateOf((action as? PythonFileAction.Rename)?.path.orEmpty()) }
    var error by remember(action) { mutableStateOf<String?>(null) }
    val fallback = stringResource(R.string.advanced_code_file_failed)
    AlertDialog(onDismissRequest = { state.fileAction = null },
        title = { Text(stringResource(when (action) {
            PythonFileAction.New -> R.string.advanced_code_new_file
            is PythonFileAction.Rename -> R.string.advanced_code_rename_file
            is PythonFileAction.Delete -> R.string.advanced_code_delete_file
        })) },
        text = {
            Column {
                if (action is PythonFileAction.Delete) Text(stringResource(R.string.advanced_code_delete_file_message, action.path))
                else {
                    OutlinedTextField(name, { name = it; error = null }, singleLine = true,
                        label = { Text(stringResource(R.string.advanced_code_file_path)) },
                        placeholder = { Text("helpers/army.py") }, isError = error != null)
                    if (action is PythonFileAction.Rename) Text(stringResource(R.string.advanced_code_file_imports),
                        style = MaterialTheme.typography.bodySmall)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(enabled = enabled && (action is PythonFileAction.Delete || name.isNotBlank()), onClick = {
            val path = name.trim().let { if (it.endsWith(".py")) it else "$it.py" }
            val success = when (action) {
                PythonFileAction.New -> onAdd(path).also { if (it) state.select(path) }
                is PythonFileAction.Rename -> onRename(action.path, path).also { if (it) state.renamed(action.path, path) }
                is PythonFileAction.Delete -> onDelete(action.path).also { if (it) state.deleted(action.path) }
            }
            if (success) state.fileAction = null else error = fileError() ?: fallback
        }) { Text(stringResource(if (action is PythonFileAction.Delete) R.string.advanced_code_delete_file else android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = { state.fileAction = null }) { Text(stringResource(android.R.string.cancel)) } })
}
