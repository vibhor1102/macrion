/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.desktop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.source.AdvancedStepScaffold

@Composable
internal fun DesktopConnectionScreen(onBack: () -> Unit, registerBackHandler: ((() -> Unit)?) -> Unit) {
    val context = LocalContext.current
    val state by DesktopConnection.state.collectAsState()
    AdvancedStepScaffold(stringResource(R.string.advanced_desktop_title), busy = false, error = state.error,
        onBack = onBack, onApply = {}, applyEnabled = false, showApply = false, registerBackHandler = registerBackHandler) {
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { Text(stringResource(R.string.advanced_desktop_help)) }
            if (!state.active) item {
                Button(onClick = { context.startActivity(Intent(context, DesktopConnectionPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    enabled = !state.starting) { Text(stringResource(R.string.advanced_desktop_connect)) }
            }
            if (state.starting) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (state.active) {
                item { Text(stringResource(if (state.paired) R.string.advanced_desktop_paired else R.string.advanced_desktop_ready)) }
                if (state.addresses.isEmpty()) item { Text(stringResource(R.string.advanced_desktop_no_network)) }
                items(state.addresses.size) { index ->
                    val address = state.addresses[index]
                    val pairing = "macrion://$address:${state.port}?fingerprint=${state.fingerprint}" +
                        if (state.code.isNotEmpty()) "&code=${state.code}" else ""
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("$address:${state.port}", style = MaterialTheme.typography.titleMedium)
                            SelectionContainer { Text(pairing, style = MaterialTheme.typography.bodySmall) }
                            Row {
                                TextButton(onClick = { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Macrion pairing", pairing)) }) {
                                    Text(stringResource(R.string.advanced_desktop_copy))
                                }
                                TextButton(onClick = { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, pairing), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) {
                                    Text(stringResource(R.string.advanced_desktop_share))
                                }
                            }
                        }
                    }
                }
                item { Text(stringResource(R.string.advanced_desktop_close_editor)) }
                item {
                    OutlinedButton(onClick = { context.stopService(Intent(context, DesktopConnectionService::class.java)) }) {
                        Text(stringResource(R.string.advanced_desktop_disconnect))
                    }
                }
            }
        }
    }
}
