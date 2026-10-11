/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.source.AdvancedStepScaffold
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceCard
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroupPosition

@Composable
internal fun DesktopConnectionScreen(onBack: () -> Unit, registerBackHandler: ((() -> Unit)?) -> Unit) {
    val context = LocalContext.current
    val state by DesktopConnection.state.collectAsState()
    fun search() {
        if (DesktopConnection.state.value.active) context.startService(Intent(context, DesktopConnectionService::class.java).setAction(DesktopConnectionService.SEARCH))
        else context.startActivity(Intent(context, DesktopConnectionPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    LaunchedEffect(Unit) { search() }
    DisposableEffect(Unit) {
        onDispose {
            if (DesktopConnection.state.value.active) context.startService(Intent(context, DesktopConnectionService::class.java).setAction(DesktopConnectionService.STOP_SEARCH))
        }
    }
    AdvancedStepScaffold(stringResource(R.string.advanced_desktop_title), busy = false, error = state.error,
        onBack = onBack, onApply = {}, applyEnabled = false, showApply = false, registerBackHandler = registerBackHandler) {
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { Text(stringResource(R.string.advanced_desktop_help)) }
            if (state.starting) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (state.active) {
                if (state.paired && state.computerName != null) item {
                    Text(stringResource(R.string.advanced_desktop_paired, state.computerName!!), style = MaterialTheme.typography.titleMedium)
                }
                if (state.addresses.isEmpty()) item { Text(stringResource(R.string.advanced_desktop_no_network)) }
                if (state.connecting != null) item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.advanced_desktop_waiting))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (state.computers.isEmpty() && state.connecting == null) item {
                    Text(stringResource(R.string.advanced_desktop_searching))
                }
                if (state.computers.isNotEmpty()) item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        state.computers.forEachIndexed { index, computer ->
                            EditorChoiceCard(title = computer.name, description = computer.host,
                                icon = R.drawable.ic_advanced_code,
                                groupPosition = EditorChoiceGroupPosition.of(index, state.computers.size), enabled = state.connecting == null,
                                onClick = { context.startService(Intent(context, DesktopConnectionService::class.java)
                                    .setAction(DesktopConnectionService.CONNECT).putExtra(DesktopConnectionService.COMPUTER_ID, computer.id)) })
                        }
                    }
                }
                item { Text(stringResource(R.string.advanced_desktop_close_editor)) }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = ::search, enabled = !state.starting && state.connecting == null) {
                        Text(stringResource(R.string.advanced_desktop_refresh))
                    }
                    if (state.active)
                    OutlinedButton(onClick = { context.stopService(Intent(context, DesktopConnectionService::class.java)) }) {
                        Text(stringResource(R.string.advanced_desktop_disconnect))
                    }
                }
            }
        }
    }
}
