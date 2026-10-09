/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Dialog
import android.graphics.Point
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.source.AdvancedOverlayEditorSession
import io.github.vibhor1102.macrion.advanced.source.ColorTargetProofDialog
import io.github.vibhor1102.macrion.advanced.source.ImageTargetProofDialog
import io.github.vibhor1102.macrion.advanced.source.LocalProofEditorInlineDialogs
import io.github.vibhor1102.macrion.advanced.source.LocalProofEditorDismissHandler
import io.github.vibhor1102.macrion.advanced.source.LocalProofEditorMaximumHeight
import io.github.vibhor1102.macrion.advanced.source.ProofEditorDialog
import io.github.vibhor1102.macrion.advanced.source.PythonSourceLiteral
import io.github.vibhor1102.macrion.advanced.source.SettingDeclarationProofDialog
import io.github.vibhor1102.macrion.advanced.source.SourceEditorProofController
import io.github.vibhor1102.macrion.advanced.source.SourceEditorProofState
import io.github.vibhor1102.macrion.advanced.source.SourceStructureProofEditor
import io.github.vibhor1102.macrion.advanced.source.TextTargetProofDialog
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Reuses the temporary two-editor authoring surface inside one native overlay window. */
internal class AdvancedOverlayEditorDialog(
    private val session: AdvancedOverlayEditorSession,
    private val onRequestDismiss: () -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {
    private var structure by mutableStateOf(true)
    private var declarations by mutableStateOf(false)
    private var selection by mutableStateOf<EditorSelection?>(null)
    private var exitConfirmation by mutableStateOf<ExitConfirmation?>(null)
    private var inlineDismiss: (() -> Unit)? = null
    private var inlineFormOpen by mutableStateOf(false)

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            MacrionTheme {
                val registerInlineDismiss = remember {
                    { dismiss: (() -> Unit)? ->
                        inlineDismiss = dismiss
                        inlineFormOpen = dismiss != null
                    }
                }
                CompositionLocalProvider(
                    LocalProofEditorInlineDialogs provides true,
                    LocalProofEditorDismissHandler provides registerInlineDismiss,
                ) { EditorContent() }
            }
        }
    }

    override fun onDialogCreated(dialog: Dialog) {
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        }
    }

    override fun back() {
        if (!canLeave()) return
        inlineDismiss?.let { it(); return }
        if (exitConfirmation != null) { exitConfirmation = null; return }
        if (selection != null) { selection = null; session.clearMessage(); return }
        requestDone()
    }

    private fun canLeave(): Boolean {
        val state = session.state.value
        return !state.busy && state.sourceState?.isApplying != true
    }

    private fun requestDone() {
        if (!canLeave()) return
        if (session.dirty) exitConfirmation = ExitConfirmation.DISCARD_AND_CLOSE
        else onRequestDismiss()
    }

    @Composable
    private fun EditorContent() {
        val current by session.state.collectAsStateWithLifecycle()
        val source = current.sourceState
        val editor = current.editor
        val document = current.document
        val busy = current.busy || source?.isApplying == true
        val density = LocalDensity.current
        val config = LocalConfiguration.current
        val topInset = WindowInsets.systemBars.getTop(density)
        val bottomInset = maxOf(WindowInsets.systemBars.getBottom(density), WindowInsets.ime.getBottom(density))
        val availableHeight = with(density) {
            (config.screenHeightDp.dp.toPx() - topInset - bottomInset).coerceAtLeast(1f).toDp()
        }
        val panelHeight = minOf(560.dp, availableHeight * 0.75f)
        Surface(
            modifier = Modifier.fillMaxWidth().height(panelHeight),
            shape = OverlayDialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(document?.draft?.name ?: stringResource(R.string.advanced_overlay_editor_title),
                    style = MaterialTheme.typography.titleLarge)
                if (current.loading || current.saving || source?.isApplying == true) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                BoxWithConstraints(Modifier.weight(1f)) {
                    CompositionLocalProvider(LocalProofEditorMaximumHeight provides maxHeight) {
                        when {
                            exitConfirmation != null -> ExitForm(exitConfirmation!!, busy)
                            selection != null && source != null && editor != null && document != null ->
                                SelectedForm(selection!!, source, editor, current.error, busy)
                            source != null && editor != null && document != null ->
                                MainPane(source, editor, document, busy, current.message, current.error, current.revisionConflict)
                            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.saved_macro_proof_loading))
                                current.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                if (!current.loading) TextButton(onClick = session::reloadDiscardingDraft, enabled = !busy) {
                                    Text(stringResource(R.string.saved_macro_proof_retry))
                                }
                            }
                        }
                    }
                }
                // Focused forms own their Save/Apply/Cancel controls in this same window.
                if (selection == null && exitConfirmation == null && !inlineFormOpen) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { session.save() }, enabled = !busy && session.dirty) {
                            Text(stringResource(R.string.saved_macro_proof_save_draft))
                        }
                        TextButton(onClick = ::requestDone, enabled = !busy) {
                            Text(stringResource(R.string.advanced_overlay_editor_done))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun MainPane(
        source: SourceEditorProofState,
        editor: SourceEditorProofController,
        document: AdvancedMacroDocument,
        busy: Boolean,
        message: String?,
        error: String?,
        revisionConflict: Boolean,
    ) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { structure = true; declarations = false }, enabled = !busy && (!structure || declarations)) {
                        Text(stringResource(R.string.source_editor_proof_structure))
                    }
                    TextButton(onClick = { structure = false; declarations = false }, enabled = !busy && (structure || declarations)) {
                        Text(stringResource(R.string.source_editor_proof_code))
                    }
                    TextButton(onClick = { declarations = true }, enabled = !busy && !declarations) {
                        Text(stringResource(R.string.advanced_overlay_editor_targets_settings))
                    }
                }
                Text(stringResource(if (session.dirty) R.string.saved_macro_proof_unsaved else R.string.saved_macro_proof_saved),
                    style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.advanced_overlay_editor_next_play), style = MaterialTheme.typography.bodySmall)
                message?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                source.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (revisionConflict) TextButton(onClick = {
                    exitConfirmation = ExitConfirmation.RELOAD
                }, enabled = !busy) { Text(stringResource(R.string.advanced_overlay_editor_reload)) }
            }
            if (declarations) {
                item { MetadataPane(document, busy) }
            } else {
                item {
                    if (source.isAnalyzing) Text(stringResource(R.string.source_editor_proof_analyzing))
                    source.analysis?.diagnostics?.forEach { diagnostic ->
                        Text(listOfNotNull(diagnostic.line?.let { "Line $it" }, diagnostic.message).joinToString(": "),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                if (structure) item {
                    SourceStructureProofEditor(
                        state = source,
                        editor = editor,
                        canEdit = !busy && source.canEditStructure,
                        imageTargets = document.draft.imageTargets.map { it.id to it.name },
                        colorTargets = document.draft.colorTargets.map { it.id to it.name },
                        textTargets = document.draft.textTargets.map { it.id to it.name },
                        settings = document.draft.settings.map { it.key to it.name },
                        onEditLiteral = { literal ->
                            source.analysis?.revision?.let { revision -> selection = EditorSelection.Literal(revision, literal) }
                        },
                    )
                } else item {
                    OutlinedTextField(
                        value = source.source,
                        onValueChange = editor::setSource,
                        label = { Text(stringResource(R.string.source_editor_proof_source)) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        minLines = 6,
                    )
                }
            }
        }
    }

    @Composable
    private fun MetadataPane(document: AdvancedMacroDocument, busy: Boolean) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.saved_macro_proof_declarations), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = { openSelection(EditorSelection.Setting(document.revision, null)) }, enabled = !busy) {
                Text(stringResource(R.string.saved_macro_proof_add_setting))
            }
            document.draft.settings.forEach { declaration ->
                TextButton(onClick = { openSelection(EditorSelection.Setting(document.revision, declaration)) }, enabled = !busy) {
                    Text(declaration.name)
                }
            }
            if (document.draft.settings.isEmpty()) Text(stringResource(R.string.overlay_macro_proof_no_settings))
            Text(stringResource(R.string.saved_macro_proof_assets), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.advanced_overlay_editor_capture_notice), style = MaterialTheme.typography.bodySmall)
            document.draft.imageTargets.forEach { target ->
                TextButton(onClick = { openSelection(EditorSelection.Image(document.revision, target)) }, enabled = !busy) {
                    Text(target.name)
                }
            }
            document.draft.colorTargets.forEach { target ->
                TextButton(onClick = { openSelection(EditorSelection.Color(document.revision, target)) }, enabled = !busy) {
                    Text(target.name)
                }
            }
            TextButton(onClick = { openSelection(EditorSelection.Text(document.revision, null, displayDimensions())) }, enabled = !busy) {
                Text(stringResource(R.string.text_saved_proof_add))
            }
            document.draft.textTargets.forEach { target ->
                TextButton(onClick = {
                    openSelection(EditorSelection.Text(document.revision, target, Point(target.frameWidth, target.frameHeight)))
                }, enabled = !busy) { Text(target.name) }
            }
        }
    }

    private fun displayDimensions(): Point = displayConfigManager.displayConfig.sizePx.let { Point(it.x, it.y) }

    private fun openSelection(next: EditorSelection) {
        session.clearMessage()
        selection = next
    }

    @Composable
    private fun SelectedForm(
        selected: EditorSelection,
        source: SourceEditorProofState,
        editor: SourceEditorProofController,
        error: String?,
        busy: Boolean,
    ) {
        key(selected) {
            val dismiss = { if (!busy) { selection = null; session.clearMessage() } }
            when (selected) {
                is EditorSelection.Literal -> {
                    var replacement by remember { mutableStateOf(selected.field.sourceText) }
                    ProofEditorDialog(
                        onDismissRequest = dismiss,
                        title = { Text(stringResource(R.string.source_editor_proof_edit)) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.source_editor_proof_literal_hint))
                                OutlinedTextField(replacement, { replacement = it }, enabled = !busy,
                                    label = { Text(stringResource(R.string.source_editor_proof_replacement)) })
                            }
                        },
                        confirmButton = {
                            TextButton(enabled = !busy && source.canEditStructure && source.analysis?.revision == selected.revision,
                                onClick = { editor.applyLiteral(selected.field, replacement); selection = null }) {
                                Text(stringResource(R.string.source_editor_proof_apply))
                            }
                        },
                        dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text(stringResource(R.string.source_editor_proof_cancel)) } },
                    )
                }
                is EditorSelection.Setting -> SettingDeclarationProofDialog(
                    declaration = selected.declaration,
                    busy = busy,
                    error = error,
                    onSave = { key, name, type, defaultText ->
                        session.updateSetting(selected.revision, selected.declaration?.key, key, name, type, defaultText) { selection = null }
                    },
                    onRemove = { selected.declaration?.let {
                        session.removeSetting(selected.revision, it.key) { selection = null }
                    } },
                    onDismiss = dismiss,
                )
                is EditorSelection.Image -> ImageTargetProofDialog(
                    target = selected.target, busy = busy, error = error,
                    onSave = { name, threshold, geometry ->
                        session.updateImageTarget(selected.revision, selected.target.id, name, threshold, geometry) { selection = null }
                    }, onDismiss = dismiss,
                )
                is EditorSelection.Color -> ColorTargetProofDialog(
                    target = selected.target, busy = busy, error = error,
                    onSave = { replacement ->
                        session.updateColorTarget(selected.revision, selected.target.id, replacement) { selection = null }
                    }, onDismiss = dismiss,
                )
                is EditorSelection.Text -> TextTargetProofDialog(
                    target = selected.target, dimensions = selected.dimensions, busy = busy, error = error,
                    onSave = { replacement ->
                        session.putTextTarget(selected.revision, selected.target?.id, replacement) { selection = null }
                    }, onDismiss = dismiss,
                )
            }
        }
    }

    @Composable
    private fun ExitForm(confirmation: ExitConfirmation, busy: Boolean) {
        ProofEditorDialog(
            onDismissRequest = { if (!busy) exitConfirmation = null },
            title = { Text(stringResource(if (confirmation == ExitConfirmation.RELOAD)
                R.string.advanced_overlay_editor_reload_title else R.string.advanced_overlay_editor_discard_title)) },
            text = { Text(stringResource(if (confirmation == ExitConfirmation.RELOAD)
                R.string.advanced_overlay_editor_reload_message else R.string.advanced_overlay_editor_discard_message)) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    exitConfirmation = null
                    if (confirmation == ExitConfirmation.RELOAD) session.reloadDiscardingDraft()
                    else onRequestDismiss()
                }) { Text(stringResource(if (confirmation == ExitConfirmation.RELOAD)
                    R.string.advanced_overlay_editor_reload else R.string.advanced_overlay_editor_discard)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { exitConfirmation = null }) {
                    Text(stringResource(R.string.advanced_overlay_editor_keep_editing))
                }
            },
        )
    }

    private enum class ExitConfirmation { DISCARD_AND_CLOSE, RELOAD }
    private sealed interface EditorSelection {
        data class Literal(val revision: String, val field: PythonSourceLiteral) : EditorSelection
        data class Setting(val revision: Long, val declaration: AdvancedSettingDeclaration?) : EditorSelection
        data class Image(val revision: Long, val target: AdvancedImageTarget) : EditorSelection
        data class Color(val revision: Long, val target: AdvancedColorTarget) : EditorSelection
        data class Text(val revision: Long, val target: AdvancedTextTarget?, val dimensions: Point) : EditorSelection
    }
}
