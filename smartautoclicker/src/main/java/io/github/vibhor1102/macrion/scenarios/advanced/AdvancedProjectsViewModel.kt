/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.scenarios.advanced

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.advanced.engine.AdvancedEngine
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectImportResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunSummary
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectImporter
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRepository
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class AdvancedProjectListItem(
    val id: String,
    val name: String,
    val entryPoint: String,
    val updatedAtMs: Long,
    val lastRunSummary: AdvancedProjectRunSummary?,
)

enum class AdvancedRunPhase {
    IDLE,
    STARTING,
    RUNNING,
    STOPPING,
}

sealed interface AdvancedBannerMessage {
    data class Imported(val name: String, val fileCount: Int) : AdvancedBannerMessage
    data class ImportError(val message: String) : AdvancedBannerMessage
    data class ActionError(val message: String) : AdvancedBannerMessage
}

data class AdvancedProjectsUiState(
    val projects: List<AdvancedProjectListItem> = emptyList(),
    val selectedProjectId: String? = null,
    val isImporting: Boolean = false,
    val activeScriptId: String? = null,
    val activeScriptName: String? = null,
    val runPhase: AdvancedRunPhase = AdvancedRunPhase.IDLE,
    val bannerMessage: AdvancedBannerMessage? = null,
    val pendingTrustRunProjectId: String? = null,
    val pendingDeleteProject: AdvancedProjectListItem? = null,
    val inspectingLogProject: AdvancedProjectListItem? = null,
) {
    val selectedProject: AdvancedProjectListItem?
        get() = projects.firstOrNull { it.id == selectedProjectId } ?: projects.firstOrNull()
}

