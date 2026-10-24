/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.view.View
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import io.github.vibhor1102.macrion.core.ui.compose.EditorGroupedItem
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroupPosition
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.core.ui.bindings.dialogs.DialogNavigationButton
import io.github.vibhor1102.macrion.core.ui.bindings.dialogs.TopBarNavigationView
import io.github.vibhor1102.macrion.core.ui.R as UiR
import kotlinx.coroutines.launch

/** Owned by the Activity ViewModel or overlay controller, independently of screen recreation. */
internal class AdvancedMacroEditorUiState {
    val outlineController = AdvancedEditorOutlineController()
    var outline by mutableStateOf(AdvancedEditorOutlineState())
    var outlineAnalysis by mutableStateOf<PythonSourceAnalysis?>(null, referentialEqualityPolicy())
    var destination by mutableStateOf(AdvancedNativeDestination.EDITOR)
    val pythonEditor = AdvancedPythonEditorState()
    var pythonValue: TextFieldValue
        get() = pythonEditor.file.value
        set(value) { pythonEditor.file.value = value }
    var pythonJumpOffset: Int?
        get() = pythonEditor.file.jumpOffset
        set(value) { pythonEditor.file.jumpOffset = value }
    val listStates = mutableMapOf<String, LazyListState>()
    var child by mutableStateOf<AdvancedNativeChild?>(null)
    var unitPicker by mutableStateOf(false)
    var flowCreation by mutableStateOf(false)
    var flowProperties by mutableStateOf(false)
    var flowName by mutableStateOf("")
    var pendingFlow by mutableStateOf<String?>(null)
    var flowStartup by mutableStateOf(true)
    var flowError by mutableStateOf<String?>(null)
    var closeConfirmation by mutableStateOf(false)
    var captureConfirmation by mutableStateOf(false)
    var desktopConnection by mutableStateOf(false)
    var contextKey by mutableStateOf<String?>(null)
}

internal enum class AdvancedEditorPresentation { APP_WINDOW, OVERLAY }

internal enum class AdvancedNativeDestination(@StringRes val label: Int, @DrawableRes val symbol: Int) {
    EDITOR(R.string.advanced_native_editor, UiR.drawable.ic_edit),
    PYTHON(R.string.advanced_native_python, R.drawable.ic_advanced_code),
    RESOURCES(R.string.advanced_native_resources, UiR.drawable.ic_image_condition),
    SETTINGS(R.string.advanced_native_settings, UiR.drawable.ic_settings),
}

internal sealed interface AdvancedNativeChild {
    val draft: AdvancedMacroDraft
    val generation: Long
    data class Step(val request: AdvancedStepRequest, override val draft: AdvancedMacroDraft,
        override val generation: Long, val uiState: AdvancedStepEditorUiState = AdvancedStepEditorUiState()) : AdvancedNativeChild
    data class Resource(val request: AdvancedResourceRequest, override val draft: AdvancedMacroDraft,
        override val generation: Long, val uiState: AdvancedResourceEditorUiState = AdvancedResourceEditorUiState()) : AdvancedNativeChild
}

