/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.Keep
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofActivity
import io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity
import io.github.vibhor1102.macrion.advanced.overlay.generalGestureProofPattern
import io.github.vibhor1102.macrion.advanced.overlay.colorScreenProofPattern
import io.github.vibhor1102.macrion.advanced.overlay.colorScreenProofRegion
import io.github.vibhor1102.macrion.advanced.overlay.COLOR_SCREEN_PROOF_RED_RGB
import io.github.vibhor1102.macrion.advanced.overlay.COLOR_SCREEN_PROOF_GREEN_RGB
import io.github.vibhor1102.macrion.advanced.overlay.textScreenProofPattern
import io.github.vibhor1102.macrion.advanced.overlay.textScreenProofRegion
import io.github.vibhor1102.macrion.advanced.overlay.TEXT_SCREEN_PROOF_READY_TEXT
import io.github.vibhor1102.macrion.advanced.overlay.TEXT_SCREEN_PROOF_DONE_TEXT
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofActivity
import io.github.vibhor1102.macrion.advanced.proof.screenProofPattern
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingInputText
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.removeAdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.updateAdvancedSettingDeclarations
import io.github.vibhor1102.macrion.advanced.storage.updateAdvancedImageTarget
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared internal alpha authoring surface and saved architecture-proof editor. */
class SavedMacroProofActivity : ComponentActivity() {
    private val viewModel: SavedMacroProofViewModel by viewModels()
    private val exportPackage = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        viewModel.exportPackage(it)
    }
    private val importPackage = registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        viewModel.importPackage(it)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val editor = viewModel.editor
            var structure by rememberSaveable { mutableStateOf(true) }
            var selected by remember { mutableStateOf<LiteralSelection?>(null) }
            var settingSelection by remember { mutableStateOf<SettingDeclarationSelection?>(null) }
            var targetSelection by remember { mutableStateOf<ImageTargetSelection?>(null) }
            var colorTargetSelection by remember { mutableStateOf<ColorTargetSelection?>(null) }
            var textTargetSelection by remember { mutableStateOf<TextTargetSelection?>(null) }
            LaunchedEffect(viewModel.launchId) {
                viewModel.launchId?.let { id ->
                    val activity = when {
                        viewModel.launchGeneralOverlay -> GeneralMacroOverlayActivity::class.java
                        viewModel.launchWithOverlay -> OverlayMacroProofActivity::class.java
                        else -> ScreenProofActivity::class.java
                    }
                    val moving = viewModel.launchMovingTarget
                    viewModel.consumeLaunch()
                    startActivity(Intent(this@SavedMacroProofActivity, activity)
                        .putExtra(ScreenProofActivity.EXTRA_MACRO_ID, id)
                        .putExtra(AdvancedMacroEditorEntry.EXTRA_AUTHORING, viewModel.authoring)
                        .putExtra(OverlayMacroProofActivity.EXTRA_MOVING_TARGET, moving))
                }
            }
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(if (viewModel.authoring) R.string.advanced_macro_editor_title
                            else R.string.saved_macro_proof_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    if (editor == null) {
                        Column(Modifier.padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (viewModel.loading || !viewModel.authoring) {
                                Text(stringResource(R.string.saved_macro_proof_loading))
                            }
                            viewModel.message?.let { Text(it) }
                            if (!viewModel.loading) TextButton(onClick = { viewModel.load() }) {
                                Text(stringResource(R.string.saved_macro_proof_retry))
                            }
                            if (viewModel.authoring && !viewModel.loading) {
                                Text(stringResource(R.string.advanced_macro_editor_select_notice))
                                TextButton(onClick = ::finish) {
                                    Text(stringResource(R.string.advanced_macro_editor_return))
                                }
                            }
                        }
                    } else {
                        val state by editor.state.collectAsStateWithLifecycle()
                        val dirty = state.source != viewModel.document?.draft?.source
                        LazyColumn(
                            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            item { Text(stringResource(if (viewModel.authoring) R.string.advanced_macro_editor_notice
                                else R.string.saved_macro_proof_notice)) }
                            if (!viewModel.authoring) item {
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createFreshMatchProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_fresh_match)) }
                                Text(stringResource(R.string.saved_macro_proof_fresh_match_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createRecoveryProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_recovery)) }
                                Text(stringResource(R.string.saved_macro_proof_recovery_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createWaitResultProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_wait_result)) }
                                Text(stringResource(R.string.saved_macro_proof_wait_result_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createTypedSettingsProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_typed_settings)) }
                                Text(stringResource(R.string.saved_macro_proof_typed_settings_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createTargetDefaultsProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_target_defaults)) }
                                Text(stringResource(R.string.saved_macro_proof_target_defaults_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createCombinedConditionProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_combined)) }
                                Text(stringResource(R.string.saved_macro_proof_combined_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createFunctionReuseProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_functions)) }
                                Text(stringResource(R.string.saved_macro_proof_functions_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createProgressLoopsProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.progress_loop_saved_proof_create)) }
                                Text(stringResource(R.string.progress_loop_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createCollectionsProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.collection_saved_proof_create)) }
                                Text(stringResource(R.string.collection_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createMutableStateProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.mutable_state_saved_proof_create)) }
                                Text(stringResource(R.string.mutable_state_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createFunctionParametersProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.function_parameters_saved_proof_create)) }
                                Text(stringResource(R.string.function_parameters_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createMethodCallsProof() },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.method_calls_saved_proof_create)) }
                                Text(stringResource(R.string.method_calls_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createMovingTargetProof(capturedDisplaySize()) },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_moving)) }
                                Text(stringResource(R.string.saved_macro_proof_moving_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createGeneralGestureProof(capturedDisplaySize()) },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.general_overlay_proof_create)) }
                                Text(stringResource(R.string.general_overlay_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createOperationValuesProof(capturedDisplaySize()) },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.operation_value_saved_proof_create)) }
                                Text(stringResource(R.string.operation_value_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createColorConditionProof(capturedDisplaySize()) },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.color_saved_proof_create)) }
                                Text(stringResource(R.string.color_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createTextConditionProof(capturedDisplaySize()) },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.text_saved_proof_create)) }
                                Text(stringResource(R.string.text_saved_proof_create_notice))
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createConditionHelpersProof(capturedDisplaySize()) },
                                    enabled = !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.condition_helpers_saved_proof_create)) }
                                Text(stringResource(R.string.condition_helpers_saved_proof_create_notice))
                            }
                            item {
                                Text(stringResource(R.string.saved_macro_proof_revision, viewModel.document?.revision ?: 0L))
                                Text(viewModel.document?.draft?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                                if (!viewModel.authoring) Text(stringResource(R.string.saved_macro_proof_identity,
                                    viewModel.document?.id.orEmpty()))
                                Text(stringResource(if (dirty) R.string.saved_macro_proof_unsaved else R.string.saved_macro_proof_saved))
                                viewModel.message?.let { Text(it) }
                                state.message?.let { Text(it) }
                            }
                            item {
                                if (!viewModel.authoring) {
                                    Button(
                                        onClick = { viewModel.save(runAfter = true) },
                                        enabled = !viewModel.busy && state.canEditStructure,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(R.string.saved_macro_proof_open_run)) }
                                    OutlinedButton(
                                        onClick = { viewModel.save(runAfter = true, overlay = true) },
                                        enabled = !viewModel.busy && state.canEditStructure,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(R.string.overlay_macro_proof_open)) }
                                    OutlinedButton(
                                        onClick = { viewModel.save(runAfter = true, overlay = true, moving = true) },
                                        enabled = !viewModel.busy && state.canEditStructure,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(R.string.saved_macro_proof_open_moving)) }
                                }
                                OutlinedButton(
                                    onClick = { viewModel.save(runAfter = true, general = true) },
                                    enabled = !viewModel.busy && state.canEditStructure,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(if (viewModel.authoring) R.string.advanced_macro_editor_load_overlay
                                    else R.string.general_overlay_proof_open)) }
                                OutlinedButton(
                                    onClick = { viewModel.save(runAfter = false) },
                                    enabled = dirty && !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_save_draft)) }
                            }
                            item {
                                Text(stringResource(R.string.saved_macro_proof_declarations), style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(R.string.saved_macro_proof_declaration_notice))
                                val current = viewModel.document
                                OutlinedButton(
                                    enabled = current != null && !viewModel.busy && !state.isApplying,
                                    onClick = {
                                        current?.let {
                                            viewModel.beginSettingEdit()
                                            settingSelection = SettingDeclarationSelection(it.id, it.revision, null)
                                        }
                                    },
                                ) { Text(stringResource(R.string.saved_macro_proof_add_setting)) }
                                current?.draft?.settings?.forEach { declaration ->
                                    TextButton(
                                        enabled = !viewModel.busy && !state.isApplying,
                                        onClick = {
                                            viewModel.beginSettingEdit()
                                            settingSelection = SettingDeclarationSelection(current.id, current.revision, declaration)
                                        },
                                    ) {
                                        Column(Modifier.fillMaxWidth()) {
                                            Text(declaration.name)
                                            Text(stringResource(R.string.saved_macro_proof_declaration_summary,
                                                declaration.key, stringResource(advancedSettingType(declaration.defaultValue).labelResource()),
                                                advancedSettingInputText(declaration.defaultValue)),
                                                style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                        }
                                    }
                                }
                                if (current?.draft?.settings.isNullOrEmpty()) Text(stringResource(R.string.overlay_macro_proof_no_settings))
                            }
                            item {
                                Text(stringResource(R.string.saved_macro_proof_assets), style = MaterialTheme.typography.titleSmall)
                                if (viewModel.authoring) Text(stringResource(R.string.advanced_macro_editor_capture_notice))
                                val current = viewModel.document
                                current?.draft?.imageTargets?.forEach { target ->
                                    TextButton(
                                        enabled = !viewModel.busy && !state.isApplying,
                                        onClick = {
                                            viewModel.beginTargetEdit()
                                            targetSelection = ImageTargetSelection(current.id, current.revision, target)
                                        },
                                    ) {
                                        Text(stringResource(R.string.saved_macro_proof_target_summary, target.name, target.threshold))
                                    }
                                }
                            }
                            item {
                                val current = viewModel.document
                                if (!current?.draft?.colorTargets.isNullOrEmpty()) {
                                    Text(stringResource(R.string.color_saved_proof_targets), style = MaterialTheme.typography.titleSmall)
                                    current?.draft?.colorTargets?.forEach { target ->
                                        TextButton(
                                            enabled = !viewModel.busy && !state.isApplying,
                                            onClick = {
                                                viewModel.beginColorTargetEdit()
                                                colorTargetSelection = ColorTargetSelection(current.id, current.revision, target)
                                            },
                                        ) {
                                            Text(stringResource(R.string.color_saved_proof_summary, target.name,
                                                String.format(Locale.ROOT, "%06X", target.rgb), target.threshold))
                                        }
                                    }
                                }
                            }
                            item {
                                val current = viewModel.document
                                Text(stringResource(R.string.text_saved_proof_targets), style = MaterialTheme.typography.titleSmall)
                                OutlinedButton(
                                    enabled = current != null && !viewModel.busy && !state.isApplying,
                                    onClick = {
                                        current?.let {
                                            viewModel.beginTextTargetEdit()
                                            textTargetSelection = TextTargetSelection(it.id, it.revision, null, capturedDisplaySize())
                                        }
                                    },
                                ) { Text(stringResource(R.string.text_saved_proof_add)) }
                                current?.draft?.textTargets?.forEach { target ->
                                    TextButton(
                                        enabled = !viewModel.busy && !state.isApplying,
                                        onClick = {
                                            viewModel.beginTextTargetEdit()
                                            textTargetSelection = TextTargetSelection(current.id, current.revision, target,
                                                Point(target.frameWidth, target.frameHeight))
                                        },
                                    ) {
                                        Text(stringResource(R.string.text_saved_proof_summary, target.name,
                                            target.text, target.minSimilarity), maxLines = 2)
                                    }
                                }
                            }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { structure = true }, enabled = !structure) {
                                        Text(stringResource(R.string.source_editor_proof_structure))
                                    }
                                    TextButton(onClick = { structure = false }, enabled = structure) {
                                        Text(stringResource(R.string.source_editor_proof_code))
                                    }
                                }
                                if (state.isAnalyzing) Text(stringResource(R.string.source_editor_proof_analyzing))
                                state.analysis?.diagnostics?.forEach { diagnostic ->
                                    Text(listOfNotNull(diagnostic.line?.let { "Line $it" }, diagnostic.message).joinToString(": "))
                                }
                            }
                            if (structure) item {
                                if (state.analysis?.valid != true) Text(stringResource(R.string.source_editor_proof_invalid))
                                else SourceStructureProofEditor(
                                    state = state, editor = editor,
                                    canEdit = state.canEditStructure && !viewModel.busy,
                                    imageTargets = viewModel.document?.draft?.imageTargets.orEmpty().map { it.id to it.name },
                                    colorTargets = viewModel.document?.draft?.colorTargets.orEmpty().map { it.id to it.name },
                                    textTargets = viewModel.document?.draft?.textTargets.orEmpty().map { it.id to it.name },
                                    settings = viewModel.document?.draft?.settings.orEmpty().map { it.key to it.name },
                                    onEditLiteral = { field ->
                                        state.analysis?.revision?.let { selected = LiteralSelection(it, field) }
                                    },
                                )
                            } else item {
                                OutlinedTextField(
                                    value = state.source, onValueChange = editor::setSource,
                                    label = { Text(stringResource(R.string.source_editor_proof_source)) },
                                    enabled = !viewModel.busy, modifier = Modifier.fillMaxWidth(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    minLines = 12,
                                )
                            }
                            item {
                                Text(stringResource(R.string.saved_macro_proof_package_title), style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(R.string.saved_macro_proof_package_notice))
                                OutlinedButton(
                                    onClick = {
                                        if (viewModel.beginPackageExport()) {
                                            try { exportPackage.launch("advanced-macro.macrion.zip") }
                                            catch (error: ActivityNotFoundException) { viewModel.packagePickerUnavailable(error) }
                                        }
                                    },
                                    enabled = !dirty && !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_export)) }
                                OutlinedButton(
                                    onClick = {
                                        if (viewModel.beginPackageImport()) {
                                            try { importPackage.launch(arrayOf("*/*")) }
                                            catch (error: ActivityNotFoundException) { viewModel.packagePickerUnavailable(error) }
                                        }
                                    },
                                    enabled = !dirty && !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_import)) }
                                if (dirty) Text(stringResource(R.string.saved_macro_proof_save_before_transfer))
                                if (viewModel.transferring) Text(stringResource(R.string.saved_macro_proof_transferring))
                            }
                            if (!viewModel.authoring) item {
                                Text(stringResource(R.string.saved_macro_proof_library), style = MaterialTheme.typography.titleSmall)
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createBlank() },
                                    enabled = !dirty && !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_new_blank)) }
                                OutlinedButton(
                                    onClick = { selected = null; viewModel.createBlank(general = true) },
                                    enabled = !dirty && !viewModel.busy && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.general_overlay_proof_blank)) }
                                viewModel.macros.forEach { macro ->
                                    TextButton(
                                        onClick = { selected = null; viewModel.load(macro.id) },
                                        enabled = macro.id != viewModel.document?.id && !dirty && !viewModel.busy && !state.isApplying,
                                    ) {
                                        Text(stringResource(R.string.saved_macro_proof_library_item,
                                            macro.name, macro.id.take(8), macro.revision))
                                    }
                                }
                            }
                            if (!viewModel.authoring) item {
                                TextButton(onClick = { editor.setSource(SAVED_SAMPLE_SOURCE) }, enabled = !viewModel.busy) {
                                    Text(stringResource(R.string.saved_macro_proof_reset))
                                }
                            }
                        }
                        selected?.let { selection ->
                            key(selection) {
                                var replacement by remember { mutableStateOf(selection.field.sourceText) }
                                AlertDialog(
                                    onDismissRequest = { selected = null },
                                    title = { Text(stringResource(R.string.source_editor_proof_edit)) },
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Text(stringResource(R.string.source_editor_proof_literal_hint))
                                            OutlinedTextField(replacement, { replacement = it }, label = {
                                                Text(stringResource(R.string.source_editor_proof_replacement))
                                            })
                                        }
                                    },
                                    confirmButton = {
                                        TextButton(
                                            enabled = !viewModel.busy && state.canEditStructure && state.analysis?.revision == selection.revision,
                                            onClick = { editor.applyLiteral(selection.field, replacement); selected = null },
                                        ) { Text(stringResource(R.string.source_editor_proof_apply)) }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { selected = null }) { Text(stringResource(R.string.source_editor_proof_cancel)) }
                                    },
                                )
                            }
                        }
                        settingSelection?.let { selection ->
                            key(selection) {
                                SettingDeclarationProofDialog(
                                    declaration = selection.declaration,
                                    busy = viewModel.busy || state.isApplying,
                                    error = viewModel.declarationError,
                                    onSave = { settingKey, name, type, defaultText ->
                                        viewModel.updateSetting(selection, settingKey, name, type, defaultText) {
                                            settingSelection = null
                                        }
                                    },
                                    onRemove = {
                                        viewModel.removeSetting(selection) { settingSelection = null }
                                    },
                                    onDismiss = { settingSelection = null },
                                )
                            }
                        }
                        targetSelection?.let { selection ->
                            key(selection) {
                                ImageTargetProofDialog(
                                    target = selection.target,
                                    busy = viewModel.busy || state.isApplying,
                                    error = viewModel.targetError,
                                    onSave = { name, threshold, geometry ->
                                        viewModel.updateTarget(selection, name, threshold, geometry) { targetSelection = null }
                                    },
                                    onDismiss = { targetSelection = null },
                                )
                            }
                        }
                        colorTargetSelection?.let { selection ->
                            key(selection) {
                                ColorTargetProofDialog(
                                    target = selection.target,
                                    busy = viewModel.busy || state.isApplying,
                                    error = viewModel.colorTargetError,
                                    onSave = { replacement ->
                                        viewModel.updateColorTarget(selection, replacement) { colorTargetSelection = null }
                                    },
                                    onDismiss = { colorTargetSelection = null },
                                )
                            }
                        }
                        textTargetSelection?.let { selection ->
                            key(selection) {
                                TextTargetProofDialog(
                                    target = selection.target,
                                    dimensions = selection.dimensions,
                                    busy = viewModel.busy || state.isApplying,
                                    error = viewModel.textTargetError,
                                    onSave = { replacement ->
                                        viewModel.updateTextTarget(selection, replacement) { textTargetSelection = null }
                                    },
                                    onDismiss = { textTargetSelection = null },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun capturedDisplaySize(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    } else Point().also { windowManager.defaultDisplay.getRealSize(it) }

    override fun onResume() {
        super.onResume()
        viewModel.refreshSavedDocument()
    }
}

internal data class SettingDeclarationSelection(
    val macroId: String,
    val revision: Long,
    val declaration: AdvancedSettingDeclaration?,
)

internal data class ImageTargetSelection(val macroId: String, val revision: Long, val target: AdvancedImageTarget)

internal data class ColorTargetSelection(val macroId: String, val revision: Long, val target: AdvancedColorTarget)

internal data class TextTargetSelection(
    val macroId: String,
    val revision: Long,
    val target: AdvancedTextTarget?,
    val dimensions: Point,
)

@Keep
internal class SavedMacroProofViewModel(
    application: Application,
    private val savedState: SavedStateHandle,
) : AndroidViewModel(application) {
    private val store = AdvancedMacroStore(File(application.filesDir, "advanced-macros-alpha"))
    private val entry = AdvancedMacroEditorEntry(
        authoring = savedState[AdvancedMacroEditorEntry.EXTRA_AUTHORING] ?: false,
        initialMacroId = savedState[AdvancedMacroEditorEntry.EXTRA_MACRO_ID],
    )
    val authoring: Boolean get() = entry.authoring
    var editor by mutableStateOf<SourceEditorProofController?>(null)
        private set
    var document by mutableStateOf<AdvancedMacroDocument?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var transferring by mutableStateOf(savedState.get<String>(TRANSFER_KIND) != null)
        private set
    var macros by mutableStateOf<List<AdvancedMacroSummary>>(emptyList())
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var declarationError by mutableStateOf<String?>(null)
        private set
    var targetError by mutableStateOf<String?>(null)
        private set
    var colorTargetError by mutableStateOf<String?>(null)
        private set
    var textTargetError by mutableStateOf<String?>(null)
        private set
    var launchId by mutableStateOf<String?>(null)
        private set
    var launchWithOverlay by mutableStateOf(false)
        private set
    var launchMovingTarget by mutableStateOf(false)
        private set
    var launchGeneralOverlay by mutableStateOf(false)
        private set
    val busy: Boolean get() = loading || saving || transferring
    private val dirty: Boolean get() = editor?.state?.value?.source != document?.draft?.source

    // Android can restore a file-picker result into a new host process. Wait for that result
    // before loading an editor so an initial sample load cannot replace an imported document.
    init { if (!transferring) load() }

    /** Overlay capture can save a new target revision while this editor is in the background. */
    fun refreshSavedDocument() {
        val current = document ?: return
        if (busy || dirty || editor?.state?.value?.isApplying == true) return
        load(current.id, preserveMessage = true)
    }

    fun load(id: String? = null, preserveMessage: Boolean = false) {
        if (busy || (id != null && (dirty || editor?.state?.value?.isApplying == true))) return
        loading = true
        if (!preserveMessage) message = null
        viewModelScope.launch {
            try {
                val selectedId = entry.selectedMacroId(savedState[SELECTED_ID], id)
                val loaded = withContext(Dispatchers.IO) {
                    if (authoring) store.load(requireNotNull(selectedId))
                    else selectedId?.let(store::load)
                        ?: store.list().firstOrNull { it.name == SAMPLE_NAME }?.let { store.load(it.id) }
                        ?: store.create(sampleDraft(getApplication()))
                }
                val summaries = withContext(Dispatchers.IO) { store.list() }
                showDocument(loaded, summaries)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to load the saved macro: ${error.message}"
            } finally { loading = false }
        }
    }

    fun save(runAfter: Boolean, overlay: Boolean = false, moving: Boolean = false, general: Boolean = false) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (busy || state.isApplying || (runAfter && !state.canEditStructure)) return
        saving = true
        message = null
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    if (state.source == current.draft.source) store.load(current.id)
                    else store.save(current.id, current.draft.copy(source = state.source), current.revision)
                }
                document = saved
                macros = withContext(Dispatchers.IO) { store.list() }
                message = "Saved revision ${saved.revision}."
                if (runAfter) {
                    launchWithOverlay = overlay
                    launchMovingTarget = moving
                    launchGeneralOverlay = general || authoring
                    launchId = saved.id
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to save this draft: ${error.message}"
            } finally { saving = false }
        }
    }

    fun beginSettingEdit() { declarationError = null }

    fun beginTargetEdit() { targetError = null }

    fun beginColorTargetEdit() { colorTargetError = null }

    fun beginTextTargetEdit() { textTargetError = null }

    fun updateTextTarget(
        selection: TextTargetSelection,
        replacement: AdvancedTextTarget,
        onSaved: () -> Unit,
    ) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (busy || state.isApplying) return
        if (current.id != selection.macroId || current.revision != selection.revision) {
            textTargetError = "This macro changed; reopen the text target before editing it."
            return
        }
        val targets = try {
            val original = selection.target
            require(replacement.frameWidth == selection.dimensions.x &&
                replacement.frameHeight == selection.dimensions.y) {
                "The text target reference display cannot change during an edit."
            }
            if (original != null) {
                require(current.draft.textTargets.any { it.id == original.id }) {
                    "This text target is no longer part of this macro."
                }
                require(replacement.id == original.id && replacement.frameWidth == original.frameWidth &&
                    replacement.frameHeight == original.frameHeight) {
                    "The text target key and reference display cannot change during an edit."
                }
            } else {
                require(current.draft.textTargets.none { it.id == replacement.id }) {
                    "This text target key already exists. Choose a different key."
                }
            }
            require(current.draft.imageTargets.none { it.id == replacement.id } &&
                current.draft.colorTargets.none { it.id == replacement.id }) {
                "This key belongs to an image or color target. Choose a different key."
            }
            validateAdvancedTextTarget(replacement)
            putAdvancedTextTarget(current.draft.textTargets, replacement)
        } catch (error: Exception) {
            textTargetError = error.message ?: "This text target is invalid."
            return
        }
        textTargetError = null
        if (targets == current.draft.textTargets && state.source == current.draft.source) {
            onSaved()
            return
        }
        saving = true
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    store.save(current.id, current.draft.copy(source = state.source, textTargets = targets), current.revision)
                }
                document = saved
                macros = macros.map { if (it.id == saved.id) it.copy(revision = saved.revision) else it }
                message = "Saved text defaults and Python draft in revision ${saved.revision}. Changes apply on the next Play."
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                textTargetError = "Unable to save this text target: ${error.message}"
            } finally { saving = false }
        }
    }

    fun updateColorTarget(
        selection: ColorTargetSelection,
        replacement: AdvancedColorTarget,
        onSaved: () -> Unit,
    ) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (busy || state.isApplying) return
        if (current.id != selection.macroId || current.revision != selection.revision) {
            colorTargetError = "This macro changed; reopen the color target before editing it."
            return
        }
        val targets = try {
            require(current.draft.colorTargets.any { it.id == selection.target.id }) {
                "This color target is no longer part of this macro."
            }
            require(replacement.id == selection.target.id && replacement.frameWidth == selection.target.frameWidth &&
                replacement.frameHeight == selection.target.frameHeight) {
                "The color target key and reference display cannot change during an edit."
            }
            validateAdvancedColorTarget(replacement)
            putAdvancedColorTarget(current.draft.colorTargets, replacement)
        } catch (error: Exception) {
            colorTargetError = error.message ?: "This color target is invalid."
            return
        }
        colorTargetError = null
        if (targets == current.draft.colorTargets && state.source == current.draft.source) {
            onSaved()
            return
        }
        saving = true
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    store.save(current.id, current.draft.copy(source = state.source, colorTargets = targets), current.revision)
                }
                document = saved
                macros = macros.map { if (it.id == saved.id) it.copy(revision = saved.revision) else it }
                message = "Saved color defaults and Python draft in revision ${saved.revision}. Changes apply on the next Play."
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                colorTargetError = "Unable to save this color target: ${error.message}"
            } finally { saving = false }
        }
    }

    fun updateTarget(
        selection: ImageTargetSelection, name: String, threshold: String,
        geometry: AdvancedImageGeometry?, onSaved: () -> Unit,
    ) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (busy || state.isApplying) return
        if (current.id != selection.macroId || current.revision != selection.revision) {
            targetError = "This macro changed; reopen the target before editing it."
            return
        }
        val targets = try { updateAdvancedImageTarget(current.draft.imageTargets, selection.target.id, name, threshold, geometry) }
        catch (error: Exception) {
            targetError = error.message ?: "This image target is invalid."
            return
        }
        targetError = null
        if (targets == current.draft.imageTargets && state.source == current.draft.source) {
            onSaved()
            return
        }
        saving = true
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    store.save(current.id, current.draft.copy(source = state.source, imageTargets = targets), current.revision)
                }
                document = saved
                macros = macros.map { if (it.id == saved.id) it.copy(revision = saved.revision) else it }
                message = "Saved target defaults and Python draft in revision ${saved.revision}. Changes apply on the next Play."
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                targetError = "Unable to save this target: ${error.message}"
            } finally { saving = false }
        }
    }

    fun updateSetting(
        selection: SettingDeclarationSelection,
        key: String,
        name: String,
        type: AdvancedSettingType,
        defaultText: String,
        onSaved: () -> Unit,
    ) {
        saveSettingDeclarations(selection, onSaved) { declarations ->
            updateAdvancedSettingDeclarations(declarations, selection.declaration?.key, key, name, type, defaultText)
        }
    }

    fun removeSetting(selection: SettingDeclarationSelection, onSaved: () -> Unit) {
        val key = selection.declaration?.key ?: return
        saveSettingDeclarations(selection, onSaved) { removeAdvancedSettingDeclaration(it, key) }
    }

    private fun saveSettingDeclarations(
        selection: SettingDeclarationSelection,
        onSaved: () -> Unit,
        edit: (List<AdvancedSettingDeclaration>) -> List<AdvancedSettingDeclaration>,
    ) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (busy || state.isApplying) return
        if (current.id != selection.macroId || current.revision != selection.revision) {
            declarationError = "This macro changed; reopen the setting before editing it."
            return
        }
        val declarations = try { edit(current.draft.settings) }
        catch (error: Exception) {
            declarationError = error.message ?: "This setting declaration is invalid."
            return
        }
        declarationError = null
        if (declarations == current.draft.settings && state.source == current.draft.source) {
            onSaved()
            return
        }
        saving = true
        viewModelScope.launch {
            try {
                // Save the exact current source and declarations as one revision. Incomplete Python
                // is still an authored draft. Independently saved chosen values belong to the store.
                val saved = withContext(Dispatchers.IO) {
                    store.save(current.id, current.draft.copy(source = state.source, settings = declarations), current.revision)
                }
                document = saved
                // Keep the same editor and its in-flight analysis; metadata never rewrites Python.
                macros = macros.map { summary ->
                    if (summary.id == saved.id) summary.copy(revision = saved.revision) else summary
                }
                message = "Saved declarations and Python draft in revision ${saved.revision}. Changes apply on the next Play."
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                declarationError = "Unable to save this setting: ${error.message}"
            } finally { saving = false }
        }
    }

    fun createBlank(general: Boolean = false) {
        if (authoring || busy || dirty || editor?.state?.value?.isApplying == true) return
        saving = true
        message = null
        viewModelScope.launch {
            try {
                val created = withContext(Dispatchers.IO) {
                    store.create(if (general) AdvancedMacroDraft("Empty Advanced alpha macro", "", emptyList())
                        else sampleDraft(getApplication()).copy(name = "Visual authoring proof", source = ""))
                }
                val summaries = withContext(Dispatchers.IO) { store.list() }
                showDocument(created, summaries)
                message = if (general) "Created an empty macro. Capture owned targets through the general alpha overlay, then add steps in Structure."
                    else "Created a blank program with owned test targets. Add steps in Structure."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to create this macro: ${error.message}"
            } finally { saving = false }
        }
    }

    /** Run a separate prepared specimen without requiring manual diagnostic authoring. */
    fun createFreshMatchProof() = createPreparedProof("Fresh match proof", "fresh-match.py")

    fun createRecoveryProof() = createPreparedProof("Cancellation recovery proof", "cancellation-recovery.py")

    fun createWaitResultProof() = createPreparedProof("Named wait result proof", "wait-results.py")

    fun createTargetDefaultsProof() = createPreparedProof("Target defaults proof", "target-defaults.py", settings = emptyList())

    fun createCombinedConditionProof() = createPreparedProof("Combined conditions proof", "combined-conditions.py", settings = emptyList())

    fun createFunctionReuseProof() = createPreparedProof("Reusable functions proof", "function-reuse.py", settings = emptyList())

    fun createProgressLoopsProof() = createPreparedProof(
        "Progress and loops proof", "progress-loops.py", settings = listOf(
            AdvancedSettingDeclaration("round_limit", "Round limit", AdvancedSettingValue.IntegerValue(3)),
            AdvancedSettingDeclaration("round_delay", "Round delay (seconds)", AdvancedSettingValue.DecimalValue(2.0)),
        ), localOnly = true,
    )

    fun createCollectionsProof() = createPreparedProof(
        "Collections proof", "collections.py", settings = emptyList(), localOnly = true,
    )

    fun createMutableStateProof() = createPreparedProof(
        "Mutable state proof", "mutable-state.py", settings = listOf(
            AdvancedSettingDeclaration("reward_points", "Reward points", AdvancedSettingValue.IntegerValue(3)),
        ), localOnly = true,
    )

    fun createFunctionParametersProof() = createPreparedProof(
        "Function parameters proof", "function-parameters.py", settings = listOf(
            AdvancedSettingDeclaration("reward_points", "Reward points", AdvancedSettingValue.IntegerValue(3)),
        ), localOnly = true,
    )

    fun createMethodCallsProof() = createPreparedProof(
        "Method calls proof", "method-calls.py", settings = listOf(
            AdvancedSettingDeclaration("reward_points", "Reward points", AdvancedSettingValue.IntegerValue(3)),
        ), localOnly = true,
    )

    fun createMovingTargetProof(dimensions: Point) = createPreparedProof(
        "Moving image target proof", "moving-target.py", settings = emptyList(), movingDimensions = Point(dimensions),
    )

    fun createGeneralGestureProof(dimensions: Point) = createPreparedProof(
        "General overlay and gesture proof", "general-gestures.py", settings = emptyList(),
        generalDimensions = Point(dimensions),
    )

    fun createOperationValuesProof(dimensions: Point) = createPreparedProof(
        "Operation values proof", "operation-values.py", settings = listOf(
            AdvancedSettingDeclaration("settle_seconds", "Settle delay (seconds)", AdvancedSettingValue.DecimalValue(0.2)),
            AdvancedSettingDeclaration("search_seconds", "Search timeout (seconds)", AdvancedSettingValue.DecimalValue(5.0)),
            AdvancedSettingDeclaration("hold_seconds", "Long press duration (seconds)", AdvancedSettingValue.DecimalValue(1.0)),
            AdvancedSettingDeclaration("swipe_seconds", "Swipe duration (seconds)", AdvancedSettingValue.DecimalValue(0.6)),
            AdvancedSettingDeclaration("tap_offset", "Tap offset (pixels)", AdvancedSettingValue.IntegerValue(8)),
        ), generalDimensions = Point(dimensions),
    )

    fun createColorConditionProof(dimensions: Point) = createPreparedProof(
        "Mixed image and color proof", "mixed-colors.py", settings = emptyList(),
        colorDimensions = Point(dimensions),
    )

    fun createTextConditionProof(dimensions: Point) = createPreparedProof(
        "Mixed image, color and text proof", "mixed-text.py", settings = emptyList(),
        textDimensions = Point(dimensions),
    )

    fun createConditionHelpersProof(dimensions: Point) = createPreparedProof(
        "Condition helpers proof", "condition-helpers.py", settings = emptyList(),
        textDimensions = Point(dimensions),
    )

    fun createTypedSettingsProof() = createPreparedProof("Typed live settings proof", "live-settings.py", listOf(
        AdvancedSettingDeclaration("battle_count", "Battle count", AdvancedSettingValue.IntegerValue(1)),
        AdvancedSettingDeclaration("settle_seconds", "Delay before tapping (seconds)", AdvancedSettingValue.DecimalValue(0.5)),
        AdvancedSettingDeclaration("proof_message", "Report message", AdvancedSettingValue.TextValue("Original")),
        AdvancedSettingDeclaration("continue_run", "Continue proof", AdvancedSettingValue.BooleanValue(false)),
    ))

    private fun createPreparedProof(
        name: String, assetName: String, settings: List<AdvancedSettingDeclaration>? = null,
        movingDimensions: Point? = null,
        generalDimensions: Point? = null,
        colorDimensions: Point? = null,
        textDimensions: Point? = null,
        localOnly: Boolean = false,
    ) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (authoring || busy || state.isApplying) return
        saving = true
        message = null
        viewModelScope.launch {
            try {
                // Even incomplete Python drafts can be saved. Preserve the author's current
                // work before selecting the independent specimen, and retain that saved
                // revision if creation of the new proof fails.
                if (state.source != current.draft.source) {
                    document = withContext(Dispatchers.IO) {
                        store.save(current.id, current.draft.copy(source = state.source), current.revision)
                    }
                    macros = withContext(Dispatchers.IO) { store.list() }
                }
                val created = withContext(Dispatchers.IO) {
                    val application = getApplication<Application>()
                    val source = application.assets.open("advanced-proofs/$assetName")
                        .bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val draft = if (localOnly) AdvancedMacroDraft(name, source, emptyList()) else sampleDraft(application)
                    val targets = textDimensions?.let { textConditionImageTargets(application, it) }
                        ?: colorDimensions?.let { colorConditionImageTargets(application, it) }
                        ?: generalDimensions?.let { generalGestureTargets(application, it) }
                        ?: movingDimensions?.let { dimensions ->
                        val pixels = (96 * application.resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
                        require(dimensions.x / 2 >= pixels && dimensions.y >= pixels) {
                            "The controlled moving proof needs room for a full target in each screen half."
                        }
                        val geometry = AdvancedImageGeometry(
                            dimensions.x, dimensions.y, AdvancedScreenRect(0, 0, pixels, pixels),
                        )
                        val ready = draft.imageTargets.first { it.id == "ready" }
                        draft.imageTargets.map { target ->
                            target.copy(geometry = if (target.id == "ready") geometry.copy(
                                searchArea = AdvancedScreenRect(0, 0, dimensions.x / 2, dimensions.y),
                            ) else geometry)
                        } + ready.copy(id = "captured", name = "Replace this with a captured crop", encodedImage = ready.encodedImage.copyOf(), geometry = geometry)
                    } ?: draft.imageTargets
                    val colors = (textDimensions ?: colorDimensions)?.let { dimensions ->
                        val area = colorScreenProofRegion(dimensions)
                        listOf(
                            AdvancedColorTarget("red", "Red color band", COLOR_SCREEN_PROOF_RED_RGB,
                                dimensions.x, dimensions.y, area, threshold = 5),
                            AdvancedColorTarget("green", "Green color band", COLOR_SCREEN_PROOF_GREEN_RGB,
                                dimensions.x, dimensions.y, area, threshold = 5),
                        )
                    } ?: draft.colorTargets
                    val texts = textDimensions?.let { dimensions ->
                        val area = textScreenProofRegion(dimensions)
                        listOf(
                            AdvancedTextTarget("start", "Start round text", TEXT_SCREEN_PROOF_READY_TEXT,
                                dimensions.x, dimensions.y, area),
                            AdvancedTextTarget("finish", "Round over text", TEXT_SCREEN_PROOF_DONE_TEXT,
                                dimensions.x, dimensions.y, area),
                        )
                    } ?: draft.textTargets
                    store.create(draft.copy(name = name, source = source, imageTargets = targets,
                        colorTargets = colors, textTargets = texts, settings = settings ?: draft.settings))
                }
                val summaries = withContext(Dispatchers.IO) { store.list() }
                showDocument(created, summaries)
                launchWithOverlay = true
                launchMovingTarget = movingDimensions != null
                launchGeneralOverlay = localOnly || generalDimensions != null || colorDimensions != null || textDimensions != null
                launchId = created.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to prepare this proof: ${error.message}"
            } finally { saving = false }
        }
    }

    /** Keep the selected saved document stable while the system file picker is open. */
    fun beginPackageExport(): Boolean = beginPackageTransfer(EXPORT)

    fun beginPackageImport(): Boolean = beginPackageTransfer(IMPORT)

    private fun beginPackageTransfer(kind: String): Boolean {
        if (busy || dirty || document == null || editor?.state?.value?.isApplying == true) return false
        savedState[TRANSFER_KIND] = kind
        savedState[TRANSFER_MACRO_ID] = document?.id
        transferring = true
        message = null
        return true
    }

    fun exportPackage(uri: Uri?) {
        if (savedState.get<String>(TRANSFER_KIND) != EXPORT) return
        val id = savedState.get<String>(TRANSFER_MACRO_ID)
        consumePackagePickerResult()
        if (uri == null) { finishPackageTransfer(); return }
        if (id == null) { finishPackageTransfer(); return }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    (resolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot open the selected file"))
                        .use { store.exportPackage(id, it) }
                }
                message = "Exported the saved macro, owned images and chosen settings."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to export this macro: ${error.message}"
            } finally { finishPackageTransfer() }
        }
    }

    fun importPackage(uri: Uri?) {
        if (savedState.get<String>(TRANSFER_KIND) != IMPORT) return
        consumePackagePickerResult()
        if (uri == null) { finishPackageTransfer(); return }
        viewModelScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    (resolver.openInputStream(uri) ?: throw IOException("Cannot open the selected file"))
                        .use { store.importPackage(it) }
                }
                val summaries = withContext(Dispatchers.IO) { store.list() }
                showDocument(imported, summaries)
                message = "Imported a new independent macro copy. The original is unchanged."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to import this macro: ${error.message}"
            } finally { finishPackageTransfer() }
        }
    }

    fun packagePickerUnavailable(error: ActivityNotFoundException) {
        message = "Unable to open the file picker: ${error.message}"
        finishPackageTransfer()
    }

    private fun finishPackageTransfer() {
        consumePackagePickerResult()
        transferring = false
        if (editor == null) load(preserveMessage = true)
    }

    private fun consumePackagePickerResult() {
        // Persist only an outstanding external result. If the process dies during file I/O,
        // the new editor must load normally rather than wait for an already consumed result.
        savedState.remove<String>(TRANSFER_KIND)
        savedState.remove<String>(TRANSFER_MACRO_ID)
    }

    private fun showDocument(loaded: AdvancedMacroDocument, summaries: List<AdvancedMacroSummary>) {
        document = loaded
        savedState[SELECTED_ID] = loaded.id
        macros = summaries
        editor?.close()
        editor = SourceEditorProofController(
            PythonSourceAnalyzer(getApplication<Application>()), viewModelScope, loaded.draft.source,
            onSourceSaved = {}, // Both entries use an explicit Save Draft transaction.
        )
    }

    fun consumeLaunch() { launchId = null }

    override fun onCleared() { editor?.close() }

    private companion object {
        const val SELECTED_ID = "saved_macro_selected_id"
        const val TRANSFER_KIND = "saved_macro_transfer_kind"
        const val TRANSFER_MACRO_ID = "saved_macro_transfer_id"
        const val EXPORT = "export"
        const val IMPORT = "import"
    }
}

