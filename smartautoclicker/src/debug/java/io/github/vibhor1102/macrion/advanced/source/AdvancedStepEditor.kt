/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.graphics.PointF
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.click.ClickPositionEditor
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.click.ClickPositionUiState
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.R as UiR
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** An immutable editing snapshot. The caller also guards publishing against its current draft. */
internal sealed interface AdvancedStepRequest {
    val revision: String

    data class Edit(
        override val revision: String,
        val statement: PythonSourceStatement,
        val parentBlock: PythonSourceBlock,
    ) : AdvancedStepRequest

    data class Insert(
        override val revision: String,
        val block: PythonSourceBlock,
        val beforeId: String? = null,
    ) : AdvancedStepRequest
}

/** Retained by the parent screen's ViewModel/overlay state, rather than this composition. */
internal class AdvancedStepEditorUiState {
    var originalSource: String? = null
    var source: String? = null
    var sourcePatch: PythonSourceTextPatch? = null
    var structureRequest: PythonSourceStructureRequest? = null
    var assetDraft by mutableStateOf<AdvancedMacroDraft?>(null)
    val fields = AdvancedFormDraftState()
}

@Composable
internal fun AdvancedTransactionalStepEditor(
    request: AdvancedStepRequest, draft: AdvancedMacroDraft, analysisService: PythonSourceAnalysisService,
    uiState: AdvancedStepEditorUiState,
    onApply: (AdvancedMacroDraft, PythonSourceTextPatch?, PythonSourceStructureRequest?) -> Boolean,
    onDismiss: () -> Unit, onOpenPython: (PythonSourceSpan) -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
) {
    val assets = uiState.assetDraft ?: draft.also { uiState.assetDraft = it }
    AdvancedDraftScreenTools(draft = { uiState.assetDraft ?: draft },
        update = { uiState.assetDraft = it; true }) {
        AdvancedStepEditorScreen(request, draft.source, analysisService,
            assets.imageTargets.map { it.id to it.name }, assets.colorTargets.map { it.id to it.name },
            assets.textTargets.map { it.id to it.name }, assets.settings.map { it.key to it.name },
            onApplySource = { source, patch, structure -> onApply((uiState.assetDraft ?: draft).copy(source = source), patch, structure) },
            onDismiss, onOpenPython, registerBackHandler, uiState,
            screenDraft = assets, onScreenDraft = { uiState.assetDraft = it })
    }
}

/**
 * One focused step transaction. Child menus edit an isolated source controller; only the final
 * Apply publishes to the macro draft. Dismissal cancels the controller and drops all local edits.
 */