/** Sparse outline and focused child menus share one exact-source working draft. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun AdvancedMacroEditorScreen(
    session: AdvancedMacroEditorSession,
    analysisService: PythonSourceAnalysisService,
    onClose: () -> Unit,
    onCapture: (String) -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedMacroEditorUiState? = null,
    presentation: AdvancedEditorPresentation = AdvancedEditorPresentation.APP_WINDOW,
) {
    val captureTarget = LocalAdvancedTargetCapture.current
    val ui = uiState ?: remember(session) { AdvancedMacroEditorUiState() }
    val current by session.state.collectAsStateWithLifecycle()
    val sourceState = current.sourceState
    val draft = current.draft
    val analysis = sourceState?.analysis?.takeIf { it.source == sourceState.source }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val busy = current.busy || sourceState?.isApplying == true
    val hideBottomNavigation = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT &&
        WindowInsets.isImeVisible
    val canEdit = !busy && sourceState?.canEditStructure == true
    val unsavedMessage = stringResource(R.string.advanced_native_save_changed)
    val invalidMessage = stringResource(R.string.advanced_native_fix_python)
    val feedbackError = current.error
    val feedbackMessage = current.message

    LaunchedEffect(AnalysisIdentity(analysis)) {
        if (analysis != null) {
            val move = sourceState?.lastStructureRequest as? PythonSourceStructureRequest.Move
            ui.outline = ui.outlineController.update(analysis, sourceState?.lastSourcePatch,
                move?.statementId, move?.direction ?: 0)
            ui.pendingFlow?.let { label ->
                ui.outline.units.lastOrNull { it.title == label }?.let { unit -> ui.outline = ui.outlineController.selectUnit(unit.key) }
                ui.pendingFlow = null
            }
            ui.outlineAnalysis = analysis
        }
    }
    LaunchedEffect(draft?.source, draft?.modules, ui.pythonEditor.path) {
        if (ui.pythonEditor.path != "program.py" && ui.pythonEditor.path !in draft?.modules.orEmpty())
            ui.pythonEditor.select("program.py")
        (if (ui.pythonEditor.path == "program.py") draft?.source else draft?.modules?.get(ui.pythonEditor.path))?.let { source ->
            if (ui.pythonValue.text != source) ui.pythonValue = TextFieldValue(source,
                TextRange(ui.pythonValue.selection.start.coerceIn(0, source.length),
                    ui.pythonValue.selection.end.coerceIn(0, source.length)))
        }
    }
    LaunchedEffect(feedbackError, feedbackMessage) {
        val message = feedbackError ?: feedbackMessage ?: return@LaunchedEffect
        snackbar.showSnackbar(message)
        if (session.state.value.error == feedbackError && session.state.value.message == feedbackMessage)
            session.clearMessage()
    }
    LaunchedEffect(sourceState?.message) {
        val message = sourceState?.message ?: return@LaunchedEffect
        if (!message.startsWith("Updated ") && !message.startsWith("Inserted ") &&
            !message.startsWith("Moved ") && !message.startsWith("Deleted ")) snackbar.showSnackbar(message)
    }

    fun openPython(span: PythonSourceSpan? = null) {
        ui.child = null
        ui.unitPicker = false
        ui.destination = AdvancedNativeDestination.PYTHON
        ui.pythonEditor.select("program.py")
        val source = session.state.value.sourceState?.source.orEmpty()
        ui.pythonValue = TextFieldValue(source, TextRange(span?.start?.coerceIn(0, source.length) ?: 0))
        ui.pythonJumpOffset = span?.start?.coerceIn(0, source.length)
    }
    fun requestClose() {
        if (busy) return
        if (session.dirty) ui.closeConfirmation = true else onClose()
    }
    fun saveThen(action: (String) -> Unit, requireValid: Boolean) {
        session.save {
            val saved = session.state.value
            if (saved.dirty) {
                scope.launch { snackbar.showSnackbar(unsavedMessage) }
                return@save
            }
            if (requireValid && saved.sourceState?.canEditStructure != true) {
                scope.launch { snackbar.showSnackbar(invalidMessage) }
                return@save
            }
            saved.document?.id?.let(action)
        }
    }
    fun editStep(statement: PythonSourceStatement, block: PythonSourceBlock) {
        val snapshot = session.state.value
        val liveAnalysis = snapshot.sourceState?.analysis ?: return
        if (snapshot.sourceState?.canEditStructure != true || snapshot.busy) return
        if (!liveAnalysis.statements.hasIdentity(statement) || !liveAnalysis.hasBlockIdentity(block)) return
        ui.child = AdvancedNativeChild.Step(AdvancedStepRequest.Edit(liveAnalysis.revision, statement, block),
            snapshot.draft ?: return, snapshot.generation)
    }
    fun insertStep(block: PythonSourceBlock, before: String? = null) {
        val snapshot = session.state.value
        val liveAnalysis = snapshot.sourceState?.analysis ?: return
        if (snapshot.sourceState?.canEditStructure != true || snapshot.busy) return
        if (!liveAnalysis.hasBlockIdentity(block)) return
        ui.child = AdvancedNativeChild.Step(AdvancedStepRequest.Insert(liveAnalysis.revision, block, before),
            snapshot.draft ?: return, snapshot.generation)
    }
    val rootBack: () -> Unit = {
        when {
            busy -> Unit
            ui.closeConfirmation -> ui.closeConfirmation = false
            ui.captureConfirmation -> ui.captureConfirmation = false
            ui.pythonEditor.fileAction != null -> ui.pythonEditor.fileAction = null
            ui.pythonEditor.filesMenu -> ui.pythonEditor.filesMenu = false
            ui.unitPicker -> ui.unitPicker = false
            ui.destination == AdvancedNativeDestination.PYTHON && ui.pythonEditor.focus -> ui.pythonEditor.focus = false
            ui.child != null -> ui.child = null
            ui.outline.focusPath.isNotEmpty() -> ui.outline = ui.outlineController.clearFocus()
            else -> requestClose()
        }
    }
    if (ui.desktopConnection) {
        io.github.vibhor1102.macrion.advanced.desktop.DesktopConnectionScreen(
            onBack = { ui.desktopConnection = false }, registerBackHandler = registerBackHandler)
        return
    }
    val child = ui.child
    if (child == null) {
        BackHandler(onBack = rootBack)
        DisposableEffect(rootBack) {
            registerBackHandler(rootBack)
            onDispose { registerBackHandler(null) }
        }
    }

    if (child is AdvancedNativeChild.Step) {
        key(child) {
            Box(if (presentation == AdvancedEditorPresentation.APP_WINDOW) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier) {
                AdvancedTransactionalStepEditor(child.request, child.draft, analysisService, child.uiState,
                    onApply = { updated, patch, request ->
                        val live = session.state.value
                        if (live.generation != child.generation || live.draft?.source != child.draft.source || live.busy) false
                        else session.updateSourceDraft(child.generation, updated, patch, request)
                    }, onDismiss = { ui.child = null }, onOpenPython = ::openPython,
                    registerBackHandler = registerBackHandler)
            }
        }
        return
    }
    if (child is AdvancedNativeChild.Resource) {
        key(child) {
            Box(if (presentation == AdvancedEditorPresentation.APP_WINDOW) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier) {
                AdvancedResourceEditorScreen(child.request, child.draft, child.generation,
                    onApply = { expected, transform ->
                        val live = session.state.value
                        live.generation == child.generation && expected == child.generation &&
                            live.draft?.source == child.draft.source && session.updateDraft(expected, transform)
                    }, onDismiss = { ui.child = null }, registerBackHandler = registerBackHandler,
                    uiState = child.uiState)
            }
        }
        return
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rail = maxWidth >= 600.dp
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
            contentWindowInsets = if (presentation == AdvancedEditorPresentation.OVERLAY)
                WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
            topBar = {
                if (!(ui.destination == AdvancedNativeDestination.PYTHON && ui.pythonEditor.focus)) EditorTopBar(
                    title = draft?.name ?: stringResource(R.string.advanced_native_macro),
                    closeEnabled = !busy,
                    saveEnabled = draft != null && !busy,
                    onClose = ::requestClose,
                    onSave = { session.save { if (!session.dirty) onClose() } },
                )
            },
            bottomBar = { if (!rail && !hideBottomNavigation &&
                !(ui.destination == AdvancedNativeDestination.PYTHON && ui.pythonEditor.focus)) EditorNavigation(ui, false, !busy) },
            snackbarHost = { SnackbarHost(snackbar) },
            floatingActionButton = {
                if (ui.destination == AdvancedNativeDestination.EDITOR && canEdit &&
                    (ui.outline.units.any { it.functionName != null } || ui.outline.rows.any { it is AdvancedEditorOutlineRow.Step })) {
                    androidx.compose.material3.FloatingActionButton(onClick = {
                        (ui.outline.focusPath.lastOrNull()?.block ?: ui.outline.selectedUnit?.block)?.let { insertStep(it) }
                    }) { Icon(painterResource(UiR.drawable.ic_add), stringResource(R.string.advanced_native_add)) }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (rail && !(ui.destination == AdvancedNativeDestination.PYTHON && ui.pythonEditor.focus)) EditorNavigation(ui, true, !busy)
                Column(Modifier.weight(1f).fillMaxSize()) {
                    if (current.loading || current.saving || sourceState?.isAnalyzing == true || sourceState?.isApplying == true)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    when {
                        draft == null -> {
                            if (!current.loading) TextButton(onClick = session::reloadDiscardingDraft) {
                                Text(stringResource(R.string.advanced_native_retry))
                            }
                        }
                        ui.destination == AdvancedNativeDestination.EDITOR -> {
                            if (analysis?.valid == true && sourceState?.canEditStructure == true && ui.outlineAnalysis === analysis) {
                                ListItem(
                                    headlineContent = { Text(ui.outline.selectedUnit?.title.orEmpty(), maxLines = 1,
                                        overflow = TextOverflow.Ellipsis) },
                                    supportingContent = if (ui.outline.selectedUnit?.functionName == null) ({
                                        Text(stringResource(R.string.advanced_startup_description))
                                    }) else null,
                                    leadingContent = { Icon(painterResource(if (ui.outline.selectedUnit?.functionName == null)
                                        R.drawable.ic_advanced_code else R.drawable.ic_advanced_function), null) },
                                    trailingContent = { Row {
                                        if (ui.outline.selectedUnit?.statement != null) IconButton(enabled = canEdit, onClick = {
                                            val unit = ui.outline.selectedUnit
                                            if (unit?.statement != null) analysis.rootBlock?.let { editStep(unit.statement, it) }
                                            else ui.destination = AdvancedNativeDestination.SETTINGS
                                        }) { Icon(painterResource(UiR.drawable.ic_settings), stringResource(R.string.advanced_native_settings)) }
                                        IconButton(enabled = !busy, onClick = { ui.unitPicker = true }) {
                                            Icon(painterResource(UiR.drawable.ic_chevron_down), stringResource(R.string.advanced_flows))
                                        }
                                    } },
                                    modifier = Modifier.combinedClickable(enabled = !busy, onClick = { ui.unitPicker = true })
                                        .heightIn(min = 56.dp),
                                )
                                if (ui.outline.focusPath.isNotEmpty()) {
                                    TextButton(onClick = { ui.outline = ui.outlineController.clearFocus() }) {
                                        Icon(painterResource(UiR.drawable.ic_back), null, Modifier.size(20.dp))
                                        Text(ui.outline.focusPath.last().title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(start = 8.dp))
                                    }
                                }
                                if (ui.outline.units.none { it.functionName != null } &&
                                    ui.outline.rows.none { it is AdvancedEditorOutlineRow.Step }) {
                                    TextButton(enabled = canEdit, onClick = {
                                        ui.flowName = ""; ui.flowStartup = true; ui.flowCreation = true
                                    }, modifier = Modifier.padding(16.dp)) {
                                        Icon(painterResource(UiR.drawable.ic_add), null)
                                        Text(stringResource(R.string.advanced_add_flow), Modifier.padding(start = 8.dp))
                                    }
                                }
                                val listKey = ui.outline.selectedUnit?.key.orEmpty() + "/" +
                                    ui.outline.focusPath.lastOrNull()?.blockKey.orEmpty()
                                val listState = ui.listStates.getOrPut(listKey) { LazyListState() }
                                val visibleRows = ui.outline.rows.filterNot {
                                    it is AdvancedEditorOutlineRow.Add || (it is AdvancedEditorOutlineRow.Branch &&
                                        it.block.label == "Else" && it.block.statements.all { statement -> statement.kind == "Pass" })
                                }
                                LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 88.dp)) {
                                    itemsIndexed(visibleRows, key = { _, row -> row.key }) { index, row ->
                                        // Outer statements own their visible descendants. Deeper nesting
                                        // keeps body guides inside this surface instead of stacking cards.
                                        val first = index == 0 || row.depth == 0
                                        val last = index == visibleRows.lastIndex || visibleRows[index + 1].depth == 0
                                        val position = when {
                                            first && last -> EditorChoiceGroupPosition.Single
                                            first -> EditorChoiceGroupPosition.First
                                            last -> EditorChoiceGroupPosition.Last
                                            else -> EditorChoiceGroupPosition.Middle
                                        }
                                        EditorGroupedItem(position, Modifier.padding(top = if (first) 6.dp else 0.dp,
                                            bottom = if (last) 6.dp else 0.dp)) {
                                            OutlineRow(row, displaySummary(row, draft), canEdit, ui.contextKey == row.key,
                                                onEdit = { when (row) {
                                                    is AdvancedEditorOutlineRow.Step -> editStep(row.statement, row.parentBlock)
                                                    is AdvancedEditorOutlineRow.Branch -> {
                                                        analysis.statements.parentOf(row.owner.id, analysis.rootBlock)?.let { editStep(row.owner, it) }
                                                    }
                                                    is AdvancedEditorOutlineRow.Add -> insertStep(row.block)
                                                } },
                                                onAddBody = when (row) {
                                                    is AdvancedEditorOutlineRow.Step -> row.statement.screenBranches().firstOrNull()?.let { body -> ({ insertStep(body) }) }
                                                    is AdvancedEditorOutlineRow.Branch -> ({ insertStep(row.block) })
                                                    else -> null
                                                },
                                                onToggle = { ui.outline = ui.outlineController.toggleCollapsed(row.key) },
                                                onMenu = { ui.contextKey = row.key },
                                                onDismissMenu = { ui.contextKey = null },
                                                onInsert = { before ->
                                                    if (row is AdvancedEditorOutlineRow.Step) insertStep(row.parentBlock, before)
                                                    ui.contextKey = null
                                                },
                                                onMove = { direction ->
                                                    if (row is AdvancedEditorOutlineRow.Step) current.editor?.moveStatement(row.statement, direction)
                                                    ui.contextKey = null
                                                },
                                                onFocus = {
                                                    if (row is AdvancedEditorOutlineRow.Step) {
                                                        if (!row.expanded) ui.outline = ui.outlineController.toggleCollapsed(row.key)
                                                        val body = row.statement.blocks.firstOrNull()
                                                        val blockKey = ui.outline.rows.firstNotNullOfOrNull { nested -> when (nested) {
                                                            is AdvancedEditorOutlineRow.Add -> nested.blockKey.takeIf { nested.block.id == body?.id }
                                                            is AdvancedEditorOutlineRow.Branch -> nested.blockKey.takeIf { nested.block.id == body?.id }
                                                            is AdvancedEditorOutlineRow.Step -> nested.blockKey.takeIf { nested.parentBlock.id == body?.id }
                                                        } }
                                                        if (blockKey != null) ui.outline = ui.outlineController.focusBlock(blockKey)
                                                    }
                                                    ui.contextKey = null
                                                },
                                                onPython = { if (row is AdvancedEditorOutlineRow.Step) openPython(row.statement.span) })
                                        }
                                    }
                                }
                            } else if (analysis?.valid != true && sourceState?.isAnalyzing != true && sourceState?.isApplying != true) {
                                ListItem(headlineContent = { Text(invalidMessage) },
                                    supportingContent = analysis?.diagnostics?.firstOrNull()?.let { diagnostic ->
                                        { Text(diagnostic.message, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                    }, leadingContent = { Icon(painterResource(UiR.drawable.ic_warning), null) },
                                    modifier = Modifier.combinedClickable(onClick = { openPython(analysis?.diagnostics?.firstOrNull()?.span) }))
                            }
                        }
                        ui.destination == AdvancedNativeDestination.PYTHON -> {
                            AdvancedPythonEditor(ui, draft, !busy, pythonResources(draft),
                                onSave = { if (!busy) session.save { if (!session.dirty) onClose() } },
                                onChange = session::setPythonFileSource, onAddFile = session::addPythonFile,
                                onRenameFile = session::renamePythonFile, onDeleteFile = session::deletePythonFile,
                                fileError = { session.state.value.error })
                        }
                        ui.destination == AdvancedNativeDestination.RESOURCES -> AdvancedResourcesList(draft,
                            onEdit = { request -> if (!busy) ui.child = AdvancedNativeChild.Resource(request, draft, current.generation) },
                            onCapture = { color ->
                                if (!busy) {
                                    if (captureTarget != null) captureTarget(color) {}
                                    else if (current.dirty) ui.captureConfirmation = true else saveThen(onCapture, false)
                                }
                            }, listState = ui.listStates.getOrPut("resources") { LazyListState() })
                        else -> AdvancedSettingsList(draft,
                            onEdit = { request -> if (!busy) ui.child = AdvancedNativeChild.Resource(request, draft, current.generation) },
                            listState = ui.listStates.getOrPut("settings") { LazyListState() },
                            onShowInputs = { value -> session.updateDraft(current.generation) { it.copy(showInputs = value) } })
                    }
                }
            }
        }
    }
    if (ui.unitPicker) EditorUnitPicker(ui, onDismiss = { ui.unitPicker = false }, onAdd = {
        ui.unitPicker = false; ui.flowName = ""; ui.flowStartup = true; ui.flowCreation = true
    }, onProperties = { ui.unitPicker = false; ui.flowProperties = true })
    if (ui.flowCreation || ui.flowProperties) AlertDialog(
        properties = advancedEditorDialogProperties(),
        onDismissRequest = { ui.flowCreation = false; ui.flowProperties = false; ui.flowError = null },
        title = { Text(if (ui.flowCreation) stringResource(R.string.advanced_add_flow) else ui.outline.selectedUnit?.title.orEmpty()) },
        text = { Column {
            if (ui.flowCreation) OutlinedTextField(ui.flowName, { ui.flowName = it }, singleLine = true,
                label = { Text(stringResource(R.string.advanced_step_name)) })
            val startup = if (ui.flowCreation) ui.flowStartup else ui.outline.selectedUnit?.routineLabels?.isNotEmpty() == true
            ListItem(headlineContent = { Text(stringResource(R.string.advanced_flow_startup)) },
                trailingContent = { Checkbox(startup, null) }, modifier = Modifier.clickable {
                    if (ui.flowCreation) ui.flowStartup = !ui.flowStartup
                    else if (analysis != null) try {
                        val unit = ui.outline.selectedUnit ?: return@clickable
                        current.editor?.setSource(AdvancedFlowAuthoring.setStartup(analysis, unit, !startup))
                        ui.flowProperties = false
                    } catch (error: IllegalArgumentException) { ui.flowError = error.message }
                })
            if (ui.flowProperties && ui.outline.selectedUnit?.statement?.functionParameters != null) ListItem(
                headlineContent = { Text(stringResource(R.string.advanced_step_parameters)) },
                modifier = Modifier.clickable {
                    val unit = ui.outline.selectedUnit
                    val root = analysis?.rootBlock
                    if (unit?.statement != null && root != null) { ui.flowProperties = false; editStep(unit.statement, root) }
                })
            ui.flowError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = { TextButton(enabled = !ui.flowCreation || ui.flowName.isNotBlank(), onClick = {
            if (ui.flowCreation && analysis != null) try {
                ui.pendingFlow = ui.flowName
                current.editor?.setSource(AdvancedFlowAuthoring.create(analysis, ui.flowName, ui.flowStartup))
                ui.flowCreation = false
            } catch (error: IllegalArgumentException) { ui.flowError = error.message }
            else ui.flowProperties = false
        }) { Text(stringResource(if (ui.flowCreation) R.string.advanced_step_apply else R.string.advanced_native_close)) } },
        dismissButton = { if (ui.flowCreation) TextButton(onClick = { ui.flowCreation = false }) { Text(stringResource(R.string.advanced_native_cancel)) } },
    )
    if (ui.closeConfirmation) AlertDialog(
        properties = advancedEditorDialogProperties(),
        onDismissRequest = { ui.closeConfirmation = false },
        title = { Text(stringResource(R.string.advanced_native_discard_title)) },
        text = { Text(stringResource(R.string.advanced_native_discard_message)) },
        confirmButton = { TextButton(enabled = !busy, onClick = {
            ui.closeConfirmation = false; onClose()
        }) { Text(stringResource(R.string.advanced_native_discard)) } },
        dismissButton = { TextButton(onClick = { ui.closeConfirmation = false }) {
            Text(stringResource(R.string.advanced_native_keep_editing))
        } },
    )
    if (ui.captureConfirmation) AlertDialog(
        properties = advancedEditorDialogProperties(),
        onDismissRequest = { ui.captureConfirmation = false },
        title = { Text(stringResource(R.string.advanced_native_capture_title)) },
        text = { Text(stringResource(R.string.advanced_native_capture_save)) },
        confirmButton = { TextButton(enabled = !busy, onClick = {
            session.save {
                if (!session.dirty) {
                    ui.captureConfirmation = false
                    session.state.value.document?.id?.let(onCapture)
                }
            }
        }) { Text(stringResource(R.string.advanced_native_save)) } },
        dismissButton = { TextButton(onClick = { ui.captureConfirmation = false }) {
            Text(stringResource(R.string.advanced_native_cancel))
        } },
    )
}

/** Reuses Smart's overlay chrome, including the filled Save action. */
@Composable
private fun EditorTopBar(
    title: String,
    closeEnabled: Boolean,
    saveEnabled: Boolean,
    onClose: () -> Unit,
    onSave: () -> Unit,
) {
    val context = LocalContext.current
    val bar = remember(context) { TopBarNavigationView(context) }
    val closeLabel = stringResource(R.string.advanced_native_close)
    val saveLabel = stringResource(R.string.advanced_native_save)
    SideEffect {
        bar.setTitle(title)
        bar.setButtonVisibility(DialogNavigationButton.SAVE, View.VISIBLE)
        bar.setButtonVisibility(DialogNavigationButton.DELETE, View.GONE)
        bar.setButtonEnabledState(DialogNavigationButton.DISMISS, closeEnabled)
        bar.setButtonEnabledState(DialogNavigationButton.SAVE, saveEnabled)
        bar.setButtonClickListener(DialogNavigationButton.DISMISS, onClose)
        bar.setButtonClickListener(DialogNavigationButton.SAVE, onSave)
        bar.setButtonModifier(DialogNavigationButton.DISMISS) {
            Modifier.semantics { contentDescription = closeLabel }
        }
        bar.setButtonModifier(DialogNavigationButton.SAVE) {
            Modifier.semantics { contentDescription = saveLabel }
        }
        bar.extraAction = null
    }
    bar.Content()
}