private const val SAMPLE_NAME = "Saved screen proof"

private fun generalGestureTargets(application: Application, dimensions: Point): List<AdvancedImageTarget> {
    val pixels = (96 * application.resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
    require(dimensions.x >= pixels && dimensions.y >= pixels) { "The display must fit a full gesture target." }
    val geometry = AdvancedImageGeometry(dimensions.x, dimensions.y, AdvancedScreenRect(0, 0, pixels, pixels))
    return listOf("ready", "held", "done").mapIndexed { stage, id ->
        val bitmap = generalGestureProofPattern(pixels, stage)
        val bytes = try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
        AdvancedImageTarget(id, "${id.replaceFirstChar { it.uppercaseChar() }} gesture pattern", bytes, geometry = geometry)
    }
}

private fun colorConditionImageTargets(application: Application, dimensions: Point): List<AdvancedImageTarget> {
    val pixels = (96 * application.resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
    require(dimensions.x >= pixels && dimensions.y >= pixels) { "The display must fit a full color proof image target." }
    val geometry = AdvancedImageGeometry(dimensions.x, dimensions.y, AdvancedScreenRect(0, 0, pixels, pixels))
    return listOf(false, true).map { done ->
        val bitmap = colorScreenProofPattern(pixels, done)
        val bytes = try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
        AdvancedImageTarget(if (done) "done" else "ready", if (done) "Done color proof pattern" else "Ready color proof pattern",
            bytes, geometry = geometry)
    }
}

private fun textConditionImageTargets(application: Application, dimensions: Point): List<AdvancedImageTarget> {
    val pixels = (96 * application.resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
    require(dimensions.x >= pixels && dimensions.y >= pixels) { "The display must fit a full text proof image target." }
    val geometry = AdvancedImageGeometry(dimensions.x, dimensions.y, AdvancedScreenRect(0, 0, pixels, pixels))
    return listOf(false, true).map { done ->
        val bitmap = textScreenProofPattern(pixels, done)
        val bytes = try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
        AdvancedImageTarget(if (done) "done" else "ready", if (done) "Done text proof pattern" else "Ready text proof pattern",
            bytes, geometry = geometry)
    }
}

private fun sampleDraft(application: Application): AdvancedMacroDraft {
    val pixels = (96 * application.resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
    val targets = listOf(false, true).map { done ->
        val bitmap = screenProofPattern(pixels, done)
        val bytes = try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
        AdvancedImageTarget(if (done) "done" else "ready", if (done) "Done pattern" else "Ready pattern", bytes)
    }
    return AdvancedMacroDraft(
        SAMPLE_NAME, SAVED_SAMPLE_SOURCE, targets,
        settings = listOf(AdvancedSettingDeclaration("settle_seconds", "Delay before tapping (seconds)", AdvancedSettingValue.DecimalValue(2.0))),
    )
}

private val SAVED_SAMPLE_SOURCE = """
    # This exact Python draft is saved with this macro's owned image targets.
    # Edit a literal in Structure, save it, then check Python and run again.
    proof_message = "Saved macro verified"

    def screen_roundtrip():
        observed = macro.wait_for(lambda: macro.detect_image("ready"), timeout=5)
        if observed is None:
            raise RuntimeError("Ready was not detected")

        earlier_delay = macro.setting("settle_seconds")
        macro.report(f"Setting before the pause: {earlier_delay}")
        macro.report("Waiting 5 seconds; a saved setting change will affect the next read.")
        macro.sleep(5)
        later_delay = macro.setting("settle_seconds")
        macro.report(f"Setting on the later read: {later_delay}")

        with macro.execution_group("Tap saved target", entry_check=lambda: macro.detect_image("ready")) as group:
            if group.allowed:
                macro.sleep(later_delay)
                fresh = macro.detect_image("ready")
                if fresh is None:
                    raise RuntimeError("Ready disappeared before the tap")
                macro.tap(fresh["x"], fresh["y"])
            else:
                raise RuntimeError("The execution entry check no longer matched")

        done = macro.wait_for(lambda: macro.detect_image("done"), timeout=5)
        if done is None:
            raise RuntimeError("The tap did not reveal Done")
        macro.report(proof_message)

    macro.start_routine("Saved screen round trip", screen_roundtrip)
""".trimIndent() + "\n"
