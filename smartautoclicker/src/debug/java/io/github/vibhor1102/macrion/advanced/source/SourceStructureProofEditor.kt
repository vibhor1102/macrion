/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R

/** Internal authoring proof: these controls do not define the production editor layout. */
@Composable
internal fun SourceStructureProofEditor(
    state: SourceEditorProofState,
    editor: SourceEditorProofController,
    canEdit: Boolean = state.canEditStructure,
    imageTargets: List<Pair<String, String>> = emptyList(),
    onEditLiteral: (PythonSourceLiteral) -> Unit,
) {
    var insertion by remember { mutableStateOf<InsertSelection?>(null) }
    var deletion by remember { mutableStateOf<DeleteSelection?>(null) }
    val analysis = state.analysis
    val canChange = canEdit && state.canEditStructure

    if (analysis?.valid != true) {
        Text(stringResource(R.string.source_editor_proof_invalid))
    } else {
        SourceStatements(
            statements = analysis.statements,
            canEdit = canChange,
            onEdit = onEditLiteral,
            parentBlock = analysis.rootBlock,
            onInsert = { block, beforeId ->
                insertion = InsertSelection(analysis.revision, block, beforeId)
            },
            onDelete = { statement -> deletion = DeleteSelection(analysis.revision, statement) },
        )
    }

    insertion?.let { selection ->
        key(selection) {
            InsertDialog(
                selection = selection,
                imageTargets = imageTargets,
                canApply = canChange && analysis?.revision == selection.revision,
                onDismiss = { insertion = null },
                onApply = { template ->
                    if (canChange && analysis?.revision == selection.revision) {
                        editor.insertStatement(selection.block, template, selection.beforeStatementId)
                        insertion = null
                    }
                },
            )
        }
    }
    deletion?.let { selection ->
        val canApply = canChange && analysis?.revision == selection.revision
        AlertDialog(
            onDismissRequest = { deletion = null },
            title = { Text(stringResource(R.string.source_structure_proof_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(selection.statement.title)
                    Text(stringResource(R.string.source_structure_proof_delete_notice))
                    if (!canApply) Text(stringResource(R.string.source_structure_proof_stale))
                }
            },
            confirmButton = {
                TextButton(
                    enabled = canApply,
                    onClick = {
                        if (canChange && analysis?.revision == selection.revision) {
                            editor.deleteStatement(selection.statement)
                            deletion = null
                        }
                    },
                ) { Text(stringResource(R.string.source_structure_proof_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deletion = null }) {
                    Text(stringResource(R.string.source_editor_proof_cancel))
                }
            },
        )
    }
}

private data class InsertSelection(
    val revision: String,
    val block: PythonSourceBlock,
    val beforeStatementId: String?,
)

private data class DeleteSelection(val revision: String, val statement: PythonSourceStatement)

private enum class ProofTemplate(val label: Int) {
    REPORT(R.string.source_structure_proof_report),
    DELAY(R.string.source_structure_proof_delay),
    IF(R.string.source_structure_proof_if),
    IMAGE_IF(R.string.source_structure_proof_image_if),
    IMAGE_GROUP(R.string.source_structure_proof_image_group),
    GROUP(R.string.source_structure_proof_group),
    CANCELLATION_HANDLER(R.string.source_structure_proof_cancellation_handler),
    TAP_RESULT(R.string.source_structure_proof_tap_result),
    REPEAT(R.string.source_structure_proof_repeat),
    FUNCTION(R.string.source_structure_proof_function),
    CALL(R.string.source_structure_proof_call),
    START_ROUTINE(R.string.source_structure_proof_start_routine),
    PARALLEL(R.string.source_structure_proof_parallel),
    STOP_MACRO(R.string.source_structure_proof_stop_macro),
}

private enum class ProofExecutionPolicy(val value: String, val label: Int) {
    WAIT("wait", R.string.source_structure_proof_policy_wait),
    CANCEL("cancel", R.string.source_structure_proof_policy_cancel),
    CONCURRENT("concurrent", R.string.source_structure_proof_policy_concurrent),
}

@Composable
private fun InsertDialog(
    selection: InsertSelection,
    imageTargets: List<Pair<String, String>>,
    canApply: Boolean,
    onDismiss: () -> Unit,
    onApply: (PythonSourceTemplate) -> Unit,
) {
    var chosen by remember { mutableStateOf(ProofTemplate.REPORT) }
    var text by remember { mutableStateOf("Visual authoring verified") }
    var delay by remember { mutableStateOf("1") }
    var condition by remember { mutableStateOf(true) }
    var includeElse by remember { mutableStateOf(true) }
    var targetId by remember { mutableStateOf(imageTargets.firstOrNull()?.first.orEmpty()) }
    var timeout by remember { mutableStateOf("5") }
    var count by remember { mutableStateOf("2") }
    var name by remember { mutableStateOf("routine") }
    var label by remember { mutableStateOf("Parallel routine") }
    var groupLabel by remember { mutableStateOf("Screen actions") }
    var policy by remember { mutableStateOf(ProofExecutionPolicy.WAIT) }
    var resultBinding by remember { mutableStateOf(selection.block.imageResults.firstOrNull()?.binding) }

    val delayValue = delay.nonnegativeDouble()
    val timeoutValue = timeout.nonnegativeDouble()
    val countValue = count.toIntOrNull()?.takeIf { it >= 0 }
    val template: PythonSourceTemplate? = when (chosen) {
        ProofTemplate.REPORT -> PythonSourceTemplate.Report(text)
        ProofTemplate.DELAY -> delayValue?.let { PythonSourceTemplate.Delay(it) }
        ProofTemplate.IF -> PythonSourceTemplate.If(condition, includeElse)
        ProofTemplate.IMAGE_IF -> if (targetId.isNotBlank() && timeoutValue != null) {
            PythonSourceTemplate.ImageIf(targetId, timeoutValue, includeElse)
        } else null
        ProofTemplate.IMAGE_GROUP -> if (targetId.isNotBlank() && groupLabel.isNotBlank()) {
            PythonSourceTemplate.ImageExecutionGroup(groupLabel, policy.value, targetId)
        } else null
        ProofTemplate.GROUP -> groupLabel.takeIf(String::isNotBlank)
            ?.let { PythonSourceTemplate.ExecutionGroup(it, policy.value) }
        ProofTemplate.CANCELLATION_HANDLER -> PythonSourceTemplate.CancellationHandler
        ProofTemplate.TAP_RESULT -> selection.block.imageResults.firstOrNull { it.binding == resultBinding }
            ?.let { PythonSourceTemplate.TapGroupResult(it.binding) }
        ProofTemplate.REPEAT -> countValue?.let { PythonSourceTemplate.Repeat(it) }
        ProofTemplate.FUNCTION -> name.takeIf(String::isNotBlank)?.let { PythonSourceTemplate.Function(it) }
        ProofTemplate.CALL -> name.takeIf(String::isNotBlank)?.let { PythonSourceTemplate.Call(it) }
        ProofTemplate.START_ROUTINE -> if (name.isNotBlank() && label.isNotBlank()) {
            PythonSourceTemplate.StartRoutine(name, label)
        } else null
        ProofTemplate.PARALLEL -> if (name.isNotBlank() && label.isNotBlank()) {
            PythonSourceTemplate.Parallel(name, label)
        } else null
        ProofTemplate.STOP_MACRO -> PythonSourceTemplate.StopMacro
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.source_structure_proof_insert_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.source_structure_proof_destination, selection.block.label))
                Text(stringResource(R.string.source_structure_proof_template_notice), style = MaterialTheme.typography.bodySmall)
                ProofTemplate.entries.chunked(2).forEach { options ->
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        options.forEach { option ->
                            TextButton(enabled = chosen != option, onClick = { chosen = option }) {
                                Text(stringResource(option.label))
                            }
                        }
                    }
                }
                Text(stringResource(chosen.label), style = MaterialTheme.typography.titleSmall)
                when (chosen) {
                    ProofTemplate.REPORT -> ProofField(
                        text, { text = it }, R.string.source_structure_proof_text,
                    )
                    ProofTemplate.DELAY -> {
                        ProofField(delay, { delay = it }, R.string.source_structure_proof_seconds, delayValue == null)
                        if (delayValue == null) Text(stringResource(R.string.source_structure_proof_nonnegative_number))
                    }
                    ProofTemplate.IF -> ProofCheck(
                        condition, { condition = it }, R.string.source_structure_proof_condition,
                    )
                    ProofTemplate.IMAGE_IF, ProofTemplate.IMAGE_GROUP -> {
                        if (imageTargets.isEmpty()) {
                            ProofField(targetId, { targetId = it }, R.string.source_structure_proof_target_id, targetId.isBlank())
                            Text(stringResource(R.string.source_structure_proof_target_manual), style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text(stringResource(R.string.source_structure_proof_target))
                            imageTargets.forEach { (id, targetName) ->
                                TextButton(enabled = id != targetId, onClick = { targetId = id }) {
                                    Text(targetName)
                                }
                            }
                        }
                        if (chosen == ProofTemplate.IMAGE_IF) {
                            ProofField(timeout, { timeout = it }, R.string.source_structure_proof_timeout, timeoutValue == null)
                            if (timeoutValue == null) Text(stringResource(R.string.source_structure_proof_nonnegative_number))
                        } else {
                            ProofField(groupLabel, { groupLabel = it }, R.string.source_structure_proof_group_label, groupLabel.isBlank())
                            Text(stringResource(R.string.source_structure_proof_group_notice), style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.source_structure_proof_nested_group_notice), style = MaterialTheme.typography.bodySmall)
                            ProofExecutionPolicy.entries.forEach { option ->
                                TextButton(enabled = policy != option, onClick = { policy = option }) {
                                    Text(stringResource(option.label))
                                }
                            }
                            Text(stringResource(policy.label), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    ProofTemplate.TAP_RESULT -> {
                        Text(stringResource(R.string.source_structure_proof_tap_notice), style = MaterialTheme.typography.bodySmall)
                        if (selection.block.imageResults.isEmpty()) {
                            Text(stringResource(R.string.source_structure_proof_no_group_result))
                        } else {
                            selection.block.imageResults.forEach { result ->
                                val targetName = imageTargets.firstOrNull { it.first == result.targetId }?.second ?: result.targetId
                                TextButton(enabled = resultBinding != result.binding, onClick = { resultBinding = result.binding }) {
                                    Text(stringResource(R.string.source_structure_proof_match_label, targetName, result.label ?: result.binding))
                                }
                            }
                        }
                    }
                    ProofTemplate.GROUP -> {
                        ProofField(groupLabel, { groupLabel = it }, R.string.source_structure_proof_group_label, groupLabel.isBlank())
                        Text(stringResource(R.string.source_structure_proof_plain_group_notice), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.source_structure_proof_nested_group_notice), style = MaterialTheme.typography.bodySmall)
                        ProofExecutionPolicy.entries.forEach { option ->
                            TextButton(enabled = policy != option, onClick = { policy = option }) {
                                Text(stringResource(option.label))
                            }
                        }
                        Text(stringResource(policy.label), style = MaterialTheme.typography.labelMedium)
                    }
                    ProofTemplate.CANCELLATION_HANDLER -> Text(
                        stringResource(R.string.source_structure_proof_cancellation_notice),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ProofTemplate.STOP_MACRO -> Text(
                        stringResource(R.string.source_structure_proof_stop_notice),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ProofTemplate.REPEAT -> {
                        ProofField(count, { count = it }, R.string.source_structure_proof_count, countValue == null)
                        if (countValue == null) Text(stringResource(R.string.source_structure_proof_nonnegative_count))
                    }
                    ProofTemplate.FUNCTION, ProofTemplate.CALL, ProofTemplate.START_ROUTINE, ProofTemplate.PARALLEL -> {
                        ProofField(name, { name = it }, R.string.source_structure_proof_function_name, name.isBlank())
                        if (chosen == ProofTemplate.START_ROUTINE || chosen == ProofTemplate.PARALLEL) {
                            ProofField(label, { label = it }, R.string.source_structure_proof_routine_label, label.isBlank())
                        }
                        if (chosen == ProofTemplate.PARALLEL) {
                            Text(stringResource(R.string.source_structure_proof_parallel_notice), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (chosen == ProofTemplate.IF || chosen == ProofTemplate.IMAGE_IF) {
                    ProofCheck(includeElse, { includeElse = it }, R.string.source_structure_proof_include_else)
                }
                if (!canApply) Text(stringResource(R.string.source_structure_proof_stale))
            }
        },
        confirmButton = {
            TextButton(enabled = canApply && template != null, onClick = { template?.let(onApply) }) {
                Text(stringResource(R.string.source_editor_proof_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.source_editor_proof_cancel)) }
        },
    )
}

@Composable
private fun ProofField(value: String, onValueChange: (String) -> Unit, label: Int, isError: Boolean = false) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(label)) },
        modifier = Modifier.fillMaxWidth(),
        isError = isError,
    )
}

@Composable
private fun ProofCheck(value: Boolean, onValueChange: (Boolean) -> Unit, label: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = value, onCheckedChange = onValueChange)
        Text(stringResource(label))
    }
}

private fun String.nonnegativeDouble(): Double? = toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
