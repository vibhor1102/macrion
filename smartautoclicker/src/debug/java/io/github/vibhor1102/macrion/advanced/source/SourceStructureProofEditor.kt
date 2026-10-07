/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget

/** Internal authoring proof: these controls do not define the production editor layout. */
@Composable
internal fun SourceStructureProofEditor(
    state: SourceEditorProofState,
    editor: SourceEditorProofController,
    canEdit: Boolean = state.canEditStructure,
    imageTargets: List<Pair<String, String>> = emptyList(),
    settings: List<Pair<String, String>> = emptyList(),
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
                settings = settings,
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
    IMAGES_IF(R.string.combined_condition_proof_if),
    IMAGES_GROUP(R.string.combined_condition_proof_group),
    GROUP(R.string.source_structure_proof_group),
    CANCELLATION_HANDLER(R.string.source_structure_proof_cancellation_handler),
    TAP_RESULT(R.string.source_structure_proof_tap_result),
    REPEAT(R.string.source_structure_proof_repeat),
    FUNCTION(R.string.source_structure_proof_function),
    CALL(R.string.source_structure_proof_call),
    START_ROUTINE(R.string.source_structure_proof_start_routine),
    PARALLEL(R.string.source_structure_proof_parallel),
    STOP_MACRO(R.string.source_structure_proof_stop_macro),
    ASSIGN(R.string.source_structure_proof_assign),
    VALUE_IF(R.string.source_structure_proof_value_if),
    REPORT_VALUE(R.string.source_structure_proof_report_value),
    TAP_OBSERVED(R.string.source_structure_proof_tap_observed),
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
    settings: List<Pair<String, String>>,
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
    var threshold by remember { mutableStateOf("") }
    var count by remember { mutableStateOf("2") }
    var name by remember { mutableStateOf("routine") }
    var label by remember { mutableStateOf("Parallel routine") }
    var groupLabel by remember { mutableStateOf("Screen actions") }
    var policy by remember { mutableStateOf(ProofExecutionPolicy.WAIT) }
    var resultBinding by remember { mutableStateOf(selection.block.imageResults.firstOrNull()?.binding) }
    var resultAlias by remember { mutableStateOf(selection.block.imageResults.firstOrNull()?.alias) }
    var imagesCondition by remember { mutableStateOf(defaultImagesCondition(imageTargets)) }
    var variableName by remember { mutableStateOf("observation") }
    var valueDraft by remember {
        mutableStateOf(ProofValueDraft(targetId = imageTargets.firstOrNull()?.first.orEmpty(),
            settingKey = settings.firstOrNull()?.first.orEmpty(), imagesCondition = defaultImagesCondition(imageTargets)))
    }

    val delayValue = delay.nonnegativeDouble()
    val timeoutValue = timeout.nonnegativeDouble()
    val thresholdValue = threshold.imageThresholdOverride()
    val thresholdValid = threshold.isBlank() || thresholdValue != null
    val countValue = count.toIntOrNull()?.takeIf { it >= 0 }
    val template: PythonSourceTemplate? = when (chosen) {
        ProofTemplate.REPORT -> PythonSourceTemplate.Report(text)
        ProofTemplate.DELAY -> delayValue?.let { PythonSourceTemplate.Delay(it) }
        ProofTemplate.IF -> PythonSourceTemplate.If(condition, includeElse)
        ProofTemplate.IMAGE_IF -> if (targetId.isNotBlank() && timeoutValue != null && thresholdValid) {
            PythonSourceTemplate.ImageIf(targetId, timeoutValue, includeElse, thresholdValue)
        } else null
        ProofTemplate.IMAGE_GROUP -> if (targetId.isNotBlank() && groupLabel.isNotBlank() && thresholdValid) {
            PythonSourceTemplate.ImageExecutionGroup(groupLabel, policy.value, targetId, thresholdValue)
        } else null
        ProofTemplate.IMAGES_IF -> timeoutValue?.let { seconds ->
            imagesCondition.toCondition()?.let { PythonSourceTemplate.ImagesIf(it, seconds, includeElse) }
        }
        ProofTemplate.IMAGES_GROUP -> if (groupLabel.isNotBlank()) imagesCondition.toCondition()
            ?.let { PythonSourceTemplate.ImagesExecutionGroup(groupLabel, policy.value, it) } else null
        ProofTemplate.GROUP -> groupLabel.takeIf(String::isNotBlank)
            ?.let { PythonSourceTemplate.ExecutionGroup(it, policy.value) }
        ProofTemplate.CANCELLATION_HANDLER -> PythonSourceTemplate.CancellationHandler
        ProofTemplate.TAP_RESULT -> selection.block.imageResults.firstOrNull {
            it.binding == resultBinding && it.alias == resultAlias
        }?.let { PythonSourceTemplate.TapGroupResult(it.binding, it.alias) }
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
        ProofTemplate.ASSIGN -> if (variableName.isNotBlank()) valueDraft.toValue()
            ?.let { PythonSourceTemplate.Assign(variableName, it) } else null
        ProofTemplate.VALUE_IF -> valueDraft.toValue()?.let { PythonSourceTemplate.ValueIf(it, includeElse) }
        ProofTemplate.REPORT_VALUE -> valueDraft.toValue()?.let { PythonSourceTemplate.ReportValue(it) }
        ProofTemplate.TAP_OBSERVED -> variableName.takeIf(String::isNotBlank)
            ?.let { PythonSourceTemplate.TapObservedResult(it) }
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
                        ProofThresholdField(threshold, { threshold = it })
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
                                TextButton(enabled = resultBinding != result.binding || resultAlias != result.alias, onClick = {
                                    resultBinding = result.binding
                                    resultAlias = result.alias
                                }) {
                                    val resultName = result.alias?.let { "${result.label ?: result.binding} · $it" }
                                        ?: (result.label ?: result.binding)
                                    Text(stringResource(R.string.source_structure_proof_match_label, targetName, resultName))
                                }
                            }
                        }
                    }
                    ProofTemplate.IMAGES_IF, ProofTemplate.IMAGES_GROUP -> {
                        ProofImagesConditionEditor(imagesCondition, { imagesCondition = it }, imageTargets)
                        if (chosen == ProofTemplate.IMAGES_IF) {
                            ProofField(timeout, { timeout = it }, R.string.source_structure_proof_timeout, timeoutValue == null)
                            if (timeoutValue == null) Text(stringResource(R.string.source_structure_proof_nonnegative_number))
                        } else {
                            ProofField(groupLabel, { groupLabel = it }, R.string.source_structure_proof_group_label,
                                groupLabel.isBlank())
                            Text(stringResource(R.string.combined_condition_proof_group_notice),
                                style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(R.string.source_structure_proof_nested_group_notice),
                                style = MaterialTheme.typography.bodySmall)
                            ProofExecutionPolicy.entries.forEach { option ->
                                TextButton(enabled = policy != option, onClick = { policy = option }) {
                                    Text(stringResource(option.label))
                                }
                            }
                            Text(stringResource(policy.label), style = MaterialTheme.typography.labelMedium)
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
                    ProofTemplate.ASSIGN, ProofTemplate.VALUE_IF, ProofTemplate.REPORT_VALUE -> {
                        if (chosen == ProofTemplate.ASSIGN) {
                            ProofField(variableName, { variableName = it }, R.string.source_structure_proof_variable_name,
                                variableName.isBlank())
                        }
                        ProofValueEditor(valueDraft, { valueDraft = it }, imageTargets, settings)
                    }
                    ProofTemplate.TAP_OBSERVED -> {
                        ProofField(variableName, { variableName = it }, R.string.source_structure_proof_variable_name,
                            variableName.isBlank())
                        Text(stringResource(R.string.source_structure_proof_observed_notice), style = MaterialTheme.typography.bodySmall)
                    }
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
                if (chosen in listOf(ProofTemplate.IF, ProofTemplate.IMAGE_IF, ProofTemplate.IMAGES_IF, ProofTemplate.VALUE_IF)) {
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

private enum class ProofValueKind(val label: Int) {
    BOOLEAN(R.string.source_structure_proof_value_boolean),
    INTEGER(R.string.source_structure_proof_value_integer),
    DECIMAL(R.string.source_structure_proof_value_decimal),
    TEXT(R.string.source_structure_proof_value_text),
    REFERENCE(R.string.source_structure_proof_value_reference),
    SETTING(R.string.source_structure_proof_value_setting),
    IMAGE_CHECK(R.string.source_structure_proof_value_image_check),
    IMAGE_WAIT(R.string.source_structure_proof_value_image_wait),
    IMAGES_CHECK(R.string.combined_condition_proof_check),
    IMAGES_WAIT(R.string.combined_condition_proof_wait),
}

/** Temporary form state only: the inserted ordinary Python is the saved program. */
private data class ProofValueDraft(
    val kind: ProofValueKind = ProofValueKind.IMAGE_WAIT,
    val boolean: Boolean = true,
    val integer: String = "1",
    val decimal: String = "1.0",
    val text: String = "Saved value",
    val reference: String = "observation",
    val settingKey: String = "",
    val targetId: String = "",
    val timeout: String = "5",
    val threshold: String = "",
    val imagesCondition: ProofImagesConditionDraft = defaultImagesCondition(emptyList()),
) {
    fun toValue(): PythonSourceValue? {
        val thresholdValue = threshold.imageThresholdOverride()
        if (kind in listOf(ProofValueKind.IMAGE_CHECK, ProofValueKind.IMAGE_WAIT) &&
            threshold.isNotBlank() && thresholdValue == null) return null
        return when (kind) {
            ProofValueKind.BOOLEAN -> PythonSourceValue.BooleanLiteral(boolean)
            ProofValueKind.INTEGER -> integer.toLongOrNull()?.let { PythonSourceValue.IntegerLiteral(it) }
            ProofValueKind.DECIMAL -> decimal.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { PythonSourceValue.DecimalLiteral(it) }
            ProofValueKind.TEXT -> PythonSourceValue.TextLiteral(text)
            ProofValueKind.REFERENCE -> reference.takeIf(String::isNotBlank)?.let { PythonSourceValue.Reference(it) }
            ProofValueKind.SETTING -> settingKey.takeIf(String::isNotBlank)?.let { PythonSourceValue.Setting(it) }
            ProofValueKind.IMAGE_CHECK -> targetId.takeIf(String::isNotBlank)?.let { PythonSourceValue.ImageCheck(it, thresholdValue) }
            ProofValueKind.IMAGE_WAIT -> if (targetId.isNotBlank()) timeout.nonnegativeDouble()
                ?.let { PythonSourceValue.ImageWait(targetId, it, thresholdValue) } else null
            ProofValueKind.IMAGES_CHECK -> imagesCondition.toCondition()?.let { PythonSourceValue.ImagesCheck(it) }
            ProofValueKind.IMAGES_WAIT -> timeout.nonnegativeDouble()?.let { seconds ->
                imagesCondition.toCondition()?.let { PythonSourceValue.ImagesWait(it, seconds) }
            }
        }
    }
}

@Composable
private fun ProofValueEditor(
    draft: ProofValueDraft,
    onChange: (ProofValueDraft) -> Unit,
    imageTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
) {
    Text(stringResource(R.string.source_structure_proof_value_type), style = MaterialTheme.typography.titleSmall)
    ProofValueKind.entries.chunked(2).forEach { options ->
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { option ->
                TextButton(enabled = draft.kind != option, onClick = { onChange(draft.copy(kind = option)) }) {
                    Text(stringResource(option.label))
                }
            }
        }
    }
    Text(stringResource(draft.kind.label), style = MaterialTheme.typography.labelMedium)
    when (draft.kind) {
        ProofValueKind.BOOLEAN -> ProofCheck(draft.boolean, { onChange(draft.copy(boolean = it)) },
            R.string.source_structure_proof_condition)
        ProofValueKind.INTEGER -> ProofField(draft.integer, { onChange(draft.copy(integer = it)) },
            R.string.source_structure_proof_value_integer, draft.toValue() == null)
        ProofValueKind.DECIMAL -> ProofField(draft.decimal, { onChange(draft.copy(decimal = it)) },
            R.string.source_structure_proof_value_decimal, draft.toValue() == null)
        ProofValueKind.TEXT -> ProofField(draft.text, { onChange(draft.copy(text = it)) },
            R.string.source_structure_proof_value_text)
        ProofValueKind.REFERENCE -> {
            ProofField(draft.reference, { onChange(draft.copy(reference = it)) },
                R.string.source_structure_proof_variable_name, draft.reference.isBlank())
            Text(stringResource(R.string.source_structure_proof_reference_notice), style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.SETTING -> {
            if (settings.isEmpty()) {
                ProofField(draft.settingKey, { onChange(draft.copy(settingKey = it)) },
                    R.string.source_structure_proof_setting_key, draft.settingKey.isBlank())
            } else {
                settings.forEach { (key, name) ->
                    TextButton(enabled = draft.settingKey != key, onClick = { onChange(draft.copy(settingKey = key)) }) {
                        Text(name)
                    }
                }
            }
        }
        ProofValueKind.IMAGE_CHECK, ProofValueKind.IMAGE_WAIT -> {
            if (imageTargets.isEmpty()) {
                ProofField(draft.targetId, { onChange(draft.copy(targetId = it)) },
                    R.string.source_structure_proof_target_id, draft.targetId.isBlank())
            } else {
                imageTargets.forEach { (id, name) ->
                    TextButton(enabled = draft.targetId != id, onClick = { onChange(draft.copy(targetId = id)) }) {
                        Text(name)
                    }
                }
            }
            ProofThresholdField(draft.threshold, { onChange(draft.copy(threshold = it)) })
            if (draft.kind == ProofValueKind.IMAGE_WAIT) {
                ProofField(draft.timeout, { onChange(draft.copy(timeout = it)) },
                    R.string.source_structure_proof_timeout, draft.timeout.nonnegativeDouble() == null)
            }
            Text(stringResource(if (draft.kind == ProofValueKind.IMAGE_WAIT)
                R.string.source_structure_proof_wait_value_notice else R.string.source_structure_proof_check_value_notice),
                style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.IMAGES_CHECK, ProofValueKind.IMAGES_WAIT -> {
            ProofImagesConditionEditor(draft.imagesCondition, { onChange(draft.copy(imagesCondition = it)) }, imageTargets)
            if (draft.kind == ProofValueKind.IMAGES_WAIT) {
                ProofField(draft.timeout, { onChange(draft.copy(timeout = it)) },
                    R.string.source_structure_proof_timeout, draft.timeout.nonnegativeDouble() == null)
            }
            Text(stringResource(R.string.combined_condition_proof_value_notice),
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (draft.toValue() == null) {
        Text(stringResource(R.string.source_structure_proof_value_invalid), style = MaterialTheme.typography.bodySmall)
    }
}

private enum class ProofImagesConditionKind(val label: Int) {
    IMAGE(R.string.combined_condition_proof_image),
    ALL(R.string.combined_condition_proof_all),
    ANY(R.string.combined_condition_proof_any),
    NOT(R.string.combined_condition_proof_not),
}

/** Editable form state only; the canonical source template emits a normal Python predicate. */
private data class ProofImagesConditionDraft(
    val kind: ProofImagesConditionKind = ProofImagesConditionKind.IMAGE,
    val alias: String = "image_1",
    val targetId: String = "",
    val threshold: String = "",
    val children: List<ProofImagesConditionDraft> = emptyList(),
) {
    val nodeCount: Int get() = 1 + children.sumOf { it.nodeCount }
    val depth: Int get() = 1 + (children.maxOfOrNull { it.depth } ?: 0)

    fun images(): List<ProofImagesConditionDraft> = if (kind == ProofImagesConditionKind.IMAGE) listOf(this)
        else children.flatMap { it.images() }

    fun withinBounds(): Boolean = nodeCount <= 64 && depth <= 8

    fun toCondition(): PythonSourceImageCondition? {
        if (!withinBounds()) return null
        val images = images()
        if (images.isEmpty() || images.any {
                it.alias.isBlank() || it.targetId.isBlank() ||
                    (it.threshold.isNotBlank() && it.threshold.imageThresholdOverride() == null)
            } || images.map { it.alias }.distinct().size != images.size) return null
        return toConditionNode()
    }

    private fun toConditionNode(): PythonSourceImageCondition? = when (kind) {
        ProofImagesConditionKind.IMAGE -> PythonSourceImageCondition.Image(alias, targetId, threshold.imageThresholdOverride())
        ProofImagesConditionKind.ALL, ProofImagesConditionKind.ANY -> {
            val converted = children.map { it.toConditionNode() }
            if (converted.isEmpty() || converted.any { it == null }) null
            else if (kind == ProofImagesConditionKind.ALL) PythonSourceImageCondition.All(converted.filterNotNull())
            else PythonSourceImageCondition.Any(converted.filterNotNull())
        }
        ProofImagesConditionKind.NOT -> children.singleOrNull()?.toConditionNode()?.let { PythonSourceImageCondition.Not(it) }
    }

    fun changeKind(next: ProofImagesConditionKind): ProofImagesConditionDraft = when {
        next == kind -> this
        next == ProofImagesConditionKind.IMAGE -> images().firstOrNull() ?: ProofImagesConditionDraft()
        next == ProofImagesConditionKind.NOT -> ProofImagesConditionDraft(kind = next, children = listOf(this))
        kind == ProofImagesConditionKind.ALL || kind == ProofImagesConditionKind.ANY -> copy(kind = next)
        else -> ProofImagesConditionDraft(kind = next, children = listOf(this))
    }
}

private fun defaultImagesCondition(targets: List<Pair<String, String>>): ProofImagesConditionDraft {
    val ready = targets.firstOrNull { it.first.equals("ready", true) || it.second.equals("ready", true) }
        ?: targets.firstOrNull()
    val done = targets.firstOrNull { it.first != ready?.first &&
        (it.first.equals("done", true) || it.second.equals("done", true)) }
        ?: targets.firstOrNull { it.first != ready?.first }
    val first = ProofImagesConditionDraft(alias = "ready", targetId = ready?.first.orEmpty())
    if (done == null) return first
    return ProofImagesConditionDraft(kind = ProofImagesConditionKind.ALL, children = listOf(
        first,
        ProofImagesConditionDraft(kind = ProofImagesConditionKind.NOT, children = listOf(
            ProofImagesConditionDraft(alias = "done", targetId = done.first),
        )),
    ))
}

@Composable
private fun ProofImagesConditionEditor(
    draft: ProofImagesConditionDraft,
    onChange: (ProofImagesConditionDraft) -> Unit,
    targets: List<Pair<String, String>>,
) {
    Text(stringResource(R.string.combined_condition_proof_screen_notice), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.combined_condition_proof_limits, draft.nodeCount, draft.depth),
        style = MaterialTheme.typography.bodySmall)
    val aliases = draft.images().map { it.alias }
    ProofImagesConditionNode(
        draft = draft,
        onChange = { if (it.withinBounds()) onChange(it) },
        canReplace = { it.withinBounds() },
        targets = targets,
        aliases = aliases,
        newImage = {
            var index = 1
            while ("image_$index" in aliases) index++
            ProofImagesConditionDraft(alias = "image_$index", targetId = targets.firstOrNull()?.first.orEmpty())
        },
    )
    if (draft.toCondition() == null) {
        Text(stringResource(R.string.combined_condition_proof_invalid), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProofImagesConditionNode(
    draft: ProofImagesConditionDraft,
    onChange: (ProofImagesConditionDraft) -> Unit,
    canReplace: (ProofImagesConditionDraft) -> Boolean,
    targets: List<Pair<String, String>>,
    aliases: List<String>,
    newImage: () -> ProofImagesConditionDraft,
) {
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = Modifier.fillMaxWidth().drawBehind {
            drawLine(guideColor, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1.dp.toPx())
        }.padding(start = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(draft.kind.label), style = MaterialTheme.typography.titleSmall)
        ProofImagesConditionKind.entries.chunked(2).forEach { options ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                options.forEach { option ->
                    val replacement = draft.changeKind(option)
                    TextButton(enabled = draft.kind != option && canReplace(replacement),
                        onClick = { onChange(replacement) }) {
                        Text(stringResource(option.label))
                    }
                }
            }
        }
        if (draft.kind == ProofImagesConditionKind.IMAGE) {
            ProofField(draft.alias, { onChange(draft.copy(alias = it)) }, R.string.combined_condition_proof_alias,
                draft.alias.isBlank() || aliases.count { it == draft.alias } > 1)
            if (targets.isEmpty()) {
                ProofField(draft.targetId, { onChange(draft.copy(targetId = it)) },
                    R.string.source_structure_proof_target_id, draft.targetId.isBlank())
                Text(stringResource(R.string.source_structure_proof_target_manual), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(stringResource(R.string.source_structure_proof_target), style = MaterialTheme.typography.bodySmall)
                targets.forEach { (id, name) ->
                    TextButton(enabled = draft.targetId != id, onClick = { onChange(draft.copy(targetId = id)) }) {
                        Text(name)
                    }
                }
            }
            ProofThresholdField(draft.threshold, { onChange(draft.copy(threshold = it)) })
        } else {
            draft.children.forEachIndexed { index, child ->
                fun replacing(replacement: ProofImagesConditionDraft) = draft.copy(
                    children = draft.children.mapIndexed { position, old -> if (position == index) replacement else old },
                )
                ProofImagesConditionNode(child, { onChange(replacing(it)) }, { canReplace(replacing(it)) },
                    targets, aliases, newImage)
                if (draft.kind != ProofImagesConditionKind.NOT) {
                    TextButton(enabled = draft.children.size > 1, onClick = {
                        onChange(draft.copy(children = draft.children.filterIndexed { position, _ -> position != index }))
                    }) { Text(stringResource(R.string.combined_condition_proof_remove)) }
                }
            }
            if (draft.kind != ProofImagesConditionKind.NOT) {
                val appended = draft.copy(children = draft.children + newImage())
                TextButton(enabled = canReplace(appended), onClick = { onChange(appended) }) {
                    Text(stringResource(R.string.combined_condition_proof_add))
                }
            }
        }
    }
}

@Composable
private fun ProofThresholdField(value: String, onChange: (String) -> Unit) {
    ProofField(value, onChange, R.string.source_structure_proof_threshold_override,
        value.isNotBlank() && value.imageThresholdOverride() == null)
    Text(stringResource(R.string.source_structure_proof_threshold_notice), style = MaterialTheme.typography.bodySmall)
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

private fun String.imageThresholdOverride(): Int? = trim().toIntOrNull()
    ?.takeIf { it in AdvancedImageTarget.MIN_THRESHOLD..AdvancedImageTarget.MAX_THRESHOLD }
