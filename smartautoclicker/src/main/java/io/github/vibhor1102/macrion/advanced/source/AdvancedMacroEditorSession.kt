/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroRevisionConflictException
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.project.PythonProjectSources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class AdvancedMacroEditorState(
    val document: AdvancedMacroDocument? = null,
    val draft: AdvancedMacroDraft? = null,
    val editor: SourceEditorProofController? = null,
    val sourceState: SourceEditorProofState? = null,
    /** Identifies authored changes, rather than disposable analysis updates. */
    val generation: Long = 0,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val revisionConflict: Boolean = false,
    val closed: Boolean = false,
) {
    val busy: Boolean get() = loading || saving || closed
    val dirty: Boolean get() = document != null && draft != null && !document.draft.sameContentAs(draft)
}

/**
 * One working draft shared by the native and Python editors. Child menus only update memory;
 * Save publishes the complete draft and Discard explicitly reloads the last saved revision.
 * Calls are made on the owning scope's main dispatcher, independently of view recreation.
 */
internal class AdvancedMacroEditorSession(
    private val store: AdvancedMacroStore,
    private val macroId: String,
    private val analysisService: PythonSourceAnalysisService,
    scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onSaved: (AdvancedMacroDocument) -> Unit = {},
) {
    private val editingLease = store.acquireEditor(macroId)
    private val ownedJob = SupervisorJob(scope.coroutineContext[Job]).also { job ->
        // Also release after an owning Activity/service is cancelled unexpectedly. Completion
        // waits for children, including a non-cancellable save, before admitting remote writes.
        job.invokeOnCompletion { editingLease.close() }
    }
    private val ownedScope = CoroutineScope(scope.coroutineContext + ownedJob)
    private val mutableState = MutableStateFlow(AdvancedMacroEditorState())
    val state: StateFlow<AdvancedMacroEditorState> = mutableState.asStateFlow()
    val dirty: Boolean get() = mutableState.value.dirty
    private var operation: Job? = null
    private var sourceObservation: Job? = null
    private var closed = false

    init { reloadDiscardingDraft() }

    /** Typing is synchronous and lossless; Save validates budgets, just as for program.py. */
    fun setPythonFileSource(path: String, source: String): Boolean {
        val current = mutableState.value
        val draft = current.draft ?: return false
        if (closed || current.loading || current.editor?.state?.value?.isApplying == true) return false
        if (path == PythonProjectSources.ENTRY_POINT) {
            current.editor?.setSource(source) ?: return false
        } else {
            if (path !in draft.modules) return false
            if (draft.modules[path] != source) mutableState.value = current.copy(
                draft = draft.copy(modules = draft.modules + (path to source)),
                generation = current.generation + 1, message = null)
        }
        return true
    }

    fun addPythonFile(path: String): Boolean = updateDraft(mutableState.value.generation) { draft ->
        require(path != PythonProjectSources.ENTRY_POINT && path !in draft.modules) { "This Python file already exists" }
        draft.copy(modules = draft.modules + (path to ""))
    }

    fun renamePythonFile(path: String, replacement: String): Boolean = updateDraft(mutableState.value.generation) { draft ->
        require(path in draft.modules) { "Only a helper file can be renamed" }
        require(replacement != PythonProjectSources.ENTRY_POINT && (replacement == path || replacement !in draft.modules)) {
            "This Python file already exists"
        }
        draft.copy(modules = (draft.modules - path) + (replacement to draft.modules.getValue(path)))
    }

    fun deletePythonFile(path: String): Boolean = updateDraft(mutableState.value.generation) { draft ->
        require(path in draft.modules) { "Only a helper file can be deleted" }
        draft.copy(modules = draft.modules - path)
    }

    /** A child applies only to the exact working version it opened. Cancel needs no mutation. */
    fun updateDraft(expectedGeneration: Long, transform: (AdvancedMacroDraft) -> AdvancedMacroDraft): Boolean =
        applyDraft(expectedGeneration, transform)

    fun updateSourceDraft(expectedGeneration: Long, updated: AdvancedMacroDraft,
        patch: PythonSourceTextPatch?, request: PythonSourceStructureRequest?): Boolean =
        applyDraft(expectedGeneration, { updated }, patch, request)

    private fun applyDraft(expectedGeneration: Long, transform: (AdvancedMacroDraft) -> AdvancedMacroDraft,
        patch: PythonSourceTextPatch? = null, request: PythonSourceStructureRequest? = null): Boolean {
        val current = mutableState.value
        val draft = current.draft ?: return false
        val editor = current.editor ?: return false
        if (closed || current.loading || editor.state.value.isApplying) return false
        if (current.generation != expectedGeneration) {
            mutableState.value = current.copy(error = "This item changed while its editor was open. Reopen it before applying.")
            return false
        }
        val updated = try {
            transform(draft.detached()).detached().also(AdvancedMacroFormat::validateDraft)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error, "Unable to apply this edit")
            return false
        }
        if (draft.sameContentAs(updated)) return true
        mutableState.value = current.copy(draft = updated, generation = current.generation + 1, message = null)
        if (editor.state.value.source != updated.source) editor.setSource(updated.source, patch, request)
        return true
    }

    /** Explicit discard; save failures and external changes never replace the working draft. */
    fun reloadDiscardingDraft() {
        val current = mutableState.value
        if (closed || current.busy || current.editor?.state?.value?.isApplying == true) return
        mutableState.value = current.copy(loading = true, message = null, error = null, revisionConflict = false)
        operation = ownedScope.launch {
            try {
                val loaded = withContext(ioDispatcher) { store.load(macroId) }
                if (!closed) showDocument(loaded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!closed) fail(error, "Unable to load this macro")
            } finally {
                if (!closed) mutableState.value = mutableState.value.copy(loading = false)
            }
        }
    }

    /** Saves even unfinished Python exactly, preserving the separately stored chosen values. */
    fun save(onSaved: () -> Unit = {}) {
        val current = mutableState.value
        val document = current.document ?: return
        val draft = current.draft ?: return
        if (closed || current.busy || current.editor?.state?.value?.isApplying == true) return
        // Capture before I/O. Later source or metadata edits remain in the same working draft.
        val snapshot = draft.extractGestureResources(current.sourceState?.analysis).detached()
        if (snapshot.source != draft.source) current.editor?.setSource(snapshot.source)
        mutableState.value = mutableState.value.copy(draft = snapshot, saving = true, message = null, error = null, revisionConflict = false)
        operation = ownedScope.launch {
            try {
                val saved = withContext(NonCancellable + ioDispatcher) {
                    if (snapshot.sameContentAs(document.draft)) {
                        store.load(document.id).also {
                            if (it.revision != document.revision) {
                                throw AdvancedMacroRevisionConflictException(document.revision, it.revision)
                            }
                        }
                    } else store.save(document.id, snapshot, document.revision)
                }
                if (closed) return@launch
                mutableState.value = mutableState.value.copy(document = saved, saving = false,
                    message = "Saved. Changes apply on the next Play.")
                this@AdvancedMacroEditorSession.onSaved(saved)
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!closed) fail(error, "Unable to save this macro")
            } finally {
                if (!closed) mutableState.value = mutableState.value.copy(saving = false)
            }
        }
    }

    fun clearMessage() {
        if (!closed) mutableState.value = mutableState.value.copy(message = null, error = null)
    }

    private fun showDocument(document: AdvancedMacroDocument) {
        sourceObservation?.cancel()
        mutableState.value.editor?.close()
        val editor = SourceEditorProofController(analysisService, ownedScope, document.draft.source,
            onSourceSaved = ::acceptSource)
        mutableState.value = mutableState.value.copy(document = document, draft = document.draft.detached(),
            editor = editor, sourceState = editor.state.value, generation = mutableState.value.generation + 1,
            error = null, revisionConflict = false)
        sourceObservation = ownedScope.launch {
            editor.state.collect { source ->
                if (!closed && mutableState.value.editor === editor) {
                    acceptSource(source.source)
                    mutableState.value = mutableState.value.copy(sourceState = source)
                }
            }
        }
    }

    /** Controller callbacks are synchronous, so Save cannot miss typing before the collector runs. */
    private fun acceptSource(source: String) {
        if (closed) return
        val current = mutableState.value
        val draft = current.draft ?: return
        val editor = current.editor ?: return
        if (editor.state.value.source != source) return
        mutableState.value = current.copy(
            draft = if (draft.source == source) draft else draft.copy(source = source),
            generation = current.generation + if (draft.source == source) 0 else 1,
            sourceState = editor.state.value,
        )
    }

    private fun fail(error: Exception, prefix: String) {
        val conflict = error is AdvancedMacroRevisionConflictException
        mutableState.value = mutableState.value.copy(error = "$prefix: ${error.message ?: error.javaClass.simpleName}" +
            if (conflict) ". Your draft was kept. Discard only when you want to reload the saved macro." else "",
            message = null, revisionConflict = conflict)
    }

    /** Revoke callbacks immediately, then drain a save that already reached the store. */
    suspend fun closeAndDrain() {
        closed = true
        mutableState.value = mutableState.value.copy(closed = true)
        mutableState.value.editor?.close()
        withContext(NonCancellable) {
            try { operation?.join(); ownedJob.cancelAndJoin() }
            finally { editingLease.close() }
        }
        mutableState.value = mutableState.value.copy(loading = false, saving = false)
    }
}

