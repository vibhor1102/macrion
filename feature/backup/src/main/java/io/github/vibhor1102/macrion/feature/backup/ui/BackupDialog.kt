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
package io.github.vibhor1102.macrion.feature.backup.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.vibhor1102.macrion.core.ui.compose.MacrionDialogSurface
import io.github.vibhor1102.macrion.feature.backup.R

private const val TAG = "BackupDialog"

@Composable
fun BackupDialog(
    viewModel: BackupViewModel,
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // Keep receiving picker results when the dialog that launched it is replaced or closed.
    val backupActivityResult = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        viewModel.completeDocumentSelection(context, uri)
    }

    if (!visible) return
    val request = viewModel.activeRequest ?: return
    val isImport = request == BackupRequest.Import

    fun launchDocumentPickerOrShowError() {
        val intent = viewModel.beginDocumentSelection() ?: return
        try {
            backupActivityResult.launch(intent)
        } catch (error: ActivityNotFoundException) {
            Log.e(TAG, "No application found to load/save a zip file.", error)
            if (isImport) {
                viewModel.completeDocumentSelection(context, uri = null)
                Toast.makeText(context, R.string.message_backup_error_no_zip_app, Toast.LENGTH_LONG).show()
            } else {
                viewModel.onExportPickerUnavailable(context)
            }
        }
    }

    fun dismiss() {
        viewModel.reset()
        onDismiss()
    }

    Dialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            MacrionDialogSurface {
                BackupDialogContent(
                    title = stringResource(
                        if (isImport) R.string.dialog_title_import_backup
                        else R.string.dialog_title_create_backup,
                    ),
                    stateFlow = viewModel.backupState,
                    onFileSelection = { state ->
                        if (state.requiresCompatibilityPreparation) {
                            viewModel.prepareKlickrCompatibleExport(context)
                        } else {
                            launchDocumentPickerOrShowError()
                        }
                    },
                    onKlickrCompatibleChanged = {
                        viewModel.setKlickrCompatibleExport(context, it)
                    },
                    onConfirm = { state ->
                        when (state.confirmation) {
                            BackupConfirmation.REVIEW_PARTIAL_IMPORT -> viewModel.reviewPartialImport(context)
                            BackupConfirmation.RESTORE_PARTIAL_IMPORT -> viewModel.confirmPartialImport(context)
                            BackupConfirmation.SELECT_EXPORT_DESTINATION -> launchDocumentPickerOrShowError()
                            BackupConfirmation.SAVE_TO_DOWNLOADS -> viewModel.startDownloadsExport(context)
                            BackupConfirmation.CLOSE -> dismiss()
                            null -> Unit
                        }
                    },
                    onCancel = ::dismiss,
                )
            }
        }
    }
}
