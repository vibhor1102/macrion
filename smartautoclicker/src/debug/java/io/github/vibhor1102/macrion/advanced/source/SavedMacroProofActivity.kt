/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofActivity
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofActivity
import io.github.vibhor1102.macrion.advanced.proof.screenProofPattern
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Joins the architecture proofs; this is an internal diagnostic authoring surface. */
class SavedMacroProofActivity : ComponentActivity() {
    private val viewModel: SavedMacroProofViewModel by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val editor = viewModel.editor
            var structure by rememberSaveable { mutableStateOf(true) }
            var selected by remember { mutableStateOf<LiteralSelection?>(null) }
            LaunchedEffect(viewModel.launchId) {
                viewModel.launchId?.let { id ->
                    val activity = if (viewModel.launchWithOverlay) OverlayMacroProofActivity::class.java else ScreenProofActivity::class.java
                    viewModel.consumeLaunch()
                    startActivity(Intent(this@SavedMacroProofActivity, activity)
                        .putExtra(ScreenProofActivity.EXTRA_MACRO_ID, id))
                }
            }
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.saved_macro_proof_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    if (editor == null) {
                        Column(Modifier.padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.saved_macro_proof_loading))
                            viewModel.message?.let { Text(it) }
                            if (!viewModel.loading) TextButton(onClick = viewModel::load) {
                                Text(stringResource(R.string.saved_macro_proof_retry))
                            }
                        }
                    } else {
                        val state by editor.state.collectAsStateWithLifecycle()
                        val dirty = state.source != viewModel.document?.draft?.source
                        LazyColumn(
                            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            item { Text(stringResource(R.string.saved_macro_proof_notice)) }
                            item {
                                Text(stringResource(R.string.saved_macro_proof_revision, viewModel.document?.revision ?: 0L))
                                Text(stringResource(if (dirty) R.string.saved_macro_proof_unsaved else R.string.saved_macro_proof_saved))
                                viewModel.message?.let { Text(it) }
                                state.message?.let { Text(it) }
                            }
                            item {
                                Button(
                                    onClick = { viewModel.save(runAfter = true) },
                                    enabled = !viewModel.saving && state.canEditStructure,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_open_run)) }
                                OutlinedButton(
                                    onClick = { viewModel.save(runAfter = true, overlay = true) },
                                    enabled = !viewModel.saving && state.canEditStructure,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.overlay_macro_proof_open)) }
                                OutlinedButton(
                                    onClick = { viewModel.save(runAfter = false) },
                                    enabled = dirty && !viewModel.saving && !state.isApplying,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.saved_macro_proof_save_draft)) }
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
                                else SourceStatements(state.analysis?.statements.orEmpty(), state.canEditStructure && !viewModel.saving) { field ->
                                    state.analysis?.revision?.let { selected = LiteralSelection(it, field) }
                                }
                            } else item {
                                OutlinedTextField(
                                    value = state.source, onValueChange = editor::setSource,
                                    label = { Text(stringResource(R.string.source_editor_proof_source)) },
                                    enabled = !viewModel.saving, modifier = Modifier.fillMaxWidth(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    minLines = 12,
                                )
                            }
                            item {
                                Text(stringResource(R.string.saved_macro_proof_assets), style = MaterialTheme.typography.titleSmall)
                                viewModel.document?.draft?.imageTargets?.forEach { Text(it.name) }
                                Text(stringResource(R.string.saved_macro_proof_setting_notice))
                            }
                            item {
                                TextButton(onClick = { editor.setSource(SAVED_SAMPLE_SOURCE) }, enabled = !viewModel.saving) {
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
                                            enabled = !viewModel.saving && state.canEditStructure && state.analysis?.revision == selection.revision,
                                            onClick = { editor.applyLiteral(selection.field, replacement); selected = null },
                                        ) { Text(stringResource(R.string.source_editor_proof_apply)) }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { selected = null }) { Text(stringResource(R.string.source_editor_proof_cancel)) }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Keep
internal class SavedMacroProofViewModel(application: Application) : AndroidViewModel(application) {
    private val store = AdvancedMacroStore(File(application.filesDir, "advanced-macros-alpha"))
    var editor by mutableStateOf<SourceEditorProofController?>(null)
        private set
    var document by mutableStateOf<AdvancedMacroDocument?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var launchId by mutableStateOf<String?>(null)
        private set
    var launchWithOverlay by mutableStateOf(false)
        private set

    init { load() }

    fun load() {
        if (loading || saving) return
        loading = true
        message = null
        viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    store.list().firstOrNull { it.name == SAMPLE_NAME }?.let { store.load(it.id) }
                        ?: store.create(sampleDraft(getApplication()))
                }
                document = loaded
                editor?.close()
                editor = SourceEditorProofController(
                    PythonSourceAnalyzer(getApplication<Application>()), viewModelScope, loaded.draft.source,
                    onSourceSaved = {}, // This diagnostic has an explicit Save Draft transaction.
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to load the saved macro: ${error.message}"
            } finally { loading = false }
        }
    }

    fun save(runAfter: Boolean, overlay: Boolean = false) {
        val current = document ?: return
        val state = editor?.state?.value ?: return
        if (saving || (runAfter && !state.canEditStructure)) return
        saving = true
        message = null
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    if (state.source == current.draft.source) store.load(current.id)
                    else store.save(current.id, current.draft.copy(source = state.source), current.revision)
                }
                document = saved
                message = "Saved revision ${saved.revision}."
                if (runAfter) {
                    launchWithOverlay = overlay
                    launchId = saved.id
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to save this draft: ${error.message}"
            } finally { saving = false }
        }
    }

    fun consumeLaunch() { launchId = null }

    override fun onCleared() { editor?.close() }
}

private const val SAMPLE_NAME = "Saved screen proof"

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
