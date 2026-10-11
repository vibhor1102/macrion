/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.scenarios

import io.github.vibhor1102.macrion.advanced.navigation.HomeMacroSelection
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedScenarioLoader
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.withResumed
import io.github.vibhor1102.macrion.crash.crashReportStore
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.feature.backup.ui.BackupViewModel
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationViewModel
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyViewModel
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job

import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.library.AdvancedMacroLibraryViewModel
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.scenarios.list.ScenarioListHost
import io.github.vibhor1102.macrion.scenarios.list.ScenarioListViewModel
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.core.display.recorder.MediaProjectionRequest
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.ui.errors.createNoMediaProjectionDialog
import io.github.vibhor1102.macrion.feature.revenue.UserConsentState
import io.github.vibhor1102.macrion.scenarios.viewmodel.ScenarioViewModel
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginLaunchFailureStore
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.notification.LocalePluginNotificationController

import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Entry point activity for the application.
 * Shown when the user clicks on the launcher icon for the application, this activity will displays the list of
 * available scenarios, if any.
 */
@AndroidEntryPoint
class ScenarioActivity : ComponentActivity() {

    /** ViewModel providing the click scenarios data to the UI. */
    private val scenarioViewModel: ScenarioViewModel by viewModels()
    private val scenarioListViewModel: ScenarioListViewModel by viewModels()
    private val scenarioCreationViewModel: ScenarioCreationViewModel by viewModels()
    private val scenarioCopyViewModel: ScenarioCopyViewModel by viewModels()
    private val backupViewModel: BackupViewModel by viewModels()
    private val conditionsMigrationViewModel: ConditionsMigrationViewModel by viewModels()
    private val advancedLibraryViewModel: AdvancedMacroLibraryViewModel by viewModels()
    private lateinit var scenarioListHost: ScenarioListHost
    @Inject lateinit var advancedLoaders: Set<@JvmSuppressWildcards AdvancedScenarioLoader>
    @Inject lateinit var localePluginLaunchFailureStore: LocalePluginLaunchFailureStore
    @Inject lateinit var localePluginNotifications: LocalePluginNotificationController

    /** The result launcher for the projection permission dialog. */
    private val mediaProjectionRequest: MediaProjectionRequest = MediaProjectionRequest()

    /** Scenario clicked by the user. */
    private var requestedItem: ScenarioListUiState.Item.ScenarioItem? = null
    private var requestedAdvancedId: String? = null
    private var advancedLoading = false
    private var selectingMacro = false
    private var startupHelpChecked = false
    private var startupCheckJob: Job? = null
    private var checkingCrashReport = false
    private var crashPromptOffered = false
    private val startupConsentFinished = CompletableDeferred<Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition {
            scenarioViewModel.userConsentState.value == UserConsentState.UNKNOWN
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        CrashDiagnostics.record(CrashDiagnostics.Event.HOME_OPENED)
        scenarioListHost = ScenarioListHost(
            activity = this,
            scenarioListViewModel = scenarioListViewModel,
            scenarioCreationViewModel = scenarioCreationViewModel,
            scenarioCopyViewModel = scenarioCopyViewModel,
            backupViewModel = backupViewModel,
            conditionsMigrationViewModel = conditionsMigrationViewModel,
            permissionsController = scenarioViewModel.permissionController,
            onLaunchScenario = ::launchScenario,
            onLaunchAdvanced = ::launchAdvanced,
            advancedLibraryViewModel = if (AdvancedAlphaNavigation.isAvailable(this)) advancedLibraryViewModel else null,
            onDialogDismissed = { window.decorView.post { offerLocalCrashReport() } },
        )
        setContent {
            scenarioListHost.Content()
        }
        scenarioListHost.start()

        scenarioViewModel.requestUserConsentIfNeeded(this) { startupConsentFinished.complete(Unit) }

        mediaProjectionRequest.registerForActivityResult(this)
    }

    override fun onResume() {
        super.onResume()
        scenarioViewModel.refreshPurchaseState()
    }

