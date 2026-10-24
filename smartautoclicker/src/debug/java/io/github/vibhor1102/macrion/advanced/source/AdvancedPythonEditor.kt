/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.graphics.Typeface
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.R as UiR
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.IThemeSource
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.pythonFiles

/** Content owns undo history; retaining it avoids discarding history when switching tabs. */
internal class AdvancedPythonEditorState {
    var path by mutableStateOf("program.py")
        private set
    private val files = mutableMapOf<String, AdvancedPythonFileState>()
    val file get() = stateFor(path)
    fun stateFor(path: String) = files.getOrPut(path) { AdvancedPythonFileState() }
    var boundPath: String? = null
    var view by mutableStateOf<AdvancedPythonCodeEditor?>(null)
    var wrap by mutableStateOf(false)
    var focus by mutableStateOf(false)
    var search by mutableStateOf(false)
    var query by mutableStateOf(TextFieldValue())
    var searchFocusRequest by mutableIntStateOf(0)
    var analysisStatus by mutableStateOf<PythonAnalysisStatus?>(null)
    var filesMenu by mutableStateOf(false)
    var fileAction by mutableStateOf<PythonFileAction?>(null)

    fun retainView(editor: AdvancedPythonCodeEditor? = view) {
        val bound = boundPath?.let(files::get) ?: return
        editor ?: return
        bound.content = editor.text
        bound.value = TextFieldValue(editor.text.toString(), TextRange(editor.cursor.left, editor.cursor.right))
        bound.scrollX = editor.offsetX
        bound.scrollY = editor.offsetY
    }

    /** One Sora view, separate Content/undo and cursor/viewport state for every file. */
    fun bind(editor: AdvancedPythonCodeEditor, path: String, source: String) {
        val switching = boundPath != path || view !== editor
        if (switching) retainView()
        val file = stateFor(path)
        val selection = file.value.selection
        boundPath = path
        view = editor
        if (switching || editor.text.toString() != source) {
            editor.setText(file.content?.takeIf { it.toString() == source } ?: Content(source))
            val left = editor.text.indexer.getCharPosition(selection.min.coerceIn(0, source.length))
            val right = editor.text.indexer.getCharPosition(selection.max.coerceIn(0, source.length))
            editor.setSelectionRegion(left.line, left.column, right.line, right.column)
            file.content = editor.text
            file.value = TextFieldValue(source, TextRange(left.index, right.index))
            if (switching && file.jumpOffset == null) editor.post { if (view === editor && boundPath == path) {
                editor.scroller.startScroll(editor.offsetX, editor.offsetY, file.scrollX - editor.offsetX, file.scrollY - editor.offsetY, 0)
                editor.invalidate()
            } }
        }
    }

    fun select(path: String) { retainView(); this.path = path }
    fun renamed(old: String, replacement: String) {
        retainView()
        files.remove(old)?.let { files[replacement] = it }
        path = replacement
    }
    fun deleted(path: String) { files.remove(path); select("program.py") }
}

internal class AdvancedPythonFileState {
    var content: Content? = null
    var value by mutableStateOf(TextFieldValue())
    var jumpOffset by mutableStateOf<Int?>(null)
    var scrollX = 0
    var scrollY = 0
}

