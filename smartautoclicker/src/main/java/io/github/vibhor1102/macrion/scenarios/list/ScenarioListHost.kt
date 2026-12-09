/*
 * Copyright (C) 2024 Kevin Buzeau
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

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.TutorialNavigator
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.getTutorialNavigator
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.common.quality.ui.AccessibilityTroubleshootingDialog
import io.github.vibhor1102.macrion.core.common.quality.ui.BackgroundLaunchTroubleshootingDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.crash.CrashReportFlow
import io.github.vibhor1102.macrion.feature.backup.ui.BackupDialog
import io.github.vibhor1102.macrion.feature.backup.ui.BackupRequest
import io.github.vibhor1102.macrion.feature.backup.ui.BackupViewModel
import io.github.vibhor1102.macrion.scenarios.advanced.AdvancedProjectsTab
import io.github.vibhor1102.macrion.scenarios.advanced.AdvancedProjectsUiState
import io.github.vibhor1102.macrion.scenarios.advanced.AdvancedProjectsViewModel
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationSheet
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationViewModel
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyDialog
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyViewModel
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioDeletion
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationDialog
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationViewModel
import io.github.vibhor1102.macrion.settings.SettingsActivity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

private sealed interface ActiveScenarioDialog {
    data object Create : ActiveScenarioDialog
    data object Copy : ActiveScenarioDialog
    data object Delete : ActiveScenarioDialog
    data object ImportExport : ActiveScenarioDialog
    data object Backup : ActiveScenarioDialog
    data object ConditionsMigration : ActiveScenarioDialog
    data class CrashReport(val reportId: String) : ActiveScenarioDialog
    data class BackgroundLaunchHelp(val onDismissed: () -> Unit) : ActiveScenarioDialog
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
    private val advancedProjectsViewModel: AdvancedProjectsViewModel? = null,
    private val onLaunchAdvancedProject: (String) -> Unit = {},
    private val onStopAdvancedProject: () -> Unit = {},
    private val onDialogDismissed: () -> Unit = {},
) {

    private val tutorialNavigator: TutorialNavigator by lazy {
        activity.getTutorialNavigator()
    }

    private var activeDialog by mutableStateOf<ActiveScenarioDialog?>(
        when {
            backupViewModel.activeRequest != null -> ActiveScenarioDialog.Backup
            scenarioListViewModel.deletion.value != null -> ActiveScenarioDialog.Delete
            scenarioCopyViewModel.state.value != null -> ActiveScenarioDialog.Copy
            scenarioCreationViewModel.state.value != null -> ActiveScenarioDialog.Create
            conditionsMigrationViewModel.hasUnacknowledgedMigration() -> ActiveScenarioDialog.ConditionsMigration
            else -> null
        },
    )
    private var needsConditionMigration = false

    fun isShowingBackupDialog(): Boolean = activeDialog == ActiveScenarioDialog.Backup

    fun hasActiveDialog(): Boolean = activeDialog != null

    fun showCrashReportDialog(reportId: String) {
        activeDialog = ActiveScenarioDialog.CrashReport(reportId)
    }

    fun showLocalePluginBackgroundLaunchHelp(onDismissed: () -> Unit) {
        if (hasActiveDialog()) return
        activeDialog = ActiveScenarioDialog.BackgroundLaunchHelp(onDismissed)
    }

    fun showAccessibilityTroubleshootingDialog(onDismissed: () -> Unit) {
        activeDialog = ActiveScenarioDialog.AccessibilityTroubleshooting(onDismissed)
    }

    private fun dismissActiveDialog() {
        val dismissed = activeDialog ?: return
        val canDismiss = when (dismissed) {
            ActiveScenarioDialog.Create -> scenarioCreationViewModel.dismiss()
            ActiveScenarioDialog.Copy -> scenarioCopyViewModel.dismiss()
            ActiveScenarioDialog.Delete -> scenarioListViewModel.dismissDeletion()
            else -> true
        }
        if (!canDismiss) return
        activeDialog = null
        if (dismissed != ActiveScenarioDialog.ConditionsMigration && needsConditionMigration) {
            onConditionMigrationRequired(true)
        }
        onDialogDismissed()
    }

    @Composable
    fun Content() {
        val uiState by scenarioListViewModel.uiState.collectAsStateWithLifecycle()
        val searchQuery by scenarioListViewModel.searchQuery.collectAsStateWithLifecycle()
        val advancedUiStateFlow = remember(advancedProjectsViewModel) {
            advancedProjectsViewModel?.uiState ?: MutableStateFlow(AdvancedProjectsUiState())
        }
        val advancedUiState by advancedUiStateFlow.collectAsStateWithLifecycle()
        var selectedTab by rememberSaveable { mutableStateOf(ScenarioHomeTab.SCENARIOS) }

        val advancedZipPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri != null) {
                advancedProjectsViewModel?.importZip(uri)
            }
        }
        val launchAdvancedZipPicker: () -> Unit = {
            try {
                advancedZipPicker.launch(ADVANCED_ZIP_MIME_TYPES)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(activity, "No file picker found on this device", Toast.LENGTH_LONG).show()
            }
        }

        MacrionTheme {
            ComposeScenarioList(
                uiState = uiState,
                selectedTab = selectedTab,
                onTabSelected = { selectedTab = it },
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
                advancedImportEnabled = advancedProjectsViewModel != null && !advancedUiState.isImporting,
                onAdvancedImportClick = launchAdvancedZipPicker,
                advancedContent = { modifier ->
                    AdvancedProjectsTab(
                        uiState = advancedUiState,
                        onImportZipClick = launchAdvancedZipPicker,
                        onSelectProject = { projectId -> advancedProjectsViewModel?.selectProject(projectId) },
                        onRunSelectedClick = { projectId ->
                            advancedProjectsViewModel?.requestRun(projectId, onLaunchAdvancedProject)
                        },
                        onStopClick = onStopAdvancedProject,
                        onRequestDelete = { item -> advancedProjectsViewModel?.requestDelete(item) },
                        onConfirmDelete = { advancedProjectsViewModel?.confirmDelete() },
                        onDismissDelete = { advancedProjectsViewModel?.dismissDeleteDialog() },
                        onConfirmTrust = {
                            advancedProjectsViewModel?.confirmTrustAndRun(onLaunchAdvancedProject)
                        },
                        onDismissTrust = { advancedProjectsViewModel?.dismissTrustDialog() },
                        onInspectLog = { item -> advancedProjectsViewModel?.inspectLog(item) },
                        onDismissLog = { advancedProjectsViewModel?.dismissLogDialog() },
                        onDismissBanner = { advancedProjectsViewModel?.dismissBanner() },
                        modifier = modifier,
                    )
                },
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
            ActiveScenarioDialog.Copy -> {
                ScenarioCopyDialog(
                    viewModel = scenarioCopyViewModel,
                    onDismiss = ::dismissActiveDialog,
                )
            }
            ActiveScenarioDialog.Delete -> {
                val deletion by scenarioListViewModel.deletion.collectAsStateWithLifecycle()
                val current = deletion
                if (current == null || current.status == ScenarioDeletion.Status.Deleted) {
                    LaunchedEffect(current) { dismissActiveDialog() }
                } else {
                    ScenarioDeleteDialog(
                        deletion = current,
                        onDelete = scenarioListViewModel::confirmDeletion,
                        onDismiss = ::dismissActiveDialog,
                    )
                }
            }
            ActiveScenarioDialog.ImportExport -> {
                ScenarioBackupActionsDialog(
                    onImport = { showBackupDialog(BackupRequest.Import) },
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
            is ActiveScenarioDialog.BackgroundLaunchHelp -> {
                BackgroundLaunchTroubleshootingDialog(
                    title = activity.getString(R.string.dialog_title_locale_plugin_background_launch),
                    message = activity.getString(R.string.message_locale_plugin_background_launch),
                    helpUrl = DONT_KILL_MY_APP_URL,
                    onDismiss = {
                        if (activeDialog === currentDialog) {
                            currentDialog.onDismissed()
                            dismissActiveDialog()
                        }
                    },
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
            scenarioListViewModel.createExportRequest()?.let(::showBackupDialog)
        }
        else if (scenarioListViewModel.getScenarioValidForBackupCount() == 0) showBackupDialog(BackupRequest.Import)
        else showImportExportDialog()
    }

    private fun onConditionMigrationRequired(isRequired: Boolean) {
        needsConditionMigration = isRequired
        if (!isRequired || hasActiveDialog()) return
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
        if (scenarioCreationViewModel.open()) activeDialog = ActiveScenarioDialog.Create
    }

    /**
     * Called when the user clicks on the delete button of a scenario.
     *
     * @param item the scenario to delete.
     */
    private fun onDeleteClicked(item: ScenarioListUiState.Item.ScenarioItem) {
        if (scenarioListViewModel.requestDeletion(item)) activeDialog = ActiveScenarioDialog.Delete
    }

    private fun showImportExportDialog() {
        activeDialog = ActiveScenarioDialog.ImportExport
    }

    private fun showBackupDialog(request: BackupRequest) {
        backupViewModel.openRequest(activity, request)
        activeDialog = ActiveScenarioDialog.Backup
        scenarioListViewModel.setUiState(ScenarioListUiState.Type.SELECTION)
    }

    private fun showCopyScenarioDialog(scenarioItem: ScenarioListUiState.Item.ScenarioItem.Valid) {
        if (scenarioCopyViewModel.open(scenarioItem.scenarioId, scenarioItem.isSmart, scenarioItem.displayName)) {
            activeDialog = ActiveScenarioDialog.Copy
        }
    }

    private fun startSettingsActivity() {
        activity.startActivity(Intent(activity, SettingsActivity::class.java))
    }
}

private val ADVANCED_ZIP_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
)
private const val DONT_KILL_MY_APP_URL = "https://dontkillmyapp.com/?app=Macrion"