@Composable
internal fun AdvancedStepEditorScreen(
    request: AdvancedStepRequest,
    source: String,
    analysisService: PythonSourceAnalysisService,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    onApplySource: (String, PythonSourceTextPatch?, PythonSourceStructureRequest?) -> Boolean,
    onDismiss: () -> Unit,
    onOpenPython: (PythonSourceSpan) -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedStepEditorUiState? = null,
    screenDraft: AdvancedMacroDraft? = null,
    onScreenDraft: (AdvancedMacroDraft) -> Unit = {},
) {
    val captureTarget = LocalAdvancedTargetCapture.current
    val tools = LocalAdvancedScreenTools.current
    val scope = rememberCoroutineScope()
    val retained = uiState ?: remember(request) { AdvancedStepEditorUiState() }
    val fields = retained.fields
    // An external parent revision must not reset an open child draft. Publication below lets the
    // parent reject stale work while the child keeps every local change for recovery.
    val initialSource = retained.originalSource ?: source.also { retained.originalSource = it }
    val controller = remember(retained, request, analysisService) {
        lateinit var local: SourceEditorProofController
        local = SourceEditorProofController(analysisService, scope, retained.source ?: initialSource,
            onSourceSaved = { updated ->
                retained.source = updated
                retained.sourcePatch = local.state.value.lastSourcePatch
                retained.structureRequest = local.state.value.lastStructureRequest
                if (request is AdvancedStepRequest.Insert)
                    fields.state("insertionPrepared") { false }.value = true
                if (retained.structureRequest is PythonSourceStructureRequest.Delete)
                    fields.state("deletionPrepared") { false }.value = true
            })
        local
    }
    DisposableEffect(controller) { onDispose { controller.close() } }
    val state by controller.state.collectAsState()
    var category by fields.state<StepCategory?>("category") { null }
    var draft by fields.state<NewStepDraft?>("draft") { null }
    var selectedValue by fields.state<StepValueSelection?>("selectedValue") { null }
    var selectedArgument by fields.state<Int?>("selectedArgument") { null }
    var editingParameters by fields.state("editingParameters") { false }
    var editingGroupPolicy by fields.state("editingGroupPolicy") { false }
    var editingGestureOptions by fields.state("editingGestureOptions") { false }
    var choosingGestureStroke by fields.state("choosingGestureStroke") { false }
    var choosingFlow by fields.state("choosingFlow") { false }
    var choosingImage by fields.state("choosingImage") { false }
    var stepName by fields.state("stepName") { (request as? AdvancedStepRequest.Edit)?.statement?.name.orEmpty() }

    var selectingFreshMatch by fields.state("selectingFreshMatch") { false }
    var deleting by fields.state("deleting") { false }
    var insertionPrepared by fields.state("insertionPrepared") { false }
    var deletionPrepared by fields.state("deletionPrepared") { false }
    var pythonConfirmation by fields.state("pythonConfirmation") { false }
    var busy by remember(request) { mutableStateOf(false) }
    var error by fields.state<String?>("error") { null }
    val conflictMessage = stringResource(R.string.advanced_step_conflict)
    val failedMessage = stringResource(R.string.advanced_step_failed)
    val staleMessage = stringResource(R.string.advanced_step_stale)
    val defaultGroupName = stringResource(R.string.advanced_step_default_group_name)
    val editRequest = request as? AdvancedStepRequest.Edit
    val statement = if (deletionPrepared) null
        else editRequest?.let { state.analysis?.statements?.findStep(it.statement.id) }
    val parentBlock = when (request) {
        is AdvancedStepRequest.Edit -> state.analysis?.findStepBlock(request.parentBlock.id)
        is AdvancedStepRequest.Insert -> state.analysis?.findStepBlock(request.block.id)
    }
    val freshMatches = parentBlock?.imageResults.orEmpty()
    val matchedTap = statement?.matchedTap?.let { tap ->
        freshMatches.firstOrNull { it.binding == tap.binding && it.alias == tap.alias }
    }
    val initialRevisionMatches = state.source != initialSource || state.analysis?.revision == request.revision
    val ready = state.canEditStructure && initialRevisionMatches && !busy
    val editable = ready && !insertionPrepared && !deletionPrepared
    val registerChildBack: ((() -> Unit)?) -> Unit = { action ->
        registerBackHandler(action?.let { back -> {
            if (pythonConfirmation) pythonConfirmation = false else back()
        } })
    }

    fun navigateToPython() {
        // The parent has not received this transaction's source. Use its original span, dropping
        // local edits on leaving, rather than sending offsets from an unpublished revision.
        val span = editRequest?.statement?.span ?: (request as? AdvancedStepRequest.Insert)?.let {
            it.beforeId?.let { id -> it.block.statements.firstOrNull { step -> step.id == id }?.span }
                ?: PythonSourceSpan(initialSource.length, initialSource.length)
        } ?: PythonSourceSpan(0, 0)
        onOpenPython(span)
    }

    fun openPython() {
        if (controller.state.value.source != initialSource || draft != null ||
            fields.hasChildEdits("value") || fields.hasChildEdits("argument") ||
            fields.hasChildEdits("parameters")
        ) pythonConfirmation = true else navigateToPython()
    }

    @Composable
    fun PythonDiscardConfirmation() {
        if (pythonConfirmation) AlertDialog(
            properties = advancedEditorDialogProperties(),
            onDismissRequest = { pythonConfirmation = false },
            title = { Text(stringResource(R.string.advanced_step_discard_title)) },
            text = { Text(stringResource(R.string.advanced_step_discard_python)) },
            confirmButton = { TextButton(onClick = ::navigateToPython) {
                Text(stringResource(R.string.advanced_step_discard))
            } },
            dismissButton = { TextButton(onClick = { pythonConfirmation = false }) {
                Text(stringResource(R.string.advanced_step_keep_editing))
            } },
        )
    }

    fun publishCurrent() {
        val current = controller.state.value
        val patch = (current.lastSourcePatch ?: retained.sourcePatch)?.takeIf { receipt ->
            receipt.span.start >= 0 && receipt.span.end >= receipt.span.start &&
                receipt.span.end <= initialSource.length &&
                initialSource.substring(receipt.span.start, receipt.span.end) == receipt.expectedText &&
                initialSource.replaceRange(receipt.span.start, receipt.span.end, receipt.replacementText) == current.source
        }
        val operation = current.lastStructureRequest ?: retained.structureRequest
        if (onApplySource(current.source, patch, operation.takeIf { patch != null })) onDismiss()
        else error = conflictMessage
    }

    fun mutate(successPrefix: String, operation: () -> Unit, onSuccess: () -> Unit) {
        if (!ready) return
        busy = true
        error = null
        scope.launch {
            val previous = controller.state.value.source
            operation()
            val result = controller.state.first { !it.isApplying && !it.isAnalyzing }
            // No-op replacements are successful too. Controller acknowledgement distinguishes
            // them from rejection while it retains the unchanged exact source.
            val applied = result.canEditStructure &&
                (result.source != previous || result.message?.startsWith(successPrefix) == true)
            busy = false
            if (applied) {
                retained.structureRequest = result.lastStructureRequest
                retained.sourcePatch = result.lastSourcePatch
                onSuccess()
            } else error = result.message ?: failedMessage
        }
    }

    fun publishNamed(selected: PythonSourceStatement?) {
        if (selected != null && selected.canRename && stepName.trim() != selected.name.orEmpty()) {
            mutate("Updated the step name", { controller.renameStatement(selected, stepName.trim()) }, ::publishCurrent)
        } else publishCurrent()
    }

    fun publish() {
        if (ready) publishNamed(statement)
    }

    if (choosingImage) {
        fun choose(id: String) {
            draft = NewStepDraft.create(NewStepKind.IfImage, defaultGroupName).let {
                it.copy(values = it.values + ("condition" to PythonSourceValue.ImageCheck(id)))
            }
            choosingImage = false
        }
        AdvancedStepScaffold(title = stringResource(R.string.advanced_if_image), busy = !ready, error = error,
            onBack = { choosingImage = false }, registerBackHandler = registerBackHandler,
            applyEnabled = false, onApply = {}, showApply = false) {
            LazyColumn {
                if (captureTarget != null) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_capture_image), UiR.drawable.ic_capture, ready) {
                        captureTarget(false, ::choose)
                    }
                }
                items(imageTargets, key = { it.first }) { target ->
                    AdvancedStepMenuRow(target.second, UiR.drawable.ic_image_condition, ready) { choose(target.first) }
                }
            }
        }
        return
    }

    val valueSelection = selectedValue
    if (valueSelection != null) {
        val expression = if (valueSelection is StepValueSelection.Expression) {
            statement?.expressions?.firstOrNull { it.id == valueSelection.id }
                ?: editRequest?.statement?.expressions?.firstOrNull { it.id == valueSelection.id }
        } else null
        val selected = when (valueSelection) {
            is StepValueSelection.Expression -> expression?.value
            is StepValueSelection.Draft -> draft?.values?.get(valueSelection.key)
            StepValueSelection.GroupName -> statement?.executionGroup?.let { PythonSourceValue.TextLiteral(it.name) }
        }
        if (selected != null) key(valueSelection) {
            AdvancedValueEditorScreen(
                title = stringResource(valueSelection.label),
                initialValue = selected,
                imageTargets = imageTargets,
                colorTargets = colorTargets,
                textTargets = textTargets,
                settings = settings,
                busy = busy || state.isApplying || state.isAnalyzing,
                error = error ?: state.message?.takeIf { !state.canEditStructure && !state.isAnalyzing },
                onDismiss = { if (!busy) { selectedValue = null; error = null } },
                onOpenPython = ::openPython,
                registerBackHandler = registerChildBack,
                uiState = fields.child("value"),
                purpose = when {
                    valueSelection == StepValueSelection.GroupName ||
                        valueSelection is StepValueSelection.Draft && valueSelection.key == "groupName" -> AdvancedValueEditorPurpose.TEXT
                    valueSelection is StepValueSelection.Draft && draft?.kind == NewStepKind.ExecutionGroup &&
                        valueSelection.key == "condition" -> AdvancedValueEditorPurpose.OPTIONAL_ENTRY_CONDITION
                    valueSelection is StepValueSelection.Draft && draft?.kind == NewStepKind.WaitFor &&
                        valueSelection.key == "condition" -> AdvancedValueEditorPurpose.ENTRY_CONDITION
                    statement?.title?.startsWith("macro.wait_for(") == true &&
                        expression?.id?.endsWith("/expression/predicate") == true -> AdvancedValueEditorPurpose.ENTRY_CONDITION
                    statement?.title?.startsWith("macro.wait_for(") == true &&
                        expression?.id?.endsWith("/expression/callback") == true -> AdvancedValueEditorPurpose.HELPER_CALLBACK
                    statement?.executionGroup != null && expression?.id?.endsWith("/expression/entry_predicate") == true ->
                        AdvancedValueEditorPurpose.ENTRY_CONDITION
                    statement?.executionGroup != null && expression?.id?.endsWith("/expression/keyword/entry_check") == true ->
                        AdvancedValueEditorPurpose.HELPER_CALLBACK
                    else -> AdvancedValueEditorPurpose.VALUE
                },
                onApply = { value ->
                    when (valueSelection) {
                        is StepValueSelection.Draft -> {
                            draft = draft?.let { it.copy(values = it.values + (valueSelection.key to value)) }
                            selectedValue = null
                            true
                        }
                        is StepValueSelection.Expression -> {
                            val currentField = controller.state.value.analysis?.statements
                                ?.findStep(editRequest?.statement?.id.orEmpty())?.expressions
                                ?.firstOrNull { it.id == valueSelection.id }
                            if (currentField == null) error = staleMessage
                            else if (value == currentField.value) {
                                selectedValue = null
                                error = null
                            } else mutate("Updated the selected expression", {
                                controller.replaceExpression(currentField, value)
                            }) { selectedValue = null }
                            false
                        }
                        StepValueSelection.GroupName -> {
                            val current = controller.state.value.analysis?.statements
                                ?.findStep(editRequest?.statement?.id.orEmpty())
                            val group = current?.executionGroup
                            val name = (value as? PythonSourceValue.TextLiteral)?.value
                            if (group == null || name == null) error = staleMessage
                            else mutate("Updated the execution group", {
                                controller.replaceExecutionGroupOptions(current, name, group.policy)
                            }) { selectedValue = null }
                            false
                        }
                    }
                },
            )
        }
        PythonDiscardConfirmation()
        return
    }

    if (editingGroupPolicy) {
        AdvancedExecutionPolicyScreen(
            current = draft?.policy ?: statement?.executionGroup?.policy ?: "wait",
            enabled = editable,
            busy = busy || state.isApplying || state.isAnalyzing,
            error = error,
            onSelect = { policy ->
                if (editRequest == null) {
                    draft = draft?.copy(policy = policy)
                    editingGroupPolicy = false
                } else {
                    val current = controller.state.value.analysis?.statements?.findStep(editRequest.statement.id)
                    val group = current?.executionGroup
                    if (group == null) error = staleMessage
                    else mutate("Updated the execution group", {
                        controller.replaceExecutionGroupOptions(current, group.name, policy)
                    }) { editingGroupPolicy = false }
                }
            },
            onDismiss = { editingGroupPolicy = false; error = null },
            registerBackHandler = registerChildBack,
        )
        PythonDiscardConfirmation()
        return
    }

    fun replaceRecordedGesture(json: String) {
        val current = controller.state.value
        val live = current.analysis?.statements?.findStep(editRequest?.statement?.id.orEmpty())
        val gesture = live?.gesture ?: return
        val span = gesture.span
        val literal = recordedGesturePythonLiteral(json)
        val replacement = "macro.gesture($literal)"
        if (json == gesture.strokes) return
        val receipt = PythonSourceTextPatch(span, current.source.substring(span.start, span.end), replacement)
        controller.setSource(current.source.replaceRange(span.start, span.end, replacement), receipt)
    }
    if (editingGestureOptions) {
        val json = draft?.gesture ?: statement?.gesture?.strokes
        if (json != null) AdvancedRecordedGestureOptions(json, fields.child("gestureOptions"),
            onApply = { updated ->
                if (draft != null) draft = draft?.copy(gesture = updated) else replaceRecordedGesture(updated)
                editingGestureOptions = false
            }, onDismiss = { editingGestureOptions = false }, registerBackHandler = registerChildBack)
        return
    }
    if (choosingGestureStroke) {
        val split = statement?.screenGesture() as? SplitDescription
        AdvancedStepScaffold(stringResource(R.string.advanced_screen_position), busy = busy, error = error,
            onBack = { choosingGestureStroke = false }, applyEnabled = false, onApply = {}, showApply = false,
            registerBackHandler = registerChildBack) {
            LazyColumn { items(split?.subDescriptions?.indices?.toList().orEmpty()) { index ->
                AdvancedStepMenuRow(stringResource(R.string.advanced_gesture_touch, index + 1), UiR.drawable.ic_click, editable) {
                    val current = split ?: return@AdvancedStepMenuRow
                    tools?.invoke(AdvancedScreenTool.Position(current.subDescriptions[index]) { result ->
                        val changed = current.subDescriptions.toMutableList().apply { set(index, result) }
                        replaceRecordedGesture(recordedGestureJson(SplitDescription(changed)))
                    })
                }
            } }
        }
        return
    }

    if (choosingFlow) {
        AdvancedStepScaffold(stringResource(R.string.advanced_flows), busy = busy, error = error,
            onBack = { choosingFlow = false }, applyEnabled = false, onApply = {}, showApply = false,
            registerBackHandler = registerChildBack) {
            LazyColumn {
                items(state.analysis?.statements.orEmpty().filter { it.kind == "FunctionDef" && it.functionParameters != null }) { flow ->
                    val name = Regex("def\\s+([\\p{L}_][\\p{L}\\p{N}_]*)").find(flow.title)?.groupValues?.get(1)
                    if (name != null) AdvancedStepMenuRow(flow.name ?: flow.flowLabel ?: name, R.drawable.ic_advanced_function, editable) {
                        draft = draft?.copy(name = name, label = flow.name ?: flow.flowLabel ?: name); choosingFlow = false
                    }
                }
            }
        }
        return
    }

    if (selectingFreshMatch) {
        val current = draft?.match ?: matchedTap
        AdvancedFreshMatchScreen(
            results = freshMatches,
            imageTargets = imageTargets,
            colorTargets = colorTargets,
            textTargets = textTargets,
            currentBinding = current?.binding,
            currentAlias = current?.alias,
            enabled = editable,
            busy = busy || state.isApplying || state.isAnalyzing,
            error = error,
            onSelect = { result ->
                if (editRequest == null) {
                    draft = draft?.copy(match = result)
                    selectingFreshMatch = false
                } else {
                    val step = controller.state.value.analysis?.statements?.findStep(editRequest.statement.id)
                    if (step?.matchedTap == null) error = staleMessage
                    else mutate("Updated the matched tap", {
                        controller.replaceTapGroupResult(step, result.binding, result.alias)
                    }) { selectingFreshMatch = false }
                }
            },
            onDismiss = { selectingFreshMatch = false; error = null },
            registerBackHandler = registerChildBack,
        )
        PythonDiscardConfirmation()
        return
    }

    selectedArgument?.let { index ->
        val current = draft ?: return
        key(index) {
            AdvancedArgumentEditorScreen(
                title = stringResource(R.string.advanced_step_argument, index + 1),
                initial = current.arguments.getOrNull(index)
                    ?: PythonSourceArgument(PythonSourceValue.NoneLiteral),
                imageTargets = imageTargets,
                colorTargets = colorTargets,
                textTargets = textTargets,
                settings = settings,
                onApply = { argument ->
                    draft = current.copy(arguments = current.arguments.toMutableList().apply {
                        if (index < size) set(index, argument) else add(argument)
                    })
                    selectedArgument = null
                },
                onDelete = if (index < current.arguments.size) ({
                    draft = current.copy(arguments = current.arguments.filterIndexed { position, _ -> position != index })
                    selectedArgument = null
                }) else null,
                onDismiss = { selectedArgument = null },
                onOpenPython = ::openPython,
                registerBackHandler = registerChildBack,
                uiState = fields.child("argument"),
                busy = busy || state.isApplying || state.isAnalyzing,
            )
        }
        PythonDiscardConfirmation()
        return
    }

    if (editingParameters) {
        val parameters = if (editRequest != null) statement?.functionParameters?.parameters
            ?: editRequest.statement.functionParameters?.parameters else draft?.parameters
        if (parameters != null) {
            AdvancedParametersScreen(
                initialParameters = parameters,
                imageTargets = imageTargets,
                colorTargets = colorTargets,
                textTargets = textTargets,
                settings = settings,
                busy = busy || state.isApplying || state.isAnalyzing,
                error = error ?: state.message?.takeIf { !state.canEditStructure && !state.isAnalyzing },
                onDismiss = { if (!busy) { editingParameters = false; error = null } },
                onOpenPython = ::openPython,
                registerBackHandler = registerChildBack,
                uiState = fields.child("parameters"),
                onApply = { values ->
                    if (editRequest == null) {
                        draft = draft?.copy(parameters = values)
                        editingParameters = false
                        true
                    } else {
                        val field = controller.state.value.analysis?.statements
                            ?.findStep(editRequest.statement.id)?.functionParameters
                        if (field == null) error = staleMessage
                        else if (values == field.parameters) {
                            editingParameters = false
                            error = null
                        } else mutate("Updated the function parameters", {
                            controller.replaceParameters(field, values)
                        }) { editingParameters = false }
                        false
                    }
                },
            )
        }
        PythonDiscardConfirmation()
        return
    }

    val isPicker = request is AdvancedStepRequest.Insert && draft == null && !insertionPrepared
    val title = when {
        isPicker -> stringResource(category?.title ?: R.string.advanced_step_add)
        draft != null -> stringResource(draft!!.kind.title)
        else -> stringResource(statement?.stepTitleResource() ?: R.string.advanced_step_edit)
    }
    fun goBack() {
        if (busy) return
        error = null
        when {
            pythonConfirmation -> pythonConfirmation = false
            deleting -> deleting = false
            insertionPrepared || deletionPrepared -> onDismiss()
            draft != null && request is AdvancedStepRequest.Insert -> draft = null
            category != null -> category = null
            else -> onDismiss()
        }
    }
    AdvancedStepScaffold(
        title = title,
        busy = busy || state.isAnalyzing || state.isApplying,
        error = error ?: if (state.analysis != null && !initialRevisionMatches) staleMessage else null,
        onBack = ::goBack,
        registerBackHandler = registerBackHandler,
        applyEnabled = ready && !isPicker && (draft == null || draft?.toTemplate() != null),
        onApply = if (request is AdvancedStepRequest.Edit) ::publish else {
            {
                if (insertionPrepared) publishCurrent()
                else {
                    val template = draft?.toTemplate()
                    val block = state.analysis?.findStepBlock((request as AdvancedStepRequest.Insert).block.id)
                    if (template == null || block == null) error = failedMessage
                    else mutate("Inserted a step", {
                        controller.insertStatement(block, template, request.beforeId)
                    }) {
                        insertionPrepared = true
                        val liveBlock = controller.state.value.analysis?.findStepBlock(request.block.id)
                        val insertedIndex = request.beforeId?.let { id -> request.block.statements.indexOfFirst { it.id == id } }
                            ?: request.block.statements.size
                        publishNamed(liveBlock?.statements?.getOrNull(insertedIndex))
                    }
                }
            }
        },
        showApply = !isPicker,
        onDelete = if (editRequest != null && statement?.canDelete == true) ({ deleting = true }) else null,
        backIcon = if (request is AdvancedStepRequest.Edit || category == null && draft == null)
            UiR.drawable.ic_cancel else UiR.drawable.ic_back,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (!isPicker && !insertionPrepared && !deletionPrepared && (draft != null || statement?.canRename == true)) item {
                OutlinedTextField(stepName, { stepName = it.take(160) }, singleLine = true,
                    label = { Text(stringResource(R.string.advanced_step_name)) }, enabled = editable,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
            }
            if (isPicker) {
                item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_if_image), UiR.drawable.ic_image_condition, ready) {
                        choosingImage = true
                    }
                }
                if (tools != null && screenDraft != null) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_record), UiR.drawable.ic_gesture_record, ready) {
                        val block = state.analysis?.findStepBlock((request as AdvancedStepRequest.Insert).block.id)
                        if (block != null) tools(AdvancedScreenTool.Branch("Record", screenDraft.copy(source = state.source), block,
                            record = true, onConfirm = { updated ->
                                onScreenDraft(updated); controller.setSource(updated.source); true
                            }))
                    }
                }
                val block = (request as AdvancedStepRequest.Insert).block
                StepCategory.entries.forEach { section ->
                    item { Text(stringResource(section.title), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
                    items(NewStepKind.entries.filter { it.category == section && it.allowedIn(block) && it != NewStepKind.TapMatch && it != NewStepKind.Function && it != NewStepKind.IfImage }) { kind ->
                        AdvancedStepMenuRow(stringResource(kind.title), kind.icon, enabled = ready) {
                            val created = NewStepDraft.create(kind, defaultGroupName)
                            draft = created
                            if (kind == NewStepKind.Swipe && tools != null) tools(AdvancedScreenTool.Position(SwipeDescription()) { result ->
                                draft = created.copy(gesture = recordedGestureJson(result))
                            })
                        }
                    }
                }
            } else if (draft != null) {
                val current = draft!!
                if (current.kind == NewStepKind.Swipe) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_screen_position), UiR.drawable.ic_swipe, editable && tools != null) {
                        tools?.invoke(AdvancedScreenTool.Position(current.gesture?.let(::recordedGestureDescription) ?: SwipeDescription()) { result ->
                            draft = current.copy(gesture = recordedGestureJson(result))
                        })
                    }
                }
                if (current.gesture != null) item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_duration),
                        stringResource(R.string.advanced_gesture_touches, org.json.JSONArray(current.gesture).length()), editable) {
                        fields.resetChild("gestureOptions"); editingGestureOptions = true
                    }
                }
                if (current.kind == NewStepKind.Call || current.kind == NewStepKind.StartRoutine) item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_flows), current.label.ifBlank { current.name }, editable) { choosingFlow = true }
                }
                if (current.kind.needsName && current.kind !in setOf(NewStepKind.Call, NewStepKind.StartRoutine)) item {
                    OutlinedTextField(
                        value = current.name,
                        onValueChange = { draft = current.copy(name = it); error = null },
                        label = { Text(stringResource(R.string.advanced_step_name)) },
                        singleLine = true,
                        enabled = editable,
                        isError = current.name.isNotEmpty() && !current.name.isAdvancedIdentifier(),
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    )
                }
                if (current.kind == NewStepKind.StartRoutine && current.name.isEmpty()) item {
                    OutlinedTextField(
                        value = current.label,
                        onValueChange = { draft = current.copy(label = it) },
                        label = { Text(stringResource(R.string.advanced_step_routine_name)) },
                        singleLine = true,
                        enabled = editable,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                if (current.kind == NewStepKind.ExecutionGroup) item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_execution_policy),
                        advancedExecutionPolicyLabel(current.policy), editable) { editingGroupPolicy = true }
                }
                if (current.kind == NewStepKind.Tap || current.kind == NewStepKind.TapMatch) item {
                    val position = if (current.match != null) null else PointF(
                        current.values["x"].literalNumber()?.toFloat() ?: 100f,
                        current.values["y"].literalNumber()?.toFloat() ?: 100f)
                    ClickPositionEditor(ClickPositionUiState(
                        positionType = if (current.match == null) Click.PositionType.USER_SELECTED else Click.PositionType.ON_DETECTED_CONDITION,
                        isTypeFieldVisible = freshMatches.isNotEmpty(), isClickOffsetVisible = false,
                        isClickOffsetEnabled = false, isSelectorEnabled = editable && (current.match != null || tools != null),
                        isSelectorInError = false,
                        selectorTitle = stringResource(if (current.match == null) R.string.advanced_screen_position else R.string.advanced_step_fresh_match),
                        selectorDescription = if (current.match != null) advancedFreshMatchSummary(current.match, imageTargets, colorTargets, textTargets)
                            else "${position?.x?.toInt()}, ${position?.y?.toInt()}",
                    ), onTypeSelected = { type ->
                        draft = current.copy(match = if (type == Click.PositionType.ON_DETECTED_CONDITION) freshMatches.firstOrNull() else null)
                    }, onPositionSelected = { tools?.invoke(AdvancedScreenTool.Position(ClickDescription(80, position)) { result ->
                        (result as? ClickDescription)?.position?.let { point -> draft = current.copy(match = null,
                            values = current.values + ("x" to PythonSourceValue.IntegerLiteral(point.x.toLong())) +
                                ("y" to PythonSourceValue.IntegerLiteral(point.y.toLong()))) }
                    }) }, onConditionSelected = { selectingFreshMatch = true }, onOffsetSelected = {},
                        modifier = Modifier.padding(16.dp))
                }
                items(current.kind.fields.filterNot { current.kind == NewStepKind.Tap && tools != null && it.key in setOf("x", "y") }, key = { it.key }) { field ->
                    val value = current.values.getValue(field.key)
                    AdvancedStepValueRow(
                        label = stringResource(field.label),
                        summary = if (current.kind == NewStepKind.ExecutionGroup && field.key == "condition" &&
                            value == PythonSourceValue.NoneLiteral) stringResource(R.string.advanced_step_no_entry_check)
                            else if (current.kind == NewStepKind.WaitFor && field.key == "condition" &&
                                value == PythonSourceValue.NoneLiteral) stringResource(R.string.advanced_value_choose)
                            else advancedValueSummary(value, imageTargets, colorTargets, textTargets, settings),
                        enabled = editable,
                    ) { fields.resetChild("value"); selectedValue = StepValueSelection.Draft(field.key, field.label) }
                }
                if (current.kind == NewStepKind.WaitFor && current.values["timeout"]?.validLiteralTimeout() == false) item {
                    Text(stringResource(R.string.advanced_value_invalid_timeout), color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (current.kind == NewStepKind.Function) item {
                    AdvancedStepValueRow(
                        label = stringResource(R.string.advanced_step_parameters),
                        summary = current.parameters.joinToString { it.name }.ifEmpty {
                            stringResource(R.string.advanced_step_no_parameters)
                        },
                        enabled = editable,
                    ) { fields.resetChild("parameters"); editingParameters = true }
                }
                if (current.kind == NewStepKind.Call || current.kind == NewStepKind.StartRoutine) {
                    items(current.arguments.indices.toList()) { index ->
                        AdvancedStepValueRow(
                            label = stringResource(R.string.advanced_step_argument, index + 1),
                            summary = advancedValueSummary(current.arguments[index].value,
                                imageTargets, colorTargets, textTargets, settings),
                            enabled = editable,
                        ) { fields.resetChild("argument"); selectedArgument = index }
                    }
                    item {
                        AdvancedStepMenuRow(stringResource(R.string.advanced_step_add_argument), UiR.drawable.ic_add, editable) {
                            fields.resetChild("argument"); selectedArgument = current.arguments.size
                        }
                    }
                }
            } else if (statement != null) {
                if (tools != null && (statement.screenGesture() != null || statement.matchedTap != null)) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_screen_position), UiR.drawable.ic_click, editable) {
                        val description = statement.screenGesture()
                        if (description != null && description !is SplitDescription) tools(AdvancedScreenTool.Position(description) { result ->
                            val json = recordedGestureJson(result)
                            if (statement.gesture != null) {
                                replaceRecordedGesture(json)
                            } else {
                                val points = when (result) {
                                    is ClickDescription -> listOfNotNull(result.position)
                                    is SwipeDescription -> listOfNotNull(result.from, result.to)
                                    else -> emptyList()
                                }
                                val names = if (points.size == 1) listOf("x", "y") else listOf("start_x", "start_y", "end_x", "end_y")
                                val numbers = points.flatMap { listOf(it.x.toLong(), it.y.toLong()) }
                                val patches = names.mapIndexedNotNull { index, name ->
                                    statement.expressions.firstOrNull { it.id.endsWith("/argument/$index") || it.id.endsWith("/keyword/$name") }
                                        ?.let { it.span to numbers[index].toString() }
                                }
                                if (patches.size == names.size) {
                                    var updated = state.source
                                    patches.sortedByDescending { it.first.start }.forEach { (span, value) -> updated = updated.replaceRange(span.start, span.end, value) }
                                    controller.setSource(updated)
                                }
                            }
                        }) else if (description is SplitDescription) choosingGestureStroke = true
                        else selectingFreshMatch = statement.matchedTap != null
                    }
                }
                if (statement.gesture != null) item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_duration),
                        stringResource(R.string.advanced_gesture_touches, org.json.JSONArray(requireNotNull(statement.gesture).strokes).length()), editable) {
                        fields.resetChild("gestureOptions"); editingGestureOptions = true
                    }
                }
                if (tools != null && screenDraft != null && statement.blocks.isNotEmpty()) {
                    items(statement.screenBranches(), key = { it.id }) { body ->
                        AdvancedStepMenuRow(if (body.label == "Body") stringResource(R.string.advanced_branch_actions) else body.label, UiR.drawable.ic_gesture_record, ready) {
                            tools(AdvancedScreenTool.Branch(body.label, screenDraft.copy(source = state.source), body,
                                onConfirm = { updated -> onScreenDraft(updated); controller.setSource(updated.source); true }))
                        }
                    }
                }
                statement.addElsePatch(state.source)?.let { patch -> item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_add_else), UiR.drawable.ic_add, editable) {
                        mutate("Added Else", {
                            controller.setSource(state.source.replaceRange(patch.span.start, patch.span.end, patch.replacementText), patch)
                        }) {}
                    }
                } }
                statement.executionGroup?.let { group ->
                    if (statement.screenBranches().firstOrNull()?.id == statement.blocks.firstOrNull()?.id) item {
                        AdvancedStepValueRow(stringResource(R.string.advanced_step_group_name), group.name, editable) {
                            fields.resetChild("value"); selectedValue = StepValueSelection.GroupName
                        }
                    }
                    item {
                        AdvancedStepValueRow(stringResource(R.string.advanced_step_execution_policy),
                            advancedExecutionPolicyLabel(group.policy), editable) { editingGroupPolicy = true }
                    }
                }
                matchedTap?.let { match -> item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_fresh_match),
                        advancedFreshMatchSummary(match, imageTargets, colorTargets, textTargets), editable) {
                        selectingFreshMatch = true
                    }
                } }
                items(statement.expressions.filterNot { field ->
                    matchedTap != null && field.id.substringAfter("/expression/") in
                        setOf("argument/0", "argument/1", "keyword/x", "keyword/y") ||
                    field.id.endsWith("/expression/wait") && statement.expressions.any { expression ->
                        expression.id.endsWith("/expression/predicate") || expression.id.endsWith("/expression/callback")
                    }
                },
                    key = { it.id }) { field ->
                    AdvancedStepValueRow(
                        label = field.stepFieldLabel(statement),
                        summary = advancedValueSummary(field.value, imageTargets, colorTargets, textTargets, settings),
                        enabled = ready,
                    ) { fields.resetChild("value"); selectedValue = StepValueSelection.Expression(field.id, field.stepFieldLabelResource(statement)) }
                }
                statement.functionParameters?.let { parameters -> item {
                    AdvancedStepValueRow(
                        stringResource(R.string.advanced_step_parameters),
                        parameters.parameters.joinToString { it.name }.ifEmpty {
                            stringResource(R.string.advanced_step_no_parameters)
                        },
                        ready,
                    ) { fields.resetChild("parameters"); editingParameters = true }
                } }
                // Unrecognized inputs retain their exact source. Python is also available for
                // changing a callee/name or adding an input not yet represented by the adapter.
                item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_step_python), UiR.drawable.ic_edit, !busy) {
                        openPython()
                    }
                }
            } else if (!state.isAnalyzing) item {
                Text(stringResource(if (deletionPrepared) R.string.advanced_step_deleted_pending
                    else if (insertionPrepared) R.string.advanced_step_apply else R.string.advanced_step_stale), Modifier.padding(16.dp))
            }
        }
    }

    if (deleting) AlertDialog(
        properties = advancedEditorDialogProperties(),
        onDismissRequest = { if (!busy) deleting = false },
        title = { Text(stringResource(R.string.advanced_step_delete)) },
        text = { Text(stringResource(R.string.advanced_step_delete_confirm)) },
        confirmButton = { TextButton(enabled = ready, onClick = {
            val current = controller.state.value.analysis?.statements?.findStep(editRequest?.statement?.id.orEmpty())
            if (current == null) error = staleMessage
            else mutate("Deleted the selected step", { controller.deleteStatement(current) }) {
                deleting = false
                deletionPrepared = true
                publishCurrent()
            }
        }) { Text(stringResource(R.string.advanced_step_delete)) } },
        dismissButton = { TextButton(enabled = !busy, onClick = { deleting = false }) {
            Text(stringResource(R.string.advanced_step_cancel))
        } },
    )
    PythonDiscardConfirmation()
}

