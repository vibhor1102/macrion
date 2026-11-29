/* Copyright (C) 2024 Kevin Buzeau; Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.scenarios.list.copy

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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

@Composable
fun ScenarioCopyDialog(
    scenarioId: Long,
    isSmart: Boolean,
    viewModel: ScenarioCopyViewModel,
    onDismiss: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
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
                        label = stringResource(R.string.default_click_name),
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
                onClick = { viewModel.copyScenario(scenarioId, isSmart) },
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
