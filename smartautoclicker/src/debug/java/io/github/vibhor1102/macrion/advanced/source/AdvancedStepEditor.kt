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
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry
import io.github.vibhor1102.macrion.advanced.storage.withRecordedGesture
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
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceCard
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroupPosition
import io.github.vibhor1102.macrion.core.ui.compose.EditorGroupedItem
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroup
import io.github.vibhor1102.macrion.core.ui.compose.NumericField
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
    var originalAssets: AdvancedMacroDraft? = null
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
    if (uiState.originalAssets == null) uiState.originalAssets = draft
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
    val displaySize = LocalAdvancedDisplaySize.current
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
    var selectedSound by fields.state<StepValueSelection?>("selectedSound") { null }
    var selectedArgument by fields.state<Int?>("selectedArgument") { null }
    var editingParameters by fields.state("editingParameters") { false }
    var editingGroupPolicy by fields.state("editingGroupPolicy") { false }
    var editingMultiTouch by fields.state("editingMultiTouch") { false }
    var editingGestureOptions by fields.state("editingGestureOptions") { false }
    var choosingGestureStroke by fields.state("choosingGestureStroke") { false }
    var choosingFlow by fields.state("choosingFlow") { false }
    var choosingImage by fields.state("choosingImage") { false }
    var inlineValues by fields.state<Map<String, PythonSourceValue>>("inlineValues") { emptyMap() }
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
    val recordLabel = stringResource(R.string.advanced_record)
    val editRequest = request as? AdvancedStepRequest.Edit
    val statement = if (deletionPrepared) null
        else editRequest?.let { state.analysis?.statements?.findStep(it.statement.id)?.withGestureResource(screenDraft, displaySize) }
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
        if (controller.state.value.source != initialSource || draft != null || inlineValues.isNotEmpty() ||
            fields.hasChildEdits("value") || fields.hasChildEdits("argument") ||
            fields.hasChildEdits("parameters") || retained.assetDraft != retained.originalAssets ||
            stepName.trim() != editRequest?.statement?.name.orEmpty()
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

    fun prepareCurrent(onPrepared: () -> Unit) {
        if (!ready) return
        val change = inlineValues.entries.firstOrNull()
        if (change != null) {
            val live = controller.state.value.analysis?.statements?.findStep(editRequest?.statement?.id.orEmpty())
            val field = live?.expressions?.firstOrNull { it.id == change.key }
            if (field == null) { error = staleMessage; return }
            mutate("Updated the selected expression", { controller.replaceExpression(field, change.value) }) {
                inlineValues = inlineValues - change.key
                prepareCurrent(onPrepared)
            }
        } else {
            val selected = controller.state.value.analysis?.statements?.findStep(editRequest?.statement?.id.orEmpty())
            if (selected != null && selected.canRename && stepName.trim() != selected.name.orEmpty()) {
                mutate("Updated the step name", { controller.renameStatement(selected, stepName.trim()) }, onPrepared)
            } else onPrepared()
        }
    }

    fun publish() = prepareCurrent(::publishCurrent)

    fun openBranch(blockId: String, title: String, record: Boolean = false) {
        if (tools == null || screenDraft == null) return
        // Stage pending parent settings before entering the carousel. Its Back applies the whole
        // transaction directly to the macro draft, then leaves the step wrapper after popping itself.
        prepareCurrent {
            val current = controller.state.value
            val block = current.analysis?.findStepBlock(blockId) ?: return@prepareCurrent
            tools(AdvancedScreenTool.Branch(title, screenDraft.copy(source = current.source), block,
                record = record, onConfirm = { updated ->
                    onScreenDraft(updated)
                    val applied = onApplySource(updated.source, null, null)
                    if (!applied) error = conflictMessage
                    applied
                }, onReturn = onDismiss))
        }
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
                itemsIndexed(imageTargets, key = { _, target -> target.first }) { index, target ->
                    AdvancedStepMenuRow(target.second, UiR.drawable.ic_image_condition, ready,
                        groupPosition = EditorChoiceGroupPosition.of(index, imageTargets.size)) { choose(target.first) }
                }
            }
        }
        return
    }

    selectedSound?.let { selection ->
        val selected = when (selection) {
            is StepValueSelection.Draft -> draft?.values?.get(selection.key)
            is StepValueSelection.Expression -> inlineValues[selection.id] ?: statement?.expressions?.firstOrNull { it.id == selection.id }?.value
            else -> null
        }
        AdvancedSoundPicker((selected as? PythonSourceValue.TextLiteral)?.value, fields.child("sound"),
            onDismiss = { selectedSound = null }, registerBackHandler = registerChildBack,
            onApply = { uri ->
                when (selection) {
                    is StepValueSelection.Draft -> draft = draft?.let { it.copy(values = it.values + (selection.key to PythonSourceValue.TextLiteral(uri))) }
                    is StepValueSelection.Expression -> inlineValues = inlineValues + (selection.id to PythonSourceValue.TextLiteral(uri))
                    else -> Unit
                }
                selectedSound = null
            })
        return
    }

    val valueSelection = selectedValue
    if (valueSelection != null) {
        val expression = if (valueSelection is StepValueSelection.Expression) {
            statement?.expressions?.firstOrNull { it.id == valueSelection.id }
                ?: editRequest?.statement?.expressions?.firstOrNull { it.id == valueSelection.id }
        } else null
        val selected = when (valueSelection) {
            is StepValueSelection.Expression -> inlineValues[valueSelection.id] ?: expression?.value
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
                    valueSelection is StepValueSelection.Draft && draft?.kind in setOf(NewStepKind.IfColor, NewStepKind.IfText, NewStepKind.IfNumber) &&
                        valueSelection.key == "condition" -> AdvancedValueEditorPurpose.ENTRY_CONDITION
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
                            inlineValues = inlineValues - valueSelection.id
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
        gesture.resourceId?.let { id ->
            val currentDraft = retained.assetDraft ?: screenDraft
            if (currentDraft != null) onScreenDraft(currentDraft.copy(gestures = currentDraft.gestures.map {
                if (it.id == id) it.copy(strokes = json,
                    geometry = displaySize?.let { size -> AdvancedGestureGeometry(size.x, size.y) } ?: it.geometry) else it
            }))
            return
        }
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
    if (editingMultiTouch || choosingGestureStroke) {
        AdvancedMultiTouchEditor(
            json = draft?.gesture ?: statement?.gesture?.strokes,
            fields = fields.child("multiTouch"),
            onApply = { json ->
                if (draft != null) draft = draft?.copy(gesture = json) else replaceRecordedGesture(json)
                editingMultiTouch = false
                choosingGestureStroke = false
            },
            onDismiss = { editingMultiTouch = false; choosingGestureStroke = false },
            registerBackHandler = registerChildBack,
        )
        return
    }

    if (choosingFlow) {
        AdvancedStepScaffold(stringResource(R.string.advanced_flows), busy = busy, error = error,
            onBack = { choosingFlow = false }, applyEnabled = false, onApply = {}, showApply = false,
            registerBackHandler = registerChildBack) {
            LazyColumn {
                val flows = state.analysis?.statements.orEmpty().filter { it.kind == "FunctionDef" && it.functionParameters != null }
                itemsIndexed(flows) { index, flow ->
                    val name = Regex("def\\s+([\\p{L}_][\\p{L}\\p{N}_]*)").find(flow.title)?.groupValues?.get(1)
                    if (name != null) AdvancedStepMenuRow(flow.name ?: flow.flowLabel ?: name, R.drawable.ic_advanced_function, editable,
                        groupPosition = EditorChoiceGroupPosition.of(index, flows.size)) {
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
        applyEnabled = ready && !isPicker && inlineValues.none { (id, value) ->
            (id.endsWith("/keyword/duration") || id.endsWith("/argument/2") && statement?.title?.startsWith("macro.tap(") == true) &&
                value == PythonSourceValue.NoneLiteral
        } && (draft == null || draft?.toTemplate() != null),
        onApply = if (request is AdvancedStepRequest.Edit) ::publish else {
            {
                if (insertionPrepared) publishCurrent()
                else {
                    var template = draft?.toTemplate()
                    if (template is PythonSourceTemplate.Gesture && screenDraft != null) {
                        val (updatedAssets, resource) = (retained.assetDraft ?: screenDraft).withRecordedGesture(
                            (template as PythonSourceTemplate.Gesture).strokes, stepName.trim().ifEmpty { "Gesture" },
                            displaySize?.let { AdvancedGestureGeometry(it.x, it.y) })
                        onScreenDraft(updatedAssets)
                        template = PythonSourceTemplate.GestureResource(resource.id)
                    }
                    val block = state.analysis?.findStepBlock((request as AdvancedStepRequest.Insert).block.id)
                    if (template == null || block == null) error = failedMessage
                    else mutate("Inserted a step", {
                        controller.insertStatement(block, requireNotNull(template), request.beforeId)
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
                val block = (request as AdvancedStepRequest.Insert).block
                fun choose(kind: NewStepKind) {
                    if (kind == NewStepKind.IfImage) { choosingImage = true; return }
                    val created = NewStepDraft.create(kind, defaultGroupName)
                    draft = created
                    if (kind in setOf(NewStepKind.IfColor, NewStepKind.IfText, NewStepKind.IfNumber)) {
                        fields.resetChild("value")
                        selectedValue = StepValueSelection.Draft("condition", R.string.advanced_step_condition)
                    }
                    if (kind == NewStepKind.MultiTouch) {
                        fields.resetChild("multiTouch"); editingMultiTouch = true
                    }
                    if (kind == NewStepKind.Swipe && tools != null) tools(AdvancedScreenTool.Position(SwipeDescription()) { result ->
                        draft = created.copy(gesture = recordedGestureJson(result))
                    })
                }
                if (category == null) {
                    val quickSteps = listOf(NewStepKind.Tap, NewStepKind.Swipe, NewStepKind.MultiTouch,
                        NewStepKind.IfImage, NewStepKind.Sleep, NewStepKind.ExecutionGroup)
                    val hasRecording = tools != null && screenDraft != null
                    val quickCount = quickSteps.size + if (hasRecording) 1 else 0
                    item { AdvancedStepMenuHeading(stringResource(R.string.advanced_step_quick_actions)) }
                    if (tools != null && screenDraft != null) item {
                        AdvancedStepMenuRow(stringResource(R.string.advanced_record), UiR.drawable.ic_gesture_record, ready,
                            groupPosition = EditorChoiceGroupPosition.First) {
                            openBranch(block.id, recordLabel, record = true)
                        }
                    }
                    itemsIndexed(quickSteps) { index, kind ->
                        AdvancedStepMenuRow(stringResource(kind.title), kind.icon, ready,
                            groupPosition = EditorChoiceGroupPosition.of(index + if (hasRecording) 1 else 0, quickCount)) { choose(kind) }
                    }
                    item { AdvancedStepMenuHeading(stringResource(R.string.advanced_step_categories), separate = true) }
                    itemsIndexed(StepCategory.entries) { index, section ->
                        AdvancedStepMenuRow(stringResource(section.title), section.icon, ready,
                            groupPosition = EditorChoiceGroupPosition.of(index, StepCategory.entries.size)) { category = section }
                    }
                } else {
                    val choices = NewStepKind.entries.filter { it.category == category && it.allowedIn(block) &&
                        it != NewStepKind.TapMatch && it != NewStepKind.Function }
                    itemsIndexed(choices) { index, kind ->
                        AdvancedStepMenuRow(stringResource(kind.title), kind.icon, ready,
                            groupPosition = EditorChoiceGroupPosition.of(index, choices.size)) { choose(kind) }
                    }
                }
            } else if (draft != null) {
                val current = draft!!
                if (current.kind == NewStepKind.MultiTouch) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_step_multi_touch), UiR.drawable.ic_simultaneous_touch, editable,
                        groupPosition = if (current.gesture != null) EditorChoiceGroupPosition.First else EditorChoiceGroupPosition.Single) {
                        fields.resetChild("multiTouch"); editingMultiTouch = true
                    }
                }
                if (current.kind == NewStepKind.Swipe) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_screen_position), UiR.drawable.ic_swipe, editable && tools != null,
                        groupPosition = if (current.gesture != null) EditorChoiceGroupPosition.First else EditorChoiceGroupPosition.Single) {
                        tools?.invoke(AdvancedScreenTool.Position(current.gesture?.let(::recordedGestureDescription) ?: SwipeDescription()) { result ->
                            draft = current.copy(gesture = recordedGestureJson(result))
                        })
                    }
                }
                if (current.gesture != null) item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_duration),
                        stringResource(R.string.advanced_gesture_touches, org.json.JSONArray(current.gesture).length()), editable,
                        groupPosition = EditorChoiceGroupPosition.Last) {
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
                    val x = current.values["x"].literalNumber()?.toFloat()
                    val y = current.values["y"].literalNumber()?.toFloat()
                    val position = if (current.match != null || x == null || y == null) null else PointF(x, y)
                    ClickPositionEditor(ClickPositionUiState(
                        positionType = if (current.match == null) Click.PositionType.USER_SELECTED else Click.PositionType.ON_DETECTED_CONDITION,
                        isTypeFieldVisible = freshMatches.isNotEmpty(), isClickOffsetVisible = false,
                        isClickOffsetEnabled = false, isSelectorEnabled = editable && (current.match != null || tools != null),
                        isSelectorInError = current.match == null && position == null,
                        selectorTitle = stringResource(if (current.match == null) R.string.advanced_screen_position else R.string.advanced_step_fresh_match),
                        selectorDescription = if (current.match != null) advancedFreshMatchSummary(current.match, imageTargets, colorTargets, textTargets)
                            else position?.let { "${it.x.toInt()}, ${it.y.toInt()}" }
                                ?: stringResource(R.string.advanced_step_choose_position),
                    ), onTypeSelected = { type ->
                        draft = current.copy(match = if (type == Click.PositionType.ON_DETECTED_CONDITION) freshMatches.firstOrNull() else null)
                    }, onPositionSelected = { tools?.invoke(AdvancedScreenTool.Position(ClickDescription(((current.values["duration"].literalNumber() ?: .08) * 1000).toLong(), position)) { result ->
                        (result as? ClickDescription)?.position?.let { point -> draft = current.copy(match = null,
                            values = current.values + ("x" to PythonSourceValue.IntegerLiteral(point.x.toLong())) +
                                ("y" to PythonSourceValue.IntegerLiteral(point.y.toLong()))) }
                    }) }, onConditionSelected = { selectingFreshMatch = true }, onOffsetSelected = {},
                        modifier = Modifier.padding(16.dp))
                }
                val actionFields = current.kind.fields.filterNot {
                    current.kind == NewStepKind.Tap && tools != null && it.key in setOf("x", "y")
                }
                itemsIndexed(actionFields, key = { _, field -> field.key }) { index, field ->
                    EditorGroupedItem(EditorChoiceGroupPosition.of(index, actionFields.size)) {
                        val value = current.values.getValue(field.key)
                        if (current.kind == NewStepKind.Tap && field.key == "duration" &&
                            (value.literalNumber() != null || value == PythonSourceValue.NoneLiteral)) {
                            var milliseconds by fields.state("clickMilliseconds") { ((value.literalNumber() ?: .08) * 1000).toLong().toString() }
                            NumericField(milliseconds, stringResource(R.string.advanced_step_press_duration),
                                milliseconds.toLongOrNull()?.let { it !in 1..59_999 } != false,
                                { raw ->
                                    milliseconds = raw
                                    val seconds = raw.toLongOrNull()?.takeIf { it in 1..59_999 }?.let { PythonSourceValue.DecimalLiteral(it / 1000.0) }
                                        ?: PythonSourceValue.NoneLiteral
                                    draft = current.copy(values = current.values + ("duration" to seconds))
                                }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), enabled = editable)
                        } else if (current.kind.deviceMethod() != null) AdvancedDeviceActionValue(
                            key = if (current.kind == NewStepKind.SystemAction) "action" else field.key.takeUnless { it == "action" } ?: "intent_action",
                            label = stringResource(field.label), value = value, enabled = editable,
                            onChange = { draft = current.copy(values = current.values + (field.key to it)) },
                            onExpression = { fields.resetChild("value"); selectedValue = StepValueSelection.Draft(field.key, field.label) },
                            onPick = when {
                                current.kind == NewStepKind.PlaySound && field.key == "uri" -> ({ fields.resetChild("sound"); selectedSound = StepValueSelection.Draft(field.key, field.label) })
                                current.kind == NewStepKind.ExternalAction && field.key == "name" && tools != null -> ({
                                    tools(AdvancedScreenTool.ExternalAction { name -> draft = current.copy(values = current.values + ("name" to PythonSourceValue.TextLiteral(name))) })
                                })
                                else -> null
                            },
                        ) else AdvancedStepValueRow(
                            label = stringResource(field.label),
                            summary = if (current.kind == NewStepKind.ExecutionGroup && field.key == "condition" &&
                                value == PythonSourceValue.NoneLiteral) stringResource(R.string.advanced_step_no_entry_check)
                                else if (current.kind == NewStepKind.WaitFor && field.key == "condition" &&
                                    value == PythonSourceValue.NoneLiteral) stringResource(R.string.advanced_value_choose)
                                else advancedValueSummary(value, imageTargets, colorTargets, textTargets, settings),
                            enabled = editable,
                        ) { fields.resetChild("value"); selectedValue = StepValueSelection.Draft(field.key, field.label) }
                    }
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
                            groupPosition = EditorChoiceGroupPosition.of(index, current.arguments.size + 1),
                        ) { fields.resetChild("argument"); selectedArgument = index }
                    }
                    item {
                        AdvancedStepMenuRow(stringResource(R.string.advanced_step_add_argument), UiR.drawable.ic_add, editable,
                            groupPosition = if (current.arguments.isEmpty()) EditorChoiceGroupPosition.Single else EditorChoiceGroupPosition.Last) {
                            fields.resetChild("argument"); selectedArgument = current.arguments.size
                        }
                    }
                }
            } else if (statement != null) {
                val click = (statement.screenGesture(screenDraft, displaySize) as? ClickDescription)?.let { original ->
                    fun coordinate(index: Int, keyword: String): Float? = statement.expressions.firstOrNull {
                        it.id.endsWith("/argument/$index") || it.id.endsWith("/keyword/$keyword")
                    }?.let { field -> (inlineValues[field.id] ?: field.value).literalNumber()?.toFloat() }
                    val x = coordinate(0, "x"); val y = coordinate(1, "y")
                    if (x != null && y != null) original.copy(position = PointF(x, y)) else original
                }
                if (tools != null && (click != null || matchedTap != null)) item {
                    ClickPositionEditor(ClickPositionUiState(
                        positionType = if (matchedTap == null) Click.PositionType.USER_SELECTED else Click.PositionType.ON_DETECTED_CONDITION,
                        isTypeFieldVisible = false, isClickOffsetVisible = false, isClickOffsetEnabled = false,
                        isSelectorEnabled = editable, isSelectorInError = false,
                        selectorTitle = stringResource(if (matchedTap == null) R.string.advanced_screen_position else R.string.advanced_step_fresh_match),
                        selectorDescription = matchedTap?.let { advancedFreshMatchSummary(it, imageTargets, colorTargets, textTargets) }
                            ?: click?.position?.let { "${it.x.toInt()}, ${it.y.toInt()}" },
                    ), onTypeSelected = {}, onPositionSelected = {
                        click?.let { tools(AdvancedScreenTool.Position(it) { result ->
                            if (statement.gesture != null) replaceRecordedGesture(recordedGestureJson(result))
                            else (result as? ClickDescription)?.position?.let { point ->
                                val x = statement.expressions.firstOrNull { it.id.endsWith("/argument/0") || it.id.endsWith("/keyword/x") }
                                val y = statement.expressions.firstOrNull { it.id.endsWith("/argument/1") || it.id.endsWith("/keyword/y") }
                                if (x != null && y != null) inlineValues = inlineValues +
                                    (x.id to PythonSourceValue.IntegerLiteral(point.x.toLong())) +
                                    (y.id to PythonSourceValue.IntegerLiteral(point.y.toLong()))
                            }
                        }) }
                    }, onConditionSelected = { selectingFreshMatch = true }, onOffsetSelected = {},
                        modifier = Modifier.padding(16.dp))
                }
                if (tools != null && click == null && matchedTap == null && statement.screenGesture(screenDraft, displaySize) != null) item {
                    AdvancedStepMenuRow(stringResource(R.string.advanced_screen_position), UiR.drawable.ic_click, editable) {
                        val description = statement.screenGesture(screenDraft, displaySize)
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
                            openBranch(body.id, body.label)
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
                statement.executionGroup?.let { group -> item {
                    val showName = statement.screenBranches().firstOrNull()?.id == statement.blocks.firstOrNull()?.id
                    EditorChoiceGroup(if (showName) listOf(false, true) else listOf(true)) { policy ->
                        if (!policy) AdvancedStepValueRow(stringResource(R.string.advanced_step_group_name), group.name, editable) {
                            fields.resetChild("value"); selectedValue = StepValueSelection.GroupName
                        }
                        else AdvancedStepValueRow(stringResource(R.string.advanced_step_execution_policy),
                            advancedExecutionPolicyLabel(group.policy), editable) { editingGroupPolicy = true }
                    }
                } }
                matchedTap?.takeIf { tools == null }?.let { match -> item {
                    AdvancedStepValueRow(stringResource(R.string.advanced_step_fresh_match),
                        advancedFreshMatchSummary(match, imageTargets, colorTargets, textTargets), editable) {
                        selectingFreshMatch = true
                    }
                } }
                val actionExpressions = statement.expressions.filterNot { field ->
                    (matchedTap != null || click != null && tools != null) && field.id.substringAfter("/expression/") in
                        setOf("argument/0", "argument/1", "keyword/x", "keyword/y") ||
                    field.id.endsWith("/expression/wait") && statement.expressions.any { expression ->
                        expression.id.endsWith("/expression/predicate") || expression.id.endsWith("/expression/callback")
                    }
                }
                itemsIndexed(actionExpressions, key = { _, field -> field.id }) { index, field ->
                    EditorGroupedItem(EditorChoiceGroupPosition.of(index, actionExpressions.size)) {
                        val kind = statement.deviceKind()
                        val path = field.id.substringAfter("/expression/")
                        val deviceField = if (path.startsWith("keyword/")) kind?.fields?.firstOrNull { it.key == path.substringAfter("keyword/") }
                            else path.substringAfter("argument/", "").toIntOrNull()?.let { kind?.fields?.getOrNull(it) }
                        if (statement.title.startsWith("macro.tap(") &&
                            (path == "keyword/duration" || path == "argument/2") && field.value.literalNumber() != null) {
                            var milliseconds by fields.state("clickMilliseconds") { (field.value.literalNumber()!! * 1000).toLong().toString() }
                            NumericField(milliseconds, stringResource(R.string.advanced_step_press_duration),
                                milliseconds.toLongOrNull()?.let { it !in 1..59_999 } != false,
                                { raw ->
                                    milliseconds = raw
                                    inlineValues = inlineValues + (field.id to (raw.toLongOrNull()?.takeIf { it in 1..59_999 }
                                        ?.let { PythonSourceValue.DecimalLiteral(it / 1000.0) } ?: PythonSourceValue.NoneLiteral))
                                }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), enabled = editable)
                        } else if (deviceField != null) AdvancedDeviceActionValue(
                            // An Intent action is free text, rather than the system Back/Home selector.
                            key = if (kind == NewStepKind.SystemAction) "action" else deviceField.key.takeUnless { it == "action" } ?: "intent_action",
                            label = stringResource(deviceField.label), value = inlineValues[field.id] ?: field.value, enabled = editable,
                            onChange = { inlineValues = inlineValues + (field.id to it) },
                            onExpression = { fields.resetChild("value"); selectedValue = StepValueSelection.Expression(field.id, deviceField.label) },
                            onPick = when {
                                kind == NewStepKind.PlaySound && deviceField.key == "uri" -> ({ fields.resetChild("sound"); selectedSound = StepValueSelection.Expression(field.id, deviceField.label) })
                                kind == NewStepKind.ExternalAction && deviceField.key == "name" && tools != null -> ({
                                    tools(AdvancedScreenTool.ExternalAction { name -> inlineValues = inlineValues + (field.id to PythonSourceValue.TextLiteral(name)) })
                                })
                                else -> null
                            },
                        ) else AdvancedStepValueRow(
                            label = field.stepFieldLabel(statement),
                            summary = advancedValueSummary(field.value, imageTargets, colorTargets, textTargets, settings),
                            enabled = ready,
                        ) { fields.resetChild("value"); selectedValue = StepValueSelection.Expression(field.id, field.stepFieldLabelResource(statement)) }
                    }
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
    Actions(R.string.advanced_step_screen_device, UiR.drawable.ic_click),
    Flow(R.string.advanced_step_logic, UiR.drawable.ic_condition),
    Functions(R.string.advanced_step_functions_variables, UiR.drawable.ic_folder),
    Controls(R.string.advanced_step_macro_controls, UiR.drawable.ic_stop),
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
        NewStepField("x", R.string.advanced_step_x, PythonSourceValue.NoneLiteral),
        NewStepField("y", R.string.advanced_step_y, PythonSourceValue.NoneLiteral),
        NewStepField("duration", R.string.advanced_step_duration, PythonSourceValue.DecimalLiteral(.08)),
    )),
    Swipe(StepCategory.Actions, R.string.advanced_swipe, UiR.drawable.ic_swipe),
    MultiTouch(StepCategory.Actions, R.string.advanced_step_multi_touch, UiR.drawable.ic_simultaneous_touch),
    WriteText(StepCategory.Actions, R.string.advanced_step_write_text, UiR.drawable.ic_action_set_text, listOf(
        NewStepField("text", R.string.advanced_step_text, PythonSourceValue.TextLiteral("")),
        NewStepField("validate", R.string.advanced_step_validate_text, PythonSourceValue.BooleanLiteral(false)),
    )),
    SystemAction(StepCategory.Actions, R.string.advanced_step_system_action, UiR.drawable.ic_action_system, listOf(
        NewStepField("action", R.string.advanced_step_system_action, PythonSourceValue.TextLiteral("back")),
    )),
    ExternalAction(StepCategory.Actions, R.string.advanced_step_external_action, UiR.drawable.ic_external_action, listOf(
        NewStepField("name", R.string.advanced_step_external_event, PythonSourceValue.TextLiteral("")),
    )),
    Notify(StepCategory.Actions, R.string.advanced_step_notification, UiR.drawable.ic_action_notification, listOf(
        NewStepField("title", R.string.advanced_step_title, PythonSourceValue.TextLiteral("Macrion")),
        NewStepField("message", R.string.advanced_step_message, PythonSourceValue.TextLiteral("")),
        NewStepField("importance", R.string.advanced_step_importance, PythonSourceValue.IntegerLiteral(3)),
    )),
    PlaySound(StepCategory.Actions, R.string.advanced_step_play_sound, UiR.drawable.ic_action_play_sound, listOf(
        NewStepField("uri", R.string.advanced_step_sound_uri, PythonSourceValue.TextLiteral("")),
    )),
    Screenshot(StepCategory.Actions, R.string.advanced_step_screenshot, UiR.drawable.ic_action_screenshot, listOf(
        NewStepField("folder_uri", R.string.advanced_step_folder_uri, PythonSourceValue.NoneLiteral),
        NewStepField("folder_name", R.string.advanced_step_folder_name, PythonSourceValue.NoneLiteral),
    )),
    Intent(StepCategory.Actions, R.string.advanced_step_intent, UiR.drawable.ic_intent, listOf(
        NewStepField("action", R.string.advanced_step_intent_action, PythonSourceValue.TextLiteral("")),
        NewStepField("broadcast", R.string.advanced_step_broadcast, PythonSourceValue.BooleanLiteral(false)),
        NewStepField("component", R.string.advanced_step_component, PythonSourceValue.NoneLiteral),
        NewStepField("data", R.string.advanced_step_intent_data, PythonSourceValue.NoneLiteral),
        NewStepField("flags", R.string.advanced_step_intent_flags, PythonSourceValue.IntegerLiteral(0)),
        NewStepField("extras", R.string.advanced_step_intent_extras, PythonSourceValue.DictionaryLiteral(emptyList())),
    )),
    TapMatch(StepCategory.Actions, R.string.advanced_step_tap_match, UiR.drawable.ic_click),
    Sleep(StepCategory.Actions, R.string.advanced_step_sleep, UiR.drawable.ic_wait, listOf(
        NewStepField("seconds", R.string.advanced_step_seconds, PythonSourceValue.DecimalLiteral(1.0)),
    )),
    Report(StepCategory.Controls, R.string.advanced_step_report, UiR.drawable.ic_action_notification, listOf(
        NewStepField("value", R.string.advanced_step_message, PythonSourceValue.TextLiteral("")),
    )),
    Stop(StepCategory.Controls, R.string.advanced_step_stop, UiR.drawable.ic_stop),
    IfImage(StepCategory.Actions, R.string.advanced_if_image, UiR.drawable.ic_image_condition, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.NoneLiteral),
    )),
    IfColor(StepCategory.Actions, R.string.advanced_step_detect_color, UiR.drawable.ic_color_condition, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.ColorCheck("")),
    )),
    IfNumber(StepCategory.Actions, R.string.advanced_step_detect_number, UiR.drawable.ic_numbers, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.NumberCheck("")),
    )),
    IfText(StepCategory.Actions, R.string.advanced_step_detect_text, UiR.drawable.ic_text_condition, listOf(
        NewStepField("condition", R.string.advanced_step_condition, PythonSourceValue.TextCheck("")),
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
    CancellationHandler(StepCategory.Controls, R.string.advanced_step_cancellation_handler, UiR.drawable.ic_cancel),
    Break(StepCategory.Flow, R.string.advanced_step_break, UiR.drawable.ic_stop),
    Continue(StepCategory.Flow, R.string.advanced_step_continue, UiR.drawable.ic_play_arrow),
    Function(StepCategory.Functions, R.string.advanced_step_function, R.drawable.ic_advanced_function, needsName = true),
    Call(StepCategory.Functions, R.string.advanced_step_call, UiR.drawable.ic_external_action, needsName = true),
    StartRoutine(StepCategory.Functions, R.string.advanced_step_start, UiR.drawable.ic_play_arrow, needsName = true),
    Return(StepCategory.Functions, R.string.advanced_step_return, UiR.drawable.ic_back, listOf(
        NewStepField("value", R.string.advanced_step_value, PythonSourceValue.NoneLiteral),
    )),
    Assign(StepCategory.Functions, R.string.advanced_step_assign, UiR.drawable.ic_change_counter, listOf(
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

private fun NewStepKind.deviceMethod(): String? = when (this) {
    NewStepKind.WriteText -> "write_text"
    NewStepKind.SystemAction -> "system_action"
    NewStepKind.ExternalAction -> "external_action"
    NewStepKind.Notify -> "notify"
    NewStepKind.PlaySound -> "play_sound"
    NewStepKind.Screenshot -> "capture_screenshot"
    NewStepKind.Intent -> "send_intent"
    else -> null
}
private fun PythonSourceStatement.deviceKind(): NewStepKind? = NewStepKind.entries.firstOrNull {
    it.deviceMethod()?.let { method -> title.startsWith("macro.$method(") } == true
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
            NewStepKind.Swipe, NewStepKind.MultiTouch -> gesture?.let(PythonSourceTemplate::Gesture)
            NewStepKind.WriteText, NewStepKind.SystemAction, NewStepKind.ExternalAction,
            NewStepKind.Notify, NewStepKind.PlaySound, NewStepKind.Screenshot, NewStepKind.Intent -> {
                if (kind.fields.any { it.key in setOf("action", "name", "uri") &&
                        (values[it.key] as? PythonSourceValue.TextLiteral)?.value?.isBlank() == true }) return null
                PythonSourceTemplate.DeviceAction(requireNotNull(kind.deviceMethod()),
                    kind.fields.map { PythonSourceArgument(values.getValue(it.key), it.key) })
            }
            NewStepKind.Tap -> if (values["duration"] == PythonSourceValue.NoneLiteral) null else match?.let { PythonSourceTemplate.TapGroupResult(it.binding, it.alias, values["duration"]) }
                ?: if (values["x"] == PythonSourceValue.NoneLiteral || values["y"] == PythonSourceValue.NoneLiteral ||
                    values["duration"] == PythonSourceValue.NoneLiteral) null
                else PythonSourceTemplate.Tap(values.getValue("x"), values.getValue("y"), values["duration"])
            NewStepKind.TapMatch -> match?.let { PythonSourceTemplate.TapGroupResult(it.binding, it.alias) }
            NewStepKind.Sleep -> PythonSourceTemplate.DelayValue(values.getValue("seconds"))
            NewStepKind.Report -> PythonSourceTemplate.ReportValue(values.getValue("value"))
            NewStepKind.Stop -> PythonSourceTemplate.StopMacro
            NewStepKind.If, NewStepKind.IfImage, NewStepKind.IfColor, NewStepKind.IfText, NewStepKind.IfNumber -> values.getValue("condition").let { condition ->
                if (condition is PythonSourceValue.ColorCheck && condition.targetId.isBlank() ||
                    condition is PythonSourceValue.TextCheck && condition.targetId.isBlank() ||
                    condition is PythonSourceValue.NumberCheck && condition.targetId.isBlank()) return null
                if (condition is PythonSourceValue.ImageCheck || condition is PythonSourceValue.ColorCheck ||
                    condition is PythonSourceValue.TextCheck || condition is PythonSourceValue.NumberCheck || condition is PythonSourceValue.ImagesCheck) PythonSourceTemplate.ValueExecutionGroup("If", "wait", condition)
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
internal fun AdvancedStepValueRow(label: String, summary: String, enabled: Boolean,
    groupPosition: EditorChoiceGroupPosition = EditorChoiceGroupPosition.Single, onClick: () -> Unit) {
    EditorChoiceCard(title = label, description = summary, enabled = enabled,
        groupPosition = groupPosition, onClick = onClick)
}

@Composable
private fun AdvancedStepMenuHeading(label: String, separate: Boolean = false) {
    Text(label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(start = 32.dp, end = 16.dp,
            top = if (separate) 24.dp else 8.dp, bottom = 8.dp).semantics { heading() })
}

@Composable
private fun AdvancedStepMenuRow(label: String, @DrawableRes icon: Int, enabled: Boolean,
    groupPosition: EditorChoiceGroupPosition? = EditorChoiceGroupPosition.Single, onClick: () -> Unit) {
    EditorChoiceCard(title = label, icon = icon, enabled = enabled, groupPosition = groupPosition, onClick = onClick)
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
            deviceKind() != null -> requireNotNull(deviceKind()).title
            title.startsWith("macro.tap(") -> R.string.advanced_step_tap
            title.startsWith("macro.sleep(") -> R.string.advanced_step_sleep
            title.startsWith("macro.wait_for(") -> R.string.advanced_step_wait_for
            title.startsWith("macro.report(") -> R.string.advanced_step_report
            title.startsWith("macro.stop_macro(") -> R.string.advanced_step_stop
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
    val kind = statement.deviceKind()
    val deviceKey = if (path.startsWith("keyword/")) path.substringAfter("keyword/") else
        path.substringAfter("argument/", "").toIntOrNull()?.let { kind?.fields?.getOrNull(it)?.key }
    kind?.fields?.firstOrNull { it.key == deviceKey }?.let { return stringResource(it.label) }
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