private sealed interface StepValueSelection {
    val label: Int
    data class Expression(val id: String, override val label: Int) : StepValueSelection
    data class Draft(val key: String, override val label: Int) : StepValueSelection
    data object GroupName : StepValueSelection { override val label = R.string.advanced_step_group_name }
}

private enum class StepCategory(@StringRes val title: Int, @DrawableRes val icon: Int) {
    Actions(R.string.advanced_step_actions, UiR.drawable.ic_click),
    Flow(R.string.advanced_step_flow, UiR.drawable.ic_condition),
    Functions(R.string.advanced_step_functions, UiR.drawable.ic_folder),
    Values(R.string.advanced_step_values, UiR.drawable.ic_change_counter),
}

private data class NewStepField(val key: String, @StringRes val label: Int, val initial: PythonSourceValue)

private enum class NewStepKind(
    val category: StepCategory,
    @StringRes val title: Int,
    @DrawableRes val icon: Int,
    val fields: List<NewStepField> = emptyList(),
    val needsName: Boolean = false,
) {
    Tap(StepCategory.Actions, R.string.advanced_step_tap, UiR.drawable.ic_click, listOf(
        NewStepField("x", R.string.advanced_step_x, PythonSourceValue.IntegerLiteral(100)),
        NewStepField("y", R.string.advanced_step_y, PythonSourceValue.IntegerLiteral(100)),
        NewStepField("duration", R.string.advanced_step_duration, PythonSourceValue.DecimalLiteral(.08)),
    )),
    Swipe(StepCategory.Actions, R.string.advanced_swipe, UiR.drawable.ic_swipe),
    TapMatch(StepCategory.Actions, R.string.advanced_step_tap_match, UiR.drawable.ic_click),
    Sleep(StepCategory.Actions, R.string.advanced_step_sleep, UiR.drawable.ic_wait, listOf(
        NewStepField("seconds", R.string.advanced_step_seconds, PythonSourceValue.DecimalLiteral(1.0)),
    )),
    Report(StepCategory.Actions, R.string.advanced_step_report, UiR.drawable.ic_action_notification, listOf(
        NewStepField("value", R.string.advanced_step_message, PythonSourceValue.TextLiteral("")),
    )),
    Stop(StepCategory.Actions, R.string.advanced_step_stop, UiR.drawable.ic_stop),
    IfImage(StepCategory.Flow, R.string.advanced_if_image, UiR.drawable.ic_image_condition, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.NoneLiteral),
    )),
    If(StepCategory.Flow, R.string.advanced_step_if, UiR.drawable.ic_condition, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.BooleanLiteral(true)),
    )),
    Repeat(StepCategory.Flow, R.string.advanced_step_repeat, R.drawable.ic_advanced_repeat, listOf(
        NewStepField("count", R.string.advanced_step_count, PythonSourceValue.IntegerLiteral(2)),
    )),
    While(StepCategory.Flow, R.string.advanced_step_while, UiR.drawable.ic_condition, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.BooleanLiteral(true)),
    )),
    ExecutionGroup(StepCategory.Flow, R.string.advanced_step_execution_group, UiR.drawable.ic_folder, listOf(
        NewStepField("groupName", R.string.advanced_step_group_name, PythonSourceValue.TextLiteral("Screen actions")),
        NewStepField("condition", R.string.advanced_step_entry_check, PythonSourceValue.NoneLiteral),
    )),
    WaitFor(StepCategory.Flow, R.string.advanced_step_wait_for, UiR.drawable.ic_wait, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.NoneLiteral),
        NewStepField("timeout", R.string.advanced_step_timeout, PythonSourceValue.IntegerLiteral(5)),
    )),
    CancellationHandler(StepCategory.Flow, R.string.advanced_step_cancellation_handler, UiR.drawable.ic_cancel),
    Break(StepCategory.Flow, R.string.advanced_step_break, UiR.drawable.ic_stop),
    Continue(StepCategory.Flow, R.string.advanced_step_continue, UiR.drawable.ic_play_arrow),
    Function(StepCategory.Functions, R.string.advanced_step_function, R.drawable.ic_advanced_function, needsName = true),
    Call(StepCategory.Functions, R.string.advanced_step_call, UiR.drawable.ic_external_action, needsName = true),
    StartRoutine(StepCategory.Functions, R.string.advanced_step_start, UiR.drawable.ic_play_arrow, needsName = true),
    Return(StepCategory.Functions, R.string.advanced_step_return, UiR.drawable.ic_back, listOf(
        NewStepField("value", R.string.advanced_step_value, PythonSourceValue.NoneLiteral),
    )),
    Assign(StepCategory.Values, R.string.advanced_step_assign, UiR.drawable.ic_change_counter, listOf(
        NewStepField("value", R.string.advanced_step_value, PythonSourceValue.IntegerLiteral(0)),
    ), needsName = true);

    fun allowedIn(block: PythonSourceBlock): Boolean = when (this) {
        Break -> block.canBreak
        Continue -> block.canContinue
        Return -> block.canReturn
        TapMatch -> block.imageResults.isNotEmpty()
        else -> true
    }
}

