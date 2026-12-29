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
package io.github.vibhor1102.macrion.scenarios.list

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioDeletion
import io.github.vibhor1102.macrion.core.ui.compose.MacrionDialogSurface
import io.github.vibhor1102.macrion.core.ui.R as UiR
import io.github.vibhor1102.macrion.feature.backup.R as BackupR

@Composable
internal fun ScenarioDeleteDialog(
    deletion: ScenarioDeletion,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val deleting = deletion.status == ScenarioDeletion.Status.Deleting
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(BackupR.string.dialog_title_delete_scenario),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.message_delete_scenario, deletion.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (deletion.status == ScenarioDeletion.Status.Failed) {
                    Text(
                        stringResource(R.string.message_delete_scenario_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDelete, enabled = !deleting) {
                if (deleting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !deleting) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
internal fun ScenarioBackupActionsDialog(
    onImport: () -> Unit,
    onExport: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            MacrionDialogSurface {
                BackupActionsContent(onImport, onExport)
            }
        }
    }
}

@Composable
private fun BackupActionsContent(onImport: () -> Unit, onExport: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 20.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.dialog_title_backup), style = MaterialTheme.typography.titleLarge)
        HorizontalDivider()
        Text(stringResource(R.string.message_backup), textAlign = TextAlign.Center)
        OutlinedButton(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
            Icon(painterResource(UiR.drawable.ic_backup_load), contentDescription = null)
            Text(stringResource(R.string.button_import), modifier = Modifier.padding(start = 8.dp))
        }
        OutlinedButton(onClick = onExport, modifier = Modifier.fillMaxWidth()) {
            Icon(painterResource(UiR.drawable.ic_menu_save), contentDescription = null)
            Text(stringResource(R.string.button_export), modifier = Modifier.padding(start = 8.dp))
        }
    }
}
