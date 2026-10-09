/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroRevisionConflictException
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.removeAdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.updateAdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.updateAdvancedSettingDeclarations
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

internal data class AdvancedOverlayEditorState(
    val document: AdvancedMacroDocument? = null,
    val editor: SourceEditorProofController? = null,
    val sourceState: SourceEditorProofState? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val revisionConflict: Boolean = false,
    val closed: Boolean = false,
) {
    val busy: Boolean get() = loading || saving || closed
    val dirty: Boolean get() = document != null && sourceState != null &&
        document.draft.source != sourceState.source
}

/**
 * A host-owned editor session, independent of overlay view recreation. Calls are made by the
 * host's main dispatcher; disk work is serialized and drained before the session is released.
 */
internal class AdvancedOverlayEditorSession(
    private val store: AdvancedMacroStore,
    private val macroId: String,
    private val analysisService: PythonSourceAnalysisService,
    scope: CoroutineScope,
    private val onSaved: (AdvancedMacroDocument) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val ownedJob = SupervisorJob(scope.coroutineContext[Job])
    private val ownedScope = CoroutineScope(scope.coroutineContext + ownedJob)
    private val mutableState = MutableStateFlow(AdvancedOverlayEditorState())
    val state: StateFlow<AdvancedOverlayEditorState> = mutableState.asStateFlow()
    val dirty: Boolean get() = mutableState.value.let { current ->
        current.document != null && current.editor != null &&
            current.document.draft.source != current.editor.state.value.source
    }
    private var operation: Job? = null
    private var sourceObservation: Job? = null
    private var closed = false

    init { reloadDiscardingDraft() }

    /** Explicitly discards local typing; saving or external revision changes never call this. */
    fun reloadDiscardingDraft() {
        if (closed || mutableState.value.busy || mutableState.value.editor?.state?.value?.isApplying == true) return
        mutableState.value = mutableState.value.copy(loading = true, message = null, error = null,
            revisionConflict = false)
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

    /** Incomplete Python remains an exact saved draft. Chosen input values are never replaced. */
    fun save(onSaved: () -> Unit = {}) = saveDraft(null, onSaved) { it }

    fun updateSetting(
        expectedRevision: Long,
        originalKey: String?,
        key: String,
        name: String,
        type: AdvancedSettingType,
        defaultText: String,
        onSaved: () -> Unit = {},
    ) = saveDraft(expectedRevision, onSaved) { draft ->
        draft.copy(settings = updateAdvancedSettingDeclarations(draft.settings, originalKey, key, name, type, defaultText))
    }

    fun removeSetting(expectedRevision: Long, key: String, onSaved: () -> Unit = {}) =
        saveDraft(expectedRevision, onSaved) { draft ->
            draft.copy(settings = removeAdvancedSettingDeclaration(draft.settings, key))
        }

    fun updateImageTarget(
        expectedRevision: Long,
        targetId: String,
        name: String,
        threshold: String,
        geometry: AdvancedImageGeometry?,
        onSaved: () -> Unit = {},
    ) = saveDraft(expectedRevision, onSaved) { draft ->
        draft.copy(imageTargets = updateAdvancedImageTarget(draft.imageTargets, targetId, name, threshold, geometry))
    }

    fun updateColorTarget(
        expectedRevision: Long,
        originalId: String,
        replacement: AdvancedColorTarget,
        onSaved: () -> Unit = {},
    ) = saveDraft(expectedRevision, onSaved) { draft ->
        val original = requireNotNull(draft.colorTargets.find { it.id == originalId }) {
            "This color target is no longer part of the macro."
        }
        require(replacement.id == original.id && replacement.frameWidth == original.frameWidth &&
            replacement.frameHeight == original.frameHeight) {
            "The color target key and reference display cannot change during an edit."
        }
        draft.copy(colorTargets = putAdvancedColorTarget(draft.colorTargets, replacement))
    }

    fun putTextTarget(
        expectedRevision: Long,
        originalId: String?,
        replacement: AdvancedTextTarget,
        onSaved: () -> Unit = {},
    ) = saveDraft(expectedRevision, onSaved) { draft ->
        if (originalId == null) {
            require(draft.textTargets.none { it.id == replacement.id }) {
                "This text target key already exists. Choose a different key."
            }
        } else {
            val original = requireNotNull(draft.textTargets.find { it.id == originalId }) {
                "This text target is no longer part of the macro."
            }
            require(replacement.id == original.id && replacement.frameWidth == original.frameWidth &&
                replacement.frameHeight == original.frameHeight) {
                "The text target key and reference display cannot change during an edit."
            }
        }
        require(draft.imageTargets.none { it.id == replacement.id } && draft.colorTargets.none { it.id == replacement.id }) {
            "This key belongs to an image or color target. Choose a different key."
        }
        draft.copy(textTargets = putAdvancedTextTarget(draft.textTargets, replacement))
    }

    fun clearMessage() {
        if (!closed) mutableState.value = mutableState.value.copy(message = null, error = null)
    }

    private fun saveDraft(
        expectedRevision: Long?,
        onSuccess: () -> Unit,
        edit: (AdvancedMacroDraft) -> AdvancedMacroDraft,
    ) {
        val current = mutableState.value
        val document = current.document ?: return
        val editor = current.editor ?: return
        if (closed || current.busy || editor.state.value.isApplying) return
        if (expectedRevision != null && document.revision != expectedRevision) {
            fail(AdvancedMacroRevisionConflictException(expectedRevision, document.revision), "Unable to save this draft")
            return
        }
        // The snapshot deliberately precedes disk I/O. Later typing stays in the same controller
        // and remains dirty after this snapshot is committed.
        val draft = try { edit(document.draft.copy(source = editor.state.value.source)) }
        catch (error: Exception) {
            fail(error, "Unable to save this draft")
            return
        }
        mutableState.value = current.copy(saving = true, message = null, error = null, revisionConflict = false)
        operation = ownedScope.launch {
            try {
                val saved = withContext(NonCancellable + ioDispatcher) {
                    if (draft == document.draft) {
                        store.load(document.id).also {
                            if (it.revision != document.revision) {
                                throw AdvancedMacroRevisionConflictException(document.revision, it.revision)
                            }
                        }
                    } else store.save(document.id, draft, document.revision)
                }
                if (closed) return@launch
                mutableState.value = mutableState.value.copy(document = saved,
                    message = "Saved revision ${saved.revision}. Changes apply on the next Play.")
                this@AdvancedOverlayEditorSession.onSaved(saved)
                onSuccess()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!closed) fail(error, "Unable to save this draft")
            } finally {
                if (!closed) mutableState.value = mutableState.value.copy(saving = false)
            }
        }
    }

    private fun showDocument(document: AdvancedMacroDocument) {
        sourceObservation?.cancel()
        mutableState.value.editor?.close()
        val editor = SourceEditorProofController(analysisService, ownedScope, document.draft.source, onSourceSaved = {})
        mutableState.value = mutableState.value.copy(document = document, editor = editor,
            sourceState = editor.state.value, error = null, revisionConflict = false)
        sourceObservation = ownedScope.launch {
            editor.state.collect { source ->
                if (!closed && mutableState.value.editor === editor) {
                    mutableState.value = mutableState.value.copy(sourceState = source)
                }
            }
        }
    }

    private fun fail(error: Exception, prefix: String) {
        val conflict = error is AdvancedMacroRevisionConflictException
        mutableState.value = mutableState.value.copy(error = "$prefix: ${error.message ?: error.javaClass.simpleName}" +
            if (conflict) ". Your draft was kept. Reload only when you want to discard it." else "",
            message = null, revisionConflict = conflict)
    }

    /** Revokes callbacks immediately, then waits for an already started save to finish durably. */
    suspend fun stopAndDrain() {
        closed = true
        mutableState.value = mutableState.value.copy(closed = true)
        mutableState.value.editor?.close()
        withContext(NonCancellable) {
            operation?.join()
            ownedJob.cancelAndJoin()
        }
        mutableState.value = mutableState.value.copy(loading = false, saving = false)
    }
}