    override fun onDestroy() {
        scenarioListHost.destroy()
        super.onDestroy()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (startupCheckJob?.isActive == true) return
        startupHelpChecked = false
        startupCheckJob = lifecycleScope.launch {
            startupConsentFinished.await()
            val needsHelp = localePluginLaunchFailureStore.consumePendingDirectLaunchFailure()
            lifecycle.withResumed {
                if (needsHelp) showLocalePluginBackgroundLaunchHelp()
                startupHelpChecked = true
                if (!needsHelp) offerLocalCrashReport()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) offerLocalCrashReport()
    }

    private fun canOfferCrashReport() = startupHelpChecked && !crashPromptOffered &&
        !isFinishing && requestedItem == null && requestedAdvancedId == null && hasWindowFocus() &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        !scenarioListHost.hasActiveDialog()

    private fun offerLocalCrashReport() {
        if (checkingCrashReport || !canOfferCrashReport()) return
        checkingCrashReport = true
        lifecycleScope.launch {
            try {
                val store = applicationContext.crashReportStore()
                val report = withContext(Dispatchers.IO) { runCatching { store.pending().firstOrNull { !it.prompted } }.getOrNull() }
                if (report != null && canOfferCrashReport()) {
                    crashPromptOffered = true
                    scenarioListHost.showCrashReportDialog(report.id)
                    withContext(Dispatchers.IO) { runCatching { store.markPrompted(report.id) } }
                }
            } finally { checkingCrashReport = false }
        }
    }

    private fun showLocalePluginBackgroundLaunchHelp() {
        if (scenarioListHost.isShowingBackgroundLaunchHelp()) return
        scenarioListHost.showLocalePluginBackgroundLaunchHelp()
    }

    private fun launchScenario(item: ScenarioListUiState.Item.ScenarioItem) {
        if (selectingMacro) return
        requestedAdvancedId = null
        requestedItem = item

        scenarioViewModel.startPermissionFlowIfNeeded(
            activity = this,
            onAllGranted = ::onMandatoryPermissionsGranted,
        )
    }

    private fun launchAdvanced(id: String) {
        if (selectingMacro || advancedLoading || advancedLoaders.isEmpty()) return
        requestedItem = null
        requestedAdvancedId = id
        scenarioViewModel.startPermissionFlowIfNeeded(this, ::onMandatoryPermissionsGranted)
    }

    @Suppress("DEPRECATION")
    private fun loadAdvanced(resultCode: Int, data: Intent, id: String) {
        if (advancedLoading) return
        advancedLoading = true
        val size = if (android.os.Build.VERSION.SDK_INT >= 30) windowManager.maximumWindowMetrics.bounds.let {
            android.graphics.Point(it.width(), it.height())
        } else android.graphics.Point().also { windowManager.defaultDisplay.getRealSize(it) }
        lifecycleScope.launch {
            try { handleSelectionResult(advancedLoaders.single().load(this@ScenarioActivity, id, resultCode, data, size)) }
            finally { advancedLoading = false; requestedAdvancedId = null }
        }
    }

    private fun onMandatoryPermissionsGranted() {
        scenarioViewModel.startTroubleshootingFlowIfNeeded(
            showTroubleshooting = scenarioListHost::showAccessibilityTroubleshootingDialog,
        ) {
            if (selectingMacro) return@startTroubleshootingFlowIfNeeded
            val selection = requestedAdvancedId?.let(HomeMacroSelection::Advanced) ?: when (val scenario = requestedItem?.scenario) {
                is DumbScenario -> HomeMacroSelection.Simple(scenario)
                is Scenario -> HomeMacroSelection.Smart(scenario)
                else -> return@startTroubleshootingFlowIfNeeded
            }
            selectingMacro = true
            lifecycleScope.launch {
                try {
                    val advanced = advancedLoaders.singleOrNull()
                    val loadedAdvancedResult = advanced?.selectFromHome(this@ScenarioActivity, selection)
                    if (loadedAdvancedResult != null) {
                        handleSelectionResult(loadedAdvancedResult)
                        return@launch
                    }
                    when (selection) {
                        is HomeMacroSelection.Simple -> {
                            val reused = scenarioViewModel.selectDumbScenarioFromHome(selection.scenario)
                            if (reused != null) handleSelectionResult(reused)
                            else launchDumbScenario(selection.scenario)
                        }
                        is HomeMacroSelection.Smart -> {
                            val reused = scenarioViewModel.selectSmartScenarioFromHome(selection.scenario)
                            if (reused != null) handleSelectionResult(reused)
                            else requestFreshCapture(selection)
                        }
                        is HomeMacroSelection.Advanced -> {
                            if (scenarioViewModel.hasSmartCapture())
                                handleSelectionResult(advanced?.switchFromSmart(this@ScenarioActivity, selection.id) == true)
                            else requestFreshCapture(selection)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.e("ScenarioActivity", "Unable to select macro", error)
                    handleSelectionResult(false)
                }
            }
        }
    }

    private fun requestFreshCapture(selection: HomeMacroSelection) {
        mediaProjectionRequest.showMediaProjectionWarning(this, scenarioViewModel.isEntireScreenCaptureForced(),
            onSuccess = { code, data ->
                when (selection) {
                    is HomeMacroSelection.Advanced -> loadAdvanced(code, data, selection.id)
                    is HomeMacroSelection.Smart -> lifecycleScope.launch {
                        if (scenarioViewModel.prepareForNewCapture()) launchSmartScenario(code, data, selection.scenario)
                        else handleSelectionResult(false)
                    }
                    is HomeMacroSelection.Simple -> Unit
                }
            },
            onFailure = { resetSelection(); showProjectionDeniedToast() },
            onError = { resetSelection(); showUnsupportedDeviceDialog() },
        )
    }

    private fun resetSelection() {
        selectingMacro = false
        requestedItem = null
        requestedAdvancedId = null
    }

    private fun handleSelectionResult(success: Boolean) {
        if (success) handleScenarioStartResult(true)
        else {
            resetSelection()
            Toast.makeText(this, R.string.toast_macro_selection_busy, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Some devices messes up too much with Android.
     * Display a dialog in those cases and stop the application.
     */
    private fun showUnsupportedDeviceDialog() {
        createNoMediaProjectionDialog { finish() }.show()
    }

    private fun launchDumbScenario(scenario: DumbScenario) {
        handleScenarioStartResult(scenarioViewModel.loadDumbScenario(
            context = this,
            scenario = scenario,
        ))
    }

    private fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario) {
        handleScenarioStartResult(scenarioViewModel.loadSmartScenario(
            context = this,
            resultCode = resultCode,
            data = data,
            scenario = scenario,
        ))
    }

    private fun handleScenarioStartResult(result: Boolean) {
        resetSelection()
        if (result) {
            localePluginNotifications.cancelLaunchFallback()
            finish()
        }
        else Toast.makeText(this, R.string.toast_denied_foreground_permission, Toast.LENGTH_SHORT).show()
    }

    private fun showProjectionDeniedToast() {
        Toast.makeText(this, R.string.toast_denied_screen_sharing_permission, Toast.LENGTH_SHORT).show()
    }
}

private const val DONT_KILL_MY_APP_URL = "https://dontkillmyapp.com/?app=Macrion"
