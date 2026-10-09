/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofHostService
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofState
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofActivity
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorActivity
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** A real local catalog for the internal alpha, using the existing source editor and runner. */
class AdvancedMacroLibraryActivity : ComponentActivity() {
    private val viewModel: AdvancedMacroLibraryViewModel by viewModels()
    private val idleHost = MutableStateFlow(OverlayMacroProofState())
    private var host by mutableStateOf<OverlayMacroProofHostService?>(null)
    private var bound = false
    private val hostConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            host = (binder as? OverlayMacroProofHostService.LocalBinder)?.service
        }
        override fun onServiceDisconnected(name: ComponentName?) { host = null }
        override fun onBindingDied(name: ComponentName?) { host = null }
        override fun onNullBinding(name: ComponentName?) { host = null }
    }
    private val exportPackage = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        viewModel.export(it)
    }
    private val importPackage = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        viewModel.import(it)
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, OverlayMacroProofHostService::class.java), hostConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    override fun onStop() {
        if (bound) unbindService(hostConnection)
        bound = false
        host = null
        super.onStop()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val hostState by (host?.state ?: idleHost).collectAsStateWithLifecycle()
            LaunchedEffect(viewModel.launchEditorId) {
                viewModel.consumeEditorLaunch()?.let(::openEditor)
            }
            MacrionTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(stringResource(R.string.advanced_library_title)) },
                            navigationIcon = {
                                IconButton(onClick = ::finish) {
                                    Icon(painterResource(UiR.drawable.ic_back), stringResource(R.string.content_desc_back))
                                }
                            },
                            actions = {
                                IconButton(onClick = ::chooseImport, enabled = !viewModel.busy) {
                                    Icon(painterResource(UiR.drawable.ic_backup_load), stringResource(R.string.advanced_library_import))
                                }
                            },
                        )
                    },
                    floatingActionButton = {
                        // FAB has no enabled parameter: omit it during a transaction/picker.
                        if (!viewModel.busy) ExtendedFloatingActionButton(
                            onClick = { viewModel.showCreate() },
                            icon = { Icon(painterResource(UiR.drawable.ic_add), contentDescription = null) },
                            text = { Text(stringResource(R.string.advanced_library_create)) },
                        )
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
                        LazyColumn(
                            modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 96.dp),
                        ) {
                            item {
                                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(stringResource(R.string.advanced_library_alpha_notice),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (viewModel.working) LinearProgressIndicator(Modifier.fillMaxWidth())
                                    if (viewModel.pickingFile) {
                                        Text(stringResource(R.string.advanced_library_picker_pending))
                                        TextButton(onClick = viewModel::cancelPicker, enabled = !viewModel.working) {
                                            Text(stringResource(R.string.advanced_library_cancel_transfer))
                                        }
                                    }
                                    viewModel.status?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                                    viewModel.error?.let { message ->
                                        Text(message, color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                        TextButton(onClick = viewModel::refresh, enabled = !viewModel.busy) {
                                            Text(stringResource(R.string.advanced_library_retry))
                                        }
                                    }
                                }
                            }
                            if (viewModel.macros.isEmpty() && !viewModel.working) item {
                                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(stringResource(R.string.advanced_library_empty), style = MaterialTheme.typography.titleMedium)
                                    Text(stringResource(R.string.advanced_library_empty_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            items(viewModel.macros, key = { it.id }) { macro ->
                                val loaded = hostState.macroId == macro.id
                                MacroRow(
                                    macro = macro,
                                    enabled = !viewModel.busy,
                                    loaded = loaded,
                                    canDelete = canDelete(macro.id),
                                    onEdit = { openEditor(macro.id) },
                                    onRun = { openOverlay(macro.id) },
                                    onDuplicate = { viewModel.showDuplicate(macro) },
                                    onExport = { chooseExport(macro) },
                                    onDelete = { viewModel.showDelete(macro) },
                                )
                                HorizontalDivider()
                            }
                        }
                    }
                }
                viewModel.nameDraft?.let { draft ->
                    NameDialog(draft, viewModel.working, viewModel.error, viewModel.status,
                        viewModel::changeName, viewModel::submitName, viewModel::dismissName)
                }
                viewModel.deleteDraft?.let { draft ->
                    val allowed = canDelete(draft.id)
                    AlertDialog(
                        onDismissRequest = viewModel::dismissDelete,
                        title = { Text(stringResource(R.string.advanced_library_delete_title)) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.advanced_library_delete_message, draft.name))
                                if (!allowed) Text(stringResource(R.string.advanced_library_close_before_delete))
                                viewModel.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { viewModel.confirmDelete(::canDelete) }, enabled = !viewModel.busy && allowed) {
                                Text(stringResource(R.string.advanced_library_delete), color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = viewModel::dismissDelete, enabled = !viewModel.working) {
                                Text(stringResource(R.string.advanced_library_cancel))
                            }
                        },
                    )
                }
            }
        }
    }

    private fun canDelete(id: String): Boolean {
        val service = host
        // While a reservation is owned but binding has not resolved, the exact ID is unknown.
        if (service == null) return !ScreenProofReservation.isReserved()
        val loadedId = service.state.value.macroId
        if (loadedId == null && ScreenProofReservation.isReserved()) return false
        return loadedId != id
    }

    private fun openEditor(id: String) {
        startActivity(Intent(this, AdvancedMacroEditorActivity::class.java)
            .putExtra(EXTRA_AUTHORING, true).putExtra(EXTRA_MACRO_ID, id))
    }

    private fun openOverlay(id: String) {
        startActivity(Intent(this, GeneralMacroOverlayActivity::class.java)
            .putExtra(EXTRA_AUTHORING, true).putExtra(ScreenProofActivity.EXTRA_MACRO_ID, id))
    }

    private fun chooseImport() {
        if (!viewModel.prepareImport()) return
        try { importPackage.launch(arrayOf("application/zip", "application/octet-stream")) }
        catch (failure: Exception) { viewModel.pickerFailed(failure) }
    }

    private fun chooseExport(macro: AdvancedMacroSummary) {
        if (!viewModel.prepareExport(macro.id)) return
        val baseName = macro.name.take(80).replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifEmpty { "advanced-macro" }
        try { exportPackage.launch("$baseName.macrion.zip") }
        catch (failure: Exception) { viewModel.pickerFailed(failure) }
    }

    companion object {
        const val EXTRA_CREATE_NAME = "advanced.alpha.createName"
        const val EXTRA_AUTHORING = "advanced.alpha.authoring"
        const val EXTRA_MACRO_ID = "advanced.alpha.macroId"
    }
}

