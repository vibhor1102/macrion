/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.scenarios.list

import android.content.Intent
import androidx.activity.ComponentActivity

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.common.navigation.TutorialNavigator
import io.github.vibhor1102.macrion.core.common.navigation.getTutorialNavigator
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.common.quality.ui.AccessibilityTroubleshootingDialog
import io.github.vibhor1102.macrion.core.common.quality.ui.BackgroundLaunchTroubleshootingDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.crash.CrashReportFlow
import io.github.vibhor1102.macrion.feature.backup.ui.BackupDialog
import io.github.vibhor1102.macrion.feature.backup.ui.BackupRequest
import io.github.vibhor1102.macrion.feature.backup.ui.BackupViewModel
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationSheet
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationViewModel
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyDialog
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyViewModel
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationDialog
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationViewModel
import io.github.vibhor1102.macrion.settings.SettingsActivity

import kotlinx.coroutines.launch

private sealed interface ActiveScenarioDialog {
    data object Create : ActiveScenarioDialog
    data class Copy(val item: ScenarioListUiState.Item.ScenarioItem.Valid) : ActiveScenarioDialog
    data class Delete(val item: ScenarioListUiState.Item.ScenarioItem) : ActiveScenarioDialog
    data object ImportExport : ActiveScenarioDialog
    data object Backup : ActiveScenarioDialog
    data object ConditionsMigration : ActiveScenarioDialog
    data class CrashReport(val reportId: String) : ActiveScenarioDialog
    data object BackgroundLaunchHelp : ActiveScenarioDialog
    data class AccessibilityTroubleshooting(val onDismissed: () -> Unit) : ActiveScenarioDialog
}

/**
 * Activity-owned host for the Compose scenario list and its dialog/navigation callbacks.
 * Accepts the shared activity base because obfuscated builds generate a separate entry point class.
 */
