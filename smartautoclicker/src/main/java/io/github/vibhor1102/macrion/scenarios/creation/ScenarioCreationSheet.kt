/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.scenarios.creation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionDialogSurface
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTextField
import io.github.vibhor1102.macrion.core.ui.R as UiR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScenarioCreationSheet(
    viewModel: ScenarioCreationViewModel,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || viewModel.canDismiss() },
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = null,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        MacrionDialogSurface {
            ScenarioCreationContent(viewModel, onDismiss)
        }
    }
}

@Composable
private fun ScenarioCreationContent(viewModel: ScenarioCreationViewModel, onDismiss: () -> Unit) {
    val draft = viewModel.state.collectAsStateWithLifecycle().value ?: return
    LaunchedEffect(draft.status) {
        if (draft.status == CreationStatus.Saved) onDismiss()
    }

    Column(Modifier.fillMaxWidth()) {
        ScenarioCreationTopBar(
            saveEnabled = draft.canSubmit,
            dismissEnabled = draft.status != CreationStatus.Saving,
            onDismiss = onDismiss,
            onSave = viewModel::createScenario,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            MacrionTextField(
                value = draft.name,
                onValueChange = viewModel::setName,
                label = stringResource(UiR.string.input_field_label_scenario_name),
                isError = draft.name.isBlank(),
                maxLength = 60,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            if (draft.status == CreationStatus.Failed) {
                Text(
                    text = stringResource(R.string.scenario_creation_error),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            ElevatedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 12.dp),
                colors = CardDefaults.elevatedCardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    ScenarioTypeCard(
                        item = ScenarioTypeItem.Dumb,
                        selected = draft.type == ScenarioTypeSelection.DUMB,
                        onClick = { viewModel.setSelectedType(ScenarioTypeSelection.DUMB) },
                    )
                    Spacer(Modifier.height(12.dp))
                    ScenarioTypeCard(
                        item = ScenarioTypeItem.Smart,
                        selected = draft.type == ScenarioTypeSelection.SMART,
                        onClick = { viewModel.setSelectedType(ScenarioTypeSelection.SMART) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ScenarioCreationTopBar(
    saveEnabled: Boolean,
    dismissEnabled: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(65.dp)
            .shadow(3.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onDismiss, enabled = dismissEnabled) {
                Icon(
                    painter = painterResource(UiR.drawable.ic_cancel),
                    contentDescription = stringResource(android.R.string.cancel),
                )
            }
            Text(
                text = stringResource(R.string.dialog_title_add_scenario),
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            IconButton(
                onClick = onSave,
                enabled = saveEnabled,
                colors = IconButtonDefaults.filledIconButtonColors(),
            ) {
                Icon(
                    painter = painterResource(UiR.drawable.ic_save_filled),
                    contentDescription = stringResource(android.R.string.ok),
                )
            }
        }
    }
}

@Composable
private fun ScenarioTypeCard(item: ScenarioTypeItem, selected: Boolean, onClick: () -> Unit) {
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = containerColor, contentColor = contentColor),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(item.iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = contentColor,
                )
                Text(
                    stringResource(item.titleRes),
                    modifier = Modifier.weight(1f).padding(start = 8.dp, end = 8.dp),
                    style = MaterialTheme.typography.titleLarge,
                    color = contentColor,
                )
                if (selected) {
                    Surface(
                        modifier = Modifier.size(22.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("✓", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            Text(
                stringResource(item.descriptionText),
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
            )
        }
    }
}
