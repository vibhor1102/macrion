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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import java.text.Normalizer

/** Internal authoring proof: these controls do not define the production editor layout. */
@Composable
internal fun SourceStructureProofEditor(
    state: SourceEditorProofState,
    editor: SourceEditorProofController,
    canEdit: Boolean = state.canEditStructure,
    imageTargets: List<Pair<String, String>> = emptyList(),
    colorTargets: List<Pair<String, String>> = emptyList(),
    textTargets: List<Pair<String, String>> = emptyList(),
    settings: List<Pair<String, String>> = emptyList(),
    onEditLiteral: (PythonSourceLiteral) -> Unit,
) {
    var insertion by remember { mutableStateOf<InsertSelection?>(null) }
    var deletion by remember { mutableStateOf<DeleteSelection?>(null) }
    var expression by remember { mutableStateOf<ExpressionSelection?>(null) }
    var parameters by remember { mutableStateOf<ParameterSelection?>(null) }
    val analysis = state.analysis
    val canChange = canEdit && state.canEditStructure
    val showingInlineForm = LocalProofEditorInlineDialogs.current &&
        (insertion != null || deletion != null || expression != null || parameters != null)

    if (!showingInlineForm) {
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
                onEditExpression = { statement, field ->
                    expression = ExpressionSelection(analysis.revision, statement.kind, field)
                },
                onEditParameters = { field -> parameters = ParameterSelection(analysis.revision, field) },
            )
        }
    }

    expression?.let { selection ->
        key(selection) {
            ExpressionDialog(
                selection, imageTargets, colorTargets, textTargets, settings,
                canApply = canChange && analysis?.revision == selection.revision,
                onDismiss = { expression = null },
                onApply = { value ->
                    if (canChange && analysis?.revision == selection.revision) {
                        editor.replaceExpression(selection.field, value)
                        expression = null
                    }
                },
            )
        }
    }

    parameters?.let { selection ->
        key(selection) {
            ParametersDialog(
                selection, imageTargets, colorTargets, textTargets, settings,
                canApply = canChange && analysis?.revision == selection.revision,
                onDismiss = { parameters = null },
                onApply = { values ->
                    if (canChange && analysis?.revision == selection.revision) {
                        editor.replaceParameters(selection.field, values)
                        parameters = null
                    }
                },
            )
        }
    }

    insertion?.let { selection ->
        key(selection) {
            InsertDialog(
                selection = selection,
                imageTargets = imageTargets,
                colorTargets = colorTargets,
                textTargets = textTargets,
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
        ProofEditorDialog(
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

private data class ExpressionSelection(val revision: String, val statementKind: String, val field: PythonSourceExpression)

private data class ParameterSelection(val revision: String, val field: PythonSourceFunctionParameters)

/** Only recognized fresh entries in this source suite are offered by nested value forms. */
private val LocalProofEntryResults = staticCompositionLocalOf<List<PythonSourceEntryResult>> { emptyList() }

@Composable
private fun ProofScopedValueDialog(
    entryResults: List<PythonSourceEntryResult>,
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalProofEntryResults provides entryResults) {
        ProofEditorDialog(onDismissRequest, title, text, confirmButton, dismissButton)
    }
}

@Composable
private fun ExpressionDialog(
    selection: ExpressionSelection,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    canApply: Boolean,
    onDismiss: () -> Unit,
    onApply: (PythonSourceValue) -> Unit,
) {
    var draft by remember { mutableStateOf(selection.field.value.toProofDraft()) }
    val fieldPath = selection.field.id.substringAfter("/expression/", "")
    val capturedCallback = fieldPath == "callback" ||
        (selection.statementKind == "With" && fieldPath == "keyword/entry_check")
    val allowedKinds = when (fieldPath) {
        "keyword/entry_check", "callback" -> if (capturedCallback) setOf(ProofValueKind.REFERENCE) else null
        "entry_predicate", "predicate" -> setOf(ProofValueKind.IMAGE_CHECK, ProofValueKind.COLOR_CHECK,
            ProofValueKind.TEXT_CHECK, ProofValueKind.IMAGES_CHECK, ProofValueKind.FUNCTION_CALL)
        "wait" -> setOf(ProofValueKind.IMAGE_WAIT, ProofValueKind.COLOR_WAIT, ProofValueKind.TEXT_WAIT,
            ProofValueKind.IMAGES_WAIT, ProofValueKind.HELPER_WAIT, ProofValueKind.HELPER_CALL_WAIT)
        else -> null
    }
    val value = draft.toValue(selection.field.entryResults)?.takeIf { allowedKinds == null || draft.kind in allowedKinds }
    ProofScopedValueDialog(
        entryResults = selection.field.entryResults,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.control_flow_authoring_proof_edit_expression)) },
        text = {
            Column(Modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val argumentIndex = selection.field.id.substringAfterLast("/argument/", "").toIntOrNull()
                val keyword = selection.field.id.substringAfterLast("/keyword/", "")
                val targetPart = selection.field.id.substringAfterLast("/expression/target/", "")
                if (argumentIndex != null) Text(stringResource(R.string.operation_value_authoring_proof_argument, argumentIndex + 1),
                    style = MaterialTheme.typography.titleSmall)
                else if (keyword.isNotEmpty()) Text(stringResource(R.string.operation_value_authoring_proof_keyword, keyword),
                    style = MaterialTheme.typography.titleSmall)
                else if (targetPart == "collection" || targetPart == "key") Text(stringResource(
                    if (targetPart == "collection") R.string.mutable_state_authoring_proof_collection
                    else R.string.mutable_state_authoring_proof_key), style = MaterialTheme.typography.titleSmall)
                Text(selection.field.sourceText, style = MaterialTheme.typography.bodySmall)
                if (capturedCallback) {
                    Text(stringResource(R.string.condition_helper_authoring_callback_notice), style = MaterialTheme.typography.bodySmall)
                }
                ProofValueEditor(draft, { draft = it }, imageTargets, colorTargets, textTargets, settings, allowedKinds = allowedKinds)
                if (!canApply) Text(stringResource(R.string.source_structure_proof_stale))
            }
        },
        confirmButton = {
            TextButton(enabled = canApply && value != null, onClick = { value?.let(onApply) }) {
                Text(stringResource(R.string.source_editor_proof_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.source_editor_proof_cancel)) }
        },
    )
}

@Composable
private fun ParametersDialog(
    selection: ParameterSelection,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    canApply: Boolean,
    onDismiss: () -> Unit,
    onApply: (List<PythonSourceParameter>) -> Unit,
) {
    var draft by remember { mutableStateOf(selection.field.parameters.map { parameter ->
        ProofParameterDraft(parameter.name, parameter.defaultValue != null,
            parameter.defaultValue?.toProofDraft() ?: ProofValueDraft(kind = ProofValueKind.NONE))
    }) }
    val values = draft.toParameters(selection.field.entryResults)
    ProofScopedValueDialog(
        entryResults = selection.field.entryResults,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.function_parameters_authoring_proof_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(selection.field.sourceText, style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.function_parameters_authoring_proof_signature_notice),
                    style = MaterialTheme.typography.bodySmall)
                ProofParametersEditor(draft, { draft = it }, imageTargets, colorTargets, textTargets, settings)
                if (!canApply) Text(stringResource(R.string.source_structure_proof_stale))
            }
        },
        confirmButton = {
            TextButton(enabled = canApply && values != null, onClick = { values?.let(onApply) }) {
                Text(stringResource(R.string.source_editor_proof_apply))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.source_editor_proof_cancel)) } },
    )
}