@Composable
internal fun AdvancedPythonEditor(ui: AdvancedMacroEditorUiState, draft: AdvancedMacroDraft, enabled: Boolean,
    resources: List<PythonResource>, onSave: () -> Unit, onChange: (String, String) -> Boolean,
    onAddFile: (String) -> Boolean, onRenameFile: (String, String) -> Boolean, onDeleteFile: (String) -> Boolean,
    fileError: () -> String?) {
    val state = ui.pythonEditor
    val files = draft.pythonFiles()
    val path = state.path.takeIf { it in files } ?: "program.py"
    val source = files.getValue(path)
    val colors = MaterialTheme.colorScheme
    val latestChange by rememberUpdatedState(onChange)
    val latestSave by rememberUpdatedState(onSave)
    val latestResources by rememberUpdatedState(resources)
    val dark = colors.surface.luminance() < .5f
    val schemeKey = colors.surface.toArgb() to dark
    val context = LocalContext.current
    val api = remember {
        val stub = context.assets.open("macrion/__init__.pyi").bufferedReader().use { it.readText() }
        val parameters = context.assets.open("resource-parameters.json").bufferedReader().use { it.readText() }
        AdvancedPythonApi(stub, parameters)
    }
    var signature by remember { mutableStateOf<String?>(null) }
    var documentation by remember { mutableStateOf<String?>(null) }
    var showDocumentation by remember(documentation) { mutableStateOf(false) }
    val searchFocus = remember { FocusRequester() }
    fun openSearch() {
        val selected = state.view?.let { editor ->
            val cursor = editor.cursor
            if (cursor.isSelected && cursor.leftLine == cursor.rightLine)
                editor.text.getLineString(cursor.leftLine).substring(cursor.leftColumn, cursor.rightColumn) else null
        }
        val query = selected?.takeIf { it.isNotEmpty() } ?: state.query.text
        state.query = TextFieldValue(query, TextRange(0, query.length))
        state.search = true
        state.searchFocusRequest++
    }
    fun closeSearch(): Boolean {
        if (!state.search) return false
        state.search = false
        state.view?.searcher?.stopSearch()
        state.view?.requestFocus()
        return true
    }
    fun findNext(backwards: Boolean = false) {
        if (!state.search) { openSearch(); return }
        state.view?.searcher?.takeIf { it.hasQuery() }?.let { searcher ->
            if (backwards) searcher.gotoPrevious() else searcher.gotoNext()
        }
    }
    LaunchedEffect(state.search, state.searchFocusRequest) {
        if (state.search) searchFocus.requestFocus()
    }
    // Restore the query when recreating Sora after a tab or orientation change.
    LaunchedEffect(state.view, state.path, state.search, state.query.text) {
        state.view?.searcher?.let { searcher ->
            if (!state.search || state.query.text.isEmpty()) searcher.stopSearch()
            else searcher.search(state.query.text, EditorSearcher.SearchOptions(true, false))
        }
    }
    LaunchedEffect(source, ui.pythonValue.selection, state.analysisStatus) {
        if (state.analysisStatus == PythonAnalysisStatus.READY) return@LaunchedEffect
        val offset = ui.pythonValue.selection.start
        val member = withContext(Dispatchers.Default) { api.cursor(source, offset).call }
        signature = member?.signature
        documentation = member?.documentation?.takeIf { it.isNotEmpty() }
    }
    Column(Modifier.fillMaxSize()) {
        if (files.size > 1) TextButton(onClick = { state.filesMenu = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth()) {
            Icon(painterResource(R.drawable.ic_advanced_code), null, Modifier.size(20.dp))
            Text(path, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
            Icon(painterResource(UiR.drawable.ic_chevron_down), stringResource(R.string.advanced_code_files))
        }
        PythonFileDialogs(state, files, enabled, onAddFile, onRenameFile, onDeleteFile, fileError)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Tool(R.drawable.ic_code_undo, stringResource(R.string.advanced_code_undo), enabled) { state.view?.undo() }
            Tool(R.drawable.ic_code_redo, stringResource(R.string.advanced_code_redo), enabled) { state.view?.redo() }
            Tool(R.drawable.ic_code_format_indent_increase, stringResource(R.string.advanced_code_indent), enabled) { state.view?.indentLines(false) }
            Tool(R.drawable.ic_code_format_indent_decrease, stringResource(R.string.advanced_code_unindent), enabled) { state.view?.unindentSelection() }
            IconButton(onClick = { if (state.search) closeSearch() else openSearch() }) {
                Icon(painterResource(UiR.drawable.ic_search), stringResource(R.string.advanced_code_search))
            }
            Box {
                var menu by remember { mutableStateOf(false) }
                IconButton(onClick = { menu = true }) { Icon(painterResource(UiR.drawable.ic_more), stringResource(R.string.advanced_code_tools)) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.advanced_code_files)) }, enabled = enabled,
                        onClick = { state.filesMenu = true; menu = false })
                    if (path != "program.py") {
                        DropdownMenuItem(text = { Text(stringResource(R.string.advanced_code_rename_file)) }, enabled = enabled,
                            onClick = { state.fileAction = PythonFileAction.Rename(path); menu = false })
                        DropdownMenuItem(text = { Text(stringResource(R.string.advanced_code_delete_file)) }, enabled = enabled,
                            onClick = { state.fileAction = PythonFileAction.Delete(path); menu = false })
                    }
                    DropdownMenuItem(text = { Text(stringResource(if (state.wrap) R.string.advanced_code_no_wrap else R.string.advanced_code_wrap)) },
                        onClick = { state.wrap = !state.wrap; menu = false })
                    DropdownMenuItem(text = { Text(stringResource(if (state.focus) R.string.advanced_code_exit_focus else R.string.advanced_code_focus)) },
                        onClick = { state.focus = !state.focus; menu = false })
                }
            }
        }
        if (state.analysisStatus == PythonAnalysisStatus.STARTING || state.analysisStatus == PythonAnalysisStatus.UNAVAILABLE) {
            Text(stringResource(if (state.analysisStatus == PythonAnalysisStatus.STARTING)
                R.string.advanced_code_analysis_starting else R.string.advanced_code_analysis_unavailable),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
        }
        signature?.let { hint ->
            Row(Modifier.fillMaxWidth().padding(start = 12.dp)) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = 4.dp))
                if (documentation != null) IconButton(onClick = { showDocumentation = !showDocumentation }) {
                    Icon(painterResource(UiR.drawable.ic_help), stringResource(R.string.advanced_code_api_help))
                }
            }
        }
        // Keep explanations on demand so small screens retain their code viewport.
        if (showDocumentation) documentation?.let { description ->
            Text(description, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp))
        }
        if (state.search) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            OutlinedTextField(state.query, { state.query = it }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { findNext() }),
                label = { Text(stringResource(R.string.advanced_code_search)) },
                modifier = Modifier.weight(1f).focusRequester(searchFocus).onPreviewKeyEvent { event ->
                    state.view?.handleShortcut(event.nativeKeyEvent, searchField = true) == true
                })
            TextButton(onClick = { findNext() }, enabled = state.query.text.isNotEmpty()) { Text(stringResource(R.string.advanced_code_next)) }
        }
        AndroidView(modifier = Modifier.weight(1f).fillMaxWidth(), factory = { context ->
            AdvancedPythonCodeEditor(context).apply {
                typefaceText = Typeface.MONOSPACE
                setTextSize(14f)
                setLineNumberEnabled(true)
                setPinLineNumber(true)
                setTabWidth(4)
                setHighlightBracketPair(true)
                state.bind(this, path, source)
                state.analysisStatus = PythonAnalysisStatus.STARTING
                attachPythonIntelligence(this, api, { latestResources }, dark,
                    onHint = { if (state.view === this) { signature = it.signature; documentation = it.documentation } },
                    onStatus = { if (state.view === this) state.analysisStatus = it },
                    projectFile = path, projectFiles = files)
                subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
                    val changed = text.toString()
                    val boundPath = state.boundPath ?: return@subscribeEvent
                    val bound = state.stateFor(boundPath)
                    bound.content = text
                    bound.value = TextFieldValue(changed, TextRange(cursor.left, cursor.right))
                    // Setting the saved/GUI source is an inbound synchronization, not a user
                    // edit. Publish every real edit, including an undo before recomposition.
                    if (event.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) latestChange(boundPath, changed)
                }
                subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
                    state.boundPath?.let { state.stateFor(it).value = TextFieldValue(text.toString(), TextRange(cursor.left, cursor.right)) }
                }
            }
        }, update = { editor ->
            editor.onFind = ::openSearch
            editor.onSave = { latestSave() }
            editor.onFindNext = ::findNext
            editor.onCloseSearch = ::closeSearch
            editor.isEditable = enabled
            state.bind(editor, path, source)
            editor.intelligence?.setProject(path, files)
            if (editor.isWordwrap != state.wrap) editor.setWordwrap(state.wrap)
            if (editor.tag != schemeKey) {
                @Suppress("DEPRECATION")
                editor.colorScheme = TextMateColorScheme.create(IThemeSource.fromInputStream(pythonTheme(dark).byteInputStream(), "macrion.json", null))
                editor.colorScheme.apply {
                    setColor(EditorColorScheme.WHOLE_BACKGROUND, colors.surfaceContainerLowest.toArgb())
                    setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, colors.surfaceContainerLowest.toArgb())
                    setColor(EditorColorScheme.LINE_NUMBER, colors.onSurfaceVariant.toArgb())
                    setColor(EditorColorScheme.TEXT_NORMAL, colors.onSurface.toArgb())
                    setColor(EditorColorScheme.SELECTION_INSERT, colors.primary.toArgb())
                    setColor(EditorColorScheme.SELECTION_HANDLE, colors.primary.toArgb())
                    setColor(EditorColorScheme.COMPLETION_WND_BACKGROUND, colors.surfaceContainerHigh.toArgb())
                    setColor(EditorColorScheme.COMPLETION_WND_TEXT_PRIMARY, colors.onSurface.toArgb())
                    setColor(EditorColorScheme.COMPLETION_WND_TEXT_SECONDARY, colors.onSurfaceVariant.toArgb())
                    setColor(EditorColorScheme.COMPLETION_WND_TEXT_MATCHED, colors.primary.toArgb())
                    setColor(EditorColorScheme.COMPLETION_WND_ITEM_CURRENT, colors.secondaryContainer.toArgb())
                    setColor(EditorColorScheme.FUNCTION_NAME, if (dark) 0xff8dcfea.toInt() else 0xff075a85.toInt())
                    setColor(EditorColorScheme.IDENTIFIER_NAME, if (dark) 0xfff3c88b.toInt() else 0xff8b4c06.toInt())
                    setColor(EditorColorScheme.IDENTIFIER_VAR, if (dark) 0xffc4d5f3.toInt() else 0xff334d71.toInt())
                    setColor(EditorColorScheme.ATTRIBUTE_NAME, if (dark) 0xffa8dca5.toInt() else 0xff286331.toInt())
                    setColor(EditorColorScheme.ANNOTATION, if (dark) 0xffc4a7ff.toInt() else 0xff7139a8.toInt())
                    setColor(EditorColorScheme.PROBLEM_ERROR, colors.error.toArgb())
                    setColor(EditorColorScheme.DIAGNOSTIC_TOOLTIP_BACKGROUND, colors.surfaceContainerHigh.toArgb())
                    setColor(EditorColorScheme.DIAGNOSTIC_TOOLTIP_BRIEF_MSG, colors.onSurface.toArgb())
                    setColor(EditorColorScheme.DIAGNOSTIC_TOOLTIP_DETAILED_MSG, colors.onSurfaceVariant.toArgb())
                }
                editor.tag = schemeKey
            }
            ui.pythonJumpOffset?.let { offset ->
                ui.pythonJumpOffset = null
                val point = editor.text.indexer.getCharPosition(offset.coerceIn(0, source.length))
                editor.setSelection(point.line, point.column)
                editor.ensurePositionVisible(point.line, point.column)
            }
        }, onRelease = { editor ->
            editor.intelligence?.close()
            editor.intelligence = null
            if (state.view === editor) {
                state.retainView(editor)
                state.view = null
                state.boundPath = null
                state.analysisStatus = null
            }
            editor.release()
        })
    }
}

