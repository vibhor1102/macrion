/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.vibhor1102.macrion.core.ui.R as UiR
import io.github.vibhor1102.macrion.feature.smart.config.R

@Composable
internal fun FolderHeaderRow(
    name: String,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onAddEventClick: () -> Unit,
    modifier: Modifier = Modifier,
    reorderHandleModifier: Modifier = Modifier,
    handleInteractionSource: MutableInteractionSource? = null,
    isBeingDragged: Boolean = false,
    onCollapseAll: () -> Unit,
    onExpandAll: () -> Unit,
    eventCount: Int,
    accessibilityActions: List<CustomAccessibilityAction>,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (isExpanded) 90f else 0f,
        label = "chevron_rotation",
    )
    val rowBackground by animateColorAsState(
        if (isBeingDragged) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
        else MaterialTheme.colorScheme.surfaceContainerHighest,
        label = "folder_row_bg",
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .background(rowBackground)
            .semantics { customActions = accessibilityActions }
            .clickable(onClick = onToggleExpand),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DragHandle(
            modifier = reorderHandleModifier,
            isBeingDragged = isBeingDragged,
            interactionSource = handleInteractionSource ?: remember { MutableInteractionSource() },
        )

        Icon(
            painter = painterResource(UiR.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier
                .size(20.dp)
                .rotate(chevronRotation),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.width(8.dp))

        Icon(
            painter = painterResource(UiR.drawable.ic_folder),
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.primary,
        )

        Spacer(Modifier.width(10.dp))

        Text(
            text = name,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(Modifier.width(8.dp))

        if (isBeingDragged) {
            Surface(
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = MaterialTheme.shapes.extraLarge,
                modifier = Modifier.padding(end = 12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(UiR.drawable.ic_screen_event), null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(eventCount.toString(), style = MaterialTheme.typography.labelLarge)
                }
            }
        } else Box {
            IconButton(
                onClick = { menuExpanded = true },
            ) {
                Icon(
                    painter = painterResource(UiR.drawable.ic_more),
                    contentDescription = stringResource(R.string.folder_menu_options),
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                shape = MaterialTheme.shapes.large,
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.folder_action_rename)) },
                    onClick = {
                        menuExpanded = false
                        onRenameClick()
                    },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(UiR.drawable.ic_write),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.folder_action_create_event)) },
                    onClick = {
                        menuExpanded = false
                        onAddEventClick()
                    },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(UiR.drawable.ic_add),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.folder_collapse_all)) },
                    onClick = { menuExpanded = false; onCollapseAll() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.folder_expand_all)) },
                    onClick = { menuExpanded = false; onExpandAll() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.folder_action_delete)) },
                    onClick = {
                        menuExpanded = false
                        onDeleteClick()
                    },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(UiR.drawable.ic_delete),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    colors = MenuDefaults.itemColors(
                        textColor = MaterialTheme.colorScheme.error,
                        leadingIconColor = MaterialTheme.colorScheme.error,
                    ),
                )
            }
        }
        Spacer(Modifier.width(4.dp))
    }
}

@Composable
internal fun FolderEndBoundaryRow(
    folderName: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        Text(
            text = folderName,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.7f),
            modifier = Modifier.padding(horizontal = 8.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
    }
}