class ScenarioListHost(
    private val activity: ComponentActivity,
    private val scenarioListViewModel: ScenarioListViewModel,
    private val scenarioCreationViewModel: ScenarioCreationViewModel,
    private val scenarioCopyViewModel: ScenarioCopyViewModel,
    private val backupViewModel: BackupViewModel,
    private val conditionsMigrationViewModel: ConditionsMigrationViewModel,
    private val permissionsController: PermissionsController,
    private val onLaunchScenario: (ScenarioListUiState.Item.ScenarioItem) -> Unit,
    private val onDialogDismissed: () -> Unit = {},
) {

    private val tutorialNavigator: TutorialNavigator by lazy {
        activity.getTutorialNavigator()
    }

    private var activeDialog by mutableStateOf<ActiveScenarioDialog?>(
        ActiveScenarioDialog.Backup.takeIf { backupViewModel.activeRequest != null },
    )
    private var needsConditionMigration = false

    fun isShowingBackupDialog(): Boolean = activeDialog == ActiveScenarioDialog.Backup

    fun hasActiveDialog(): Boolean = activeDialog != null

    fun isShowingBackgroundLaunchHelp(): Boolean = activeDialog == ActiveScenarioDialog.BackgroundLaunchHelp

    fun showCrashReportDialog(reportId: String) {
        activeDialog = ActiveScenarioDialog.CrashReport(reportId)
    }

    fun showLocalePluginBackgroundLaunchHelp() {
        activeDialog = ActiveScenarioDialog.BackgroundLaunchHelp
    }

    fun showAccessibilityTroubleshootingDialog(onDismissed: () -> Unit) {
        activeDialog = ActiveScenarioDialog.AccessibilityTroubleshooting(onDismissed)
    }

    private fun dismissActiveDialog() {
        val migrationWasDeferred = isShowingBackupDialog() || activeDialog is ActiveScenarioDialog.AccessibilityTroubleshooting
        activeDialog = null
        if (migrationWasDeferred && needsConditionMigration) onConditionMigrationRequired(true)
        onDialogDismissed()
    }

    @Composable
    fun Content() {
        val uiState by scenarioListViewModel.uiState.collectAsStateWithLifecycle()
        val searchQuery by scenarioListViewModel.searchQuery.collectAsStateWithLifecycle()

        MacrionTheme {
            ComposeScenarioList(
                uiState = uiState,
                searchQuery = searchQuery.orEmpty(),
                bitmapProvider = scenarioListViewModel::loadConditionBitmap,
                onSearchQueryChanged = scenarioListViewModel::updateSearchQuery,
                onSearchRequested = {
                    scenarioListViewModel.setUiState(ScenarioListUiState.Type.SEARCH)
                    scenarioListViewModel.updateSearchQuery("")
                },
                onCancel = {
                    scenarioListViewModel.updateSearchQuery(null)
                    scenarioListViewModel.setUiState(ScenarioListUiState.Type.SELECTION)
                },
                onSelectAll = scenarioListViewModel::toggleAllScenarioSelectionForBackup,
                onImportExport = ::onImportExportClicked,
                onTutorials = { tutorialNavigator.startTutorialActivity(activity) },
                onSettings = ::startSettingsActivity,
                onCreate = ::onCreateClicked,
                onLaunch = ::onStartClicked,
                onExpand = scenarioListViewModel::expandCollapseItem,
                onExport = ::onExportClicked,
                onCopy = ::showCopyScenarioDialog,
                onDelete = ::onDeleteClicked,
                onSortTypeClicked = scenarioListViewModel::updateSortType,
                onSmartChipClicked = scenarioListViewModel::updateSmartVisible,
                onDumbChipClicked = scenarioListViewModel::updateDumbVisible,
                onSortOrderClicked = scenarioListViewModel::updateSortOrder,
            )
            ShowActiveDialog()
            BackupDialog(
                viewModel = backupViewModel,
                visible = isShowingBackupDialog(),
                onDismiss = ::dismissActiveDialog,
            )
            PermissionsHost(permissionsController = permissionsController)
        }
    }

    @Composable
    private fun ShowActiveDialog() {
        when (val currentDialog = activeDialog) {
            ActiveScenarioDialog.Create -> {
                ScenarioCreationSheet(
                    viewModel = scenarioCreationViewModel,
                    onDismiss = ::dismissActiveDialog,
                )
            }
            is ActiveScenarioDialog.Copy -> {
                ScenarioCopyDialog(
                    scenarioId = currentDialog.item.getScenarioId(),
                    isSmart = currentDialog.item is ScenarioListUiState.Item.ScenarioItem.Valid.Smart,
                    viewModel = scenarioCopyViewModel,
                    onDismiss = ::dismissActiveDialog,
                )
            }
            is ActiveScenarioDialog.Delete -> {
                ScenarioDeleteDialog(
                    name = currentDialog.item.displayName,
                    onDelete = {
                        scenarioListViewModel.deleteScenario(currentDialog.item)
                        dismissActiveDialog()
                    },
                    onDismiss = ::dismissActiveDialog,
                )
            }
            ActiveScenarioDialog.ImportExport -> {
                ScenarioBackupActionsDialog(
                    onImport = { showBackupDialog(isImport = true) },
                    onExport = {
                        dismissActiveDialog()
                        scenarioListViewModel.setUiState(ScenarioListUiState.Type.EXPORT)
                    },
                    onDismiss = ::dismissActiveDialog,
                )
            }
            ActiveScenarioDialog.ConditionsMigration -> {
                ConditionsMigrationDialog(
                    viewModel = conditionsMigrationViewModel,
                    onDismiss = ::dismissActiveDialog,
                )
            }
            is ActiveScenarioDialog.CrashReport -> {
                CrashReportFlow(
                    reportId = currentDialog.reportId,
                    onDismiss = ::dismissActiveDialog,
                )
            }
            ActiveScenarioDialog.BackgroundLaunchHelp -> {
                BackgroundLaunchTroubleshootingDialog(
                    title = activity.getString(R.string.dialog_title_locale_plugin_background_launch),
                    message = activity.getString(R.string.message_locale_plugin_background_launch),
                    helpUrl = DONT_KILL_MY_APP_URL,
                    onDismiss = ::dismissActiveDialog,
                )
            }
            is ActiveScenarioDialog.AccessibilityTroubleshooting -> {
                AccessibilityTroubleshootingDialog(
                    onDismiss = {
                        val onDismissed = currentDialog.onDismissed
                        dismissActiveDialog()
                        onDismissed()
                    },
                )
            }
            ActiveScenarioDialog.Backup, null -> Unit
        }
    }

    fun start() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                scenarioListViewModel.needsConditionMigration.collect(::onConditionMigrationRequired)
            }
        }
    }

    fun destroy() {
        activeDialog = null
    }

    private fun onImportExportClicked() {
        val uiState = scenarioListViewModel.uiState.value ?: return
        if (uiState.type == ScenarioListUiState.Type.EXPORT) {
            showBackupDialog(
                isImport = false,
                smartScenariosToBackup = scenarioListViewModel.getSmartScenariosSelectedForBackup(),
                dumbScenariosToBackup = scenarioListViewModel.getDumbScenariosSelectedForBackup(),
            )
        }
        else if (scenarioListViewModel.getScenarioValidForBackupCount() == 0) showBackupDialog(isImport = true)
        else showImportExportDialog()
    }

    private fun onConditionMigrationRequired(isRequired: Boolean) {
        needsConditionMigration = isRequired
        if (!isRequired || isShowingBackupDialog() || activeDialog is ActiveScenarioDialog.AccessibilityTroubleshooting) return
        if (activeDialog == ActiveScenarioDialog.ConditionsMigration) return
        activeDialog = ActiveScenarioDialog.ConditionsMigration
    }

    /**
     * Called when the user clicks on a scenario.
     * @param scenario the scenario clicked.
     */
    private fun onStartClicked(scenario: ScenarioListUiState.Item.ScenarioItem) {
        onLaunchScenario(scenario)
    }

    /**
     * Called when the user clicks on the export button of a scenario.
     *
     * @param item the scenario clicked.
     */
    private fun onExportClicked(item: ScenarioListUiState.Item) {
        scenarioListViewModel.toggleScenarioSelectionForBackup(item)
    }

    /**
     * Called when the user clicks on the add scenario button.
     */
    private fun onCreateClicked() {
        activeDialog = ActiveScenarioDialog.Create
    }

    /**
     * Called when the user clicks on the delete button of a scenario.
     *
     * @param item the scenario to delete.
     */
    private fun onDeleteClicked(item: ScenarioListUiState.Item.ScenarioItem) {
        activeDialog = ActiveScenarioDialog.Delete(item)
    }

    private fun showImportExportDialog() {
        activeDialog = ActiveScenarioDialog.ImportExport
    }

    /**
     * Shows the backup dialog.
     *
     * @param isImport true to display in import mode, false for export.
     * @param smartScenariosToBackup the list of identifiers for the smart scenarios to export. Null if isImport = true.
     * @param dumbScenariosToBackup the list of identifiers for the dumb scenarios to export. Null if isImport = true.
     */
    private fun showBackupDialog(
        isImport: Boolean,
        smartScenariosToBackup: Collection<Long>? = null,
        dumbScenariosToBackup: Collection<Long>? = null,
    ) {
        val request = if (isImport) BackupRequest.Import else BackupRequest.Export(
            dumbScenarioIds = dumbScenariosToBackup?.toList().orEmpty(),
            smartScenarioIds = smartScenariosToBackup?.toList().orEmpty(),
        )
        backupViewModel.openRequest(activity, request)
        activeDialog = ActiveScenarioDialog.Backup
        scenarioListViewModel.setUiState(ScenarioListUiState.Type.SELECTION)
    }

    private fun showCopyScenarioDialog(scenarioItem: ScenarioListUiState.Item.ScenarioItem.Valid) {
        if (scenarioCopyViewModel.open(scenarioItem.displayName)) {
            activeDialog = ActiveScenarioDialog.Copy(scenarioItem)
        }
    }

    private fun startSettingsActivity() {
        activity.startActivity(Intent(activity, SettingsActivity::class.java))
    }
}

private const val DONT_KILL_MY_APP_URL = "https://dontkillmyapp.com/?app=Macrion"
