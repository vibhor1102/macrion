/*
 * Copyright (C) 2024 Kevin Buzeau
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.imageevents

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal sealed interface FolderDialog {
    data class Move(val id: Identifier, val name: String, val folder: String?) : FolderDialog
    data object Create : FolderDialog
    data class Rename(val name: String) : FolderDialog
    data class Delete(val name: String) : FolderDialog
}

@Composable
internal fun FolderDialogContent(
    dialog: FolderDialog,
    existingNames: Collection<String>,
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit,
    onMove: (Identifier, String?) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String, Boolean) -> Unit,
) {
    key(dialog) {
        when (dialog) {
            is FolderDialog.Move -> InlineModalDialogContent(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(R.string.folder_move_event)) },
                text = {
                    Column {
                        Text(dialog.name, style = MaterialTheme.typography.titleSmall)
                        val destinations = listOf(null) + existingNames
                        destinations.forEach { destination ->
                            TextButton(
                                enabled = destination != dialog.folder,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    onMove(dialog.id, destination)
                                    onDismiss()
                                },
                            ) {
                                Icon(
                                    painterResource(if (destination == null) UiR.drawable.ic_move else UiR.drawable.ic_folder),
                                    contentDescription = null,
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    destination ?: stringResource(R.string.folder_ungrouped_label),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.generic_cancel)) } },
            )
            FolderDialog.Create -> FolderNameDialog(
                originalName = null,
                existingNames = existingNames,
                onDismiss = onDismiss,
                onConfirm = onCreate,
            )
            is FolderDialog.Rename -> FolderNameDialog(
                originalName = dialog.name,
                existingNames = existingNames,
                onDismiss = onDismiss,
                onConfirm = { newName -> if (newName != dialog.name) onRename(dialog.name, newName) },
            )
            is FolderDialog.Delete -> DeleteFolderDialog(
                name = dialog.name,
                onDismiss = onDismiss,
                onDelete = { deleteEvents -> onDelete(dialog.name, deleteEvents) },
            )
        }
    }
}

@Composable
private fun FolderNameDialog(
    originalName: String?,
    existingNames: Collection<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var input by remember { mutableStateOf(originalName.orEmpty()) }
    val name = input.trim()
    val canConfirm = name.isNotEmpty() && (name == originalName || name !in existingNames)
    val create = originalName == null
    val confirm = {
        if (canConfirm) {
            onConfirm(name)
            onDismiss()
        }
    }

    InlineModalDialogContent(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (create) R.string.folder_action_new else R.string.folder_action_rename)) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(stringResource(R.string.folder_name_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { confirm() }),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = confirm, enabled = canConfirm) {
                Text(stringResource(if (create) R.string.generic_create else R.string.generic_modify))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.generic_cancel)) } },
    )
}

@Composable
private fun DeleteFolderDialog(name: String, onDismiss: () -> Unit, onDelete: (Boolean) -> Unit) {
    InlineModalDialogContent(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.folder_delete_dialog_title)) },
        text = { Text(stringResource(R.string.folder_delete_dialog_message, name)) },
        confirmButton = {
            TextButton(onClick = { onDelete(true); onDismiss() }) {
                Text(
                    text = stringResource(R.string.folder_delete_all_events),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.generic_cancel)) }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { onDelete(false); onDismiss() }) {
                    Text(stringResource(R.string.folder_delete_keep_events))
                }
            }
        },
    )
}

@Composable
private fun InlineModalDialogContent(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
) {
    BackHandler(onBack = onDismissRequest)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.54f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismissRequest,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val verticalPadding = if (isLandscape) 16.dp else 24.dp
        val titleSpacer = if (isLandscape) 12.dp else 16.dp
        val buttonSpacer = if (isLandscape) 16.dp else 24.dp

        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier
                .widthIn(min = 280.dp, max = 440.dp)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { /* prevent click-through */ },
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = verticalPadding),
            ) {
                CompositionLocalProvider(
                    LocalContentColor provides MaterialTheme.colorScheme.onSurface,
                ) {
                    ProvideTextStyle(
                        if (isLandscape) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                    ) {
                        title()
                    }
                    Spacer(Modifier.height(titleSpacer))
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        text()
                    }
                    Spacer(Modifier.height(buttonSpacer))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        dismissButton?.invoke()
                        if (dismissButton != null) {
                            Spacer(Modifier.width(8.dp))
                        }
                        confirmButton()
                    }
                }
            }
        }
    }
}