@Composable
private fun MacroRow(
    macro: AdvancedMacroSummary,
    enabled: Boolean,
    loaded: Boolean,
    canDelete: Boolean,
    onEdit: () -> Unit,
    onRun: () -> Unit,
    onDuplicate: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember(macro.id) { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(macro.name) },
        supportingContent = {
            Text(stringResource(if (loaded) R.string.advanced_library_loaded else R.string.advanced_library_macro_kind))
        },
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onEdit),
        trailingContent = {
            Row {
                IconButton(onClick = onRun, enabled = enabled) {
                    Icon(painterResource(UiR.drawable.ic_play_arrow), stringResource(R.string.advanced_library_load_named, macro.name))
                }
                Box {
                    IconButton(onClick = { menu = true }, enabled = enabled) {
                        Icon(painterResource(UiR.drawable.ic_more), stringResource(R.string.advanced_library_actions_named, macro.name))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.advanced_library_edit)) },
                            onClick = { menu = false; onEdit() }, enabled = enabled)
                        DropdownMenuItem(text = { Text(stringResource(R.string.advanced_library_duplicate)) },
                            onClick = { menu = false; onDuplicate() }, enabled = enabled)
                        DropdownMenuItem(text = { Text(stringResource(R.string.advanced_library_export)) },
                            onClick = { menu = false; onExport() }, enabled = enabled)
                        DropdownMenuItem(text = { Text(stringResource(R.string.advanced_library_delete)) },
                            onClick = { menu = false; onDelete() }, enabled = enabled && canDelete)
                    }
                }
            }
        },
    )
}

@Composable
private fun NameDialog(
    draft: AdvancedMacroNameDraft,
    busy: Boolean,
    error: String?,
    status: String?,
    onChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val trimmed = draft.name.trim()
    val tooLong = trimmed.length > AdvancedMacroLibraryViewModel.MAX_NAME_LENGTH
    val valid = trimmed.isNotEmpty() && !tooLong
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (draft.duplicateId == null) R.string.advanced_library_create_title else R.string.advanced_library_duplicate_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = onChange,
                    label = { Text(stringResource(R.string.advanced_library_name)) },
                    enabled = !busy,
                    singleLine = true,
                    isError = tooLong,
                    supportingText = {
                        if (tooLong) Text(stringResource(R.string.advanced_library_name_limit, AdvancedMacroLibraryViewModel.MAX_NAME_LENGTH))
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid && !busy) onSubmit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                status?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = onSubmit, enabled = valid && !busy) {
                Text(stringResource(if (draft.duplicateId == null) R.string.advanced_library_create else R.string.advanced_library_duplicate))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.advanced_library_cancel)) }
        },
    )
}