private fun AdvancedMacroDraft.detached(): AdvancedMacroDraft = copy(
    imageTargets = imageTargets.map { it.copy(encodedImage = it.encodedImage.copyOf()) },
    settings = settings.toList(),
    colorTargets = colorTargets.toList(),
    textTargets = textTargets.toList(),
    numberTargets = numberTargets.toList(),
    gestures = gestures.toList(),
    modules = modules.toMap(),
)

/** ByteArray identity must not mark independently loaded or copied assets as edited. */
private fun AdvancedMacroDraft.sameContentAs(other: AdvancedMacroDraft): Boolean =
    name == other.name && source == other.source && showInputs == other.showInputs && settings == other.settings &&
        referenceLayout == other.referenceLayout && modules == other.modules &&
        colorTargets == other.colorTargets && textTargets == other.textTargets && numberTargets == other.numberTargets &&
        gestures.size == other.gestures.size && gestures.zip(other.gestures).all { (left, right) ->
            left.id == right.id && left.name == right.name && left.geometry == right.geometry &&
                (left.strokes == right.strokes || sameGestureJson(JSONArray(left.strokes), JSONArray(right.strokes)))
        } &&
        imageTargets.size == other.imageTargets.size && imageTargets.zip(other.imageTargets).all { (left, right) ->
            left.id == right.id && left.name == right.name && left.threshold == right.threshold &&
                left.geometry == right.geometry && left.encodedImage.contentEquals(right.encodedImage)
        }

/** Storage rewrites JSON whitespace, key order and numeric spelling without changing geometry. */
private fun sameGestureJson(left: Any, right: Any): Boolean = when {
    left is JSONObject && right is JSONObject -> {
        val keys = left.keys().asSequence().toSet()
        keys == right.keys().asSequence().toSet() && keys.all { sameGestureJson(left.get(it), right.get(it)) }
    }
    left is JSONArray && right is JSONArray -> left.length() == right.length() &&
        (0 until left.length()).all { sameGestureJson(left.get(it), right.get(it)) }
    left is Number && right is Number -> left.toDouble() == right.toDouble()
    else -> left == right
}
