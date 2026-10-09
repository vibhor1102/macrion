/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofController
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofProtocol
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme

/** Exercises source interchangeability; this layout does not define the future authoring UI. */
class SourceEditorProofActivity : ComponentActivity() {
    private val viewModel: SourceEditorProofViewModel by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val editor = viewModel.editor
            val state by editor.state.collectAsStateWithLifecycle()
            val workerState by viewModel.worker.state.collectAsStateWithLifecycle()
            var structure by rememberSaveable { mutableStateOf(false) }
            var selected by remember { mutableStateOf<LiteralSelection?>(null) }
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.source_editor_proof_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item { Text(stringResource(R.string.source_editor_proof_notice)) }
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(!structure, { structure = false }, { Text(stringResource(R.string.source_editor_proof_code)) })
                                FilterChip(structure, { structure = true }, { Text(stringResource(R.string.source_editor_proof_structure)) })
                            }
                            TextButton(onClick = { editor.setSource(SAMPLE_SOURCE) }) {
                                Text(stringResource(R.string.source_editor_proof_sample))
                            }
                        }
                        item {
                            if (state.isAnalyzing) Text(stringResource(R.string.source_editor_proof_analyzing))
                            if (state.isApplying) Text(stringResource(R.string.source_editor_proof_applying))
                            state.message?.let { Text(it) }
                            state.analysis?.diagnostics?.forEach { diagnostic ->
                                Text(listOfNotNull(diagnostic.line?.let { "Line $it" }, diagnostic.message).joinToString(": "))
                            }
                        }
                        if (!structure) {
                            item {
                                OutlinedTextField(
                                    value = state.source,
                                    onValueChange = editor::setSource,
                                    label = { Text(stringResource(R.string.source_editor_proof_source)) },
                                    modifier = Modifier.fillMaxWidth(),
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    minLines = 12,
                                )
                            }
                        } else {
                            item {
                                if (state.analysis?.valid != true) {
                                    Text(stringResource(R.string.source_editor_proof_invalid))
                                } else {
                                    SourceStructureProofEditor(
                                        state = state,
                                        editor = editor,
                                        onEditLiteral = { field ->
                                            state.analysis?.revision?.let { selected = LiteralSelection(it, field) }
                                        },
                                    )
                                }
                            }
                        }
                        item {
                            Card {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(stringResource(R.string.source_editor_proof_worker_notice))
                                    Text(stringResource(R.string.source_editor_proof_worker_status, workerState.status.name))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            enabled = !workerState.isActive,
                                            onClick = { viewModel.worker.run(PythonWorkerProofProtocol.PROGRAM_STUCK) },
                                        ) { Text(stringResource(R.string.source_editor_proof_worker_start)) }
                                        TextButton(enabled = workerState.isActive, onClick = viewModel.worker::stop) {
                                            Text(stringResource(R.string.python_worker_proof_stop))
                                        }
                                    }
                                    workerState.events.takeLast(2).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                                }
                            }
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
                                    OutlinedTextField(
                                        value = replacement,
                                        onValueChange = { replacement = it },
                                        label = { Text(stringResource(R.string.source_editor_proof_replacement)) },
                                    )
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    enabled = state.canEditStructure && state.analysis?.revision == selection.revision,
                                    onClick = {
                                        editor.applyLiteral(selection.field, replacement)
                                        selected = null
                                    },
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

