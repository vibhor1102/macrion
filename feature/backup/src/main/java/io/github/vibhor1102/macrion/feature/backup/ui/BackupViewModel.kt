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

    private class RequestSession(val request: BackupRequest) {
        var klickrCompatibleExport = false
        var reviewedExport: PreparedBackupExport? = null
        var reviewedImport: BackupImportPlan? = null
        var operation: Job? = null

        val isBusy: Boolean get() = operation?.isActive == true

        fun takeReviewedExport(): PreparedBackupExport? = reviewedExport.also { reviewedExport = null }
        fun takeReviewedImport(): BackupImportPlan? = reviewedImport.also { reviewedImport = null }
    }

    private var requestSession: RequestSession? = null
    val activeRequest: BackupRequest?
        get() = requestSession?.request
    private var documentSelection: RequestSession? = null

    /** The state of the backup. Null if not started yet. */
    private val _backupState = MutableStateFlow<BackupDialogUiState?>(null)
    /** The current UI state of the backup. Null if not started yet. */
    val backupState: StateFlow<BackupDialogUiState?> = _backupState

    fun openRequest(context: Context, request: BackupRequest) {
        if (activeRequest != null) return
        val session = RequestSession(request)
        requestSession = session
        publish(session, BackupDialogPresentation.initial(
            context, isImport = request == BackupRequest.Import, klickrCompatibleExport = false,
        ))
    }

    fun reset() {
        val session = requestSession
        requestSession = null
        session?.operation?.cancel()
        session?.takeReviewedImport()?.let(repository::releasePreparedImport)
        session?.takeReviewedExport()?.let(repository::releasePreparedExport)
        if (requestSession == null) _backupState.value = null
    }

    fun setKlickrCompatibleExport(context: Context, enabled: Boolean) {
        val session = requestSession ?: return
        if (session.request !is BackupRequest.Export || documentSelection != null || session.isBusy) return
        session.klickrCompatibleExport = enabled
        session.takeReviewedExport()?.let(repository::releasePreparedExport)
        publish(session, BackupDialogPresentation.initial(
            context, isImport = false, klickrCompatibleExport = enabled,
        ))
    }

    fun prepareKlickrCompatibleExport(context: Context) {
        val session = requestSession ?: return
        val request = session.request as? BackupRequest.Export ?: return
        if (!session.klickrCompatibleExport || documentSelection != null || session.isBusy) return
        session.takeReviewedExport()?.let(repository::releasePreparedExport)
        launchBackup(session) {
            try {
                publish(session, BackupDialogPresentation.compatibilityAnalysis(context))
                currentCoroutineContext().ensureActive()
                val plan = repository.prepareScenarioBackup(
                    request.dumbScenarioIds, request.smartScenarioIds, klickrCompatible = true,
                ).releaseIfCancelled(repository::releasePreparedExport)
                session.reviewedExport = plan
                publish(session, BackupDialogPresentation.compatibilityReview(context, plan.value))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                session.takeReviewedExport()?.let(repository::releasePreparedExport)
                reportBackupError(session, context, isImport = false, error)
            }
        }
    }

    /** One document picker can own this request at a time, including across activity recreation. */
    internal fun beginDocumentSelection(): Intent? {
        val session = requestSession ?: return null
        val request = session.request
        if (documentSelection != null || session.isBusy) return null
        if (request is BackupRequest.Export && session.klickrCompatibleExport && session.reviewedExport == null) return null

        documentSelection = session
        return Intent(
            if (request == BackupRequest.Import) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT,
        ).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = MIME_TYPE_ZIP
            if (request is BackupRequest.Export) {
                putExtra(
                    Intent.EXTRA_TITLE,
                    exportFileName(session.klickrCompatibleExport),
                )
            }
        }
    }

    internal fun completeDocumentSelection(context: Context, uri: Uri?) {
        val session = documentSelection ?: return
        documentSelection = null
        if (uri != null && session === requestSession) startBackup(context, uri)
    }

    internal fun onExportPickerUnavailable(context: Context) {
        val session = documentSelection ?: return
        documentSelection = null
        if (session !== requestSession || session.request !is BackupRequest.Export) return
        val state = if (repository.isDownloadsExportSupported()) {
            BackupDialogPresentation.exportPickerUnavailableDownloadsFallback(
                context,
                fileName = exportFileName(session.klickrCompatibleExport),
                klickrCompatibleExport = session.klickrCompatibleExport,
            )
        } else {
            BackupDialogPresentation.exportPickerUnavailableError(context)
        }
        publish(session, state)
    }

    internal fun startDownloadsExport(context: Context) {
        val session = requestSession ?: return
        val request = session.request as? BackupRequest.Export ?: return
        if (_backupState.value?.confirmation != BackupConfirmation.SAVE_TO_DOWNLOADS || session.isBusy) return
        val fileName = exportFileName(session.klickrCompatibleExport)
        launchBackup(session) {
            try {
                exportToDownloads(session, request, context, fileName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportBackupError(session, context, isImport = false, error)
            }
        }
    }

    /** Start the backup associated with the open dialog using the selected document. */
    internal fun startBackup(context: Context, uri: Uri) {
        val session = requestSession ?: return
        if (session.isBusy) return
        session.takeReviewedImport()?.let(repository::releasePreparedImport)
        launchBackup(session) {
            try {
                when (val request = session.request) {
                    BackupRequest.Import -> analyzeImport(session, context, uri)
                    is BackupRequest.Export -> export(session, request, context, uri)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportBackupError(session, context, session.request == BackupRequest.Import, error)
            }
        }
    }

    private suspend fun analyzeImport(session: RequestSession, context: Context, uri: Uri) {
        publish(session, BackupDialogPresentation.importAnalysis(context))
        currentCoroutineContext().ensureActive()
        val plan = repository.prepareScenarioImport(uri).releaseIfCancelled { repository.releasePreparedImport(it) }
        if (plan.requiresReview) {
            session.reviewedImport = plan
            publish(session, BackupDialogPresentation.importReview(context, plan, partial = false))
        } else {
            restorePreparedImport(session, context, plan, allowPartial = false)
        }
    }

    private suspend fun export(session: RequestSession, request: BackupRequest.Export, context: Context, uri: Uri) {
        val prepared = session.takeReviewedExport()
        try {
            check(!session.klickrCompatibleExport || prepared != null) { "Klick'r export requires a reviewed plan" }
            val screenSize = displayConfigManager.readCurrentDisplaySize()
            val backupFlow = if (prepared != null) {
                repository.createPreparedScenarioBackup(uri, prepared, screenSize)
            } else {
                repository.createNativeScenarioBackup(uri, request.dumbScenarioIds, request.smartScenarioIds, screenSize)
            }
            backupFlow.collect { backup ->
                publish(session, BackupDialogPresentation.progress(
                    context, backup, isImport = false, klickrCompatibleExport = prepared != null,
                ))
            }
        } finally {
            prepared?.let(repository::releasePreparedExport)
        }
    }

    private suspend fun exportToDownloads(
        session: RequestSession,
        request: BackupRequest.Export,
        context: Context,
        fileName: String,
    ) {
        val prepared = session.takeReviewedExport()
        try {
            check(!session.klickrCompatibleExport || prepared != null) { "Klick'r export requires a reviewed plan" }
            val screenSize = displayConfigManager.readCurrentDisplaySize()
            val backupFlow = if (prepared != null) {
                repository.createPreparedScenarioBackupToDownloads(fileName, prepared, screenSize)
            } else {
                repository.createNativeScenarioBackupToDownloads(
                    fileName, request.dumbScenarioIds, request.smartScenarioIds, screenSize,
                )
            }
            backupFlow.collect { backup ->
                publish(session, BackupDialogPresentation.progress(
                    context, backup, isImport = false, klickrCompatibleExport = prepared != null,
                ))
            }
        } finally {
            prepared?.let(repository::releasePreparedExport)
        }
    }

    private fun exportFileName(klickrCompatible: Boolean): String =
        if (klickrCompatible) EXPORT_FILE_NAME_KLICKR else EXPORT_FILE_NAME_NATIVE

    fun reviewPartialImport(context: Context) {
        val session = requestSession ?: return
        val plan = session.reviewedImport ?: return
        if (_backupState.value?.confirmation != BackupConfirmation.REVIEW_PARTIAL_IMPORT || plan.recoverableCount == 0) return
        publish(session, BackupDialogPresentation.importReview(context, plan, partial = true))
    }

    fun confirmPartialImport(context: Context) {
        val session = requestSession ?: return
        if (_backupState.value?.confirmation != BackupConfirmation.RESTORE_PARTIAL_IMPORT || session.isBusy) return
        launchBackup(session) {
            val plan = session.takeReviewedImport() ?: return@launchBackup
            restorePreparedImport(session, context, plan, allowPartial = true)
        }
    }

    private suspend fun restorePreparedImport(
        session: RequestSession,
        context: Context,
        plan: BackupImportPlan,
        allowPartial: Boolean,
    ) {
        try {
            if (allowPartial) publish(session, BackupDialogPresentation.loading(context, Backup.Loading(), true))
            currentCoroutineContext().ensureActive()
            repository.restorePreparedScenarioBackup(plan, displayConfigManager.readCurrentDisplaySize(), allowPartial).collect { backup ->
                publish(session, BackupDialogPresentation.progress(
                    context, backup, isImport = true, partialPlan = plan.takeIf { allowPartial },
                ))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportBackupError(session, context, isImport = true, error)
        } finally {
            repository.releasePreparedImport(plan)
        }
    }

    private fun launchBackup(session: RequestSession, operation: suspend () -> Unit) {
        if (requestSession !== session || session.isBusy) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) { operation() }
        // State observers can close or replace the request as soon as progress is published.
        session.operation = job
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

    private suspend fun reportBackupError(session: RequestSession, context: Context, isImport: Boolean, error: Exception) {
        currentCoroutineContext().ensureActive()
        Log.e(TAG, "Backup operation failed", error)
        publish(session, BackupDialogPresentation.error(context, isImport, error is MalformedBackupArchiveException))
    }

    private fun publish(session: RequestSession, state: BackupDialogUiState) {
        if (requestSession === session) _backupState.value = state
    }

    override fun onCleared() {
        reset()
        super.onCleared()
    }
}

/** Zip mime type. */
private const val MIME_TYPE_ZIP = "application/zip"
private const val EXPORT_FILE_NAME_NATIVE = "Macrion-Backup.macrion.zip"
private const val EXPORT_FILE_NAME_KLICKR = "Klickr-Compatible-Backup.zip"
private const val TAG = "BackupViewModel"