private data class NewStepDraft(
    val kind: NewStepKind,
    val name: String,
    val label: String = "",
    val values: Map<String, PythonSourceValue>,
    val arguments: List<PythonSourceArgument> = emptyList(),
    val parameters: List<PythonSourceParameter> = emptyList(),
    val policy: String = "wait",
    val match: PythonSourceImageResult? = null,
    val gesture: String? = null,
) {
    fun toTemplate(): PythonSourceTemplate? {
        if (kind.needsName && !name.isAdvancedIdentifier()) return null
        if (parameters.any { !it.name.isAdvancedIdentifier() } ||
            parameters.map { it.name }.distinct().size != parameters.size ||
            parameters.dropWhile { it.defaultValue == null }.any { it.defaultValue == null }
        ) return null
        if (arguments.any { argument -> argument.name?.let { !it.isAdvancedIdentifier() } == true } ||
            arguments.mapNotNull { it.name }.distinct().size != arguments.count { it.name != null } ||
            arguments.dropWhile { it.name == null }.any { it.name == null }
        ) return null
        return when (kind) {
            NewStepKind.Swipe -> gesture?.let(PythonSourceTemplate::Gesture)
            NewStepKind.Tap -> match?.let { PythonSourceTemplate.TapGroupResult(it.binding, it.alias, values["duration"]) }
                ?: PythonSourceTemplate.Tap(values.getValue("x"), values.getValue("y"), values["duration"])
            NewStepKind.TapMatch -> match?.let { PythonSourceTemplate.TapGroupResult(it.binding, it.alias) }
            NewStepKind.Sleep -> PythonSourceTemplate.DelayValue(values.getValue("seconds"))
            NewStepKind.Report -> PythonSourceTemplate.ReportValue(values.getValue("value"))
            NewStepKind.Stop -> PythonSourceTemplate.StopMacro
            NewStepKind.If, NewStepKind.IfImage -> values.getValue("condition").let { condition ->
                if (condition is PythonSourceValue.ImageCheck || condition is PythonSourceValue.ColorCheck ||
                    condition is PythonSourceValue.TextCheck || condition is PythonSourceValue.ImagesCheck) PythonSourceTemplate.ValueExecutionGroup("If", "wait", condition)
                else PythonSourceTemplate.ValueIf(condition, includeElse = false)
            }
            NewStepKind.Repeat -> PythonSourceTemplate.RepeatValue(values.getValue("count"))
            NewStepKind.While -> PythonSourceTemplate.While(values.getValue("condition"))
            NewStepKind.ExecutionGroup -> (values["groupName"] as? PythonSourceValue.TextLiteral)?.value
                ?.takeIf(String::isNotBlank)?.let { PythonSourceTemplate.ValueExecutionGroup(it, policy,
                    values["condition"]?.takeUnless { value -> value == PythonSourceValue.NoneLiteral }) }
            NewStepKind.WaitFor -> values["condition"]?.takeIf { it.isImmediateEntryCondition() }?.let { condition ->
                values["timeout"]?.takeIf { it.validLiteralTimeout() }?.let { PythonSourceTemplate.WaitForValue(condition, it) }
            }
            NewStepKind.CancellationHandler -> PythonSourceTemplate.CancellationHandler
            NewStepKind.Break -> PythonSourceTemplate.Break
            NewStepKind.Continue -> PythonSourceTemplate.Continue
            NewStepKind.Function -> PythonSourceTemplate.Function(name, parameters)
            NewStepKind.Call -> PythonSourceTemplate.Call(name, arguments)
            NewStepKind.StartRoutine -> PythonSourceTemplate.StartRoutine(name, label.ifBlank { name }, arguments)
            NewStepKind.Return -> PythonSourceTemplate.Return(values.getValue("value"))
            NewStepKind.Assign -> PythonSourceTemplate.Assign(name, values.getValue("value"))
        }
    }

    companion object {
        fun create(kind: NewStepKind, defaultGroupName: String) = NewStepDraft(
            kind = kind,
            name = "",
            values = kind.fields.associate { it.key to if (it.key == "groupName")
                PythonSourceValue.TextLiteral(defaultGroupName) else it.initial },
        )
    }
}

