/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.backup.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.feature.backup.domain.Backup
import io.github.vibhor1102.macrion.feature.backup.domain.BackupRepository
import io.github.vibhor1102.macrion.feature.backup.domain.PreparedBackupExport
import dagger.hilt.android.lifecycle.HiltViewModel

import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * View model for the [BackupDialog].
 * Handle the state of a backup, import or export.
 */
@HiltViewModel
class BackupViewModel @Inject constructor(
    private val repository: BackupRepository,
    private val displayConfigManager: DisplayConfigManager,
) : ViewModel() {

    private class RequestSession(val request: BackupRequest)

    private var requestSession: RequestSession? = null
    val activeRequest: BackupRequest?
        get() = requestSession?.request
    private var klickrCompatibleExport: Boolean = false
    private var preparedKlickrExport: PreparedBackupExport? = null
    private var preparedImport: BackupImportPlan? = null
    private var backupJob: Job? = null
    private var documentSelection: RequestSession? = null

    /** The state of the backup. Null if not started yet. */
    private val _backupState = MutableStateFlow<BackupDialogUiState?>(null)
    /** The current UI state of the backup. Null if not started yet. */
    val backupState: StateFlow<BackupDialogUiState?> = _backupState

    fun openRequest(context: Context, request: BackupRequest) {
        if (activeRequest != null) return
        requestSession = RequestSession(request)
        _backupState.value = BackupDialogPresentation.initial(
            context, isImport = request == BackupRequest.Import, klickrCompatibleExport = klickrCompatibleExport,
        )
    }

    fun reset() {
        val operation = backupJob
        val importPlan = preparedImport
        val exportPlan = preparedKlickrExport
        backupJob = null
        requestSession = null
        preparedImport = null
        preparedKlickrExport = null
        klickrCompatibleExport = false

        operation?.cancel()
        importPlan?.let(repository::releasePreparedImport)
        exportPlan?.let(repository::releasePreparedExport)
        if (requestSession == null) _backupState.value = null
    }

    fun setKlickrCompatibleExport(context: Context, enabled: Boolean) {
        if (activeRequest !is BackupRequest.Export || documentSelection != null || backupJob?.isActive == true) return
        klickrCompatibleExport = enabled
        discardReviewedExport()
        _backupState.value = BackupDialogPresentation.initial(
            context, isImport = false, klickrCompatibleExport = enabled,
        )
    }

    fun prepareKlickrCompatibleExport(context: Context) {
        val request = activeRequest as? BackupRequest.Export ?: return
        if (!klickrCompatibleExport) return

        if (documentSelection != null || backupJob?.isActive == true) return
        discardReviewedExport()
        launchBackup {
            try {
                _backupState.value = BackupDialogPresentation.compatibilityAnalysis(context)
                currentCoroutineContext().ensureActive()
                val plan = repository.prepareScenarioBackup(
                    request.dumbScenarioIds, request.smartScenarioIds, klickrCompatible = true,
                ).releaseIfCancelled(repository::releasePreparedExport)
                preparedKlickrExport = plan
                _backupState.value = BackupDialogPresentation.compatibilityReview(context, plan.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                discardReviewedExport()
                reportBackupError(context, isImport = false, error)
            }
        }
    }

    /** One document picker can own this request at a time, including across activity recreation. */
    internal fun beginDocumentSelection(): Intent? {
        val session = requestSession ?: return null
        val request = session.request
        if (documentSelection != null || backupJob?.isActive == true) return null
        if (request is BackupRequest.Export && klickrCompatibleExport && preparedKlickrExport == null) return null

        documentSelection = session
        return Intent(
            if (request == BackupRequest.Import) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT,
        ).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = MIME_TYPE_ZIP
            if (request is BackupRequest.Export) {
                putExtra(
                    Intent.EXTRA_TITLE,
                    if (klickrCompatibleExport) "Klickr-Compatible-Backup.zip" else "Macrion-Backup.macrion.zip",
                )
            }
        }
    }

    internal fun completeDocumentSelection(context: Context, uri: Uri?) {
        val session = documentSelection ?: return
        documentSelection = null
        if (uri != null && session === requestSession) startBackup(context, uri)
    }

    /** Start the backup associated with the open dialog using the selected document. */
    internal fun startBackup(context: Context, uri: Uri) {
        val request = activeRequest ?: return
        if (backupJob?.isActive == true) return
        val isImport = request == BackupRequest.Import
        discardReviewedImport()
        launchBackup {
            try {
                if (isImport) {
                    _backupState.value = BackupDialogPresentation.importAnalysis(context)
                    currentCoroutineContext().ensureActive()
                    val plan = repository.prepareScenarioImport(uri).releaseIfCancelled {
                        repository.releasePreparedImport(it)
                    }
                    if (plan.requiresReview) {
                        preparedImport = plan
                        _backupState.value = BackupDialogPresentation.importReview(context, plan, partial = false)
                    } else {
                        restorePreparedImport(context, plan, allowPartial = false)
                    }
                } else if (request is BackupRequest.Export) {
                    val prepared = preparedKlickrExport
                    check(!klickrCompatibleExport || prepared != null) { "Klick'r export requires a reviewed plan" }
                    preparedKlickrExport = null
                    try {
                        val screenSize = displayConfigManager.readCurrentDisplaySize()
                        val backupFlow = if (prepared != null) {
                            repository.createPreparedScenarioBackup(uri, prepared, screenSize)
                        } else {
                            repository.createNativeScenarioBackup(
                                uri, request.dumbScenarioIds, request.smartScenarioIds, screenSize,
                            )
                        }
                        backupFlow.collect { backup ->
                            _backupState.value = BackupDialogPresentation.progress(
                                context, backup, isImport = false, klickrCompatibleExport = prepared != null,
                            )
                        }
                    } finally {
                        prepared?.let(repository::releasePreparedExport)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportBackupError(context, isImport, error)
            }
        }
    }

    fun reviewPartialImport(context: Context) {
        val plan = preparedImport ?: return
        if (_backupState.value?.confirmation != BackupConfirmation.REVIEW_PARTIAL_IMPORT || plan.recoverableCount == 0) return
        _backupState.value = BackupDialogPresentation.importReview(context, plan, partial = true)
    }

    fun confirmPartialImport(context: Context) {
        val plan = preparedImport ?: return
        if (_backupState.value?.confirmation != BackupConfirmation.RESTORE_PARTIAL_IMPORT || backupJob?.isActive == true) return
        launchBackup {
            preparedImport = null
            restorePreparedImport(context, plan, allowPartial = true)
        }
    }

    private suspend fun restorePreparedImport(context: Context, plan: BackupImportPlan, allowPartial: Boolean) {
        try {
            if (allowPartial) _backupState.value = BackupDialogPresentation.loading(context, Backup.Loading(), true)
            currentCoroutineContext().ensureActive()
            repository.restorePreparedScenarioBackup(plan, displayConfigManager.readCurrentDisplaySize(), allowPartial).collect { backup ->
                _backupState.value = BackupDialogPresentation.progress(
                    context, backup, isImport = true, partialPlan = plan.takeIf { allowPartial },
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportBackupError(context, isImport = true, error)
        } finally {
            repository.releasePreparedImport(plan)
        }
    }

    private fun launchBackup(operation: suspend () -> Unit) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { operation() }
        // State observers can close or replace the request as soon as progress is published.
        backupJob = job
        job.start()
    }

    private suspend fun <T> T.releaseIfCancelled(release: (T) -> Unit): T {
        try {
            currentCoroutineContext().ensureActive()
            return this
        } catch (cancelled: CancellationException) {
            release(this)
            throw cancelled
        }
    }

    private suspend fun reportBackupError(context: Context, isImport: Boolean, error: Exception) {
        currentCoroutineContext().ensureActive()
        Log.e(TAG, "Backup operation failed", error)
        _backupState.value = BackupDialogPresentation.error(context, isImport, error is MalformedBackupArchiveException)
    }

    private fun discardReviewedImport() {
        preparedImport?.let(repository::releasePreparedImport)
        preparedImport = null
    }

    private fun discardReviewedExport() {
        preparedKlickrExport?.let(repository::releasePreparedExport)
        preparedKlickrExport = null
    }

    override fun onCleared() {
        reset()
        super.onCleared()
    }
}

/** Zip mime type. */
private const val MIME_TYPE_ZIP = "application/zip"
private const val TAG = "BackupViewModel"
