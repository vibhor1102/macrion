/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

data class AdvancedMacroNameDraft(val duplicateId: String?, val name: String)
data class AdvancedMacroDeleteDraft(val id: String, val name: String)

/** Alpha catalog; all persistent ownership and portable-package checks remain in the store. */
class AdvancedMacroLibraryViewModel(
    application: Application,
    private val savedState: SavedStateHandle,
) : AndroidViewModel(application) {
    private val store = AdvancedMacroStore(File(application.filesDir, "advanced-macros-alpha"))
    private val creationRequest = AdvancedMacroLibraryCreationRequest(savedState)
    var macros by mutableStateOf<List<AdvancedMacroSummary>>(emptyList())
        private set
    var working by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var launchEditorId by mutableStateOf<String?>(null)
        private set
    var nameDraft by mutableStateOf(savedState.get<String>(NAME)?.let {
        AdvancedMacroNameDraft(savedState[DUPLICATE_ID], it)
    })
        private set
    var deleteDraft by mutableStateOf(savedState.get<String>(DELETE_ID)?.let {
        AdvancedMacroDeleteDraft(it, savedState.get<String>(DELETE_NAME).orEmpty())
    })
        private set
    val busy: Boolean get() = working

    init {
        // The main creation sheet already collected and confirmed this name. Consume that request
        // before starting I/O; recreation must never silently repeat an uncertain create operation.
        val suppliedName = creationRequest.take(savedState[AdvancedAlphaNavigation.EXTRA_CREATE_NAME])
        if (suppliedName != null) {
            showCreate(suppliedName)
            submitName()
        } else if (creationRequest.interruptedName != null) {
            status = text(R.string.advanced_library_creation_interrupted)
        }
        refresh()
        viewModelScope.launch {
            store.catalogChanges.drop(1).collect { refresh() }
        }
    }

    fun refresh() {
        if (busy) return
        working = true
        viewModelScope.launch {
            try {
                macros = withContext(Dispatchers.IO) { store.list() }
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failureMessage(R.string.advanced_library_refresh, failure)
            } finally { working = false }
        }
    }

    fun showCreate(name: String = "") {
        if (busy || nameDraft != null || deleteDraft != null) return
        savedState.remove<String>(DUPLICATE_ID)
        savedState[NAME] = name
        nameDraft = AdvancedMacroNameDraft(null, name)
        error = null
        status = null
    }

    /** The common creation sheet has already collected and confirmed this name. */
    fun createNamed(name: String) {
        if (busy) return
        showCreate(name)
        submitName()
    }

    fun showDuplicate(macro: AdvancedMacroSummary) {
        if (busy || nameDraft != null || deleteDraft != null) return
        val name = text(R.string.advanced_library_copy_name, macro.name).take(MAX_NAME_LENGTH)
        savedState[DUPLICATE_ID] = macro.id
        savedState[NAME] = name
        nameDraft = AdvancedMacroNameDraft(macro.id, name)
        error = null
        status = null
    }

    fun changeName(value: String) {
        val current = nameDraft ?: return
        if (working) return
        savedState[NAME] = value
        nameDraft = current.copy(name = value)
    }

    fun dismissName() {
        if (working) return
        savedState.remove<String>(NAME)
        savedState.remove<String>(DUPLICATE_ID)
        nameDraft = null
    }

    fun submitName() {
        val draft = nameDraft ?: return
        val name = draft.name.trim()
        if (busy || name.isEmpty() || name.length > MAX_NAME_LENGTH) return
        val duplicateId = draft.duplicateId
        if (duplicateId == null) creationRequest.began(name)
        perform(
            action = if (duplicateId == null) R.string.advanced_library_create else R.string.advanced_library_duplicate,
            success = if (duplicateId == null) R.string.advanced_library_created else R.string.advanced_library_duplicated,
            reload = true,
            afterSuccess = { id ->
                savedState.remove<String>(NAME)
                savedState.remove<String>(DUPLICATE_ID)
                if (duplicateId == null && id != null) creationRequest.completed(id)
                nameDraft = null
                if (duplicateId == null) launchEditorId = id
            },
            afterFailure = { if (duplicateId == null) creationRequest.failed() },
        ) {
            if (duplicateId == null) store.create(AdvancedMacroDraft(name, INITIAL_SOURCE)).id
            else store.duplicate(duplicateId, name).id
        }
    }

    fun showDelete(macro: AdvancedMacroSummary) {
        if (busy || nameDraft != null || deleteDraft != null) return
        savedState[DELETE_ID] = macro.id
        savedState[DELETE_NAME] = macro.name
        deleteDraft = AdvancedMacroDeleteDraft(macro.id, macro.name)
    }

    fun dismissDelete() {
        if (working) return
        savedState.remove<String>(DELETE_ID)
        savedState.remove<String>(DELETE_NAME)
        deleteDraft = null
    }

    fun confirmDelete(canDelete: (String) -> Boolean) {
        val current = deleteDraft ?: return
        if (busy || !canDelete(current.id)) return
        perform(R.string.advanced_library_delete, R.string.advanced_library_deleted, reload = true,
            afterSuccess = {
                savedState.remove<String>(DELETE_ID)
                savedState.remove<String>(DELETE_NAME)
                deleteDraft = null
            }) {
            // The ownership check and disk deletion share the reservation lock. A new launcher
            // cannot reserve this macro between the UI check and deleting its live input values.
            ScreenProofReservation.withMacroDeletionAllowed(current.id) { store.delete(current.id) }
            null
        }
    }

    fun consumeEditorLaunch(): String? = launchEditorId.also { launchEditorId = null }

    private fun perform(
        action: Int,
        success: Int,
        reload: Boolean = false,
        afterSuccess: (String?) -> Unit = {},
        afterFailure: () -> Unit = {},
        operation: () -> String?,
    ) {
        if (busy) return
        working = true
        error = null
        status = null
        viewModelScope.launch {
            try {
                val id = withContext(Dispatchers.IO) { operation() }
                status = text(success)
                afterSuccess(id)
                // A successful mutation is never retried merely because catalog refresh failed.
                if (reload) {
                    try { macros = withContext(Dispatchers.IO) { store.list() } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failureMessage(R.string.advanced_library_refresh, failure) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                afterFailure()
                error = failureMessage(action, failure)
            } finally { working = false }
        }
    }

    private fun text(resource: Int, vararg arguments: Any): String =
        getApplication<Application>().getString(resource, *arguments)

    private fun failureMessage(action: Int, failure: Exception): String = text(
        R.string.advanced_library_error, text(action), failure.message ?: text(R.string.advanced_library_unknown_error),
    )

    companion object {
        const val MAX_NAME_LENGTH = 160
        private const val NAME = "advanced.library.name"
        private const val DUPLICATE_ID = "advanced.library.duplicateId"
        private const val DELETE_ID = "advanced.library.deleteId"
        private const val DELETE_NAME = "advanced.library.deleteName"
        private val INITIAL_SOURCE = """
            from macrion import macro
            def flow():
                pass

            macro.start_routine("Flow", flow)
        """.trimIndent() + "\n"
    }
}
