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
import io.github.vibhor1102.macrion.feature.backup.R
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssue
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssueKind
import io.github.vibhor1102.macrion.feature.backup.domain.Backup
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Maps backup progress and review plans to the text and controls shown by the dialog. */
internal object BackupDialogPresentation {
    fun progress(
        context: Context,
        backup: Backup,
        isImport: Boolean,
        klickrCompatibleExport: Boolean = false,
        partialPlan: BackupImportPlan? = null,
    ): BackupDialogUiState = when (backup) {
        is Backup.Loading -> loading(context, backup, isImport, klickrCompatibleExport)
        Backup.Verification -> verification(context)
        is Backup.Error -> error(context, isImport, backup.malformedArchive)
        is Backup.Completed -> completed(context, backup, isImport).let { state ->
            if (partialPlan == null) state else state.copy(
                textStatusText = state.textStatusText.orEmpty() + "\n\n" +
                    context.getString(R.string.message_backup_partial_completed) + "\n\n" +
                    context.getString(
                        R.string.message_backup_import_recovery_counts,
                        partialPlan.recoverableCount,
                        partialPlan.excludedCount,
                    ) + "\n\n" + importDetails(context, partialPlan.issues),
            )
        }
    }

    fun importAnalysis(context: Context) = loading(context, Backup.Loading(), true).copy(
        textStatusText = context.getString(R.string.message_backup_import_analysis),
        cancelEnabled = true,
    )

    fun importReview(context: Context, plan: BackupImportPlan, partial: Boolean) = BackupDialogUiState(
        iconStatus = UiR.drawable.ic_warning,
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

    /**
     * Get the initial UI state.
     * @param isImport true for an import, false for an export.
     * @return the initial state.
     */
    fun initial(
        context: Context,
        isImport: Boolean,
        klickrCompatibleExport: Boolean,
    ) = BackupDialogUiState(
        showKlickrOption = !isImport,
        warnOnExportLoss = !isImport && klickrCompatibleExport,
        klickrCompatibleChecked = klickrCompatibleExport,
        requiresCompatibilityPreparation = !isImport && klickrCompatibleExport,
        fileSelectionText = if (isImport) context.getString(R.string.item_title_backup_import_select_file)
                            else context.getString(R.string.item_title_backup_create_select_file),
        iconStatus = if (isImport) R.drawable.img_load else R.drawable.img_save,
    )

    fun compatibilityAnalysis(context: Context) = BackupDialogUiState(
        isLoading = true,
        warnOnExportLoss = true,
        klickrCompatibleChecked = true,
        textStatusText = context.getString(R.string.message_backup_klickr_compatibility_analysis),
    )

    fun compatibilityReview(
        context: Context,
        plan: BackupExportPlan,
    ) = BackupDialogUiState(
        warnOnExportLoss = true,
        klickrCompatibleChecked = true,
        iconStatus = UiR.drawable.ic_warning,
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

    fun exportPickerUnavailableDownloadsFallback(
        context: Context,
        klickrCompatibleExport: Boolean,
    ) = BackupDialogUiState(
        iconStatus = UiR.drawable.ic_warning,
        warnOnExportLoss = klickrCompatibleExport,
        klickrCompatibleChecked = klickrCompatibleExport,
        textStatusText = context.getString(R.string.message_backup_export_no_picker_downloads),
        confirmation = BackupConfirmation.SAVE_TO_DOWNLOADS,
        confirmButtonText = context.getString(R.string.button_backup_save_to_downloads),
        cancelEnabled = true,
    )

    fun exportPickerUnavailableError(context: Context) = BackupDialogUiState(
        iconStatus = R.drawable.img_error,
        textStatusText = context.getString(R.string.message_backup_export_no_picker_unsupported),
        confirmation = BackupConfirmation.CLOSE,
        cancelEnabled = false,
    )

    /**
     * Get the loading backup UI state.
     * @param backup the last backup results.
     * @param isImport true for an import, false for an export.
     * @return the loading state.
     */
    fun loading(
        context: Context,
        backup: Backup.Loading,
        isImport: Boolean,
        klickrCompatibleExport: Boolean = false,
    ) = BackupDialogUiState(
        isLoading = true,
        warnOnExportLoss = !isImport && klickrCompatibleExport,
        klickrCompatibleChecked = klickrCompatibleExport,
        cancelEnabled = false,
        textStatusText = if (isImport) context.getString(R.string.message_backup_import_progress, backup.progress ?: 0)
                         else context.getString(R.string.message_backup_create_progress, backup.progress ?: 0, backup.maxProgress ?: 0),
    )

    /** @return Get the verification backup UI state. */
    private fun verification(context: Context) = BackupDialogUiState(
        isLoading = true,
        cancelEnabled = false,
        textStatusText = context.getString(R.string.message_backup_import_verification)
    )

    /**
     * Get the error UI state.
     * @param isImport true for an import, false for an export.
     * @return the error state.
     */
    fun error(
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
    private fun completed(context: Context, backup: Backup.Completed, isImport: Boolean): BackupDialogUiState {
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
                iconStatus = UiR.drawable.ic_warning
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

        if (backup.compatWarning) iconStatus = UiR.drawable.ic_warning
        val finalText = if (backup.savedToDownloadsFileName != null) {
            textStatus + "\n\n" + context.getString(
                R.string.message_backup_create_saved_to_downloads,
                backup.savedToDownloadsFileName,
            )
        } else {
            textStatus
        }

        return BackupDialogUiState(
            iconStatus = iconStatus,
            textStatusText = finalText,
            warnOnScreenSize = backup.compatWarning,
            warnOnExportLoss = backup.klickrCompatibleExport,
            klickrCompatibleChecked = backup.klickrCompatibleExport,
            confirmation = BackupConfirmation.CLOSE,
            cancelEnabled = false,
        )
    }
}