/** Shared by the actual AndroidView and the device regression check. */
internal fun attachPythonIntelligence(editor: AdvancedPythonCodeEditor, api: AdvancedPythonApi,
    resources: () -> List<PythonResource>, dark: Boolean,
    onHint: (PythonCallHint) -> Unit = {}, onStatus: (PythonAnalysisStatus) -> Unit = {},
    projectFile: String = "program.py", projectFiles: Map<String, String> = emptyMap(),
): PythonEditorIntelligence {
    val intelligence = PythonEditorIntelligence(editor, api).apply { this.onHint = onHint; this.onStatus = onStatus }
    intelligence.setProject(projectFile, projectFiles)
    val theme = pythonTheme(dark)
    @Suppress("DEPRECATION")
    val language = editor.context.assets.open("python-editor/python.json").bufferedReader().use { grammar ->
        val enhanced = macrionPythonGrammar(grammar.readText(), api)
        TextMateLanguage.create(IGrammarSource.fromInputStream(enhanced.byteInputStream(), "python.json", null),
            PYTHON_CONFIG.reader(), IThemeSource.fromInputStream(theme.byteInputStream(), "macrion.json", null))
    }
    language.useTab(false)
    language.setTabSize(4)
    language.setCompleterKeywords(arrayOf("macro", "def", "class", "if", "elif", "else", "for", "while",
        "return", "break", "continue", "pass", "try", "except", "finally", "with", "as", "import", "from",
        "lambda", "and", "or", "not", "in", "is", "True", "False", "None"))
    editor.props.autoCompletionOnComposing = true
    editor.setEditorLanguage(AdvancedPythonLanguage(language, api, intelligence, resources))
    editor.replaceComponent(EditorAutoCompletion::class.java, AdvancedPythonAutoCompletion(editor, api))
    editor.colorScheme = TextMateColorScheme.create(io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry.getInstance())
    editor.intelligence = intelligence
    intelligence.start()
    return intelligence
}