@Composable
internal fun SourceStatements(
    statements: List<PythonSourceStatement>,
    canEdit: Boolean,
    onEdit: (PythonSourceLiteral) -> Unit,
    parentBlock: PythonSourceBlock? = null,
    onInsert: ((PythonSourceBlock, String?) -> Unit)? = null,
    onDelete: ((PythonSourceStatement) -> Unit)? = null,
    onEditExpression: ((PythonSourceStatement, PythonSourceExpression) -> Unit)? = null,
    onEditParameters: ((PythonSourceFunctionParameters) -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        statements.forEach { statement ->
            key(statement.id) {
                var expanded by rememberSaveable { mutableStateOf(true) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (parentBlock != null && onInsert != null) {
                        TextButton(
                            enabled = canEdit && statement.canInsertBefore,
                            onClick = { onInsert(parentBlock, statement.id) },
                        ) { Text(stringResource(R.string.source_structure_add_before)) }
                    }
                    if (onDelete != null) {
                        TextButton(enabled = canEdit && statement.canDelete, onClick = { onDelete(statement) }) {
                            Text(stringResource(R.string.source_structure_delete))
                        }
                    }
                }
                statement.deleteRejection?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                val expandable = statement.blocks.isNotEmpty() || statement.fields.isNotEmpty() ||
                    statement.expressions.isNotEmpty()
                if (expandable) {
                    val description = stringResource(
                        if (expanded) R.string.source_editor_proof_collapse else R.string.source_editor_proof_expand,
                        statement.title,
                    )
                    TextButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.semantics { contentDescription = description },
                    ) {
                        Text((if (expanded) "▾ " else "▸ ") + statement.title)
                    }
                } else {
                    SelectionContainer { Text(statement.title, style = MaterialTheme.typography.bodySmall) }
                }
                if (expanded) {
                    val guideColor = MaterialTheme.colorScheme.outlineVariant
                    Column(
                        Modifier.drawBehind { drawLine(guideColor, Offset(0f, 0f), Offset(0f, size.height), 2.dp.toPx()) }
                            .padding(start = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (onEditParameters != null) statement.functionParameters?.let { field ->
                            TextButton(enabled = canEdit, onClick = { onEditParameters(field) }) {
                                Text(stringResource(R.string.function_parameters_authoring_proof_edit))
                            }
                        }
                        if (onEditExpression != null) statement.expressions.forEach { field ->
                            TextButton(enabled = canEdit, onClick = { onEditExpression(statement, field) }) {
                                val argumentIndex = field.id.substringAfterLast("/argument/", "").toIntOrNull()
                                val keyword = field.id.substringAfterLast("/keyword/", "").takeIf(String::isNotEmpty)
                                val targetPart = field.id.substringAfterLast("/expression/target/", "")
                                Text(when {
                                    field.id.endsWith("/expression/callback") ||
                                        (statement.kind == "With" && field.id.endsWith("/expression/keyword/entry_check")) ->
                                        stringResource(R.string.condition_helper_authoring_edit_callback, field.sourceText)
                                    field.id.endsWith("/expression/predicate") || field.id.endsWith("/expression/entry_predicate") ->
                                        stringResource(R.string.condition_helper_authoring_edit_predicate, field.sourceText)
                                    field.id.endsWith("/expression/wait") -> stringResource(R.string.condition_helper_authoring_edit_wait,
                                        field.sourceText)
                                    field.id.endsWith("/expression/timeout") -> stringResource(R.string.condition_helper_authoring_edit_timeout,
                                        field.sourceText)
                                    field.id.endsWith("/expression/call") -> stringResource(R.string.method_call_authoring_proof_edit_call,
                                        field.sourceText)
                                    field.id.endsWith("/expression/receiver") -> stringResource(R.string.method_call_authoring_proof_edit_receiver,
                                        field.sourceText)
                                    argumentIndex != null -> stringResource(R.string.operation_parameter_edit_argument,
                                        argumentIndex + 1, field.sourceText)
                                    keyword != null -> stringResource(R.string.operation_parameter_edit_keyword,
                                        keyword, field.sourceText)
                                    targetPart == "collection" -> stringResource(R.string.mutable_state_authoring_proof_edit_collection,
                                        field.sourceText)
                                    targetPart == "key" -> stringResource(R.string.mutable_state_authoring_proof_edit_key,
                                        field.sourceText)
                                    else -> stringResource(R.string.control_flow_authoring_proof_expression_field, field.sourceText)
                                })
                            }
                        }
                        statement.fields.filter { literal ->
                            (onEditExpression == null || statement.expressions.none {
                                literal.span.start >= it.span.start && literal.span.end <= it.span.end
                            }) && (onEditParameters == null || statement.functionParameters?.let {
                                literal.span.start < it.span.start || literal.span.end > it.span.end
                            } != false)
                        }.forEach { field ->
                            TextButton(enabled = canEdit, onClick = { onEdit(field) }) {
                                Text("${field.kind}: ${field.sourceText}")
                            }
                        }
                        statement.blocks.forEach { block ->
                            Text(block.label, style = MaterialTheme.typography.labelMedium)
                            SourceStatements(block.statements, canEdit, onEdit, block, onInsert, onDelete, onEditExpression, onEditParameters)
                        }
                    }
                }
            }
        }
        if (parentBlock != null && onInsert != null) {
            TextButton(enabled = canEdit && parentBlock.canInsert, onClick = { onInsert(parentBlock, null) }) {
                Text(stringResource(R.string.source_structure_add_to_block, parentBlock.label))
            }
            parentBlock.insertRejection?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

internal data class LiteralSelection(val revision: String, val field: PythonSourceLiteral)

// Default ViewModel construction and its constructor are reflective in local performance builds.
@Keep
internal class SourceEditorProofViewModel(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences("source-editor-proof", Application.MODE_PRIVATE)
    val editor = SourceEditorProofController(
        service = PythonSourceAnalyzer(application),
        scope = viewModelScope,
        initialSource = preferences.getString("draft", null) ?: SAMPLE_SOURCE,
        onSourceSaved = { preferences.edit().putString("draft", it).apply() },
    )
    val worker = PythonWorkerProofController(application)

    override fun onCleared() {
        editor.close()
        worker.close()
    }
}

private val SAMPLE_SOURCE = """
    # One program, two views. Keep this comment and custom spacing.
    attempts  =  3  # Change this number in Structure, then inspect Python.
    collect_rewards = True

    def battle(ready):
        if ready:
            for number in range(attempts):
                if collect_rewards:
                    print("Collect reward", number)
                else:
                    print("Skip reward")
        else:
            print("Wait for ready")
""".trimIndent() + "\n"
