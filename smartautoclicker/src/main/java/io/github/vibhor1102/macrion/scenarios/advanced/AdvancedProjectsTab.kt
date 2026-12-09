/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.scenarios.advanced

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunStatus
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunSummary
import java.util.Locale

@Composable
internal fun AdvancedProjectsTab(
    uiState: AdvancedProjectsUiState,
    onImportZipClick: () -> Unit,
    onSelectProject: (String) -> Unit,
    onRunSelectedClick: (String) -> Unit,
    onStopClick: () -> Unit,
    onRequestDelete: (AdvancedProjectListItem) -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmTrust: () -> Unit,
    onDismissTrust: () -> Unit,
    onInspectLog: (AdvancedProjectListItem) -> Unit,
    onDismissLog: () -> Unit,
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (uiState.runPhase != AdvancedRunPhase.IDLE) {
            ActiveRunCard(
                runPhase = uiState.runPhase,
                scriptName = uiState.activeScriptName,
                onStopClick = onStopClick,
            )
        }

        uiState.bannerMessage?.let { banner ->
            BannerCard(
                banner = banner,
                onDismiss = onDismissBanner,
            )
        }

        if (uiState.projects.isEmpty()) {
            EmptyAdvancedProjectsState(
                isImporting = uiState.isImporting,
                onImportZipClick = onImportZipClick,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            RunnerActionsRow(
                selectedProject = uiState.selectedProject,
                runPhase = uiState.runPhase,
                isImporting = uiState.isImporting,
                onImportZipClick = onImportZipClick,
                onRunClick = { selected -> onRunSelectedClick(selected.id) },
                onStopClick = onStopClick,
            )

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                items(uiState.projects, key = { it.id }) { project ->
                    val selected = uiState.selectedProject?.id == project.id
                    val isThisRunning = uiState.runPhase != AdvancedRunPhase.IDLE && uiState.activeScriptId == project.id
                    AdvancedProjectCard(
                        project = project,
                        isSelected = selected,
                        isThisRunning = isThisRunning,
                        canDelete = !isThisRunning,
                        onSelect = { onSelectProject(project.id) },
                        onInspectLog = { onInspectLog(project) },
                        onRequestDelete = { onRequestDelete(project) },
                    )
                }
            }
        }
    }

    if (uiState.pendingTrustRunProjectId != null) {
        AlertDialog(
            onDismissRequest = onDismissTrust,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_warning),
                    contentDescription = null,
                )
            },
            title = { Text(stringResource(R.string.advanced_mode_trust_title)) },
            text = { Text(stringResource(R.string.advanced_mode_trust_message)) },
            confirmButton = {
                Button(onClick = onConfirmTrust) {
                    Text(stringResource(R.string.advanced_mode_trust_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissTrust) {
                    Text(stringResource(R.string.advanced_mode_cancel))
                }
            },
        )
    }

    uiState.pendingDeleteProject?.let { project ->
        AlertDialog(
            onDismissRequest = onDismissDelete,
            title = { Text(stringResource(R.string.advanced_mode_delete_title)) },
            text = { Text(stringResource(R.string.advanced_mode_delete_message, project.name)) },
            confirmButton = {
                Button(
                    onClick = onConfirmDelete,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.advanced_mode_confirm_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDelete) {
                    Text(stringResource(R.string.advanced_mode_cancel))
                }
            },
        )
    }

    uiState.inspectingLogProject?.let { project ->
        val summary = project.lastRunSummary
        AlertDialog(
            onDismissRequest = onDismissLog,
            title = { Text("${project.name} · ${stringResource(R.string.advanced_mode_log_title)}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (summary != null) {
                        Text(
                            text = formatSummaryHeadline(summary),
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                    ) {
                        val scrollState = rememberScrollState()
                        Text(
                            text = summary?.logText?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.advanced_mode_no_log_details),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier
                                .padding(10.dp)
                                .verticalScroll(scrollState),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onDismissLog) {
                    Text(stringResource(R.string.advanced_mode_close))
                }
            },
        )
    }
}

@Composable
private fun ActiveRunCard(
    runPhase: AdvancedRunPhase,
    scriptName: String?,
    onStopClick: () -> Unit,
) {
    val label = when (runPhase) {
        AdvancedRunPhase.STARTING -> stringResource(R.string.advanced_mode_starting)
        AdvancedRunPhase.RUNNING -> stringResource(R.string.advanced_mode_running)
        AdvancedRunPhase.STOPPING -> stringResource(R.string.advanced_mode_stopping)
        AdvancedRunPhase.IDLE -> ""
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (!scriptName.isNullOrBlank()) "$label · $scriptName" else label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(12.dp))
            Button(
                onClick = onStopClick,
                enabled = runPhase != AdvancedRunPhase.STOPPING,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Icon(painterResource(R.drawable.ic_stop), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.advanced_mode_stop))
            }
        }
    }
}

@Composable
private fun BannerCard(
    banner: AdvancedBannerMessage,
    onDismiss: () -> Unit,
) {
    val isError = banner is AdvancedBannerMessage.ImportError || banner is AdvancedBannerMessage.ActionError
    val message = when (banner) {
        is AdvancedBannerMessage.Imported -> stringResource(R.string.advanced_mode_imported_format, banner.name, banner.fileCount)
        is AdvancedBannerMessage.ImportError -> banner.message
        is AdvancedBannerMessage.ActionError -> banner.message
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.advanced_mode_dismiss))
            }
        }
    }
}

