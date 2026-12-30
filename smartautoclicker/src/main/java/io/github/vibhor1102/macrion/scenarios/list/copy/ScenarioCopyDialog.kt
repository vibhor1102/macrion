/*
 * Copyright (C) 2024 Kevin Buzeau
 *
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
package io.github.vibhor1102.macrion.scenarios.list.copy

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionDialogSurface
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTextField
import io.github.vibhor1102.macrion.feature.smart.config.R as SmartConfigR

@Composable
fun ScenarioCopyDialog(
    viewModel: ScenarioCopyViewModel,
    onDismiss: () -> Unit,
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value ?: return
    val isSubmitting = state.status == CopyStatus.Copying
    LaunchedEffect(state.status) {
        if (state.status == CopyStatus.Copied) onDismiss()
    }

    AlertDialog(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        title = { Text(stringResource(R.string.dialog_title_copy_scenario)) },
        text = {
            MacrionDialogSurface {
                Column {
                    val focusRequester = remember { FocusRequester() }
                    MacrionTextField(
                        value = state.name,
                        onValueChange = viewModel::setCopyName,
                        label = stringResource(SmartConfigR.string.default_click_name),
                        isError = state.name.isBlank(),
                        maxLength = 60,
                        modifier = Modifier
                            .padding(vertical = 8.dp)
                            .focusRequester(focusRequester),
                    )
                    if (state.status == CopyStatus.Failed) {
                        Text(
                            text = stringResource(R.string.scenario_copy_error),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    LaunchedEffect(Unit) {
                        focusRequester.requestFocus()
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = viewModel::copyScenario,
                enabled = state.canSubmit,
            ) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isSubmitting,
            ) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}
