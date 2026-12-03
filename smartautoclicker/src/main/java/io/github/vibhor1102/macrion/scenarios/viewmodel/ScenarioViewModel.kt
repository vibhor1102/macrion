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
package io.github.vibhor1102.macrion.scenarios.viewmodel

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

import androidx.core.content.PermissionChecker
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.display.recorder.PendingProjectionGrant
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityRepository
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.scenarioLaunchPermissions
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository

import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

internal data class ScenarioLaunchRequest(
    val scenarioId: Long,
    val isSmart: Boolean,
    val step: Step,
) {
    enum class Step { Permissions, CheckingTroubleshooting, Troubleshooting, Ready }
}

internal enum class ScenarioStartResult { Accepted, ForegroundPermissionDenied, Failed }

/** Holds the scenario selection while the activity obtains permission to launch it. */
@HiltViewModel
class ScenarioViewModel @Inject constructor(
    private val qualityRepository: QualityRepository,
    val permissionController: PermissionsController,
    private val settingsRepository: SettingsRepository,
    private val appComponentsProvider: AppComponentsProvider,
    private val serviceConnection: LocalAccessibilityServiceConnection,
    private val scenarioRepository: IRepository,
    private val simpleRepository: IDumbRepository,
) : ViewModel() {

    private val pendingLaunch = MutableStateFlow<ScenarioLaunchRequest?>(null)
    internal val launchRequest = pendingLaunch.asStateFlow()

    internal fun beginLaunch(scenarioId: Long, isSmart: Boolean): Boolean =
        pendingLaunch.compareAndSet(null, ScenarioLaunchRequest(scenarioId, isSmart, ScenarioLaunchRequest.Step.Permissions))

    internal fun onPermissionsDenied(request: ScenarioLaunchRequest) {
        if (pendingLaunch.value === request) pendingLaunch.value = null
    }

    internal fun onPermissionsGranted(request: ScenarioLaunchRequest) {
        if (pendingLaunch.value !== request || request.step != ScenarioLaunchRequest.Step.Permissions) return
        val checking = request.copy(step = ScenarioLaunchRequest.Step.CheckingTroubleshooting)
        pendingLaunch.value = checking
        viewModelScope.launch {
            val showTroubleshooting = try {
                qualityRepository.shouldShowTroubleshooting()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ScenarioViewModel", "Could not check accessibility troubleshooting", error)
                false
            }
            if (pendingLaunch.value !== checking) return@launch
            pendingLaunch.value = checking.copy(
                step = if (showTroubleshooting) ScenarioLaunchRequest.Step.Troubleshooting else ScenarioLaunchRequest.Step.Ready,
            )
        }
    }

    internal fun onTroubleshootingDismissed(request: ScenarioLaunchRequest) {
        if (pendingLaunch.value !== request || request.step != ScenarioLaunchRequest.Step.Troubleshooting) return
        pendingLaunch.value = request.copy(step = ScenarioLaunchRequest.Step.Ready)
    }

    internal fun consumeLaunch(request: ScenarioLaunchRequest): Boolean {
        if (pendingLaunch.value !== request || request.step != ScenarioLaunchRequest.Step.Ready) return false
        pendingLaunch.value = null
        return true
    }

    private val pendingProjection = PendingProjectionGrant<Long>()
    internal val projectionGrant = pendingProjection.grant

    internal fun storeProjectionGrant(scenarioId: Long, resultCode: Int, data: Intent) {
        pendingProjection.record(scenarioId, resultCode, data)
    }

    internal suspend fun resolveProjectionGrant(grant: PendingProjectionGrant.Grant<Long>) =
        pendingProjection.resolveAndConsume(grant, scenarioRepository::getScenario)

    fun isEntireScreenCaptureForced(): Boolean =
        settingsRepository.isEntireScreenCaptureForced()

    fun startPermissionFlowIfNeeded(
        activity: Context,
        onAllGranted: () -> Unit,
        onMandatoryDenied: () -> Unit,
        resumeExisting: Boolean = false,
    ) {
        permissionController.startPermissionsUiFlow(
            activity = activity,
            permissions = scenarioLaunchPermissions(
                serviceComponent = appComponentsProvider.macrionServiceComponentName,
                isServiceRunning = { serviceConnection.isServiceStarted() },
            ),
            onAllGranted = onAllGranted,
            onMandatoryDenied = onMandatoryDenied,
            resumeExisting = resumeExisting,
        )
    }

    /**
     * Start the overlay UI and instantiates the detection objects for a given scenario.
     *
     * This requires the media projection permission code and its data intent, they both can be retrieved using the
     * results of the activity intent provided by
     * [android.media.projection.MediaProjectionManager.createScreenCaptureIntent] (this Intent shows the dialog
     * warning about screen recording privacy). Any attempt to call this method without the correct screen capture
     * intent result will leads to a crash.
     *
     * @param resultCode the result code provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param data the data intent provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param scenario the identifier of the scenario of clicks to be used for detection.
     */
    internal fun loadSmartScenario(
        context: Context,
        resultCode: Int,
        data: Intent,
        scenario: Scenario,
    ): ScenarioStartResult = startScenario(context) {
        serviceConnection.getLocalService()?.launchSmartScenario(resultCode, data, scenario) == true
    }

    /** Keep the launch pending until the selected Simple scenario has been revalidated. */
    internal suspend fun launchSimpleScenario(
        context: Context,
        request: ScenarioLaunchRequest,
    ): ScenarioStartResult? {
        if (request.isSmart || request.step != ScenarioLaunchRequest.Step.Ready || pendingLaunch.value !== request) return null

        val exists = try {
            simpleRepository.getScenarioName(request.scenarioId) != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("ScenarioViewModel", "Could not verify the selected Simple scenario", error)
            false
        }

        currentCoroutineContext().ensureActive()
        if (!consumeLaunch(request)) return null
        if (!exists) return ScenarioStartResult.Failed
        return startScenario(context) { serviceConnection.getLocalService()?.launchDumbScenario(request.scenarioId) == true }
    }

    private inline fun startScenario(context: Context, requestStart: () -> Boolean): ScenarioStartResult {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val permission = PermissionChecker.checkSelfPermission(context, Manifest.permission.FOREGROUND_SERVICE)
            if (permission != PermissionChecker.PERMISSION_GRANTED) return ScenarioStartResult.ForegroundPermissionDenied
        }

        return if (requestStart()) ScenarioStartResult.Accepted else ScenarioStartResult.Failed
    }

    /** Stop the overlay UI and release all associated resources. */
    fun stopScenario() {
        serviceConnection.getLocalService()?.stopScenario()
    }
}
