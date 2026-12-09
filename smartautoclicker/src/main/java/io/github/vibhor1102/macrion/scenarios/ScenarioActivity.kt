/*
 * Copyright (C) 2023 Kevin Buzeau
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

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.withResumed
import io.github.vibhor1102.macrion.crash.NativeCrashRecovery
import io.github.vibhor1102.macrion.crash.crashReportStore
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.feature.backup.ui.BackupViewModel
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationViewModel
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyViewModel
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job

import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.scenarios.advanced.AdvancedProjectsViewModel
import io.github.vibhor1102.macrion.scenarios.list.ScenarioListHost
import io.github.vibhor1102.macrion.scenarios.list.ScenarioListViewModel
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.core.display.recorder.MediaProjectionRequest
import io.github.vibhor1102.macrion.core.display.recorder.ProjectionTargetResolution
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.ui.errors.createNoMediaProjectionDialog
import io.github.vibhor1102.macrion.scenarios.viewmodel.ScenarioLaunchRequest
import io.github.vibhor1102.macrion.scenarios.viewmodel.ScenarioStartResult
import io.github.vibhor1102.macrion.scenarios.viewmodel.ScenarioViewModel
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginLaunchFailureStore
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.notification.LocalePluginNotificationController

import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.filterNotNull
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
    private val advancedProjectsViewModel: AdvancedProjectsViewModel by viewModels()
    private lateinit var scenarioListHost: ScenarioListHost
    @Inject lateinit var localePluginLaunchFailureStore: LocalePluginLaunchFailureStore
    @Inject lateinit var localePluginNotifications: LocalePluginNotificationController
    @Inject internal lateinit var nativeCrashRecovery: NativeCrashRecovery

    /** The result launcher for the projection permission dialog. */
    private val mediaProjectionRequest: MediaProjectionRequest = MediaProjectionRequest()

    /** Scenario or Advanced project awaiting capture permission. */
    private var pendingProjectionScenarioId: Long? = null
    private var pendingProjectionAdvancedProjectId: String? = null
    private var startupHelpChecked = false
    private var startupCheckJob: Job? = null
    private var checkingCrashReport = false
    private var crashPromptOffered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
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
            advancedProjectsViewModel = advancedProjectsViewModel,
            permissionsController = scenarioViewModel.permissionController,
            onLaunchScenario = ::launchScenario,
            onLaunchAdvancedProject = ::launchAdvancedProject,
            onStopAdvancedProject = scenarioViewModel::stopScenario,
            onDialogDismissed = {
                window.decorView.post {
                    if (startupHelpChecked) offerLocalCrashReport() else checkStartupHelp()
                }
            },
        )
        mediaProjectionRequest.registerForActivityResult(this)
        setContent {
            scenarioListHost.Content()
        }
        scenarioListHost.start()

        pendingProjectionScenarioId = savedInstanceState?.takeIf { it.containsKey(STATE_PROJECTION_SCENARIO_ID) }
            ?.getLong(STATE_PROJECTION_SCENARIO_ID) ?: scenarioViewModel.projectionGrant.value?.target
        pendingProjectionAdvancedProjectId = savedInstanceState?.getString(STATE_PROJECTION_ADVANCED_PROJECT_ID)
            ?: scenarioViewModel.advancedProjectionGrant.value?.target
        if (!hasPendingProjection() && scenarioViewModel.launchRequest.value == null) {
            scenarioViewModel.stopNonAdvancedScenario()
        }

        if (scenarioViewModel.projectionGrant.value == null) {
            pendingProjectionScenarioId?.let { requestSmartProjection(it, launchRequest = false) }
        }
        if (scenarioViewModel.advancedProjectionGrant.value == null) {
            pendingProjectionAdvancedProjectId?.let { requestAdvancedProjection(it, launchRequest = false) }
        }
        scenarioViewModel.launchRequest.value
            ?.takeIf { it.step == ScenarioLaunchRequest.Step.Permissions }
            ?.let { startLaunchPermissions(it, resumeExisting = true) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                scenarioViewModel.launchRequest.filterNotNull().collect(::continueScenarioLaunch)
            }
        }
        lifecycleScope.launch {
            // Activity results can arrive at STARTED. Promote the capture service from the resumed screen.
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                scenarioViewModel.projectionGrant.filterNotNull().collect { grant ->
                    val result = scenarioViewModel.resolveProjectionGrant(grant)
                    if (result == ProjectionTargetResolution.Superseded) return@collect

                    clearProjectionRequest()
                    when (result) {
                        is ProjectionTargetResolution.Resolved ->
                            launchSmartScenario(grant.resultCode, grant.data, result.target)
                        is ProjectionTargetResolution.Failed -> {
                            Log.w("ScenarioActivity", "Could not load the selected scenario", result.error)
                            handleScenarioStartResult(ScenarioStartResult.Failed)
                        }
                        ProjectionTargetResolution.Missing -> handleScenarioStartResult(ScenarioStartResult.Failed)
                        ProjectionTargetResolution.Superseded -> Unit
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                scenarioViewModel.advancedProjectionGrant.filterNotNull().collect { grant ->
                    if (!scenarioViewModel.consumeAdvancedProjectionGrant(grant)) return@collect

                    clearProjectionRequest()
                    val result = scenarioViewModel.launchAdvancedProject(
                        context = this@ScenarioActivity,
                        resultCode = grant.resultCode,
                        data = grant.data,
                        projectId = grant.target,
                    )
                    handleScenarioStartResult(result, finishOnAccepted = false)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        advancedProjectsViewModel.refreshProjects()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingProjectionScenarioId?.let { outState.putLong(STATE_PROJECTION_SCENARIO_ID, it) }
        pendingProjectionAdvancedProjectId?.let { outState.putString(STATE_PROJECTION_ADVANCED_PROJECT_ID, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        scenarioListHost.destroy()
        super.onDestroy()
    }

    override fun onPostResume() {
        super.onPostResume()
        checkStartupHelp()
    }

    private fun checkStartupHelp() {
        if (startupCheckJob?.isActive == true) return
        startupHelpChecked = false
        if (!canShowStartupDialog()) return
        startupCheckJob = lifecycleScope.launch {
            val failedRequestId = localePluginLaunchFailureStore.pendingDirectLaunchFailure()
            lifecycle.withResumed {
                if (!canShowStartupDialog()) return@withResumed
                startupHelpChecked = true
                if (failedRequestId == null) {
                    offerLocalCrashReport()
                } else {
                    scenarioListHost.showLocalePluginBackgroundLaunchHelp {
                        startupHelpChecked = true
                        lifecycleScope.launch {
                            localePluginLaunchFailureStore.clearDirectLaunchFailure(failedRequestId)
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (startupHelpChecked) offerLocalCrashReport() else checkStartupHelp()
    }

    private fun canShowStartupDialog(): Boolean =
        !isFinishing && !scenarioListHost.hasActiveDialog() &&
            scenarioViewModel.launchRequest.value == null && !hasPendingProjection()

    private fun hasPendingProjection(): Boolean =
        pendingProjectionScenarioId != null || pendingProjectionAdvancedProjectId != null

    private fun canOfferCrashReport(): Boolean =
        startupHelpChecked && !crashPromptOffered && canShowStartupDialog() && hasWindowFocus() &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun offerLocalCrashReport() {
        if (checkingCrashReport || !canOfferCrashReport()) return
        checkingCrashReport = true
        lifecycleScope.launch {
            try {
                nativeCrashRecovery.awaitCompletion()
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

    private fun launchScenario(item: ScenarioListUiState.Item.ScenarioItem) {
        if (hasPendingProjection() || !scenarioViewModel.beginLaunch(item.scenarioId, item.isSmart)) return
        scenarioViewModel.launchRequest.value?.let { startLaunchPermissions(it) }
    }

    private fun launchAdvancedProject(projectId: String) {
        if (hasPendingProjection() || !scenarioViewModel.beginAdvancedLaunch(projectId)) return
        scenarioViewModel.launchRequest.value?.let { startLaunchPermissions(it) }
    }

    private fun startLaunchPermissions(request: ScenarioLaunchRequest, resumeExisting: Boolean = false) {
        scenarioViewModel.startPermissionFlowIfNeeded(
            activity = this,
            onAllGranted = { scenarioViewModel.onPermissionsGranted(request) },
            onMandatoryDenied = { scenarioViewModel.onPermissionsDenied(request) },
            resumeExisting = resumeExisting,
        )
    }

    private suspend fun continueScenarioLaunch(request: ScenarioLaunchRequest) {
        when (request.step) {
            ScenarioLaunchRequest.Step.Permissions,
            ScenarioLaunchRequest.Step.CheckingTroubleshooting -> Unit
            ScenarioLaunchRequest.Step.Troubleshooting ->
                scenarioListHost.showAccessibilityTroubleshootingDialog {
                    scenarioViewModel.onTroubleshootingDismissed(request)
                }
            ScenarioLaunchRequest.Step.Ready -> {
                val advancedProjectId = request.advancedProjectId
                when {
                    advancedProjectId != null -> {
                        if (scenarioViewModel.consumeLaunch(request)) requestAdvancedProjection(advancedProjectId)
                    }
                    request.isSmart -> {
                        if (scenarioViewModel.consumeLaunch(request)) requestSmartProjection(request.scenarioId)
                    }
                    else -> {
                        scenarioViewModel.launchSimpleScenario(this, request)?.let(::handleScenarioStartResult)
                    }
                }
            }
        }
    }

    private fun requestSmartProjection(scenarioId: Long, launchRequest: Boolean = true) {
        pendingProjectionScenarioId = scenarioId
        pendingProjectionAdvancedProjectId = null
        requestProjection(launchRequest) { resultCode, data ->
            scenarioViewModel.storeProjectionGrant(scenarioId, resultCode, data)
        }
    }

    private fun requestAdvancedProjection(projectId: String, launchRequest: Boolean = true) {
        pendingProjectionAdvancedProjectId = projectId
        pendingProjectionScenarioId = null
        requestProjection(launchRequest) { resultCode, data ->
            scenarioViewModel.storeAdvancedProjectionGrant(projectId, resultCode, data)
        }
    }

    private fun requestProjection(
        launchRequest: Boolean,
        onSuccess: (resultCode: Int, data: Intent) -> Unit,
    ) {
        mediaProjectionRequest.showMediaProjectionWarning(
            context = this,
            forceEntireScreen = scenarioViewModel.isEntireScreenCaptureForced(),
            onSuccess = onSuccess,
            onFailure = {
                clearProjectionRequest()
                showScreenSharingNotStartedToast()
            },
            onError = {
                clearProjectionRequest()
                showUnsupportedDeviceDialog()
            },
            launchRequest = launchRequest,
        )
    }

    private fun clearProjectionRequest() {
        pendingProjectionScenarioId = null
        pendingProjectionAdvancedProjectId = null
    }

    /**
     * Some devices messes up too much with Android.
     * Display a dialog in those cases and stop the application.
     */
    private fun showUnsupportedDeviceDialog() {
        createNoMediaProjectionDialog { finish() }.show()
    }

    private fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario) {
        handleScenarioStartResult(scenarioViewModel.loadSmartScenario(
            context = this,
            resultCode = resultCode,
            data = data,
            scenario = scenario,
        ))
    }

    private fun handleScenarioStartResult(
        result: ScenarioStartResult,
        finishOnAccepted: Boolean = true,
    ) {
        val message = when (result) {
            ScenarioStartResult.Accepted -> {
                localePluginNotifications.cancelLaunchFallback()
                if (finishOnAccepted) finish()
                return
            }
            ScenarioStartResult.ForegroundPermissionDenied -> R.string.toast_denied_foreground_permission
            ScenarioStartResult.Failed -> R.string.toast_scenario_launch_failed
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showScreenSharingNotStartedToast() {
        Toast.makeText(this, R.string.toast_screen_sharing_not_started, Toast.LENGTH_SHORT).show()
    }
}

private const val STATE_PROJECTION_SCENARIO_ID = "pendingProjectionScenarioId"
private const val STATE_PROJECTION_ADVANCED_PROJECT_ID = "pendingProjectionAdvancedProjectId"
private const val DONT_KILL_MY_APP_URL = "https://dontkillmyapp.com/?app=Macrion"
