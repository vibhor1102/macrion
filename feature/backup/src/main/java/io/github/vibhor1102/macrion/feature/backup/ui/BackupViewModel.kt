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
import io.github.vibhor1102.macrion.feature.backup.R
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.domain.Backup
import io.github.vibhor1102.macrion.feature.backup.domain.BackupRepository
import io.github.vibhor1102.macrion.feature.backup.domain.PreparedBackupExport
import dagger.hilt.android.lifecycle.HiltViewModel

import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssue
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssueKind
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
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

    private var isImportMode: Boolean = false
    private var klickrCompatibleExport: Boolean = false
    private var preparedKlickrExport: PreparedBackupExport? = null
    private var preparedImport: BackupImportPlan? = null
    private var backupJob: Job? = null

    /** The state of the backup. Null if not started yet. */
    private val _backupState = MutableStateFlow<BackupDialogUiState?>(null)
    /** The current UI state of the backup. Null if not started yet. */
    val backupState: StateFlow<BackupDialogUiState?> = _backupState

    /**
     * Setup this view model by specifying if we want to import or export.
     * @param isImport true for import, false for export.
     */
    fun initialize(context: Context, isImport: Boolean) {
        if (_backupState.value != null) return

        isImportMode = isImport
        _backupState.value = getInitialState(context, isImport)
    }

    fun reset() {
        backupJob?.cancel()
        backupJob = null
        discardReviewedImport()
        _backupState.value = null
        discardReviewedExport()
        klickrCompatibleExport = false
    }

    fun setKlickrCompatibleExport(context: Context, enabled: Boolean) {
        if (isImportMode || backupJob?.isActive == true) return
        klickrCompatibleExport = enabled
        discardReviewedExport()
        _backupState.value = getInitialState(context, isImport = false)
    }

    fun prepareKlickrCompatibleExport(
        context: Context,
        dumbScenarios: List<Long>,
        smartScenarios: List<Long>,
    ) {
        if (isImportMode || !klickrCompatibleExport) return

        if (backupJob?.isActive == true) return
        discardReviewedExport()
        _backupState.value = getCompatibilityAnalysisState(context)
        backupJob = viewModelScope.launch {
            try {
                val plan = repository.prepareScenarioBackup(dumbScenarios, smartScenarios, klickrCompatible = true)
                preparedKlickrExport = plan
                _backupState.value = getCompatibilityReviewState(context, plan.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                discardReviewedExport()
                reportBackupError(context, isImport = false, error)
            }
        }
    }

    /** @return the intent for selecting the file for the new exported backup. */
    fun createBackupFileCreationIntent() =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = MIME_TYPE_ZIP
            putExtra(
                Intent.EXTRA_TITLE,
                if (klickrCompatibleExport) "Klickr-Compatible-Backup.zip" else "Macrion-Backup.macrion.zip",
            )
        }

    /** @return the intent for selecting the file containing the imported backup. */
    fun createBackupRestorationFileSelectionIntent() =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = MIME_TYPE_ZIP
        }

    /**
     * Start the backup.
     *
     * @param uri the uri of the file provided by [createBackupFileCreationIntent] or
     * [createBackupRestorationFileSelectionIntent] intent data result.
     * @param isImport true for an import, false for an export.
     * @param smartScenarios the list of scenario to be exported. Ignored for an import.
     */
    fun startBackup(
        context: Context,
        uri: Uri,
        isImport: Boolean,
        dumbScenarios: List<Long> = emptyList(),
        smartScenarios: List<Long> = emptyList(),
    ) {
        if (backupJob?.isActive == true) return
        discardReviewedImport()
        backupJob = viewModelScope.launch {
            try {
                if (isImport) {
                    _backupState.value = getImportAnalysisState(context)
                    val plan = repository.prepareScenarioImport(uri)
                    if (plan.requiresReview) {
                        preparedImport = plan
                        _backupState.value = getImportReviewState(context, plan, partial = false)
                    } else {
                        restorePreparedImport(context, plan, allowPartial = false)
                    }
                } else {
                    val prepared = preparedKlickrExport
                    preparedKlickrExport = null
                    try {
                        val screenSize = displayConfigManager.displayConfig.sizePx
                        val backupFlow = if (prepared != null) {
                            repository.createPreparedScenarioBackup(uri, prepared, screenSize)
                        } else {
                            repository.createNativeScenarioBackup(uri, dumbScenarios, smartScenarios, screenSize)
                        }
                        backupFlow.collect { backup -> updateBackupState(context, backup, false) }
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
        _backupState.value = getImportReviewState(context, plan, partial = true)
    }

    fun confirmPartialImport(context: Context) {
        val plan = preparedImport ?: return
        if (_backupState.value?.confirmation != BackupConfirmation.RESTORE_PARTIAL_IMPORT || backupJob?.isActive == true) return
        _backupState.value = getLoadingState(context, Backup.Loading(), true)
        backupJob = viewModelScope.launch {
            preparedImport = null
            restorePreparedImport(context, plan, allowPartial = true)
        }
    }

    private suspend fun restorePreparedImport(context: Context, plan: BackupImportPlan, allowPartial: Boolean) {
        try {
            repository.restorePreparedScenarioBackup(plan, displayConfigManager.displayConfig.sizePx, allowPartial).collect { backup ->
                updateBackupState(context, backup, true)
                if (backup is Backup.Completed && allowPartial) {
                    _backupState.value = _backupState.value?.copy(
                        textStatusText = _backupState.value?.textStatusText.orEmpty() + "\n\n" +
                            context.getString(R.string.message_backup_partial_completed) + "\n\n" +
                            context.getString(R.string.message_backup_import_recovery_counts, plan.recoverableCount, plan.excludedCount) +
                            "\n\n" + importDetails(context, plan.issues),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reportBackupError(context, isImport = true, error)
        } finally {
            plan.close()
        }
    }

    private suspend fun reportBackupError(context: Context, isImport: Boolean, error: Exception) {
        currentCoroutineContext().ensureActive()
        Log.e(TAG, "Backup operation failed", error)
        _backupState.value = getErrorState(context, isImport, error is MalformedBackupArchiveException)
    }

    private fun getImportAnalysisState(context: Context) = getLoadingState(context, Backup.Loading(), true).copy(
        textStatusText = context.getString(R.string.message_backup_import_analysis),
        cancelEnabled = true,
    )

    private fun getImportReviewState(context: Context, plan: BackupImportPlan, partial: Boolean) = BackupDialogUiState(
        iconStatus = R.drawable.ic_warning,
        confirmation = when {
            plan.recoverableCount == 0 -> null
            partial -> BackupConfirmation.RESTORE_PARTIAL_IMPORT
            else -> BackupConfirmation.REVIEW_PARTIAL_IMPORT
        },
        confirmButtonText = context.getString(if (partial) R.string.button_backup_import_compatible else R.string.button_backup_try_partial),
        textStatusText = context.getString(when {
            partial -> R.string.message_backup_partial_review
            plan.recoverableCount == 0 -> R.string.message_backup_import_unsupported_schema
            else -> R.string.message_backup_import_incompatible
        }) +
            "\n\n" + context.getString(R.string.message_backup_import_recovery_counts, plan.recoverableCount, plan.excludedCount) +
            "\n\n" + importDetails(context, plan.issues, limit = if (partial) 100 else 5),
    )

    private fun importDetails(context: Context, issues: List<ImportIssue>, limit: Int = 100): String = issues.take(limit).joinToString("\n") { issue ->
        val label = context.getString(when (issue.kind) {
            ImportIssueKind.VERSION -> R.string.backup_issue_version
            ImportIssueKind.FIELD -> R.string.backup_issue_field
            ImportIssueKind.ACTION -> R.string.backup_issue_action
            ImportIssueKind.EVENT -> R.string.backup_issue_event
            ImportIssueKind.SCENARIO -> R.string.backup_issue_scenario
            ImportIssueKind.REFERENCE -> R.string.backup_issue_reference
        })
        val detail = when (issue.detail) {
            "persistent hold" -> context.getString(R.string.backup_feature_hold)
            "timed movement sequence" -> context.getString(R.string.backup_feature_timing)
            "dynamic gesture coordinates", "dynamic offset" -> context.getString(R.string.backup_feature_coordinates)
            else -> issue.detail
        }
        "• " + listOf(issue.scenario, issue.item, label, detail).filter { it.isNotBlank() }.joinToString(" — ")
    } + if (issues.size > limit) "\n" + context.getString(R.string.message_backup_more_issues, issues.size - limit) else ""

    private fun discardReviewedImport() {
        preparedImport?.close()
        preparedImport = null
    }

    private fun discardReviewedExport() {
        preparedKlickrExport?.let(repository::releasePreparedExport)
        preparedKlickrExport = null
    }

    override fun onCleared() {
        backupJob?.cancel()
        discardReviewedImport()
        discardReviewedExport()
        super.onCleared()
    }

    /**
     * Update the backup with the last results.
     * @param backup the last backup results.
     * @param isImport true for an import, false for an export.
     */
    private fun updateBackupState(context: Context, backup: Backup?, isImport: Boolean) {
        _backupState.value = when (backup) {
            is Backup.Loading -> getLoadingState(context, backup, isImport)
            Backup.Verification -> getVerificationState(context)
            is Backup.Error -> getErrorState(context, isImport, backup.malformedArchive)
            is Backup.Completed -> getCompletedState(context, backup, isImport)
            null -> getInitialState(context, isImport)
        }
    }

    /**
     * Get the initial UI state.
     * @param isImport true for an import, false for an export.
     * @return the initial state.
     */
    private fun getInitialState(context: Context, isImport: Boolean) = BackupDialogUiState(
        showKlickrOption = !isImport,
        warnOnExportLoss = !isImport && klickrCompatibleExport,
        klickrCompatibleChecked = klickrCompatibleExport,
        requiresCompatibilityPreparation = !isImport && klickrCompatibleExport,
        fileSelectionText = if (isImport) context.getString(R.string.item_title_backup_import_select_file)
                            else context.getString(R.string.item_title_backup_create_select_file),
        iconStatus = if (isImport) R.drawable.img_load else R.drawable.img_save,
    )

    private fun getCompatibilityAnalysisState(context: Context) = BackupDialogUiState(
        isLoading = true,
        warnOnExportLoss = true,
        klickrCompatibleChecked = true,
        textStatusText = context.getString(R.string.message_backup_klickr_compatibility_analysis),
    )

    private fun getCompatibilityReviewState(
        context: Context,
        plan: BackupExportPlan,
    ) = BackupDialogUiState(
        warnOnExportLoss = true,
        klickrCompatibleChecked = true,
        iconStatus = R.drawable.ic_warning,
        confirmation = BackupConfirmation.SELECT_EXPORT_DESTINATION.takeIf {
            plan.dumbScenarios.isNotEmpty() || plan.smartScenarios.isNotEmpty()
        },
        textStatusText = if (plan.omittedComponentCount == 0 && plan.excludedScenarioCount == 0) {
            context.getString(
                R.string.message_backup_klickr_compatibility_review_without_loss,
                plan.profile?.displayName.orEmpty(),
            )
        } else {
            context.getString(
                R.string.message_backup_klickr_compatibility_review,
                plan.profile?.displayName.orEmpty(),
                plan.omittedComponentCount,
                plan.excludedScenarioCount,
            ) + if (plan.omittedCurvedSwipeCount > 0) "\n\n" + context.getString(
                R.string.message_backup_klickr_curved_swipes_excluded,
                plan.omittedCurvedSwipeCount,
            ) else ""
        } + if (plan.losses.isNotEmpty()) "\n\n" + plan.losses.take(100).joinToString("\n") { loss ->
            "• " + listOf(loss.scenarioName, loss.componentNames.joinToString(", "), loss.componentCount.toString())
                .filter { it.isNotBlank() }.joinToString(" — ")
        } else "",
    )

    /**
     * Get the loading backup UI state.
     * @param backup the last backup results.
     * @param isImport true for an import, false for an export.
     * @return the loading state.
     */
    private fun getLoadingState(context: Context, backup: Backup.Loading, isImport: Boolean) = BackupDialogUiState(
        isLoading = true,
        warnOnExportLoss = !isImport && klickrCompatibleExport,
        klickrCompatibleChecked = klickrCompatibleExport,
        cancelEnabled = false,
        textStatusText = if (isImport) context.getString(R.string.message_backup_import_progress, backup.progress ?: 0)
                         else context.getString(R.string.message_backup_create_progress, backup.progress ?: 0, backup.maxProgress ?: 0),
    )

    /** @return Get the verification backup UI state. */
    private fun getVerificationState(context: Context) = BackupDialogUiState(
        isLoading = true,
        cancelEnabled = false,
        textStatusText = context.getString(R.string.message_backup_import_verification)
    )

    /**
     * Get the error UI state.
     * @param isImport true for an import, false for an export.
     * @return the error state.
     */
    private fun getErrorState(
        context: Context,
        isImport: Boolean,
        malformedArchive: Boolean,
    ) = BackupDialogUiState(
        textStatusText = if (isImport && malformedArchive) context.getString(R.string.message_backup_import_malformed)
                         else if (isImport) context.getString(R.string.message_backup_import_error)
                         else context.getString(R.string.message_backup_create_error),
        iconStatus = R.drawable.img_error,
    )

    /**
     * Get the completed backup UI state.
     * @param backup the last backup results.
     * @param isImport true for an import, false for an export.
     * @return the completed state.
     */
    private fun getCompletedState(context: Context, backup: Backup.Completed, isImport: Boolean): BackupDialogUiState {
        var iconStatus = R.drawable.img_success
        val textStatus = when {
            !isImport && backup.klickrCompatibleExport ->
                if (backup.omittedComponentCount == 0) {
                    context.getString(R.string.message_backup_create_klickr_compatible_completed_without_loss)
                } else {
                    context.getString(
                        R.string.message_backup_create_klickr_compatible_completed,
                        backup.omittedComponentCount,
                    )
                }
            !isImport -> context.getString(R.string.message_backup_create_completed)
            backup.failureCount == 0 ->
                context.resources.getQuantityString(
                    R.plurals.message_backup_import_completed,
                    backup.successCount,
                    backup.successCount,
                )
            else -> {
                iconStatus = R.drawable.ic_warning
                context.getString(
                    R.string.message_backup_import_completed_with_error,
                    context.resources.getQuantityString(
                        R.plurals.message_backup_import_scenarios,
                        backup.successCount,
                        backup.successCount,
                    ),
                    context.resources.getQuantityString(
                        R.plurals.message_backup_import_errors,
                        backup.failureCount,
                        backup.failureCount,
                    ),
                )
            }
        }

        if (backup.compatWarning) iconStatus = R.drawable.ic_warning

        return BackupDialogUiState(
            iconStatus = iconStatus,
            textStatusText = textStatus,
            warnOnScreenSize = backup.compatWarning,
            warnOnExportLoss = backup.klickrCompatibleExport,
            klickrCompatibleChecked = backup.klickrCompatibleExport,
            confirmation = BackupConfirmation.CLOSE,
            cancelEnabled = false,
        )
    }
}

/** Zip mime type. */
private const val MIME_TYPE_ZIP = "application/zip"
private const val TAG = "BackupViewModel"