private enum class ProofTemplate(val label: Int) {
    REPORT(R.string.source_structure_proof_report),
    DELAY(R.string.source_structure_proof_delay),
    TAP(R.string.gesture_authoring_proof_tap),
    SWIPE(R.string.gesture_authoring_proof_swipe),
    IF(R.string.source_structure_proof_if),
    IMAGE_IF(R.string.source_structure_proof_image_if),
    IMAGE_GROUP(R.string.source_structure_proof_image_group),
    COLOR_IF(R.string.color_authoring_proof_if),
    COLOR_GROUP(R.string.color_authoring_proof_group),
    TEXT_IF(R.string.text_authoring_proof_if),
    TEXT_GROUP(R.string.text_authoring_proof_group),
    IMAGES_IF(R.string.combined_condition_proof_if),
    IMAGES_GROUP(R.string.combined_condition_proof_group),
    GROUP(R.string.source_structure_proof_group),
    HELPER_GROUP(R.string.condition_helper_authoring_group),
    HELPER_WAIT(R.string.condition_helper_authoring_wait),
    CANCELLATION_HANDLER(R.string.source_structure_proof_cancellation_handler),
    TAP_RESULT(R.string.source_structure_proof_tap_result),
    REPEAT(R.string.source_structure_proof_repeat),
    FOR_EACH(R.string.collection_authoring_proof_for_each),
    WHILE(R.string.control_flow_authoring_proof_while),
    BREAK(R.string.control_flow_authoring_proof_break),
    CONTINUE(R.string.control_flow_authoring_proof_continue),
    FUNCTION(R.string.source_structure_proof_function),
    CALL(R.string.source_structure_proof_call),
    METHOD_CALL(R.string.method_call_authoring_proof_call),
    RETURN(R.string.function_authoring_proof_return),
    START_ROUTINE(R.string.source_structure_proof_start_routine),
    PARALLEL(R.string.source_structure_proof_parallel),
    STOP_MACRO(R.string.source_structure_proof_stop_macro),
    ASSIGN(R.string.source_structure_proof_assign),
    SET_ITEM(R.string.mutable_state_authoring_proof_set_item),
    UPDATE(R.string.mutable_state_authoring_proof_update),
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
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    canApply: Boolean,
    onDismiss: () -> Unit,
    onApply: (PythonSourceTemplate) -> Unit,
) {
    var chosen by remember { mutableStateOf(ProofTemplate.REPORT) }
    var text by remember { mutableStateOf("Visual authoring verified") }
    var delay by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = "1.0")) }
    var condition by remember { mutableStateOf(true) }
    var includeElse by remember { mutableStateOf(true) }
    var targetId by remember { mutableStateOf(imageTargets.firstOrNull()?.first.orEmpty()) }
    var colorTargetId by remember { mutableStateOf(colorTargets.firstOrNull()?.first.orEmpty()) }
    var textTargetId by remember { mutableStateOf(textTargets.firstOrNull()?.first.orEmpty()) }
    var minSimilarity by remember { mutableStateOf("") }
    var timeout by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = "5.0")) }
    var threshold by remember { mutableStateOf("") }
    var region by remember { mutableStateOf(ProofRegionDraft()) }
    var name by remember { mutableStateOf("routine") }
    var parameters by remember { mutableStateOf(emptyList<ProofParameterDraft>()) }
    var arguments by remember { mutableStateOf(emptyList<ProofArgumentDraft>()) }
    var methodDraft by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.METHOD_CALL,
        receiver = ProofValueDraft(kind = ProofValueKind.REFERENCE, reference = "rewards"))) }
    var returnValue by remember { mutableStateOf(true) }
    var label by remember { mutableStateOf("Parallel routine") }
    var groupLabel by remember { mutableStateOf("Screen actions") }
    var policy by remember { mutableStateOf(ProofExecutionPolicy.WAIT) }
    var helperName by remember { mutableStateOf("ready_condition") }
    var resultBinding by remember { mutableStateOf(selection.block.imageResults.firstOrNull()?.binding) }
    var resultAlias by remember { mutableStateOf(selection.block.imageResults.firstOrNull()?.alias) }
    var imagesCondition by remember { mutableStateOf(defaultImagesCondition(imageTargets, colorTargets, textTargets)) }
    var variableName by remember { mutableStateOf("observation") }
    var valueDraft by remember {
        mutableStateOf(ProofValueDraft(
            kind = if (imageTargets.isEmpty() && colorTargets.isEmpty() && textTargets.isNotEmpty())
                ProofValueKind.TEXT_WAIT else ProofValueKind.IMAGE_WAIT,
            targetId = imageTargets.firstOrNull()?.first.orEmpty(),
            colorTargetId = colorTargets.firstOrNull()?.first.orEmpty(),
            textTargetId = textTargets.firstOrNull()?.first.orEmpty(),
            settingKey = settings.firstOrNull()?.first.orEmpty(), imagesCondition = defaultImagesCondition(imageTargets, colorTargets, textTargets)))
    }
    fun coordinateDraft(value: String) = ProofValueDraft(kind = ProofValueKind.INTEGER, integer = value,
        targetId = imageTargets.firstOrNull()?.first.orEmpty(),
        colorTargetId = colorTargets.firstOrNull()?.first.orEmpty(), textTargetId = textTargets.firstOrNull()?.first.orEmpty(),
        settingKey = settings.firstOrNull()?.first.orEmpty(),
        imagesCondition = defaultImagesCondition(imageTargets, colorTargets, textTargets))
    var xDraft by remember { mutableStateOf(coordinateDraft("100")) }
    var yDraft by remember { mutableStateOf(coordinateDraft("100")) }
    var endXDraft by remember { mutableStateOf(coordinateDraft("300")) }
    var endYDraft by remember { mutableStateOf(coordinateDraft("300")) }
    var tapDurationEnabled by remember { mutableStateOf(false) }
    var swipeDurationEnabled by remember { mutableStateOf(false) }
    var tapDurationDraft by remember { mutableStateOf(coordinateDraft("1").copy(kind = ProofValueKind.DECIMAL, decimal = "0.08")) }
    var swipeDurationDraft by remember { mutableStateOf(coordinateDraft("1").copy(kind = ProofValueKind.DECIMAL, decimal = "0.3")) }
    var repeatDraft by remember { mutableStateOf(coordinateDraft("2")) }
    var forEachName by remember { mutableStateOf("item") }
    var iterableDraft by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.LIST)) }
    var whileDraft by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.BOOLEAN)) }
    var itemCollection by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.REFERENCE, reference = "progress")) }
    var itemKey by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.TEXT, text = "points")) }
    var updateTarget by remember { mutableStateOf(ProofValueDraft(kind = ProofValueKind.REFERENCE, reference = "counter")) }
    var mutationValue by remember { mutableStateOf(coordinateDraft("1")) }
    var updateOperator by remember { mutableStateOf("+") }
    var mutationPart by remember(chosen) { mutableStateOf(0) }

    val entryResults = selection.block.entryResults
    val delayValue = delay.toDurationValue(entryResults)
    val timeoutValue = timeout.toDurationValue(entryResults)
    val thresholdValue = threshold.imageThresholdOverride()
    val thresholdValid = threshold.isBlank() || thresholdValue != null
    val similarityValue = minSimilarity.textSimilarityOverride()
    val similarityValid = minSimilarity.isBlank() || similarityValue != null
    val tapDrafts = listOf(xDraft, yDraft) + if (tapDurationEnabled) listOf(tapDurationDraft) else emptyList()
    val swipeDrafts = listOf(xDraft, yDraft, endXDraft, endYDraft) +
        if (swipeDurationEnabled) listOf(swipeDurationDraft) else emptyList()
    val tapValues = tapDrafts.toBoundedValues(entryResults)
    val swipeValues = swipeDrafts.toBoundedValues(entryResults)
    val tapDuration = if (tapDurationEnabled) tapDurationDraft.toValue(entryResults) else null
    val tapDurationValid = !tapDurationEnabled || tapDuration != null
    val itemDrafts = listOf(itemCollection, itemKey, mutationValue)
    val updateDrafts = listOf(updateTarget, mutationValue)
    val itemValues = itemDrafts.toBoundedValues(entryResults)
    val updateValues = updateDrafts.toBoundedValues(entryResults)?.takeIf {
        (it[0] is PythonSourceValue.Reference || it[0] is PythonSourceValue.ItemAccess) &&
            proofOperators(ProofValueKind.ARITHMETIC).any { option -> option.value == updateOperator }
    }
    val template: PythonSourceTemplate? = when (chosen) {
        ProofTemplate.REPORT -> PythonSourceTemplate.Report(text)
        ProofTemplate.DELAY -> delayValue?.let {
            if (it is PythonSourceValue.DecimalLiteral) PythonSourceTemplate.Delay(it.value)
            else PythonSourceTemplate.DelayValue(it)
        }
        ProofTemplate.TAP -> tapValues?.let { PythonSourceTemplate.Tap(it[0], it[1], it.getOrNull(2)) }
        ProofTemplate.SWIPE -> swipeValues?.let {
            PythonSourceTemplate.Swipe(it[0], it[1], it[2], it[3], it.getOrNull(4))
        }
        ProofTemplate.IF -> PythonSourceTemplate.If(condition, includeElse)
        ProofTemplate.IMAGE_IF -> if (targetId.isNotBlank() && timeoutValue != null && thresholdValid && region.isValid) {
            if (timeoutValue is PythonSourceValue.DecimalLiteral) PythonSourceTemplate.ImageIf(
                targetId, timeoutValue.value, includeElse, thresholdValue, region.toRegion())
            else timeout.toWaitValue(PythonSourceValue.ImageCheck(targetId, thresholdValue, region.toRegion()), entryResults)
                    ?.let { PythonSourceTemplate.ValueIf(it, includeElse) }
        } else null
        ProofTemplate.IMAGE_GROUP -> if (targetId.isNotBlank() && groupLabel.isNotBlank() && thresholdValid && region.isValid) {
            PythonSourceTemplate.ImageExecutionGroup(groupLabel, policy.value, targetId, thresholdValue, region.toRegion())
        } else null
        ProofTemplate.COLOR_IF -> if (colorTargetId.isNotBlank() && timeoutValue != null && thresholdValid && region.isValid) {
            if (timeoutValue is PythonSourceValue.DecimalLiteral) PythonSourceTemplate.ColorIf(
                colorTargetId, timeoutValue.value, includeElse, thresholdValue, region.toRegion())
            else timeout.toWaitValue(PythonSourceValue.ColorCheck(colorTargetId, thresholdValue, region.toRegion()), entryResults)
                    ?.let { PythonSourceTemplate.ValueIf(it, includeElse) }
        } else null
        ProofTemplate.COLOR_GROUP -> if (colorTargetId.isNotBlank() && groupLabel.isNotBlank() && thresholdValid && region.isValid) {
            PythonSourceTemplate.ColorExecutionGroup(groupLabel, policy.value, colorTargetId, thresholdValue, region.toRegion())
        } else null
        ProofTemplate.TEXT_IF -> if (textTargetId.isNotBlank() && timeoutValue != null && similarityValid && region.isValid) {
            if (timeoutValue is PythonSourceValue.DecimalLiteral) PythonSourceTemplate.TextIf(
                textTargetId, timeoutValue.value, includeElse, similarityValue, region.toRegion())
            else timeout.toWaitValue(PythonSourceValue.TextCheck(textTargetId, similarityValue, region.toRegion()), entryResults)
                    ?.let { PythonSourceTemplate.ValueIf(it, includeElse) }
        } else null
        ProofTemplate.TEXT_GROUP -> if (textTargetId.isNotBlank() && groupLabel.isNotBlank() && similarityValid && region.isValid) {
            PythonSourceTemplate.TextExecutionGroup(groupLabel, policy.value, textTargetId, similarityValue, region.toRegion())
        } else null
        ProofTemplate.IMAGES_IF -> if (timeoutValue != null) imagesCondition.toCondition()?.let { condition ->
            if (timeoutValue is PythonSourceValue.DecimalLiteral) PythonSourceTemplate.ImagesIf(condition,
                timeoutValue.value, includeElse)
            else timeout.toWaitValue(PythonSourceValue.ImagesCheck(condition), entryResults)
                    ?.let { PythonSourceTemplate.ValueIf(it, includeElse) }
        } else null
        ProofTemplate.IMAGES_GROUP -> if (groupLabel.isNotBlank()) imagesCondition.toCondition()
            ?.let { PythonSourceTemplate.ImagesExecutionGroup(groupLabel, policy.value, it) } else null
        ProofTemplate.GROUP -> groupLabel.takeIf(String::isNotBlank)
            ?.let { PythonSourceTemplate.ExecutionGroup(it, policy.value) }
        ProofTemplate.HELPER_GROUP -> if (groupLabel.isNotBlank() && helperName.isPythonProofIdentifier()) {
            PythonSourceTemplate.HelperExecutionGroup(groupLabel, policy.value, helperName)
        } else null
        ProofTemplate.HELPER_WAIT -> if (helperName.isPythonProofIdentifier()) timeoutValue?.takeIf {
            timeout.nodeCount + 1 <= 64 && timeout.depth + 1 <= 8
        }?.let { PythonSourceTemplate.HelperWait(helperName, it) } else null
        ProofTemplate.CANCELLATION_HANDLER -> PythonSourceTemplate.CancellationHandler
        ProofTemplate.TAP_RESULT -> selection.block.imageResults.firstOrNull {
            it.binding == resultBinding && it.alias == resultAlias
        }?.takeIf { tapDurationValid }?.let { PythonSourceTemplate.TapGroupResult(it.binding, it.alias, tapDuration) }
        ProofTemplate.REPEAT -> repeatDraft.toValue(entryResults)?.let { PythonSourceTemplate.RepeatValue(it) }
        ProofTemplate.FOR_EACH -> if (forEachName.isPythonProofIdentifier()) iterableDraft.toValue(entryResults)
            ?.let { PythonSourceTemplate.ForEach(forEachName, it) } else null
        ProofTemplate.WHILE -> whileDraft.toValue(entryResults)?.let { PythonSourceTemplate.While(it) }
        ProofTemplate.BREAK -> PythonSourceTemplate.Break.takeIf { selection.block.canBreak }
        ProofTemplate.CONTINUE -> PythonSourceTemplate.Continue.takeIf { selection.block.canContinue }
        ProofTemplate.FUNCTION -> name.takeIf { it.isPythonProofIdentifier() }?.let { functionName ->
            parameters.toParameters(entryResults)?.let { PythonSourceTemplate.Function(functionName, it) }
        }
        ProofTemplate.CALL -> name.takeIf { it.isPythonProofIdentifier() }?.let { functionName ->
            arguments.toArguments(entryResults)?.let { PythonSourceTemplate.Call(functionName, it) }
        }
        ProofTemplate.METHOD_CALL -> (methodDraft.toValue(entryResults) as? PythonSourceValue.MethodCall)?.let {
            PythonSourceTemplate.MethodCall(it.receiver, it.method, it.arguments)
        }
        ProofTemplate.RETURN -> if (!selection.block.canReturn) null else if (!returnValue) {
            PythonSourceTemplate.Return()
        } else valueDraft.toValue(entryResults)?.let { PythonSourceTemplate.Return(it) }
        ProofTemplate.START_ROUTINE -> if (name.isPythonProofIdentifier() && label.isNotBlank()) {
            arguments.toArguments(entryResults)?.let { PythonSourceTemplate.StartRoutine(name, label, it) }
        } else null
        ProofTemplate.PARALLEL -> if (name.isPythonProofIdentifier() && label.isNotBlank()) {
            arguments.toArguments(entryResults)?.let { PythonSourceTemplate.Parallel(name, label, it) }
        } else null
        ProofTemplate.STOP_MACRO -> PythonSourceTemplate.StopMacro
        ProofTemplate.ASSIGN -> if (variableName.isPythonProofIdentifier()) valueDraft.toValue(entryResults)
            ?.let { PythonSourceTemplate.Assign(variableName, it) } else null
        ProofTemplate.SET_ITEM -> itemValues?.let { PythonSourceTemplate.SetItem(it[0], it[1], it[2]) }
        ProofTemplate.UPDATE -> updateValues?.let { PythonSourceTemplate.Update(it[0], updateOperator, it[1]) }
        ProofTemplate.VALUE_IF -> valueDraft.toValue(entryResults)?.let { PythonSourceTemplate.ValueIf(it, includeElse) }
        ProofTemplate.REPORT_VALUE -> valueDraft.toValue(entryResults)?.let { PythonSourceTemplate.ReportValue(it) }
        ProofTemplate.TAP_OBSERVED -> variableName.takeIf { it.isPythonProofIdentifier() && tapDurationValid }
            ?.let { PythonSourceTemplate.TapObservedResult(it, tapDuration) }
    }

    ProofScopedValueDialog(
        entryResults = entryResults,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.source_structure_proof_insert_title)) },
        text = {
            Column(
                Modifier,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.source_structure_proof_destination, selection.block.label))
                Text(stringResource(R.string.source_structure_proof_template_notice), style = MaterialTheme.typography.bodySmall)
                ProofTemplate.entries.filter {
                    when (it) {
                        ProofTemplate.RETURN -> selection.block.canReturn
                        ProofTemplate.BREAK -> selection.block.canBreak
                        ProofTemplate.CONTINUE -> selection.block.canContinue
                        else -> true
                    }
                }
                    .chunked(2).forEach { options ->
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
                        Text(stringResource(R.string.operation_value_authoring_proof_delay_notice),
                            style = MaterialTheme.typography.bodySmall)
                        ProofValueEditor(delay, { delay = it }, imageTargets, colorTargets, textTargets, settings)
                        if (delayValue == null) Text(stringResource(R.string.operation_value_authoring_proof_duration_invalid))
                    }
                    ProofTemplate.TAP, ProofTemplate.SWIPE -> {
                        Text(stringResource(R.string.gesture_authoring_proof_coordinates_notice),
                            style = MaterialTheme.typography.bodySmall)
                        val isSwipe = chosen == ProofTemplate.SWIPE
                        fun replacing(index: Int, draft: ProofValueDraft): Boolean =
                            (if (isSwipe) swipeDrafts else tapDrafts).mapIndexed { position, old ->
                                if (position == index) draft else old
                            }.valuesWithinBounds()
                        ProofGestureValueEditor(xDraft, { xDraft = it },
                            if (isSwipe) R.string.gesture_authoring_proof_start_x else R.string.gesture_authoring_proof_x,
                            imageTargets, colorTargets, textTargets, settings, canReplace = { replacing(0, it) })
                        ProofGestureValueEditor(yDraft, { yDraft = it },
                            if (isSwipe) R.string.gesture_authoring_proof_start_y else R.string.gesture_authoring_proof_y,
                            imageTargets, colorTargets, textTargets, settings, canReplace = { replacing(1, it) })
                        if (isSwipe) {
                            ProofGestureValueEditor(endXDraft, { endXDraft = it }, R.string.gesture_authoring_proof_end_x,
                                imageTargets, colorTargets, textTargets, settings, canReplace = { replacing(2, it) })
                            ProofGestureValueEditor(endYDraft, { endYDraft = it }, R.string.gesture_authoring_proof_end_y,
                                imageTargets, colorTargets, textTargets, settings, canReplace = { replacing(3, it) })
                            ProofGestureDurationEditor(swipeDurationEnabled, { swipeDurationEnabled = it },
                                swipeDurationDraft, { swipeDurationDraft = it }, imageTargets, colorTargets, textTargets, settings,
                                R.string.gesture_authoring_proof_swipe_duration_notice,
                                canReplace = { (listOf(xDraft, yDraft, endXDraft, endYDraft) + it).valuesWithinBounds() })
                        } else {
                            ProofGestureDurationEditor(tapDurationEnabled, { tapDurationEnabled = it },
                                tapDurationDraft, { tapDurationDraft = it }, imageTargets, colorTargets, textTargets, settings,
                                R.string.gesture_authoring_proof_tap_duration_notice,
                                canReplace = { (listOf(xDraft, yDraft) + it).valuesWithinBounds() })
                        }
                        if (!(if (isSwipe) swipeDrafts else tapDrafts).valuesWithinBounds()) {
                            Text(stringResource(R.string.gesture_authoring_proof_value_limits),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    ProofTemplate.IF -> ProofCheck(
                        condition, { condition = it }, R.string.source_structure_proof_condition,
                    )
                    ProofTemplate.IMAGE_IF, ProofTemplate.IMAGE_GROUP,
                    ProofTemplate.COLOR_IF, ProofTemplate.COLOR_GROUP,
                    ProofTemplate.TEXT_IF, ProofTemplate.TEXT_GROUP -> {
                        val isColor = chosen == ProofTemplate.COLOR_IF || chosen == ProofTemplate.COLOR_GROUP
                        val isText = chosen == ProofTemplate.TEXT_IF || chosen == ProofTemplate.TEXT_GROUP
                        val targets = if (isText) textTargets else if (isColor) colorTargets else imageTargets
                        val selectedTarget = if (isText) textTargetId else if (isColor) colorTargetId else targetId
                        val chooseTarget: (String) -> Unit = {
                            if (isText) textTargetId = it else if (isColor) colorTargetId = it else targetId = it
                        }
                        ProofTargetPicker(selectedTarget, chooseTarget, targets, isColor, isText)
                        if (isText) ProofTextSimilarityField(minSimilarity, { minSimilarity = it })
                        else ProofThresholdField(threshold, { threshold = it }, isColor)
                        ProofRegionEditor(region, { region = it })
                        if (chosen == ProofTemplate.IMAGE_IF || chosen == ProofTemplate.COLOR_IF || chosen == ProofTemplate.TEXT_IF) {
                            ProofWaitTimeoutEditor(timeout, { timeout = it }, imageTargets, colorTargets, textTargets, settings)
                        } else {
                            ProofField(groupLabel, { groupLabel = it }, R.string.source_structure_proof_group_label, groupLabel.isBlank())
                            Text(stringResource(if (isText) R.string.text_authoring_proof_group_notice
                                else if (isColor) R.string.color_authoring_proof_group_notice
                                else R.string.source_structure_proof_group_notice), style = MaterialTheme.typography.bodySmall)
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
                                val targetNames = (imageTargets + colorTargets + textTargets).filter { it.first == result.targetId }
                                    .map { it.second }.distinct()
                                val targetName = targetNames.singleOrNull() ?: result.targetId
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
                        ProofGestureDurationEditor(tapDurationEnabled, { tapDurationEnabled = it },
                            tapDurationDraft, { tapDurationDraft = it }, imageTargets, colorTargets, textTargets, settings,
                            R.string.gesture_authoring_proof_tap_duration_notice)
                    }
                    ProofTemplate.IMAGES_IF, ProofTemplate.IMAGES_GROUP -> {
                        ProofImagesConditionEditor(imagesCondition, { imagesCondition = it }, imageTargets, colorTargets, textTargets)
                        if (chosen == ProofTemplate.IMAGES_IF) {
                            ProofWaitTimeoutEditor(timeout, { timeout = it }, imageTargets, colorTargets, textTargets, settings)
                        } else {
                            ProofField(groupLabel, { groupLabel = it }, R.string.source_structure_proof_group_label,
                                groupLabel.isBlank())
                            Text(stringResource(if (imagesCondition.hasText) R.string.text_authoring_proof_mixed_group_notice
                                else if (imagesCondition.hasColors) R.string.color_authoring_proof_mixed_group_notice
                                else R.string.combined_condition_proof_group_notice),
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
                    ProofTemplate.HELPER_WAIT -> {
                        ProofField(helperName, { helperName = it }, R.string.condition_helper_authoring_name,
                            !helperName.isPythonProofIdentifier())
                        ProofWaitTimeoutEditor(timeout, { timeout = it }, imageTargets, colorTargets, textTargets, settings,
                            canReplace = { it.nodeCount + 1 <= 64 && it.depth + 1 <= 8 })
                        Text(stringResource(R.string.condition_helper_authoring_wait_notice), style = MaterialTheme.typography.bodySmall)
                    }
                    ProofTemplate.GROUP, ProofTemplate.HELPER_GROUP -> {
                        ProofField(groupLabel, { groupLabel = it }, R.string.source_structure_proof_group_label, groupLabel.isBlank())
                        if (chosen == ProofTemplate.HELPER_GROUP) {
                            ProofField(helperName, { helperName = it }, R.string.condition_helper_authoring_name,
                                !helperName.isPythonProofIdentifier())
                            Text(stringResource(R.string.condition_helper_authoring_group_notice), style = MaterialTheme.typography.bodySmall)
                        } else Text(stringResource(R.string.source_structure_proof_plain_group_notice), style = MaterialTheme.typography.bodySmall)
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
                                !variableName.isPythonProofIdentifier())
                        }
                        ProofValueEditor(valueDraft, { valueDraft = it }, imageTargets, colorTargets, textTargets, settings)
                    }
                    ProofTemplate.SET_ITEM, ProofTemplate.UPDATE -> {
                        val settingItem = chosen == ProofTemplate.SET_ITEM
                        val drafts = if (settingItem) itemDrafts else updateDrafts
                        val labels = if (settingItem) listOf(R.string.mutable_state_authoring_proof_collection,
                            R.string.mutable_state_authoring_proof_key, R.string.collection_authoring_proof_value)
                        else listOf(R.string.mutable_state_authoring_proof_target, R.string.collection_authoring_proof_value)
                        Text(stringResource(if (settingItem) R.string.mutable_state_authoring_proof_set_notice
                            else R.string.mutable_state_authoring_proof_update_notice), style = MaterialTheme.typography.bodySmall)
                        labels.forEachIndexed { index, label ->
                            TextButton(enabled = mutationPart != index, onClick = { mutationPart = index }) {
                                Text(stringResource(R.string.mutable_state_authoring_proof_part,
                                    stringResource(label), drafts[index].collectionSummary()))
                            }
                        }
                        if (!settingItem) {
                            Text(stringResource(R.string.mutable_state_authoring_proof_operator), style = MaterialTheme.typography.titleSmall)
                            proofOperators(ProofValueKind.ARITHMETIC).chunked(3).forEach { options ->
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    options.forEach { option ->
                                        TextButton(enabled = updateOperator != option.value,
                                            onClick = { updateOperator = option.value }) { Text(option.value + "=") }
                                    }
                                }
                            }
                            Text(updateOperator + "=", style = MaterialTheme.typography.labelMedium)
                        }
                        fun replacing(next: ProofValueDraft) = drafts.mapIndexed { index, old ->
                            if (index == mutationPart) next else old
                        }
                        fun changePart(next: ProofValueDraft) {
                            if (settingItem) when (mutationPart) {
                                0 -> itemCollection = next
                                1 -> itemKey = next
                                else -> mutationValue = next
                            } else if (mutationPart == 0) updateTarget = next else mutationValue = next
                        }
                        ProofNestedForm {
                            Text(stringResource(labels[mutationPart]), style = MaterialTheme.typography.titleSmall)
                            key(chosen, mutationPart) {
                                ProofValueEditor(drafts[mutationPart], ::changePart, imageTargets, colorTargets, textTargets, settings,
                                    canReplace = { replacing(it).valuesWithinBounds() },
                                    allowedKinds = if (!settingItem && mutationPart == 0)
                                        setOf(ProofValueKind.REFERENCE, ProofValueKind.ITEM_ACCESS) else null)
                            }
                        }
                        if ((if (settingItem) itemValues else updateValues) == null) {
                            Text(stringResource(R.string.mutable_state_authoring_proof_invalid), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    ProofTemplate.TAP_OBSERVED -> {
                        ProofField(variableName, { variableName = it }, R.string.source_structure_proof_variable_name,
                            !variableName.isPythonProofIdentifier())
                        Text(stringResource(R.string.source_structure_proof_observed_notice), style = MaterialTheme.typography.bodySmall)
                        ProofGestureDurationEditor(tapDurationEnabled, { tapDurationEnabled = it },
                            tapDurationDraft, { tapDurationDraft = it }, imageTargets, colorTargets, textTargets, settings,
                            R.string.gesture_authoring_proof_tap_duration_notice)
                    }
                    ProofTemplate.REPEAT -> {
                        Text(stringResource(R.string.control_flow_authoring_proof_repeat_notice), style = MaterialTheme.typography.bodySmall)
                        ProofValueEditor(repeatDraft, { repeatDraft = it }, imageTargets, colorTargets, textTargets, settings)
                    }
                    ProofTemplate.FOR_EACH -> {
                        ProofField(forEachName, { forEachName = it }, R.string.collection_authoring_proof_loop_variable,
                            !forEachName.isPythonProofIdentifier())
                        Text(stringResource(R.string.collection_authoring_proof_for_each_notice),
                            style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.collection_authoring_proof_iterable),
                            style = MaterialTheme.typography.titleSmall)
                        ProofValueEditor(iterableDraft, { iterableDraft = it }, imageTargets, colorTargets, textTargets, settings)
                    }
                    ProofTemplate.WHILE -> {
                        Text(stringResource(R.string.control_flow_authoring_proof_while_notice), style = MaterialTheme.typography.bodySmall)
                        ProofValueEditor(whileDraft, { whileDraft = it }, imageTargets, colorTargets, textTargets, settings)
                    }
                    ProofTemplate.BREAK -> Text(stringResource(R.string.control_flow_authoring_proof_break_notice),
                        style = MaterialTheme.typography.bodySmall)
                    ProofTemplate.CONTINUE -> Text(stringResource(R.string.control_flow_authoring_proof_continue_notice),
                        style = MaterialTheme.typography.bodySmall)
                    ProofTemplate.FUNCTION, ProofTemplate.CALL, ProofTemplate.START_ROUTINE, ProofTemplate.PARALLEL -> {
                        ProofField(name, { name = it }, R.string.source_structure_proof_function_name,
                            !name.isPythonProofIdentifier())
                        if (chosen == ProofTemplate.FUNCTION) {
                            ProofParametersEditor(parameters, { parameters = it }, imageTargets, colorTargets, textTargets, settings)
                        } else {
                            ProofArgumentsEditor(arguments, { arguments = it }, imageTargets, colorTargets, textTargets, settings,
                                canReplace = { it.argumentsWithinBounds() })
                        }
                        if (chosen == ProofTemplate.START_ROUTINE || chosen == ProofTemplate.PARALLEL) {
                            ProofField(label, { label = it }, R.string.source_structure_proof_routine_label, label.isBlank())
                        }
                        if (chosen == ProofTemplate.PARALLEL) {
                            Text(stringResource(R.string.source_structure_proof_parallel_notice), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    ProofTemplate.METHOD_CALL -> ProofValueEditor(methodDraft, { methodDraft = it },
                        imageTargets, colorTargets, textTargets, settings, allowedKinds = setOf(ProofValueKind.METHOD_CALL))
                    ProofTemplate.RETURN -> {
                        ProofCheck(returnValue, { returnValue = it }, R.string.function_authoring_proof_return_value)
                        if (returnValue) ProofValueEditor(valueDraft, { valueDraft = it }, imageTargets, colorTargets, textTargets, settings)
                        Text(stringResource(R.string.function_authoring_proof_return_notice),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (chosen in listOf(ProofTemplate.IF, ProofTemplate.IMAGE_IF, ProofTemplate.COLOR_IF, ProofTemplate.TEXT_IF, ProofTemplate.IMAGES_IF, ProofTemplate.VALUE_IF)) {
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
    NONE(R.string.function_authoring_proof_none),
    BOOLEAN(R.string.source_structure_proof_value_boolean),
    INTEGER(R.string.source_structure_proof_value_integer),
    DECIMAL(R.string.source_structure_proof_value_decimal),
    TEXT(R.string.source_structure_proof_value_text),
    LIST(R.string.collection_authoring_proof_list),
    TUPLE(R.string.collection_authoring_proof_tuple),
    DICTIONARY(R.string.collection_authoring_proof_dictionary),
    ITEM_ACCESS(R.string.collection_authoring_proof_item_access),
    REFERENCE(R.string.source_structure_proof_value_reference),
    ENTRY_RESULT(R.string.operation_value_authoring_proof_entry_result),
    SETTING(R.string.source_structure_proof_value_setting),
    IMAGE_CHECK(R.string.source_structure_proof_value_image_check),
    IMAGE_WAIT(R.string.source_structure_proof_value_image_wait),
    COLOR_CHECK(R.string.color_authoring_proof_check),
    COLOR_WAIT(R.string.color_authoring_proof_wait),
    TEXT_CHECK(R.string.text_authoring_proof_check),
    TEXT_WAIT(R.string.text_authoring_proof_wait),
    IMAGES_CHECK(R.string.combined_condition_proof_check),
    IMAGES_WAIT(R.string.combined_condition_proof_wait),
    HELPER_WAIT(R.string.condition_helper_authoring_wait),
    HELPER_CALL_WAIT(R.string.condition_helper_authoring_inline_wait),
    FUNCTION_CALL(R.string.function_authoring_proof_call_value),
    METHOD_CALL(R.string.method_call_authoring_proof_value),
    ARITHMETIC(R.string.control_flow_authoring_proof_arithmetic),
    COMPARISON(R.string.control_flow_authoring_proof_comparison),
    LOGIC(R.string.control_flow_authoring_proof_logic),
    UNARY(R.string.control_flow_authoring_proof_unary),
}

private val proofDefaultValueKinds = setOf(ProofValueKind.NONE, ProofValueKind.BOOLEAN, ProofValueKind.INTEGER,
    ProofValueKind.DECIMAL, ProofValueKind.TEXT)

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
    val colorTargetId: String = "",
    val textTargetId: String = "",
    val minSimilarity: String = "",
    val timeout: ProofValueDraft? = null,
    val entryBinding: String = "",
    val threshold: String = "",
    val region: ProofRegionDraft = ProofRegionDraft(),
    val imagesCondition: ProofImagesConditionDraft = defaultImagesCondition(emptyList()),
    val functionName: String = "routine",
    val methodName: String = "append",
    val receiver: ProofValueDraft? = null,
    val arguments: List<ProofArgumentDraft> = emptyList(),
    val operator: String = "+",
    val left: ProofValueDraft? = null,
    val right: ProofValueDraft? = null,
    val operand: ProofValueDraft? = null,
    val items: List<ProofValueDraft> = emptyList(),
    val entries: List<ProofDictionaryEntryDraft> = emptyList(),
    val collection: ProofValueDraft? = null,
    val itemKey: ProofValueDraft? = null,
) {
    val timeoutDraft: ProofValueDraft get() = timeout ?: ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = "5.0")
    private val hasNestedWaitTimeout: Boolean get() = kind.isWaitingKind() && !timeoutDraft.isLegacyTimeout()
    private val children: List<ProofValueDraft> get() = when (kind) {
        ProofValueKind.FUNCTION_CALL -> arguments.map { it.value }
        ProofValueKind.METHOD_CALL -> listOfNotNull(receiver) + arguments.map { it.value }
        ProofValueKind.HELPER_WAIT -> listOf(timeoutDraft)
        ProofValueKind.HELPER_CALL_WAIT -> listOf(ProofValueDraft(kind = ProofValueKind.FUNCTION_CALL,
            functionName = functionName, arguments = arguments), timeoutDraft)
        ProofValueKind.ARITHMETIC, ProofValueKind.COMPARISON, ProofValueKind.LOGIC -> listOfNotNull(left, right)
        ProofValueKind.UNARY -> listOfNotNull(operand)
        ProofValueKind.LIST, ProofValueKind.TUPLE -> items
        ProofValueKind.DICTIONARY -> entries.flatMap { listOf(it.key, it.value) }
        ProofValueKind.ITEM_ACCESS -> listOfNotNull(collection, itemKey)
        ProofValueKind.IMAGE_WAIT, ProofValueKind.COLOR_WAIT, ProofValueKind.TEXT_WAIT, ProofValueKind.IMAGES_WAIT ->
            if (hasNestedWaitTimeout) listOf(timeoutDraft) else emptyList()
        else -> emptyList()
    }
    val nodeCount: Int get() = 1 + children.sumOf { it.nodeCount } + if (hasNestedWaitTimeout) 1 else 0
    val depth: Int get() = 1 + maxOf(children.maxOfOrNull { it.depth } ?: 0, if (hasNestedWaitTimeout) 1 else 0)

    fun withinBounds(): Boolean = nodeCount <= 64 && depth <= 8 &&
        (kind !in setOf(ProofValueKind.FUNCTION_CALL, ProofValueKind.METHOD_CALL, ProofValueKind.HELPER_CALL_WAIT) || arguments.size <= 64)

    fun changeKind(next: ProofValueKind): ProofValueDraft {
        val options = proofOperators(next)
        return copy(
            kind = next,
            operator = operator.takeIf { old -> options.any { it.value == old } } ?: options.firstOrNull()?.value.orEmpty(),
            left = left ?: if (next.isBinaryKind()) ProofValueDraft(kind = ProofValueKind.INTEGER) else null,
            right = right ?: if (next.isBinaryKind()) ProofValueDraft(kind = ProofValueKind.INTEGER) else null,
            operand = operand ?: if (next == ProofValueKind.UNARY) ProofValueDraft(kind = ProofValueKind.BOOLEAN) else null,
            receiver = receiver ?: if (next == ProofValueKind.METHOD_CALL)
                ProofValueDraft(kind = ProofValueKind.REFERENCE, reference = "items") else null,
            collection = collection ?: if (next == ProofValueKind.ITEM_ACCESS)
                ProofValueDraft(kind = ProofValueKind.REFERENCE, reference = "items") else null,
            itemKey = itemKey ?: if (next == ProofValueKind.ITEM_ACCESS)
                ProofValueDraft(kind = ProofValueKind.INTEGER, integer = "0") else null,
            timeout = timeout ?: if (next.isWaitingKind() || next in setOf(ProofValueKind.HELPER_WAIT, ProofValueKind.HELPER_CALL_WAIT))
                ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = "5.0") else null,
        )
    }

    fun toValue(entryResults: List<PythonSourceEntryResult>? = null): PythonSourceValue? {
        if (!withinBounds()) return null
        val thresholdValue = threshold.imageThresholdOverride()
        if (kind in listOf(ProofValueKind.IMAGE_CHECK, ProofValueKind.IMAGE_WAIT, ProofValueKind.COLOR_CHECK, ProofValueKind.COLOR_WAIT) &&
            ((threshold.isNotBlank() && thresholdValue == null) || !region.isValid)) return null
        val similarityValue = minSimilarity.textSimilarityOverride()
        if (kind in listOf(ProofValueKind.TEXT_CHECK, ProofValueKind.TEXT_WAIT) &&
            ((minSimilarity.isNotBlank() && similarityValue == null) || !region.isValid)) return null
        return when (kind) {
            ProofValueKind.NONE -> PythonSourceValue.NoneLiteral
            ProofValueKind.BOOLEAN -> PythonSourceValue.BooleanLiteral(boolean)
            ProofValueKind.INTEGER -> integer.toLongOrNull()?.let { PythonSourceValue.IntegerLiteral(it) }
            ProofValueKind.DECIMAL -> decimal.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { PythonSourceValue.DecimalLiteral(it) }
            ProofValueKind.TEXT -> PythonSourceValue.TextLiteral(text)
            ProofValueKind.LIST, ProofValueKind.TUPLE -> {
                val values = items.map { it.toValue(entryResults) ?: return null }
                if (kind == ProofValueKind.LIST) PythonSourceValue.ListLiteral(values)
                else PythonSourceValue.TupleLiteral(values)
            }
            ProofValueKind.DICTIONARY -> PythonSourceValue.DictionaryLiteral(entries.map {
                PythonSourceDictionaryEntry(it.key.toValue(entryResults) ?: return null, it.value.toValue(entryResults) ?: return null)
            })
            ProofValueKind.ITEM_ACCESS -> {
                val source = collection?.toValue(entryResults)
                val key = itemKey?.toValue(entryResults)
                if (source == null || key == null) null else PythonSourceValue.ItemAccess(source, key)
            }
            ProofValueKind.REFERENCE -> reference.takeIf { it.isPythonProofIdentifier() }?.let { PythonSourceValue.Reference(it) }
            ProofValueKind.ENTRY_RESULT -> entryBinding.takeIf { binding -> binding.isPythonProofIdentifier() &&
                (entryResults == null || entryResults.any { it.binding == binding }) }?.let { PythonSourceValue.EntryResult(it) }
            ProofValueKind.SETTING -> settingKey.takeIf(String::isNotBlank)?.let { PythonSourceValue.Setting(it) }
            ProofValueKind.IMAGE_CHECK -> targetId.takeIf(String::isNotBlank)?.let { PythonSourceValue.ImageCheck(it, thresholdValue, region.toRegion()) }
            ProofValueKind.IMAGE_WAIT -> if (targetId.isNotBlank()) timeoutDraft
                .toWaitValue(PythonSourceValue.ImageCheck(targetId, thresholdValue, region.toRegion()), entryResults) else null
            ProofValueKind.COLOR_CHECK -> colorTargetId.takeIf(String::isNotBlank)
                ?.let { PythonSourceValue.ColorCheck(it, thresholdValue, region.toRegion()) }
            ProofValueKind.COLOR_WAIT -> if (colorTargetId.isNotBlank()) timeoutDraft
                .toWaitValue(PythonSourceValue.ColorCheck(colorTargetId, thresholdValue, region.toRegion()), entryResults) else null
            ProofValueKind.TEXT_CHECK -> textTargetId.takeIf(String::isNotBlank)
                ?.let { PythonSourceValue.TextCheck(it, similarityValue, region.toRegion()) }
            ProofValueKind.TEXT_WAIT -> if (textTargetId.isNotBlank()) timeoutDraft
                .toWaitValue(PythonSourceValue.TextCheck(textTargetId, similarityValue, region.toRegion()), entryResults) else null
            ProofValueKind.IMAGES_CHECK -> imagesCondition.toCondition()?.let { PythonSourceValue.ImagesCheck(it) }
            ProofValueKind.IMAGES_WAIT -> imagesCondition.toCondition()?.let {
                timeoutDraft.toWaitValue(PythonSourceValue.ImagesCheck(it), entryResults)
            }
            ProofValueKind.HELPER_WAIT -> if (functionName.isPythonProofIdentifier()) timeoutDraft.toDurationValue(entryResults)
                ?.let { PythonSourceValue.HelperWait(functionName, it) } else null
            ProofValueKind.HELPER_CALL_WAIT -> if (functionName.isPythonProofIdentifier()) {
                val duration = timeoutDraft.toDurationValue(entryResults) ?: return null
                arguments.toArguments(entryResults)?.let {
                    PythonSourceValue.WaitValue(PythonSourceValue.FunctionCall(functionName, it), duration)
                }
            } else null
            ProofValueKind.FUNCTION_CALL -> functionName.takeIf { it.isPythonProofIdentifier() }?.let { name ->
                arguments.toArguments(entryResults)?.let { PythonSourceValue.FunctionCall(name, it) }
            }
            ProofValueKind.METHOD_CALL -> methodName.takeIf { it.isPythonProofIdentifier(allowReservedMacro = true) }?.let { method ->
                val owner = receiver?.toValue(entryResults) ?: return null
                arguments.toArguments(entryResults)?.let { PythonSourceValue.MethodCall(owner, method, it) }
            }
            ProofValueKind.ARITHMETIC, ProofValueKind.COMPARISON, ProofValueKind.LOGIC -> {
                val l = left?.toValue(entryResults)
                val r = right?.toValue(entryResults)
                if (l == null || r == null || proofOperators(kind).none { it.value == operator }) null
                else PythonSourceValue.Binary(l, operator, r)
            }
            ProofValueKind.UNARY -> operand?.toValue(entryResults)?.takeIf { proofOperators(kind).any { it.value == operator } }
                ?.let { PythonSourceValue.Unary(operator, it) }
        }
    }
}

private fun ProofValueKind.isWaitingKind(): Boolean = this in setOf(ProofValueKind.IMAGE_WAIT,
    ProofValueKind.COLOR_WAIT, ProofValueKind.TEXT_WAIT, ProofValueKind.IMAGES_WAIT)

/** Keep the original numeric wait projection for its original literal form. */
private fun ProofValueDraft.isLegacyTimeout(): Boolean = kind == ProofValueKind.DECIMAL && decimal.nonnegativeDouble() != null

private fun ProofValueDraft.toDurationValue(entryResults: List<PythonSourceEntryResult>? = null): PythonSourceValue? =
    toValue(entryResults)?.takeUnless { value ->
        value is PythonSourceValue.DecimalLiteral && value.value < 0.0 ||
            value is PythonSourceValue.IntegerLiteral && value.value < 0
    }

private fun ProofValueDraft.withinWaitBounds(): Boolean = withinBounds() &&
    (isLegacyTimeout() || nodeCount + 2 <= 64 && depth + 1 <= 8)

private fun ProofValueDraft.toWaitValue(
    detection: PythonSourceValue,
    entryResults: List<PythonSourceEntryResult>? = null,
): PythonSourceValue? {
    if (!withinWaitBounds()) return null
    val duration = toDurationValue(entryResults) ?: return null
    if (duration !is PythonSourceValue.DecimalLiteral) return PythonSourceValue.WaitValue(detection, duration)
    return when (detection) {
        is PythonSourceValue.ImageCheck -> PythonSourceValue.ImageWait(detection.targetId, duration.value,
            detection.threshold, detection.region)
        is PythonSourceValue.ColorCheck -> PythonSourceValue.ColorWait(detection.targetId, duration.value,
            detection.threshold, detection.region)
        is PythonSourceValue.TextCheck -> PythonSourceValue.TextWait(detection.targetId, duration.value,
            detection.minSimilarity, detection.region)
        is PythonSourceValue.ImagesCheck -> PythonSourceValue.ImagesWait(detection.condition, duration.value)
        else -> null
    }
}

private fun ProofValueKind.isBinaryKind(): Boolean =
    this in setOf(ProofValueKind.ARITHMETIC, ProofValueKind.COMPARISON, ProofValueKind.LOGIC)

private data class ProofOperator(val value: String, val label: Int)

private fun proofOperators(kind: ProofValueKind): List<ProofOperator> = when (kind) {
    ProofValueKind.ARITHMETIC -> listOf(
        ProofOperator("+", R.string.control_flow_authoring_proof_add),
        ProofOperator("-", R.string.control_flow_authoring_proof_subtract),
        ProofOperator("*", R.string.control_flow_authoring_proof_multiply),
        ProofOperator("/", R.string.control_flow_authoring_proof_divide),
        ProofOperator("//", R.string.control_flow_authoring_proof_floor_divide),
        ProofOperator("%", R.string.control_flow_authoring_proof_remainder),
        ProofOperator("**", R.string.control_flow_authoring_proof_power),
    )
    ProofValueKind.COMPARISON -> listOf(
        ProofOperator("==", R.string.control_flow_authoring_proof_equal),
        ProofOperator("!=", R.string.control_flow_authoring_proof_not_equal),
        ProofOperator("<", R.string.control_flow_authoring_proof_less),
        ProofOperator("<=", R.string.control_flow_authoring_proof_less_equal),
        ProofOperator(">", R.string.control_flow_authoring_proof_greater),
        ProofOperator(">=", R.string.control_flow_authoring_proof_greater_equal),
        ProofOperator("is", R.string.control_flow_authoring_proof_is),
        ProofOperator("is not", R.string.control_flow_authoring_proof_is_not),
        ProofOperator("in", R.string.control_flow_authoring_proof_in),
        ProofOperator("not in", R.string.control_flow_authoring_proof_not_in),
    )
    ProofValueKind.LOGIC -> listOf(
        ProofOperator("and", R.string.control_flow_authoring_proof_and),
        ProofOperator("or", R.string.control_flow_authoring_proof_or),
    )
    ProofValueKind.UNARY -> listOf(
        ProofOperator("not", R.string.control_flow_authoring_proof_not),
        ProofOperator("+", R.string.control_flow_authoring_proof_positive),
        ProofOperator("-", R.string.control_flow_authoring_proof_negative),
    )
    else -> emptyList()
}

private fun PythonSourceRegion?.toProofDraft(): ProofRegionDraft = this?.let {
    ProofRegionDraft(true, it.left.toString(), it.top.toString(), it.right.toString(), it.bottom.toString())
} ?: ProofRegionDraft()

private fun PythonSourceImageCondition.toProofDraft(): ProofImagesConditionDraft = when (this) {
    is PythonSourceImageCondition.Image -> ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.IMAGE, alias = alias, targetId = targetId,
        threshold = threshold?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceImageCondition.Color -> ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.COLOR, alias = alias, targetId = targetId,
        threshold = threshold?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceImageCondition.Text -> ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.TEXT, alias = alias, targetId = targetId,
        minSimilarity = minSimilarity?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceImageCondition.All -> ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.ALL, children = children.map { it.toProofDraft() })
    is PythonSourceImageCondition.Any -> ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.ANY, children = children.map { it.toProofDraft() })
    is PythonSourceImageCondition.Not -> ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.NOT, children = listOf(child.toProofDraft()))
}

/** Re-open the disposable projection using the same form fields as insertion. */
private fun PythonSourceValue.toProofDraft(): ProofValueDraft = when (this) {
    PythonSourceValue.NoneLiteral -> ProofValueDraft(kind = ProofValueKind.NONE)
    is PythonSourceValue.BooleanLiteral -> ProofValueDraft(kind = ProofValueKind.BOOLEAN, boolean = value)
    is PythonSourceValue.IntegerLiteral -> ProofValueDraft(kind = ProofValueKind.INTEGER, integer = value.toString())
    is PythonSourceValue.DecimalLiteral -> ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = value.toString())
    is PythonSourceValue.TextLiteral -> ProofValueDraft(kind = ProofValueKind.TEXT, text = value)
    is PythonSourceValue.ListLiteral -> ProofValueDraft(kind = ProofValueKind.LIST,
        items = items.map { it.toProofDraft() })
    is PythonSourceValue.TupleLiteral -> ProofValueDraft(kind = ProofValueKind.TUPLE,
        items = items.map { it.toProofDraft() })
    is PythonSourceValue.DictionaryLiteral -> ProofValueDraft(kind = ProofValueKind.DICTIONARY,
        entries = entries.map { ProofDictionaryEntryDraft(it.key.toProofDraft(), it.value.toProofDraft()) })
    is PythonSourceValue.ItemAccess -> ProofValueDraft(kind = ProofValueKind.ITEM_ACCESS,
        collection = collection.toProofDraft(), itemKey = key.toProofDraft())
    is PythonSourceValue.Reference -> ProofValueDraft(kind = ProofValueKind.REFERENCE, reference = name)
    is PythonSourceValue.EntryResult -> ProofValueDraft(kind = ProofValueKind.ENTRY_RESULT, entryBinding = binding)
    is PythonSourceValue.Setting -> ProofValueDraft(kind = ProofValueKind.SETTING, settingKey = key)
    is PythonSourceValue.ImageCheck -> ProofValueDraft(kind = ProofValueKind.IMAGE_CHECK, targetId = targetId,
        threshold = threshold?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceValue.ImageWait -> ProofValueDraft(kind = ProofValueKind.IMAGE_WAIT, targetId = targetId,
        timeout = ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = timeoutSeconds.toString()),
        threshold = threshold?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceValue.ColorCheck -> ProofValueDraft(kind = ProofValueKind.COLOR_CHECK, colorTargetId = targetId,
        threshold = threshold?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceValue.ColorWait -> ProofValueDraft(kind = ProofValueKind.COLOR_WAIT, colorTargetId = targetId,
        timeout = ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = timeoutSeconds.toString()),
        threshold = threshold?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceValue.TextCheck -> ProofValueDraft(kind = ProofValueKind.TEXT_CHECK, textTargetId = targetId,
        minSimilarity = minSimilarity?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceValue.TextWait -> ProofValueDraft(kind = ProofValueKind.TEXT_WAIT, textTargetId = targetId,
        timeout = ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = timeoutSeconds.toString()),
        minSimilarity = minSimilarity?.toString().orEmpty(), region = region.toProofDraft())
    is PythonSourceValue.ImagesCheck -> ProofValueDraft(kind = ProofValueKind.IMAGES_CHECK, imagesCondition = condition.toProofDraft())
    is PythonSourceValue.ImagesWait -> ProofValueDraft(kind = ProofValueKind.IMAGES_WAIT,
        imagesCondition = condition.toProofDraft(),
        timeout = ProofValueDraft(kind = ProofValueKind.DECIMAL, decimal = timeoutSeconds.toString()))
    is PythonSourceValue.WaitValue -> detection.toProofDraft().copy(
        kind = when (detection) {
            is PythonSourceValue.ImageCheck -> ProofValueKind.IMAGE_WAIT
            is PythonSourceValue.ColorCheck -> ProofValueKind.COLOR_WAIT
            is PythonSourceValue.TextCheck -> ProofValueKind.TEXT_WAIT
            is PythonSourceValue.ImagesCheck -> ProofValueKind.IMAGES_WAIT
            is PythonSourceValue.FunctionCall -> ProofValueKind.HELPER_CALL_WAIT
            else -> ProofValueKind.IMAGE_WAIT
        },
        timeout = timeout.toProofDraft(),
    )
    is PythonSourceValue.HelperWait -> ProofValueDraft(kind = ProofValueKind.HELPER_WAIT, functionName = name,
        timeout = timeout.toProofDraft())
    is PythonSourceValue.FunctionCall -> ProofValueDraft(kind = ProofValueKind.FUNCTION_CALL, functionName = name,
        arguments = arguments.map { ProofArgumentDraft(value = it.value.toProofDraft(), named = it.name != null,
            name = it.name.orEmpty()) })
    is PythonSourceValue.MethodCall -> ProofValueDraft(kind = ProofValueKind.METHOD_CALL, methodName = method,
        receiver = receiver.toProofDraft(),
        arguments = arguments.map { ProofArgumentDraft(value = it.value.toProofDraft(), named = it.name != null,
            name = it.name.orEmpty()) })
    is PythonSourceValue.Binary -> ProofValueDraft(
        kind = when (operator) {
            "and", "or" -> ProofValueKind.LOGIC
            "==", "!=", "<", "<=", ">", ">=", "is", "is not", "in", "not in" -> ProofValueKind.COMPARISON
            else -> ProofValueKind.ARITHMETIC
        },
        operator = operator, left = left.toProofDraft(), right = right.toProofDraft(),
    )
    is PythonSourceValue.Unary -> ProofValueDraft(kind = ProofValueKind.UNARY, operator = operator, operand = operand.toProofDraft())
}

private fun List<ProofValueDraft>.valuesWithinBounds(): Boolean =
    sumOf { it.nodeCount } <= 64 && all { it.withinBounds() }

private fun List<ProofValueDraft>.toBoundedValues(entryResults: List<PythonSourceEntryResult>? = null): List<PythonSourceValue>? {
    if (!valuesWithinBounds()) return null
    return map { it.toValue(entryResults) ?: return null }
}

/** Keep collection rows readable without opening every nested value editor at once. */
@Composable
private fun ProofValueDraft.collectionSummary(): String {
    val summary = when (kind) {
        ProofValueKind.BOOLEAN -> if (boolean) "True" else "False"
        ProofValueKind.INTEGER -> integer
        ProofValueKind.DECIMAL -> decimal
        ProofValueKind.TEXT -> text
        ProofValueKind.REFERENCE -> reference
        ProofValueKind.ENTRY_RESULT -> LocalProofEntryResults.current.firstOrNull { it.binding == entryBinding }?.label ?: entryBinding
        ProofValueKind.SETTING -> settingKey
        ProofValueKind.FUNCTION_CALL -> functionName
        ProofValueKind.HELPER_WAIT, ProofValueKind.HELPER_CALL_WAIT -> functionName
        ProofValueKind.METHOD_CALL -> methodName
        else -> stringResource(kind.label)
    }.replace('\n', ' ').replace('\r', ' ').ifBlank { stringResource(kind.label) }
    return if (summary.length > 32) summary.take(32) + "…" else summary
}

@Composable
private fun ProofGestureValueEditor(
    draft: ProofValueDraft,
    onChange: (ProofValueDraft) -> Unit,
    label: Int,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    canReplace: (ProofValueDraft) -> Boolean = { it.withinBounds() },
) {
    ProofNestedForm {
        Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
        ProofValueEditor(draft, onChange, imageTargets, colorTargets, textTargets, settings, canReplace = canReplace)
    }
}

@Composable
private fun ProofGestureDurationEditor(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    draft: ProofValueDraft,
    onChange: (ProofValueDraft) -> Unit,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    notice: Int,
    canReplace: (ProofValueDraft) -> Boolean = { it.withinBounds() },
) {
    ProofCheck(enabled, onEnabledChange, R.string.gesture_authoring_proof_custom_duration)
    Text(stringResource(notice), style = MaterialTheme.typography.bodySmall)
    if (enabled) ProofGestureValueEditor(draft, onChange, R.string.gesture_authoring_proof_duration,
        imageTargets, colorTargets, textTargets, settings, canReplace)
}

@Composable
private fun ProofWaitTimeoutEditor(
    draft: ProofValueDraft,
    onChange: (ProofValueDraft) -> Unit,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    canReplace: (ProofValueDraft) -> Boolean = { it.withinWaitBounds() },
) {
    val entryResults = LocalProofEntryResults.current
    ProofNestedForm {
        Text(stringResource(R.string.source_structure_proof_timeout), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.operation_value_authoring_proof_timeout_notice), style = MaterialTheme.typography.bodySmall)
        ProofValueEditor(draft, onChange, imageTargets, colorTargets, textTargets, settings,
            canReplace = canReplace)
        if (!canReplace(draft) || draft.toDurationValue(entryResults) == null) {
            Text(stringResource(R.string.operation_value_authoring_proof_duration_invalid), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ProofValueEditor(
    draft: ProofValueDraft,
    onChange: (ProofValueDraft) -> Unit,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    literalOnly: Boolean = false,
    canReplace: (ProofValueDraft) -> Boolean = { it.withinBounds() },
    allowedKinds: Set<ProofValueKind>? = null,
) {
    val entryResults = LocalProofEntryResults.current
    Text(stringResource(R.string.source_structure_proof_value_type), style = MaterialTheme.typography.titleSmall)
    ProofValueKind.entries.filter { (!literalOnly || it in proofDefaultValueKinds) &&
        (allowedKinds == null || it in allowedKinds) &&
        (it != ProofValueKind.ENTRY_RESULT || entryResults.isNotEmpty()) }.chunked(2).forEach { options ->
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { option ->
                val replacement = draft.changeKind(option).copy(
                    colorTargetId = draft.colorTargetId.ifBlank { colorTargets.firstOrNull()?.first.orEmpty() },
                    textTargetId = draft.textTargetId.ifBlank { textTargets.firstOrNull()?.first.orEmpty() },
                    entryBinding = draft.entryBinding.takeIf { binding -> entryResults.any { it.binding == binding } }
                        ?: entryResults.firstOrNull()?.binding.orEmpty(),
                    imagesCondition = if ((colorTargets.isNotEmpty() || textTargets.isNotEmpty()) &&
                        option in listOf(ProofValueKind.IMAGES_CHECK, ProofValueKind.IMAGES_WAIT) &&
                        draft.imagesCondition.leaves().all { it.targetId.isBlank() }) {
                        defaultImagesCondition(imageTargets, colorTargets, textTargets)
                    } else draft.imagesCondition,
                )
                TextButton(enabled = draft.kind != option && canReplace(replacement), onClick = { onChange(replacement) }) {
                    Text(stringResource(option.label))
                }
            }
        }
    }
    Text(stringResource(draft.kind.label), style = MaterialTheme.typography.labelMedium)
    when (draft.kind) {
        ProofValueKind.NONE -> Text(stringResource(R.string.function_authoring_proof_none_notice),
            style = MaterialTheme.typography.bodySmall)
        ProofValueKind.BOOLEAN -> ProofCheck(draft.boolean, { onChange(draft.copy(boolean = it)) },
            R.string.source_structure_proof_condition)
        ProofValueKind.INTEGER -> ProofField(draft.integer, { onChange(draft.copy(integer = it)) },
            R.string.source_structure_proof_value_integer, draft.toValue() == null)
        ProofValueKind.DECIMAL -> ProofField(draft.decimal, { onChange(draft.copy(decimal = it)) },
            R.string.source_structure_proof_value_decimal, draft.toValue() == null)
        ProofValueKind.TEXT -> ProofField(draft.text, { onChange(draft.copy(text = it)) },
            R.string.source_structure_proof_value_text)
        ProofValueKind.LIST, ProofValueKind.TUPLE -> {
            var expandedItem by remember(draft.kind) { mutableStateOf<Int?>(null) }
            Text(stringResource(if (draft.kind == ProofValueKind.LIST)
                R.string.collection_authoring_proof_list_notice else R.string.collection_authoring_proof_tuple_notice),
                style = MaterialTheme.typography.bodySmall)
            if (draft.items.isEmpty()) Text(stringResource(R.string.collection_authoring_proof_empty_items),
                style = MaterialTheme.typography.bodySmall)
            draft.items.forEachIndexed { index, item ->
                fun replacing(next: ProofValueDraft) = draft.copy(items = draft.items.mapIndexed { position, old ->
                    if (position == index) next else old
                })
                TextButton(onClick = { expandedItem = index.takeUnless { expandedItem == index } }) {
                    Text(stringResource(R.string.collection_authoring_proof_item, index + 1, item.collectionSummary()))
                }
                if (expandedItem == index) ProofNestedForm {
                    ProofValueEditor(item, { onChange(replacing(it)) }, imageTargets, colorTargets, textTargets, settings,
                        canReplace = { canReplace(replacing(it)) })
                    TextButton(onClick = {
                        expandedItem = null
                        onChange(draft.copy(items = draft.items.filterIndexed { position, _ -> position != index }))
                    }) { Text(stringResource(R.string.collection_authoring_proof_remove_item)) }
                }
            }
            val added = draft.copy(items = draft.items + ProofValueDraft(kind = ProofValueKind.TEXT, text = "Item"))
            TextButton(enabled = canReplace(added), onClick = {
                expandedItem = draft.items.size
                onChange(added)
            }) {
                Text(stringResource(R.string.collection_authoring_proof_add_item))
            }
            Text(stringResource(R.string.control_flow_authoring_proof_expression_limits, draft.nodeCount, draft.depth),
                style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.DICTIONARY -> {
            var expandedEntry by remember { mutableStateOf<Int?>(null) }
            var editingKey by remember { mutableStateOf(false) }
            Text(stringResource(R.string.collection_authoring_proof_dictionary_notice),
                style = MaterialTheme.typography.bodySmall)
            if (draft.entries.isEmpty()) Text(stringResource(R.string.collection_authoring_proof_empty_entries),
                style = MaterialTheme.typography.bodySmall)
            draft.entries.forEachIndexed { index, entry ->
                fun replacing(next: ProofDictionaryEntryDraft) = draft.copy(entries = draft.entries.mapIndexed { position, old ->
                    if (position == index) next else old
                })
                TextButton(onClick = {
                    expandedEntry = index.takeUnless { expandedEntry == index }
                    editingKey = false
                }) {
                    Text(stringResource(R.string.collection_authoring_proof_entry, index + 1, entry.key.collectionSummary()))
                }
                if (expandedEntry == index) ProofNestedForm {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(enabled = !editingKey, onClick = { editingKey = true }) {
                            Text(stringResource(R.string.collection_authoring_proof_edit_key, entry.key.collectionSummary()))
                        }
                        TextButton(enabled = editingKey, onClick = { editingKey = false }) {
                            Text(stringResource(R.string.collection_authoring_proof_edit_value, entry.value.collectionSummary()))
                        }
                    }
                    Text(stringResource(if (editingKey) R.string.collection_authoring_proof_key
                        else R.string.collection_authoring_proof_value), style = MaterialTheme.typography.titleSmall)
                    fun changingPart(next: ProofValueDraft) = replacing(if (editingKey) entry.copy(key = next)
                        else entry.copy(value = next))
                    key(editingKey) {
                        ProofValueEditor(if (editingKey) entry.key else entry.value, { onChange(changingPart(it)) },
                            imageTargets, colorTargets, textTargets, settings,
                            canReplace = { canReplace(changingPart(it)) })
                    }
                    TextButton(onClick = {
                        expandedEntry = null
                        onChange(draft.copy(entries = draft.entries.filterIndexed { position, _ -> position != index }))
                    }) { Text(stringResource(R.string.collection_authoring_proof_remove_entry)) }
                }
            }
            val added = draft.copy(entries = draft.entries + ProofDictionaryEntryDraft(
                key = ProofValueDraft(kind = ProofValueKind.TEXT, text = "key${draft.entries.size + 1}"),
                value = ProofValueDraft(kind = ProofValueKind.TEXT),
            ))
            TextButton(enabled = canReplace(added), onClick = {
                expandedEntry = draft.entries.size
                editingKey = true
                onChange(added)
            }) {
                Text(stringResource(R.string.collection_authoring_proof_add_entry))
            }
            Text(stringResource(R.string.control_flow_authoring_proof_expression_limits, draft.nodeCount, draft.depth),
                style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.ITEM_ACCESS -> {
            Text(stringResource(R.string.collection_authoring_proof_item_access_notice),
                style = MaterialTheme.typography.bodySmall)
            listOf(draft.collection to R.string.collection_authoring_proof_collection,
                draft.itemKey to R.string.collection_authoring_proof_key_or_index).forEachIndexed { index, (value, label) ->
                value?.let {
                    fun replacing(next: ProofValueDraft) = if (index == 0) draft.copy(collection = next)
                        else draft.copy(itemKey = next)
                    ProofNestedForm {
                        Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
                        ProofValueEditor(value, { onChange(replacing(it)) }, imageTargets, colorTargets, textTargets, settings,
                            canReplace = { canReplace(replacing(it)) })
                    }
                }
            }
            Text(stringResource(R.string.control_flow_authoring_proof_expression_limits, draft.nodeCount, draft.depth),
                style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.REFERENCE -> {
            ProofField(draft.reference, { onChange(draft.copy(reference = it)) },
                R.string.source_structure_proof_variable_name, !draft.reference.isPythonProofIdentifier())
            Text(stringResource(R.string.source_structure_proof_reference_notice), style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.ENTRY_RESULT -> {
            Text(stringResource(R.string.operation_value_authoring_proof_entry_notice), style = MaterialTheme.typography.bodySmall)
            entryResults.forEach { result ->
                TextButton(enabled = draft.entryBinding != result.binding,
                    onClick = { onChange(draft.copy(entryBinding = result.binding)) }) {
                    Text(result.label ?: result.binding)
                }
            }
            entryResults.firstOrNull { it.binding == draft.entryBinding }?.let { result ->
                Text(result.label ?: result.binding, style = MaterialTheme.typography.labelMedium)
            } ?: Text(stringResource(R.string.operation_value_authoring_proof_no_entry),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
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
        ProofValueKind.IMAGE_CHECK, ProofValueKind.IMAGE_WAIT,
        ProofValueKind.COLOR_CHECK, ProofValueKind.COLOR_WAIT,
        ProofValueKind.TEXT_CHECK, ProofValueKind.TEXT_WAIT -> {
            val isColor = draft.kind == ProofValueKind.COLOR_CHECK || draft.kind == ProofValueKind.COLOR_WAIT
            val isText = draft.kind == ProofValueKind.TEXT_CHECK || draft.kind == ProofValueKind.TEXT_WAIT
            val isWait = draft.kind == ProofValueKind.IMAGE_WAIT || draft.kind == ProofValueKind.COLOR_WAIT ||
                draft.kind == ProofValueKind.TEXT_WAIT
            ProofTargetPicker(if (isText) draft.textTargetId else if (isColor) draft.colorTargetId else draft.targetId,
                { onChange(if (isText) draft.copy(textTargetId = it)
                    else if (isColor) draft.copy(colorTargetId = it) else draft.copy(targetId = it)) },
                if (isText) textTargets else if (isColor) colorTargets else imageTargets, isColor, isText)
            if (isText) ProofTextSimilarityField(draft.minSimilarity, { onChange(draft.copy(minSimilarity = it)) })
            else ProofThresholdField(draft.threshold, { onChange(draft.copy(threshold = it)) }, isColor)
            ProofRegionEditor(draft.region, { onChange(draft.copy(region = it)) })
            if (isWait) {
                ProofWaitTimeoutEditor(draft.timeoutDraft, { onChange(draft.copy(timeout = it)) },
                    imageTargets, colorTargets, textTargets, settings,
                    canReplace = { canReplace(draft.copy(timeout = it)) })
            }
            Text(stringResource(if (isText && isWait) R.string.text_authoring_proof_wait_notice
                else if (isText) R.string.text_authoring_proof_check_notice
                else if (isColor && isWait) R.string.color_authoring_proof_wait_notice
                else if (isColor) R.string.color_authoring_proof_check_notice
                else if (isWait) R.string.source_structure_proof_wait_value_notice
                else R.string.source_structure_proof_check_value_notice), style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.IMAGES_CHECK, ProofValueKind.IMAGES_WAIT -> {
            ProofImagesConditionEditor(draft.imagesCondition, { onChange(draft.copy(imagesCondition = it)) }, imageTargets, colorTargets, textTargets)
            if (draft.kind == ProofValueKind.IMAGES_WAIT) {
                ProofWaitTimeoutEditor(draft.timeoutDraft, { onChange(draft.copy(timeout = it)) },
                    imageTargets, colorTargets, textTargets, settings,
                    canReplace = { canReplace(draft.copy(timeout = it)) })
            }
            Text(stringResource(if (draft.imagesCondition.hasText) R.string.text_authoring_proof_mixed_value_notice
                else if (draft.imagesCondition.hasColors) R.string.color_authoring_proof_mixed_value_notice
                else R.string.combined_condition_proof_value_notice),
                style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.HELPER_WAIT, ProofValueKind.HELPER_CALL_WAIT -> {
            ProofField(draft.functionName, { onChange(draft.copy(functionName = it)) },
                R.string.condition_helper_authoring_name, !draft.functionName.isPythonProofIdentifier())
            if (draft.kind == ProofValueKind.HELPER_CALL_WAIT) {
                ProofArgumentsEditor(draft.arguments, { onChange(draft.copy(arguments = it)) },
                    imageTargets, colorTargets, textTargets, settings,
                    canReplace = { canReplace(draft.copy(arguments = it)) })
            }
            ProofWaitTimeoutEditor(draft.timeoutDraft, { onChange(draft.copy(timeout = it)) },
                imageTargets, colorTargets, textTargets, settings,
                canReplace = { canReplace(draft.copy(timeout = it)) })
            Text(stringResource(if (draft.kind == ProofValueKind.HELPER_WAIT) R.string.condition_helper_authoring_wait_notice
                else R.string.condition_helper_authoring_inline_notice), style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.FUNCTION_CALL -> {
            ProofField(draft.functionName, { onChange(draft.copy(functionName = it)) },
                R.string.source_structure_proof_function_name, !draft.functionName.isPythonProofIdentifier())
            ProofArgumentsEditor(draft.arguments, { onChange(draft.copy(arguments = it)) }, imageTargets, colorTargets, textTargets, settings,
                canReplace = { canReplace(draft.copy(arguments = it)) })
            Text(stringResource(R.string.function_authoring_proof_call_notice), style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.METHOD_CALL -> {
            ProofField(draft.methodName, { onChange(draft.copy(methodName = it)) },
                R.string.method_call_authoring_proof_name, !draft.methodName.isPythonProofIdentifier(allowReservedMacro = true))
            draft.receiver?.let { receiver ->
                ProofNestedForm {
                    Text(stringResource(R.string.method_call_authoring_proof_receiver), style = MaterialTheme.typography.titleSmall)
                    ProofValueEditor(receiver, { onChange(draft.copy(receiver = it)) },
                        imageTargets, colorTargets, textTargets, settings,
                        canReplace = { canReplace(draft.copy(receiver = it)) })
                }
            }
            ProofArgumentsEditor(draft.arguments, { onChange(draft.copy(arguments = it)) },
                imageTargets, colorTargets, textTargets, settings,
                canReplace = { canReplace(draft.copy(arguments = it)) })
            Text(stringResource(R.string.method_call_authoring_proof_notice), style = MaterialTheme.typography.bodySmall)
        }
        ProofValueKind.ARITHMETIC, ProofValueKind.COMPARISON, ProofValueKind.LOGIC, ProofValueKind.UNARY -> {
            proofOperators(draft.kind).chunked(2).forEach { options ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    options.forEach { option ->
                        TextButton(enabled = draft.operator != option.value,
                            onClick = { onChange(draft.copy(operator = option.value)) }) {
                            Text(stringResource(option.label))
                        }
                    }
                }
            }
            proofOperators(draft.kind).firstOrNull { it.value == draft.operator }?.let {
                Text(stringResource(it.label), style = MaterialTheme.typography.labelMedium)
            }
            if (draft.kind == ProofValueKind.UNARY) {
                draft.operand?.let { operand ->
                    ProofNestedForm {
                        Text(stringResource(R.string.control_flow_authoring_proof_operand), style = MaterialTheme.typography.titleSmall)
                        ProofValueEditor(operand, { onChange(draft.copy(operand = it)) },
                            imageTargets, colorTargets, textTargets, settings,
                            canReplace = { canReplace(draft.copy(operand = it)) })
                    }
                }
            } else {
                listOf(draft.left to R.string.control_flow_authoring_proof_left,
                    draft.right to R.string.control_flow_authoring_proof_right).forEachIndexed { index, (operand, label) ->
                    operand?.let {
                        fun replacing(next: ProofValueDraft) = if (index == 0) draft.copy(left = next) else draft.copy(right = next)
                        ProofNestedForm {
                            Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
                            ProofValueEditor(operand, { onChange(replacing(it)) },
                                imageTargets, colorTargets, textTargets, settings,
                                canReplace = { canReplace(replacing(it)) })
                        }
                    }
                }
            }
            Text(stringResource(R.string.control_flow_authoring_proof_expression_limits, draft.nodeCount, draft.depth),
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (draft.toValue(entryResults) == null) {
        Text(stringResource(R.string.source_structure_proof_value_invalid), style = MaterialTheme.typography.bodySmall)
    }
}

private data class ProofParameterDraft(
    val name: String,
    val hasDefault: Boolean = false,
    val defaultValue: ProofValueDraft = ProofValueDraft(kind = ProofValueKind.NONE),
)

private data class ProofDictionaryEntryDraft(
    val key: ProofValueDraft,
    val value: ProofValueDraft,
)

private data class ProofArgumentDraft(
    val value: ProofValueDraft = ProofValueDraft(kind = ProofValueKind.TEXT),
    val named: Boolean = false,
    val name: String = "",
)

private fun List<ProofParameterDraft>.parametersWithinBounds(): Boolean = size <= 64 &&
    filter { it.hasDefault }.map { it.defaultValue }.valuesWithinBounds()

private fun List<ProofParameterDraft>.toParameters(entryResults: List<PythonSourceEntryResult>? = null): List<PythonSourceParameter>? {
    if (!parametersWithinBounds() || any { !it.name.isPythonProofIdentifier() } ||
        map { it.name.normalizedPythonName() }.distinct().size != size) return null
    var sawDefault = false
    val result = mutableListOf<PythonSourceParameter>()
    for (parameter in this) {
        if (parameter.hasDefault) {
            sawDefault = true
            val value = parameter.defaultValue.toValue(entryResults) ?: return null
            result += PythonSourceParameter(parameter.name, value)
        } else {
            if (sawDefault) return null
            result += PythonSourceParameter(parameter.name)
        }
    }
    return result
}

private fun List<ProofArgumentDraft>.argumentsWithinBounds(): Boolean = size <= 64 &&
    1 + sumOf { it.value.nodeCount } <= 64 && 1 + (maxOfOrNull { it.value.depth } ?: 0) <= 8

private fun List<ProofArgumentDraft>.toArguments(entryResults: List<PythonSourceEntryResult>? = null): List<PythonSourceArgument>? {
    if (!argumentsWithinBounds()) return null
    val keywordNames = mutableSetOf<String>()
    var sawNamed = false
    return map { argument ->
        val name = if (argument.named) {
            sawNamed = true
            if (!argument.name.isPythonProofIdentifier() || !keywordNames.add(argument.name.normalizedPythonName())) {
                return null
            }
            argument.name
        } else {
            if (sawNamed) return null
            null
        }
        PythonSourceArgument(argument.value.toValue(entryResults) ?: return null, name)
    }
}

@Composable
private fun ProofParametersEditor(
    parameters: List<ProofParameterDraft>,
    onChange: (List<ProofParameterDraft>) -> Unit,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
) {
    Text(stringResource(R.string.function_authoring_proof_parameters), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.function_authoring_proof_parameters_notice), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.function_parameters_authoring_proof_defaults_notice), style = MaterialTheme.typography.bodySmall)
    parameters.forEachIndexed { index, parameter ->
        fun replacing(replacement: ProofParameterDraft) = parameters.mapIndexed { position, old ->
            if (position == index) replacement else old
        }
        ProofNestedForm {
            Text(stringResource(R.string.function_authoring_proof_parameter_number, index + 1),
                style = MaterialTheme.typography.labelMedium)
            ProofField(parameter.name, { onChange(replacing(parameter.copy(name = it))) },
                R.string.function_authoring_proof_parameter_name, !parameter.name.isPythonProofIdentifier() ||
                    parameters.count { it.name.normalizedPythonName() == parameter.name.normalizedPythonName() } > 1)
            ProofCheck(parameter.hasDefault, { onChange(replacing(parameter.copy(hasDefault = it))) },
                R.string.function_authoring_proof_has_default)
            if (parameter.hasDefault) ProofValueEditor(parameter.defaultValue,
                { onChange(replacing(parameter.copy(defaultValue = it))) }, imageTargets, colorTargets, textTargets, settings,
                canReplace = { replacing(parameter.copy(defaultValue = it)).parametersWithinBounds() })
            TextButton(onClick = { onChange(parameters.filterIndexed { position, _ -> position != index }) }) {
                Text(stringResource(R.string.function_authoring_proof_remove_parameter))
            }
        }
    }
    TextButton(enabled = parameters.size < 64 && (!parameters.any { it.hasDefault } ||
        parameters.filter { it.hasDefault }.sumOf { it.defaultValue.nodeCount } < 64), onClick = {
        var index = 1
        val names = parameters.map { it.name.normalizedPythonName() }
        while ("parameter_$index" in names) index++
        onChange(parameters + ProofParameterDraft("parameter_$index", hasDefault = parameters.any { it.hasDefault }))
    }) { Text(stringResource(R.string.function_authoring_proof_add_parameter)) }
    if (parameters.toParameters(LocalProofEntryResults.current) == null) {
        Text(stringResource(R.string.function_authoring_proof_parameters_invalid), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProofArgumentsEditor(
    arguments: List<ProofArgumentDraft>,
    onChange: (List<ProofArgumentDraft>) -> Unit,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    canReplace: (List<ProofArgumentDraft>) -> Boolean,
) {
    Text(stringResource(R.string.function_authoring_proof_arguments), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.function_authoring_proof_arguments_notice), style = MaterialTheme.typography.bodySmall)
    arguments.forEachIndexed { index, argument ->
        fun replacing(replacement: ProofArgumentDraft) = arguments.mapIndexed { position, old ->
            if (position == index) replacement else old
        }
        ProofNestedForm {
            Text(stringResource(R.string.function_authoring_proof_argument_number, index + 1),
                style = MaterialTheme.typography.labelMedium)
            ProofCheck(argument.named, { onChange(replacing(argument.copy(named = it))) },
                R.string.function_authoring_proof_named_argument)
            if (argument.named) ProofField(argument.name, { onChange(replacing(argument.copy(name = it))) },
                R.string.function_authoring_proof_parameter_name, !argument.name.isPythonProofIdentifier() ||
                    arguments.count { it.named && it.name.normalizedPythonName() == argument.name.normalizedPythonName() } > 1)
            ProofValueEditor(argument.value, { onChange(replacing(argument.copy(value = it))) }, imageTargets, colorTargets, textTargets, settings,
                canReplace = { value -> canReplace(replacing(argument.copy(value = value))) })
            TextButton(onClick = { onChange(arguments.filterIndexed { position, _ -> position != index }) }) {
                Text(stringResource(R.string.function_authoring_proof_remove_argument))
            }
        }
    }
    val appended = arguments + ProofArgumentDraft(named = arguments.any { it.named })
    TextButton(enabled = arguments.size < 64 && canReplace(appended), onClick = { onChange(appended) }) {
        Text(stringResource(R.string.function_authoring_proof_add_argument))
    }
    if (arguments.toArguments(LocalProofEntryResults.current) == null) {
        Text(stringResource(R.string.function_authoring_proof_arguments_invalid), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProofNestedForm(content: @Composable () -> Unit) {
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    Column(Modifier.fillMaxWidth().drawBehind {
        drawLine(guideColor, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1.dp.toPx())
    }.padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        content()
    }
}

private fun String.normalizedPythonName(): String = Normalizer.normalize(this, Normalizer.Form.NFKC)

/** Catch invalid form names early; trusted Python parsing remains the final authority. */
private fun String.isPythonProofIdentifier(allowReservedMacro: Boolean = false): Boolean {
    val normalized = normalizedPythonName()
    if (normalized.isEmpty() || (!allowReservedMacro && normalized == "macro") || normalized in pythonProofKeywords) return false
    val points = normalized.codePoints().toArray()
    fun starts(point: Int): Boolean = point == '_'.code || Character.isUnicodeIdentifierStart(point) ||
        point in setOf(0x2118, 0x212E, 0x309B, 0x309C)
    fun continues(point: Int): Boolean = starts(point) ||
        (Character.isUnicodeIdentifierPart(point) && !Character.isIdentifierIgnorable(point)) ||
        point == 0x00B7 || point == 0x0387 || point in 0x1369..0x1371 || point == 0x19DA
    return starts(points.first()) && points.drop(1).all(::continues)
}

private val pythonProofKeywords = setOf("False", "None", "True", "and", "as", "assert", "async", "await", "break",
    "class", "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import",
    "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield")

private enum class ProofImagesConditionKind(val label: Int) {
    IMAGE(R.string.combined_condition_proof_image),
    COLOR(R.string.color_authoring_proof_visible),
    TEXT(R.string.text_authoring_proof_visible),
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
    val minSimilarity: String = "",
    val region: ProofRegionDraft = ProofRegionDraft(),
    val children: List<ProofImagesConditionDraft> = emptyList(),
) {
    val nodeCount: Int get() = 1 + children.sumOf { it.nodeCount }
    val depth: Int get() = 1 + (children.maxOfOrNull { it.depth } ?: 0)
    val isLeaf: Boolean get() = kind in listOf(ProofImagesConditionKind.IMAGE, ProofImagesConditionKind.COLOR, ProofImagesConditionKind.TEXT)
    val hasColors: Boolean get() = leaves().any { it.kind == ProofImagesConditionKind.COLOR }
    val hasText: Boolean get() = leaves().any { it.kind == ProofImagesConditionKind.TEXT }

    fun leaves(): List<ProofImagesConditionDraft> = if (isLeaf) listOf(this)
        else children.flatMap { it.leaves() }

    fun withinBounds(): Boolean = nodeCount <= 64 && depth <= 8

    fun toCondition(): PythonSourceImageCondition? {
        if (!withinBounds()) return null
        val leaves = leaves()
        if (leaves.isEmpty() || leaves.any {
                it.alias.isBlank() || it.targetId.isBlank() ||
                    (if (it.kind == ProofImagesConditionKind.TEXT)
                        it.minSimilarity.isNotBlank() && it.minSimilarity.textSimilarityOverride() == null
                    else it.threshold.isNotBlank() && it.threshold.imageThresholdOverride() == null) || !it.region.isValid
            } || leaves.map { it.alias }.distinct().size != leaves.size) return null
        return toConditionNode()
    }

    private fun toConditionNode(): PythonSourceImageCondition? = when (kind) {
        ProofImagesConditionKind.IMAGE -> PythonSourceImageCondition.Image(alias, targetId,
            threshold.imageThresholdOverride(), region.toRegion())
        ProofImagesConditionKind.COLOR -> PythonSourceImageCondition.Color(alias, targetId,
            threshold.imageThresholdOverride(), region.toRegion())
        ProofImagesConditionKind.TEXT -> PythonSourceImageCondition.Text(alias, targetId,
            minSimilarity.textSimilarityOverride(), region.toRegion())
        ProofImagesConditionKind.ALL, ProofImagesConditionKind.ANY -> {
            val converted = children.map { it.toConditionNode() }
            if (converted.isEmpty() || converted.any { it == null }) null
            else if (kind == ProofImagesConditionKind.ALL) PythonSourceImageCondition.All(converted.filterNotNull())
            else PythonSourceImageCondition.Any(converted.filterNotNull())
        }
        ProofImagesConditionKind.NOT -> children.singleOrNull()?.toConditionNode()?.let { PythonSourceImageCondition.Not(it) }
    }

    fun changeKind(next: ProofImagesConditionKind, targets: List<Pair<String, String>>): ProofImagesConditionDraft = when {
        next == kind -> this
        next in listOf(ProofImagesConditionKind.IMAGE, ProofImagesConditionKind.COLOR, ProofImagesConditionKind.TEXT) ->
            leaves().firstOrNull { it.kind == next } ?: if (isLeaf) copy(kind = next,
                targetId = targets.firstOrNull()?.first.orEmpty(), children = emptyList())
            else ProofImagesConditionDraft(kind = next, targetId = targets.firstOrNull()?.first.orEmpty())
        next == ProofImagesConditionKind.NOT -> ProofImagesConditionDraft(kind = next, children = listOf(this))
        kind == ProofImagesConditionKind.ALL || kind == ProofImagesConditionKind.ANY -> copy(kind = next)
        else -> ProofImagesConditionDraft(kind = next, children = listOf(this))
    }
}

private fun defaultImagesCondition(
    targets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>> = emptyList(),
    textTargets: List<Pair<String, String>> = emptyList(),
): ProofImagesConditionDraft {
    if (targets.isEmpty() && colorTargets.isEmpty() && textTargets.isNotEmpty()) return ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.TEXT, alias = "text_1", targetId = textTargets.first().first)
    if (targets.isEmpty() && colorTargets.isNotEmpty()) return ProofImagesConditionDraft(
        kind = ProofImagesConditionKind.COLOR, alias = "color_1", targetId = colorTargets.first().first)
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
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
) {
    Text(stringResource(if (draft.hasText) R.string.text_authoring_proof_mixed_screen_notice
        else if (draft.hasColors) R.string.color_authoring_proof_mixed_screen_notice
        else R.string.combined_condition_proof_screen_notice), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.combined_condition_proof_limits, draft.nodeCount, draft.depth),
        style = MaterialTheme.typography.bodySmall)
    val aliases = draft.leaves().map { it.alias }
    ProofImagesConditionNode(
        draft = draft,
        onChange = { if (it.withinBounds()) onChange(it) },
        canReplace = { it.withinBounds() },
        targets = targets,
        colorTargets = colorTargets,
        textTargets = textTargets,
        aliases = aliases,
        newLeaf = { kind ->
            val prefix = if (kind == ProofImagesConditionKind.TEXT) "text"
                else if (kind == ProofImagesConditionKind.COLOR) "color" else "image"
            val candidates = if (kind == ProofImagesConditionKind.TEXT) textTargets
                else if (kind == ProofImagesConditionKind.COLOR) colorTargets else targets
            var index = 1
            while ("${prefix}_$index" in aliases) index++
            ProofImagesConditionDraft(kind = kind, alias = "${prefix}_$index",
                targetId = candidates.firstOrNull()?.first.orEmpty())
        },
    )
    if (draft.toCondition() == null) {
        Text(stringResource(if (draft.hasText) R.string.text_authoring_proof_mixed_invalid
            else if (draft.hasColors) R.string.color_authoring_proof_mixed_invalid
            else R.string.combined_condition_proof_invalid), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProofImagesConditionNode(
    draft: ProofImagesConditionDraft,
    onChange: (ProofImagesConditionDraft) -> Unit,
    canReplace: (ProofImagesConditionDraft) -> Boolean,
    targets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    aliases: List<String>,
    newLeaf: (ProofImagesConditionKind) -> ProofImagesConditionDraft,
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
                    val replacement = draft.changeKind(option,
                        if (option == ProofImagesConditionKind.TEXT) textTargets
                            else if (option == ProofImagesConditionKind.COLOR) colorTargets else targets)
                    TextButton(enabled = draft.kind != option && canReplace(replacement),
                        onClick = { onChange(replacement) }) {
                        Text(stringResource(option.label))
                    }
                }
            }
        }
        if (draft.isLeaf) {
            val isColor = draft.kind == ProofImagesConditionKind.COLOR
            val isText = draft.kind == ProofImagesConditionKind.TEXT
            ProofField(draft.alias, { onChange(draft.copy(alias = it)) }, R.string.combined_condition_proof_alias,
                draft.alias.isBlank() || aliases.count { it == draft.alias } > 1)
            ProofTargetPicker(draft.targetId, { onChange(draft.copy(targetId = it)) },
                if (isText) textTargets else if (isColor) colorTargets else targets, isColor, isText)
            if (isText) ProofTextSimilarityField(draft.minSimilarity, { onChange(draft.copy(minSimilarity = it)) })
            else ProofThresholdField(draft.threshold, { onChange(draft.copy(threshold = it)) }, isColor)
            ProofRegionEditor(draft.region, { onChange(draft.copy(region = it)) })
        } else {
            draft.children.forEachIndexed { index, child ->
                fun replacing(replacement: ProofImagesConditionDraft) = draft.copy(
                    children = draft.children.mapIndexed { position, old -> if (position == index) replacement else old },
                )
                ProofImagesConditionNode(child, { onChange(replacing(it)) }, { canReplace(replacing(it)) },
                    targets, colorTargets, textTargets, aliases, newLeaf)
                if (draft.kind != ProofImagesConditionKind.NOT) {
                    TextButton(enabled = draft.children.size > 1, onClick = {
                        onChange(draft.copy(children = draft.children.filterIndexed { position, _ -> position != index }))
                    }) { Text(stringResource(R.string.combined_condition_proof_remove)) }
                }
            }
            if (draft.kind != ProofImagesConditionKind.NOT) {
                val appendedImage = draft.copy(children = draft.children + newLeaf(ProofImagesConditionKind.IMAGE))
                TextButton(enabled = canReplace(appendedImage), onClick = { onChange(appendedImage) }) {
                    Text(stringResource(R.string.combined_condition_proof_add))
                }
                val appendedColor = draft.copy(children = draft.children + newLeaf(ProofImagesConditionKind.COLOR))
                TextButton(enabled = canReplace(appendedColor), onClick = { onChange(appendedColor) }) {
                    Text(stringResource(R.string.color_authoring_proof_add_condition))
                }
                val appendedText = draft.copy(children = draft.children + newLeaf(ProofImagesConditionKind.TEXT))
                TextButton(enabled = canReplace(appendedText), onClick = { onChange(appendedText) }) {
                    Text(stringResource(R.string.text_authoring_proof_add_condition))
                }
            }
        }
    }
}

@Composable
private fun ProofTargetPicker(
    targetId: String,
    onChange: (String) -> Unit,
    targets: List<Pair<String, String>>,
    isColor: Boolean,
    isText: Boolean = false,
) {
    if (targets.isEmpty()) {
        ProofField(targetId, onChange, if (isText) R.string.text_authoring_proof_target_id
            else if (isColor) R.string.color_authoring_proof_target_id
            else R.string.source_structure_proof_target_id, targetId.isBlank())
        Text(stringResource(R.string.source_structure_proof_target_manual), style = MaterialTheme.typography.bodySmall)
    } else {
        Text(stringResource(if (isText) R.string.text_authoring_proof_target
            else if (isColor) R.string.color_authoring_proof_target
            else R.string.source_structure_proof_target), style = MaterialTheme.typography.bodySmall)
        targets.forEach { (id, name) ->
            TextButton(enabled = targetId != id, onClick = { onChange(id) }) { Text(name) }
        }
    }
}

@Composable
private fun ProofThresholdField(value: String, onChange: (String) -> Unit, isColor: Boolean = false) {
    ProofField(value, onChange, if (isColor) R.string.color_authoring_proof_threshold_override
        else R.string.source_structure_proof_threshold_override,
        value.isNotBlank() && value.imageThresholdOverride() == null)
    Text(stringResource(if (isColor) R.string.color_authoring_proof_threshold_notice
        else R.string.source_structure_proof_threshold_notice), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ProofTextSimilarityField(value: String, onChange: (String) -> Unit) {
    ProofField(value, onChange, R.string.text_authoring_proof_similarity_override,
        value.isNotBlank() && value.textSimilarityOverride() == null)
    Text(stringResource(R.string.text_authoring_proof_similarity_notice), style = MaterialTheme.typography.bodySmall)
}

/** Temporary override form; a disabled override is omitted from the Python call. */
private data class ProofRegionDraft(
    val enabled: Boolean = false,
    val left: String = "0",
    val top: String = "0",
    val right: String = "100",
    val bottom: String = "100",
) {
    val isValid: Boolean get() = !enabled || toRegion() != null

    fun toRegion(): PythonSourceRegion? {
        if (!enabled) return null
        val l = left.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val t = top.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val r = right.toIntOrNull()?.takeIf { it > l } ?: return null
        val b = bottom.toIntOrNull()?.takeIf { it > t } ?: return null
        return PythonSourceRegion(l, t, r, b)
    }
}

@Composable
private fun ProofRegionEditor(draft: ProofRegionDraft, onChange: (ProofRegionDraft) -> Unit) {
    ProofCheck(draft.enabled, { onChange(draft.copy(enabled = it)) }, R.string.geometry_override_proof_enabled)
    Text(stringResource(R.string.geometry_override_proof_notice), style = MaterialTheme.typography.bodySmall)
    if (draft.enabled) {
        ProofField(draft.left, { onChange(draft.copy(left = it)) }, R.string.geometry_override_proof_left,
            draft.left.toIntOrNull()?.let { it >= 0 } != true)
        ProofField(draft.top, { onChange(draft.copy(top = it)) }, R.string.geometry_override_proof_top,
            draft.top.toIntOrNull()?.let { it >= 0 } != true)
        ProofField(draft.right, { onChange(draft.copy(right = it)) }, R.string.geometry_override_proof_right,
            draft.right.toIntOrNull()?.let { right -> draft.left.toIntOrNull()?.let { right > it } } != true)
        ProofField(draft.bottom, { onChange(draft.copy(bottom = it)) }, R.string.geometry_override_proof_bottom,
            draft.bottom.toIntOrNull()?.let { bottom -> draft.top.toIntOrNull()?.let { bottom > it } } != true)
        if (!draft.isValid) Text(stringResource(R.string.geometry_override_proof_invalid), style = MaterialTheme.typography.bodySmall)
    }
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

private fun String.textSimilarityOverride(): Int? = trim().toIntOrNull()
    ?.takeIf { it in AdvancedTextTarget.MIN_SIMILARITY..AdvancedTextTarget.MAX_SIMILARITY }