@Composable
private fun Tool(@androidx.annotation.DrawableRes symbol: Int, description: String, enabled: Boolean, action: () -> Unit) {
    IconButton(onClick = action, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Icon(painterResource(symbol), description)
    }
}

private const val PYTHON_CONFIG = """{"brackets":[["(",")"],["[","]"],["{","}"]],"autoClosingPairs":[["(",")"],["[","]"],["{","}"],["\"","\""],["'","'"]],"indentationRules":{"increaseIndentPattern":"^.*:\\s*(#.*)?$","decreaseIndentPattern":"^\\s*(elif|else|except|finally)\\b.*:"}}"""

private fun pythonTheme(dark: Boolean): String {
    val palette = if (dark) listOf("#c4a7ff", "#a8dca5", "#f3c88b", "#8dcfea", "#9ca8b6")
        else listOf("#7139a8", "#286331", "#8b4c06", "#075a85", "#586675")
    val settings = JSONArray().put(JSONObject().put("settings", JSONObject().put("foreground", if (dark) "#e5e9ee" else "#17212b").put("background", if (dark) "#101418" else "#fafafa")))
    listOf("keyword,storage,variable.language.macrion", "string", "constant.numeric,constant.language",
        "entity.name.function,entity.name.class,support.function,support.type,meta.function-call.generic", "comment").forEachIndexed { i, scope ->
        settings.put(JSONObject().put("scope", scope).put("settings", JSONObject().put("foreground", palette[i])))
    }
    return JSONObject().put("name", "Macrion Python").put("settings", settings).toString()
}