@Composable
private fun EditorNavigation(ui: AdvancedMacroEditorUiState, rail: Boolean, enabled: Boolean) {
    if (rail) NavigationRail(modifier = Modifier.fillMaxHeight()) {
        Spacer(Modifier.weight(1f))
        AdvancedNativeDestination.entries.forEach { destination ->
            NavigationRailItem(selected = ui.destination == destination, enabled = enabled,
                onClick = { ui.destination = destination },
                icon = { Icon(painterResource(destination.symbol), stringResource(destination.label)) })
            Spacer(Modifier.weight(1f))
        }
    } else NavigationBar {
        AdvancedNativeDestination.entries.forEach { destination ->
            NavigationBarItem(selected = ui.destination == destination, enabled = enabled,
                onClick = { ui.destination = destination },
                icon = { Icon(painterResource(destination.symbol), stringResource(destination.label)) },
                label = { Text(stringResource(destination.label), maxLines = 1) },
                alwaysShowLabel = false)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun EditorUnitPicker(ui: AdvancedMacroEditorUiState, onDismiss: () -> Unit, onAdd: () -> Unit, onProperties: () -> Unit) {
    BackHandler(onBack = onDismiss)
    AlertDialog(properties = advancedEditorDialogProperties(), onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.advanced_flows)) },
        text = {
            LazyColumn {
                item { ListItem(headlineContent = { Text(stringResource(R.string.advanced_add_flow)) },
                    leadingContent = { Icon(painterResource(UiR.drawable.ic_add), null) }, modifier = Modifier.clickable(onClick = onAdd)) }
                if (ui.outline.selectedUnit?.functionName != null) item {
                    ListItem(headlineContent = { Text(stringResource(R.string.advanced_native_settings)) },
                        leadingContent = { Icon(painterResource(UiR.drawable.ic_settings), null) }, modifier = Modifier.clickable(onClick = onProperties))
                }
                items(ui.outline.units.sortedBy { it.functionName == null }, key = { it.key }) { unit ->
                    ListItem(headlineContent = { Text(unit.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = if (unit.functionName == null) ({
                            Text(stringResource(R.string.advanced_startup_description))
                        }) else null,
                        leadingContent = { Icon(painterResource(if (unit.functionName == null)
                            R.drawable.ic_advanced_code else R.drawable.ic_advanced_function), null) },
                        trailingContent = { if (unit.key == ui.outline.selectedUnit?.key)
                            Icon(painterResource(UiR.drawable.ic_check), stringResource(R.string.advanced_native_selected)) },
                        modifier = Modifier.combinedClickable(onClick = {
                            ui.outline = ui.outlineController.selectUnit(unit.key)
                            onDismiss()
                        }).heightIn(min = 48.dp))
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.advanced_native_cancel)) } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OutlineRow(
    row: AdvancedEditorOutlineRow,
    displaySummary: String?,
    enabled: Boolean,
    menuOpen: Boolean,
    onEdit: () -> Unit,
    onAddBody: (() -> Unit)?,
    onToggle: () -> Unit,
    onMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    onInsert: (String?) -> Unit,
    onMove: (Int) -> Unit,
    onFocus: () -> Unit,
    onPython: () -> Unit,
) {
    val guides = MaterialTheme.colorScheme.outlineVariant
    val indent = 14.dp
    val collapsed = stringResource(R.string.advanced_native_collapsed)
    val expanded = stringResource(R.string.advanced_native_expanded)
    val summary = when (row) {
        is AdvancedEditorOutlineRow.Step -> displaySummary ?: row.summary
        is AdvancedEditorOutlineRow.Branch -> if (row.label == "Skipped")
            stringResource(R.string.advanced_step_skipped) else if (row.label == "Except macro.GroupCancelled")
            stringResource(R.string.advanced_step_on_cancellation) else row.label
        is AdvancedEditorOutlineRow.Add -> stringResource(R.string.advanced_native_add)
    }
    Box(Modifier.fillMaxWidth().drawBehind {
        repeat(row.depth) { level ->
            val x = 16.dp.toPx() + (level + .5f) * indent.toPx()
            val position = if (layoutDirection == LayoutDirection.Ltr) x else size.width - x
            drawLine(guides, Offset(position, 0f), Offset(position, size.height), 1.dp.toPx())
        }
    }) {
        Row(Modifier.fillMaxWidth().padding(start = indent * row.depth)
            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).combinedClickable(enabled = enabled, role = Role.Button,
                onClick = onEdit, onLongClick = if (row is AdvancedEditorOutlineRow.Step) onMenu else null)
                .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (row !is AdvancedEditorOutlineRow.Branch) Icon(
                    painterResource(if (row is AdvancedEditorOutlineRow.Step) row.symbol.drawable() else UiR.drawable.ic_add),
                    null, Modifier.size(24.dp), tint = if (row is AdvancedEditorOutlineRow.Add)
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(summary, modifier = Modifier.padding(start = if (row is AdvancedEditorOutlineRow.Branch) 0.dp else 12.dp),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (row is AdvancedEditorOutlineRow.Add) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onAddBody != null) IconButton(enabled = enabled, onClick = onAddBody) {
                Icon(painterResource(UiR.drawable.ic_add), stringResource(R.string.advanced_native_add))
            }
            if (row is AdvancedEditorOutlineRow.Step && row.statement.blocks.isNotEmpty()) {
                IconButton(enabled = enabled, onClick = onToggle,
                    modifier = Modifier.semantics { stateDescription = if (row.expanded) expanded else collapsed }) {
                    Icon(painterResource(if (row.expanded) UiR.drawable.ic_chevron_down else UiR.drawable.ic_chevron_right),
                        stringResource(if (row.expanded) R.string.advanced_native_collapse else R.string.advanced_native_expand, summary))
                }
            }
        }
        if (row is AdvancedEditorOutlineRow.Step) DropdownMenu(expanded = menuOpen, onDismissRequest = onDismissMenu) {
            val index = row.parentBlock.statements.indexOfFirst { it.id == row.statement.id }
            MenuAction(R.string.advanced_native_edit, UiR.drawable.ic_edit, onEdit = { onDismissMenu(); onEdit() })
            if (row.statement.canInsertBefore) MenuAction(R.string.advanced_native_insert_before, UiR.drawable.ic_add) { onInsert(row.statement.id) }
            if (row.parentBlock.canInsert) MenuAction(R.string.advanced_native_insert_after, UiR.drawable.ic_add) {
                onInsert(row.parentBlock.statements.getOrNull(index + 1)?.id)
            }
            if (index > 0) MenuAction(R.string.advanced_native_move_up, UiR.drawable.ic_move_up) { onMove(-1) }
            if (index >= 0 && index < row.parentBlock.statements.lastIndex)
                MenuAction(R.string.advanced_native_move_down, UiR.drawable.ic_move_down) { onMove(1) }
            if (row.statement.blocks.isNotEmpty()) MenuAction(R.string.advanced_native_focus, UiR.drawable.ic_folder, onEdit = onFocus)
            MenuAction(R.string.advanced_native_python, R.drawable.ic_advanced_code, onEdit = { onDismissMenu(); onPython() })
        }
    }
}

@Composable
private fun MenuAction(@StringRes label: Int, @DrawableRes symbol: Int, onEdit: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(symbol), null) }, onClick = onEdit)
}

private fun List<PythonSourceStatement>.parentOf(id: String, root: PythonSourceBlock?): PythonSourceBlock? {
    if (root?.statements?.any { it.id == id } == true) return root
    forEach { statement -> statement.blocks.forEach { block ->
        if (block.statements.any { it.id == id }) return block
        block.statements.parentOf(id, null)?.let { return it }
    } }
    return null
}

private class AnalysisIdentity(private val analysis: PythonSourceAnalysis?) {
    override fun equals(other: Any?): Boolean = other is AnalysisIdentity && other.analysis === analysis
    override fun hashCode(): Int = System.identityHashCode(analysis)
}

private fun List<PythonSourceStatement>.hasIdentity(selected: PythonSourceStatement): Boolean =
    any { it === selected || it.blocks.any { block -> block.statements.hasIdentity(selected) } }

private fun PythonSourceAnalysis.hasBlockIdentity(selected: PythonSourceBlock): Boolean {
    fun List<PythonSourceStatement>.visit(): Boolean = any { statement ->
        statement.blocks.any { it === selected || it.statements.visit() }
    }
    return rootBlock === selected || statements.visit()
}

/** Resolve only known resource values; ordinary variable/function names keep their identity. */
@Composable
private fun displaySummary(row: AdvancedEditorOutlineRow, draft: AdvancedMacroDraft): String? {
    if (row !is AdvancedEditorOutlineRow.Step) return null
    row.statement.name?.let { return it }
    if (row.statement.executionGroup != null && row.symbol == AdvancedEditorSymbol.IF) {
        val predicate = row.statement.expressions.firstOrNull { it.id.endsWith("/expression/entry_predicate") }?.value
        if (predicate != null) return stringResource(R.string.advanced_condition_if_summary,
            advancedValueSummary(predicate, draft.imageTargets.map { it.id to it.name },
                draft.colorTargets.map { it.id to it.name }, draft.textTargets.map { it.id to it.name }))
    }
    if (row.summary == "Run" && row.statement.kind == "If") return stringResource(R.string.advanced_step_run)
    if (row.summary == "Handle cancellation" && row.statement.kind == "Try")
        return stringResource(R.string.advanced_step_cancellation_handler)
    val condition = row.statement.expressions.firstOrNull { it.id.endsWith("/expression/test") }?.value
    if (condition is PythonSourceValue.ImagesCheck || condition is PythonSourceValue.ImagesWait ||
        condition is PythonSourceValue.WaitValue && condition.detection is PythonSourceValue.ImagesCheck) {
        return stringResource(if (row.statement.kind == "While") R.string.advanced_condition_while_summary
            else R.string.advanced_condition_if_summary,
            advancedValueSummary(condition, draft.imageTargets.map { it.id to it.name },
                draft.colorTargets.map { it.id to it.name }, draft.textTargets.map { it.id to it.name }))
    }
    if (row.statement.title.startsWith("macro.wait_for(")) {
        val predicate = row.statement.expressions.firstOrNull {
            it.id.endsWith("/expression/predicate") || it.id.endsWith("/expression/callback")
        }?.value
        if (predicate != null) {
            val summary = when (predicate) {
                is PythonSourceValue.ImageCheck -> draft.imageTargets.firstOrNull { it.id == predicate.targetId }?.name ?: predicate.targetId
                is PythonSourceValue.ColorCheck -> draft.colorTargets.firstOrNull { it.id == predicate.targetId }?.name ?: predicate.targetId
                is PythonSourceValue.NumberCheck -> draft.numberTargets.firstOrNull { it.id == predicate.targetId }?.name ?: predicate.targetId
                is PythonSourceValue.TextCheck -> draft.textTargets.firstOrNull { it.id == predicate.targetId }?.name ?: predicate.targetId
                else -> advancedValueSummary(predicate, draft.imageTargets.map { it.id to it.name },
                    draft.colorTargets.map { it.id to it.name }, draft.textTargets.map { it.id to it.name })
            }
            return stringResource(R.string.advanced_condition_wait_summary, summary)
        }
    }
    row.statement.matchedTap?.let { tap ->
        val match = row.parentBlock.imageResults.singleOrNull { it.binding == tap.binding && it.alias == tap.alias }
        if (match != null) return stringResource(R.string.advanced_step_tap_target,
            advancedFreshMatchSummary(match, draft.imageTargets.map { it.id to it.name },
                draft.colorTargets.map { it.id to it.name }, draft.textTargets.map { it.id to it.name }))
    }
    val names = row.statement.expressions.mapNotNull { expression ->
        val value = expression.value
        when (value) {
            is PythonSourceValue.ImageCheck -> draft.imageTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.ImageWait -> draft.imageTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.ColorCheck -> draft.colorTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.ColorWait -> draft.colorTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.NumberCheck -> draft.numberTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.NumberWait -> draft.numberTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.TextCheck -> draft.textTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.TextWait -> draft.textTargets.find { it.id == value.targetId }?.let { value.targetId to it.name }
            is PythonSourceValue.Setting -> draft.settings.find { it.key == value.key }?.let { value.key to it.name }
            else -> null
        }
    }.toMap()
    val separator = row.summary.indexOf(' ')
    if (separator < 0) return row.summary
    val detail = row.summary.substring(separator + 1)
    return names[detail]?.let { row.summary.substring(0, separator + 1) + it } ?: row.summary
}

@DrawableRes
private fun AdvancedEditorSymbol.drawable(): Int = when (this) {
    AdvancedEditorSymbol.IF -> R.drawable.ic_advanced_call_split
    AdvancedEditorSymbol.REPEAT, AdvancedEditorSymbol.WHILE, AdvancedEditorSymbol.FOR_EACH -> R.drawable.ic_advanced_repeat
    AdvancedEditorSymbol.FUNCTION, AdvancedEditorSymbol.CALL -> R.drawable.ic_advanced_function
    AdvancedEditorSymbol.GROUP -> UiR.drawable.ic_folder
    AdvancedEditorSymbol.TAP -> UiR.drawable.ic_click
    AdvancedEditorSymbol.SWIPE -> UiR.drawable.ic_swipe
    AdvancedEditorSymbol.TEXT -> UiR.drawable.ic_action_set_text
    AdvancedEditorSymbol.SYSTEM -> UiR.drawable.ic_action_system
    AdvancedEditorSymbol.EXTERNAL -> UiR.drawable.ic_external_action
    AdvancedEditorSymbol.SOUND -> UiR.drawable.ic_action_play_sound
    AdvancedEditorSymbol.SCREENSHOT -> UiR.drawable.ic_action_screenshot
    AdvancedEditorSymbol.INTENT -> UiR.drawable.ic_intent
    AdvancedEditorSymbol.WAIT -> UiR.drawable.ic_wait
    AdvancedEditorSymbol.REPORT -> UiR.drawable.ic_action_notification
    AdvancedEditorSymbol.START_ROUTINE -> UiR.drawable.ic_play_arrow
    AdvancedEditorSymbol.PARALLEL -> UiR.drawable.ic_simultaneous_touch
    AdvancedEditorSymbol.STOP -> UiR.drawable.ic_stop
    AdvancedEditorSymbol.ASSIGN -> UiR.drawable.ic_change_counter
    AdvancedEditorSymbol.RETURN -> UiR.drawable.ic_back
    AdvancedEditorSymbol.BREAK -> UiR.drawable.ic_cancel
    AdvancedEditorSymbol.CONTINUE -> UiR.drawable.ic_chevron_right
    AdvancedEditorSymbol.IMPORT -> UiR.drawable.ic_download
    AdvancedEditorSymbol.CODE -> R.drawable.ic_advanced_code
}

internal fun displayTitle(statement: PythonSourceStatement, fallback: String): String = statement.name ?: fallback