@Composable
internal fun AdvancedStepValueRow(label: String, summary: String, enabled: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = { Text(summary, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = { Icon(painterResource(UiR.drawable.ic_chevron_right), null) },
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
private fun AdvancedStepMenuRow(label: String, @DrawableRes icon: Int, enabled: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        leadingContent = { Icon(painterResource(icon), null) },
        trailingContent = { Icon(painterResource(UiR.drawable.ic_chevron_right), null) },
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
internal fun AdvancedStepScaffold(
    title: String,
    busy: Boolean,
    error: String?,
    onBack: () -> Unit,
    applyEnabled: Boolean,
    onApply: () -> Unit,
    showApply: Boolean = true,
    onDelete: (() -> Unit)? = null,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    @DrawableRes backIcon: Int = UiR.drawable.ic_back,
    content: @Composable () -> Unit,
) {
    BackHandler { if (!busy) onBack() }
    val currentBack by rememberUpdatedState(onBack)
    val currentBusy by rememberUpdatedState(busy)
    val currentRegister by rememberUpdatedState(registerBackHandler)
    DisposableEffect(Unit) {
        currentRegister { if (!currentBusy) currentBack() }
        onDispose { currentRegister(null) }
    }
    AdvancedEditorChildPanel(
        title = title,
        onBack = onBack,
        busy = busy,
        error = error,
        applyEnabled = applyEnabled,
        onApply = onApply.takeIf { showApply },
        onDelete = onDelete,
        backIcon = backIcon,
        content = content,
    )
}

/**
 * The same focused, content-sized form surface used by Smart action editors. The host provides a
 * bounded window; only the body scrolls when it outgrows that window or the keyboard reduces it.
 * No child reserves the whole display merely because the root workspace did.
 */
@Composable
internal fun AdvancedEditorChildPanel(
    title: String,
    onBack: () -> Unit,
    busy: Boolean = false,
    error: String? = null,
    applyEnabled: Boolean = true,
    onApply: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    @DrawableRes backIcon: Int = UiR.drawable.ic_back,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = OverlayDialogShape,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = onBack, enabled = !busy) {
                    Icon(painterResource(backIcon), stringResource(if (backIcon == UiR.drawable.ic_cancel)
                        R.string.advanced_step_cancel else R.string.advanced_step_back))
                }
                Text(
                    title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                onDelete?.let { delete ->
                    FilledTonalIconButton(onClick = delete, enabled = !busy) {
                        Icon(painterResource(UiR.drawable.ic_delete), stringResource(R.string.advanced_step_delete))
                    }
                }
                onApply?.let { apply ->
                    FilledIconButton(onClick = apply, enabled = applyEnabled && !busy) {
                        Icon(painterResource(UiR.drawable.ic_save_filled), stringResource(R.string.advanced_step_apply))
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite })
            }
            Box(Modifier.fillMaxWidth().weight(1f, fill = false)) { content() }
        }
    }
}

private fun List<PythonSourceStatement>.findStep(id: String): PythonSourceStatement? {
    for (statement in this) {
        if (statement.id == id) return statement
        for (block in statement.blocks) block.statements.findStep(id)?.let { return it }
    }
    return null
}

private fun PythonSourceAnalysis.findStepBlock(id: String): PythonSourceBlock? {
    if (rootBlock?.id == id) return rootBlock
    fun visit(statements: List<PythonSourceStatement>): PythonSourceBlock? {
        for (statement in statements) for (block in statement.blocks) {
            if (block.id == id) return block
            visit(block.statements)?.let { return it }
        }
        return null
    }
    return visit(statements)
}

@StringRes
private fun PythonSourceStatement.stepTitleResource(): Int = when {
    executionGroup != null -> R.string.advanced_step_execution_group
    matchedTap != null -> R.string.advanced_step_tap_match
    kind == "Try" && blocks.any { it.label == "Except macro.GroupCancelled" } -> R.string.advanced_step_cancellation_handler
    else -> when (kind) {
        "If" -> R.string.advanced_step_if
        "For" -> R.string.advanced_step_repeat
        "While" -> R.string.advanced_step_while
        "FunctionDef" -> R.string.advanced_step_function
        "Return" -> R.string.advanced_step_return
        "Assign", "AnnAssign", "AugAssign" -> R.string.advanced_step_assign
        "Break" -> R.string.advanced_step_break
        "Continue" -> R.string.advanced_step_continue
        else -> when {
            title.startsWith("macro.tap(") -> R.string.advanced_step_tap
            title.startsWith("macro.sleep(") -> R.string.advanced_step_sleep
            title.startsWith("macro.wait_for(") -> R.string.advanced_step_wait_for
            title.startsWith("macro.report(") -> R.string.advanced_step_report
            title.startsWith("macro.stop(") -> R.string.advanced_step_stop
            title.startsWith("macro.start_routine(") -> R.string.advanced_step_start
            else -> R.string.advanced_step_edit
        }
    }
}

@StringRes
private fun PythonSourceExpression.stepFieldLabelResource(statement: PythonSourceStatement): Int {
    val path = id.substringAfter("/expression/")
    return when (path) {
        "test", "predicate", "callback", "entry_predicate", "keyword/entry_check", "wait" -> R.string.advanced_step_condition
        "count" -> R.string.advanced_step_count
        "timeout", "keyword/timeout" -> R.string.advanced_step_timeout
        "value" -> R.string.advanced_step_value
        "keyword/duration" -> R.string.advanced_step_duration
        "keyword/name" -> R.string.advanced_step_name
        else -> when {
            statement.title.startsWith("macro.tap(") && path == "argument/0" -> R.string.advanced_step_x
            statement.title.startsWith("macro.tap(") && path == "argument/1" -> R.string.advanced_step_y
            statement.title.startsWith("macro.tap(") && path == "argument/2" -> R.string.advanced_step_duration
            statement.title.startsWith("macro.sleep(") -> R.string.advanced_step_seconds
            statement.title.startsWith("macro.report(") -> R.string.advanced_step_message
            else -> R.string.advanced_step_value
        }
    }
}

@Composable
private fun PythonSourceExpression.stepFieldLabel(statement: PythonSourceStatement): String {
    val path = id.substringAfter("/expression/")
    val resource = stepFieldLabelResource(statement)
    return if (resource == R.string.advanced_step_value && path.startsWith("argument/")) {
        stringResource(R.string.advanced_step_argument, (path.substringAfterLast('/').toIntOrNull() ?: 0) + 1)
    } else if (resource == R.string.advanced_step_value && path.startsWith("keyword/")) {
        path.substringAfter("keyword/")
    } else stringResource(resource)
}

internal fun String.isAdvancedIdentifier(): Boolean = validValueIdentifier()

/** Parameter edits are one local transaction, including recursively edited default values. */
@Composable
private fun AdvancedParametersScreen(
    initialParameters: List<PythonSourceParameter>,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onOpenPython: () -> Unit,
    onApply: (List<PythonSourceParameter>) -> Boolean,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedFormDraftState? = null,
) {
    val retained = uiState ?: remember { AdvancedFormDraftState() }
    var parameters by retained.state("parameters") { initialParameters }
    var selected by retained.state<Int?>("selected") { null }
    var parameterDraft by retained.state<PythonSourceParameter?>("parameterDraft") { null }
    var editingDefault by retained.state("editingDefault") { false }
    val current = parameterDraft
    if (editingDefault && current != null) {
        AdvancedValueEditorScreen(
            title = stringResource(R.string.advanced_step_default),
            initialValue = current.defaultValue ?: PythonSourceValue.NoneLiteral,
            imageTargets = imageTargets,
            colorTargets = colorTargets,
            textTargets = textTargets,
            settings = settings,
            onDismiss = { editingDefault = false },
            onOpenPython = onOpenPython,
            registerBackHandler = registerBackHandler,
            uiState = retained.child("default"),
            onApply = { parameterDraft = current.copy(defaultValue = it); editingDefault = false; true },
        )
        return
    }
    val namesValid = parameters.all { it.name.isAdvancedIdentifier() }
    val unique = parameters.map { it.name }.distinct().size == parameters.size
    val defaultsOrdered = parameters.dropWhile { it.defaultValue == null }.all { it.defaultValue != null }
    val localError = when {
        !namesValid -> stringResource(R.string.advanced_step_identifier_error)
        !unique -> stringResource(R.string.advanced_step_duplicate_parameter)
        !defaultsOrdered -> stringResource(R.string.advanced_step_parameter_order_error)
        else -> null
    }
    AdvancedStepScaffold(
        title = stringResource(if (current == null) R.string.advanced_step_parameters else R.string.advanced_step_parameter),
        busy = busy,
        error = error ?: if (current == null) localError else null,
        onBack = { if (current != null) { parameterDraft = null; selected = null } else onDismiss() },
        registerBackHandler = registerBackHandler,
        applyEnabled = if (current != null) current.name.isAdvancedIdentifier() else namesValid && unique && defaultsOrdered,
        onApply = {
            if (current != null) {
                val index = selected
                parameters = if (index == null) parameters + current
                else parameters.mapIndexed { position, item -> if (position == index) current else item }
                selected = null
                parameterDraft = null
            } else onApply(parameters)
        },
    ) {
        LazyColumn(Modifier.fillMaxWidth()) {
            if (current == null) {
                items(parameters.indices.toList()) { index ->
                    val parameter = parameters[index]
                    AdvancedStepValueRow(
                        label = parameter.name,
                        summary = parameter.defaultValue?.let {
                            advancedValueSummary(it, imageTargets, colorTargets, textTargets, settings)
                        }.orEmpty(),
                        enabled = !busy,
                    ) { selected = index; parameterDraft = parameter }
                }
                item { AdvancedStepMenuRow(stringResource(R.string.advanced_step_add_parameter), UiR.drawable.ic_add, !busy) {
                    selected = null
                    parameterDraft = PythonSourceParameter("")
                } }
            } else {
                item { OutlinedTextField(
                    value = current.name,
                    onValueChange = { parameterDraft = current.copy(name = it) },
                    label = { Text(stringResource(R.string.advanced_step_name)) },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = current.defaultValue != null,
                            enabled = !busy,
                            role = Role.Checkbox,
                            onValueChange = { checked -> parameterDraft = current.copy(defaultValue =
                                if (checked) PythonSourceValue.NoneLiteral else null) },
                        ).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(checked = current.defaultValue != null, onCheckedChange = null, enabled = !busy)
                        Text(stringResource(R.string.advanced_step_default_enabled))
                    }
                }
                current.defaultValue?.let { value -> item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_default),
                        advancedValueSummary(value, imageTargets, colorTargets, textTargets, settings), !busy) {
                        retained.resetChild("default"); editingDefault = true
                    }
                } }
                if (selected != null) item {
                    TextButton(onClick = {
                        parameters = parameters.filterIndexed { index, _ -> index != selected }
                        selected = null
                        parameterDraft = null
                    }, enabled = !busy, modifier = Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.advanced_step_remove_parameter), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

private fun PythonSourceValue?.literalNumber(): Double? = when (this) {
    is PythonSourceValue.IntegerLiteral -> value.toDouble()
    is PythonSourceValue.DecimalLiteral -> value
    else -> null
}