@Composable
private fun RunnerActionsRow(
    selectedProject: AdvancedProjectListItem?,
    runPhase: AdvancedRunPhase,
    isImporting: Boolean,
    onImportZipClick: () -> Unit,
    onRunClick: (AdvancedProjectListItem) -> Unit,
    onStopClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalButton(
            onClick = onImportZipClick,
            enabled = !isImporting,
            modifier = Modifier.weight(1f),
        ) {
            if (isImporting) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.advanced_mode_importing))
            } else {
                Icon(painterResource(R.drawable.ic_load), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.advanced_mode_import_zip))
            }
        }

        if (runPhase != AdvancedRunPhase.IDLE) {
            Button(
                onClick = onStopClick,
                enabled = runPhase != AdvancedRunPhase.STOPPING,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Icon(painterResource(R.drawable.ic_stop), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (runPhase == AdvancedRunPhase.STOPPING) {
                        stringResource(R.string.advanced_mode_stopping)
                    } else {
                        stringResource(R.string.advanced_mode_stop)
                    },
                )
            }
        } else {
            Button(
                onClick = { selectedProject?.let(onRunClick) },
                enabled = selectedProject != null,
                modifier = Modifier.weight(1f),
            ) {
                Icon(painterResource(R.drawable.ic_play_arrow), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.advanced_mode_run))
            }
        }
    }
}

@Composable
private fun EmptyAdvancedProjectsState(
    isImporting: Boolean,
    onImportZipClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        ElevatedCard(
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_advanced_code),
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Text(
                        text = stringResource(R.string.advanced_mode_trust_badge),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.advanced_mode_empty_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.advanced_mode_empty_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                Button(
                    onClick = onImportZipClick,
                    enabled = !isImporting,
                ) {
                    if (isImporting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.advanced_mode_importing))
                    } else {
                        Icon(painterResource(R.drawable.ic_load), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.advanced_mode_import_zip))
                    }
                }
            }
        }
    }
}

@Composable
private fun AdvancedProjectCard(
    project: AdvancedProjectListItem,
    isSelected: Boolean,
    isThisRunning: Boolean,
    canDelete: Boolean,
    onSelect: () -> Unit,
    onInspectLog: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    OutlinedCard(
        onClick = onSelect,
        border = if (isSelected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            CardDefaults.outlinedCardBorder()
        },
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = project.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.advanced_mode_entry_point_format, project.entryPoint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = onRequestDelete,
                    enabled = canDelete,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = stringResource(R.string.advanced_mode_delete),
                    )
                }
            }

            if (isThisRunning) {
                StatusPill(
                    text = stringResource(R.string.advanced_mode_running),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            } else {
                RunSummarySection(summary = project.lastRunSummary)
            }

            if (project.lastRunSummary != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onInspectLog) {
                        Text(stringResource(R.string.advanced_mode_view_log))
                    }
                }
            }
        }
    }
}

@Composable
private fun RunSummarySection(summary: AdvancedProjectRunSummary?) {
    if (summary == null) {
        Text(
            text = stringResource(R.string.advanced_mode_not_run_yet),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    when (summary.status) {
        AdvancedProjectRunStatus.COMPLETED -> {
            val duration = summary.durationMs?.let { " · ${formatDuration(it)}" }.orEmpty()
            StatusPill(
                text = "${stringResource(R.string.advanced_mode_status_completed)}$duration",
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
        AdvancedProjectRunStatus.STOPPED -> {
            val reason = formatStopReason(summary.stopReason)
            val detail = listOfNotNull(reason, summary.durationMs?.let(::formatDuration)).joinToString(" · ")
            StatusPill(
                text = buildString {
                    append(stringResource(R.string.advanced_mode_status_stopped))
                    if (detail.isNotEmpty()) append(" · $detail")
                },
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
        AdvancedProjectRunStatus.FAILED -> {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val headline = buildFailureLocationHeadline(summary)
                        ?: stringResource(R.string.advanced_mode_status_failed)
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    summary.errorMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        AdvancedProjectRunStatus.UNKNOWN -> {
            StatusPill(
                text = stringResource(R.string.advanced_mode_status_unknown),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatSummaryHeadline(summary: AdvancedProjectRunSummary): String = when (summary.status) {
    AdvancedProjectRunStatus.COMPLETED ->
        listOfNotNull("Completed", summary.durationMs?.let(::formatDuration)).joinToString(" · ")
    AdvancedProjectRunStatus.STOPPED ->
        listOfNotNull("Stopped", formatStopReason(summary.stopReason), summary.durationMs?.let(::formatDuration))
            .joinToString(" · ")
    AdvancedProjectRunStatus.FAILED ->
        buildFailureLocationHeadline(summary) ?: summary.errorSummary ?: "Failed"
    AdvancedProjectRunStatus.UNKNOWN -> "Unknown status"
}

private fun buildFailureLocationHeadline(summary: AdvancedProjectRunSummary): String? {
    val file = summary.errorFile
    val line = summary.errorLine
    val location = when {
        file != null && line != null -> "$file:$line"
        file != null -> file
        else -> null
    }
    val type = summary.errorType
    return when {
        type != null && location != null -> "$type in $location"
        location != null -> location
        type != null -> type
        else -> summary.errorSummary
    }
}

private fun formatStopReason(wireName: String?): String? = when (wireName) {
    null -> null
    "user_stop" -> "by user"
    "script_stop" -> "by script"
    "projection_revoked" -> "screen share ended"
    "accessibility_lost" -> "service disconnected"
    "gesture_failed" -> "gesture unavailable"
    "capture_incompatible" -> "screen changed"
    "timeout" -> "timed out"
    "host_teardown" -> "host stopped"
    else -> wireName.replace('_', ' ')
}

private fun formatDuration(durationMs: Long): String =
    if (durationMs < 1000L) "$durationMs ms" else String.format(Locale.getDefault(), "%.1f s", durationMs / 1000.0)