@HiltViewModel
class AdvancedProjectsViewModel @VisibleForTesting internal constructor(
    private val repository: AdvancedProjectRepository,
    private val importer: AdvancedProjectImporter,
    private val engineState: StateFlow<AdvancedExecutionState>,
    private val displayNameResolver: (Uri) -> String?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        repository: AdvancedProjectRepository,
        importer: AdvancedProjectImporter,
        engine: AdvancedEngine,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        repository = repository,
        importer = importer,
        engineState = engine.state,
        displayNameResolver = { uri -> queryDisplayName(context.contentResolver, uri) },
        ioDispatcher = ioDispatcher,
    )

    private val _uiState = MutableStateFlow(AdvancedProjectsUiState())
    val uiState: StateFlow<AdvancedProjectsUiState> = _uiState.asStateFlow()

    init {
        refreshProjects()
        observeEngineState()
    }

    fun refreshProjects() {
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) { loadProjectItems() }
            _uiState.update { state -> applyLoadedItems(state, loaded) }
        }
    }

    fun importZip(uri: Uri) {
        if (_uiState.value.isImporting) return
        _uiState.update { it.copy(isImporting = true, bannerMessage = null) }
        viewModelScope.launch {
            try {
                val hint = withContext(ioDispatcher) { displayNameResolver(uri) } ?: "project"
                val projectId = withContext(ioDispatcher) { repository.nextAvailableProjectId(hint) }
                when (val result = importer.importZipFromUri(projectId = projectId, uri = uri)) {
                    is AdvancedProjectImportResult.Success -> {
                        val loaded = withContext(ioDispatcher) { loadProjectItems() }
                        _uiState.update { state ->
                            applyLoadedItems(
                                state = state.copy(
                                    selectedProjectId = result.project.id,
                                    bannerMessage = AdvancedBannerMessage.Imported(
                                        name = result.project.name,
                                        fileCount = result.importedFileCount,
                                    ),
                                ),
                                loaded = loaded,
                            )
                        }
                    }
                    is AdvancedProjectImportResult.InvalidArchive -> {
                        _uiState.update { it.copy(bannerMessage = AdvancedBannerMessage.ImportError(result.message)) }
                    }
                    is AdvancedProjectImportResult.PermissionDenied -> {
                        _uiState.update { it.copy(bannerMessage = AdvancedBannerMessage.ImportError(result.message)) }
                    }
                    is AdvancedProjectImportResult.Failed -> {
                        _uiState.update { it.copy(bannerMessage = AdvancedBannerMessage.ImportError(result.message)) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update {
                    it.copy(
                        bannerMessage = AdvancedBannerMessage.ImportError(
                            error.message ?: "Could not import archive",
                        ),
                    )
                }
            } finally {
                _uiState.update { it.copy(isImporting = false) }
            }
        }
    }

    fun selectProject(projectId: String) {
        _uiState.update { state ->
            if (state.projects.any { it.id == projectId }) {
                state.copy(selectedProjectId = projectId)
            } else {
                state
            }
        }
    }

    fun requestRun(projectId: String, onLaunchApproved: (String) -> Unit) {
        if (engineState.value.isActive) return
        viewModelScope.launch {
            val trusted = withContext(ioDispatcher) { repository.hasAcknowledgedTrust() }
            if (engineState.value.isActive) return@launch
            if (trusted) {
                onLaunchApproved(projectId)
            } else {
                _uiState.update { it.copy(pendingTrustRunProjectId = projectId) }
            }
        }
    }

    fun confirmTrustAndRun(onLaunchApproved: (String) -> Unit) {
        val projectId = _uiState.value.pendingTrustRunProjectId ?: return
        _uiState.update { it.copy(pendingTrustRunProjectId = null) }
        viewModelScope.launch {
            withContext(ioDispatcher) { repository.acknowledgeTrust() }
            if (!engineState.value.isActive) {
                onLaunchApproved(projectId)
            }
        }
    }

    fun dismissTrustDialog() {
        _uiState.update { it.copy(pendingTrustRunProjectId = null) }
    }

    fun requestDelete(project: AdvancedProjectListItem) {
        val current = _uiState.value
        if (current.runPhase != AdvancedRunPhase.IDLE && current.activeScriptId == project.id) return
        _uiState.update { it.copy(pendingDeleteProject = project) }
    }

    fun confirmDelete() {
        val target = _uiState.value.pendingDeleteProject ?: return
        _uiState.update { it.copy(pendingDeleteProject = null) }
        val activeState = engineState.value
        if (activeState.isActive && activeScriptIdOf(activeState) == target.id) {
            _uiState.update {
                it.copy(bannerMessage = AdvancedBannerMessage.ActionError("Stop the running script before deleting it."))
            }
            return
        }
        viewModelScope.launch {
            withContext(ioDispatcher) { repository.deleteProject(target.id) }
            val loaded = withContext(ioDispatcher) { loadProjectItems() }
            _uiState.update { state -> applyLoadedItems(state, loaded) }
        }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(pendingDeleteProject = null) }
    }

    fun inspectLog(project: AdvancedProjectListItem) {
        _uiState.update { it.copy(inspectingLogProject = project) }
    }

    fun dismissLogDialog() {
        _uiState.update { it.copy(inspectingLogProject = null) }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(bannerMessage = null) }
    }

    private fun observeEngineState() {
        viewModelScope.launch {
            var wasActive = engineState.value.isActive
            engineState.collect { executionState ->
                val phase = when (executionState) {
                    is AdvancedExecutionState.Starting -> AdvancedRunPhase.STARTING
                    is AdvancedExecutionState.Running -> AdvancedRunPhase.RUNNING
                    is AdvancedExecutionState.Stopping -> AdvancedRunPhase.STOPPING
                    AdvancedExecutionState.Idle,
                    is AdvancedExecutionState.Completed,
                    is AdvancedExecutionState.Stopped,
                    is AdvancedExecutionState.Failed -> AdvancedRunPhase.IDLE
                }
                val activeId = activeScriptIdOf(executionState)
                val activeName = activeScriptNameOf(executionState)
                _uiState.update {
                    it.copy(
                        runPhase = phase,
                        activeScriptId = activeId,
                        activeScriptName = activeName,
                    )
                }
                val isTerminal = executionState is AdvancedExecutionState.Completed ||
                    executionState is AdvancedExecutionState.Stopped ||
                    executionState is AdvancedExecutionState.Failed
                if (isTerminal || (wasActive && !executionState.isActive)) {
                    val loaded = withContext(ioDispatcher) { loadProjectItems() }
                    _uiState.update { state -> applyLoadedItems(state, loaded) }
                }
                wasActive = executionState.isActive
            }
        }
    }

    private fun loadProjectItems(): List<AdvancedProjectListItem> =
        repository.listProjects().map { overview ->
            AdvancedProjectListItem(
                id = overview.id,
                name = overview.name,
                entryPoint = overview.entryPoint,
                updatedAtMs = overview.updatedAtMs,
                lastRunSummary = repository.getLastRunSummary(overview.id),
            )
        }

    private fun applyLoadedItems(
        state: AdvancedProjectsUiState,
        loaded: List<AdvancedProjectListItem>,
    ): AdvancedProjectsUiState {
        val nextSelected = state.selectedProjectId
            ?.takeIf { selectedId -> loaded.any { it.id == selectedId } }
            ?: loaded.firstOrNull()?.id
        val nextInspecting = state.inspectingLogProject
            ?.let { current -> loaded.firstOrNull { it.id == current.id } }
        return state.copy(
            projects = loaded,
            selectedProjectId = nextSelected,
            inspectingLogProject = nextInspecting,
        )
    }

    private companion object {
        fun activeScriptIdOf(state: AdvancedExecutionState): String? = when (state) {
            is AdvancedExecutionState.Starting -> state.scriptId
            is AdvancedExecutionState.Running -> state.scriptId
            is AdvancedExecutionState.Stopping -> state.scriptId
            else -> null
        }

        fun activeScriptNameOf(state: AdvancedExecutionState): String? = when (state) {
            is AdvancedExecutionState.Starting -> state.scriptName
            is AdvancedExecutionState.Running -> state.scriptName
            is AdvancedExecutionState.Stopping -> state.scriptName
            else -> null
        }

        fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? =
            runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                }
            }.getOrNull()
    }
}
