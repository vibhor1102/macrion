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
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel

import io.github.vibhor1102.macrion.core.display.recorder.PendingProjectionGrant
import io.github.vibhor1102.macrion.core.display.recorder.ProjectionTargetResolution
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.scenarioLaunchPermissions
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository

import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import kotlinx.coroutines.withContext


internal enum class TileLaunchResult { Accepted, Failed, Superseded }

@HiltViewModel
class QSTileLauncherViewModel @Inject constructor(
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val qsTileRepository: ExternalLaunchRepository,
    val permissionController: PermissionsController,
    private val smartRepository: IRepository,
    private val dumbRepository: IDumbRepository,
    private val settingsRepository: SettingsRepository,
    private val appComponentsProvider: AppComponentsProvider,
) : ViewModel() {

    internal class SimpleLaunch(val scenarioId: Long)

    private val pendingSimpleLaunch = MutableStateFlow<SimpleLaunch?>(null)
    internal val simpleLaunch = pendingSimpleLaunch.asStateFlow()

    private val pendingProjection = PendingProjectionGrant<Long>()
    internal val projectionGrant = pendingProjection.grant

    fun startPermissionFlowIfNeeded(activity: Context, onAllGranted: () -> Unit, onMandatoryDenied: () -> Unit, resumeExisting: Boolean = false) {
        permissionController.startPermissionsUiFlow(
            activity = activity,
            permissions = scenarioLaunchPermissions(
                serviceComponent = appComponentsProvider.macrionServiceComponentName,
                isServiceRunning = { qsTileRepository.isAccessibilityServiceStarted() },
            ),
            onAllGranted = onAllGranted,
            onMandatoryDenied = onMandatoryDenied,
            resumeExisting = resumeExisting,
        )
    }

    internal fun storeProjectionGrant(resultCode: Int, data: Intent, scenarioId: Long) {
        pendingProjection.record(scenarioId, resultCode, data)
    }

    internal suspend fun launchGrantedScenario(grant: PendingProjectionGrant.Grant<Long>): TileLaunchResult {
        val result = pendingProjection.resolveAndConsume(grant) { id ->
            withContext(ioDispatcher) { smartRepository.getScenario(id) }
        }
        return when (result) {
            is ProjectionTargetResolution.Resolved -> {
                val accepted = qsTileRepository.launchSmartScenario(grant.resultCode, grant.data, result.target)
                if (accepted) TileLaunchResult.Accepted else TileLaunchResult.Failed
            }
            is ProjectionTargetResolution.Failed -> {
                Log.w("QSTileLauncherViewModel", "Could not load the selected scenario", result.error)
                TileLaunchResult.Failed
            }
            ProjectionTargetResolution.Missing -> TileLaunchResult.Failed
            ProjectionTargetResolution.Superseded -> TileLaunchResult.Superseded
        }
    }

    internal fun storeSimpleLaunch(scenarioId: Long) {
        pendingSimpleLaunch.compareAndSet(null, SimpleLaunch(scenarioId))
    }

    internal suspend fun launchSimpleScenario(request: SimpleLaunch): TileLaunchResult {
        if (pendingSimpleLaunch.value !== request) return TileLaunchResult.Superseded

        val name = try {
            withContext(ioDispatcher) { dumbRepository.getScenarioName(request.scenarioId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("QSTileLauncherViewModel", "Could not load the selected scenario", error)
            null
        }

        currentCoroutineContext().ensureActive()
        if (!pendingSimpleLaunch.compareAndSet(request, null)) return TileLaunchResult.Superseded
        if (name == null) return TileLaunchResult.Failed

        val accepted = qsTileRepository.launchDumbScenario(request.scenarioId)
        return if (accepted) TileLaunchResult.Accepted else TileLaunchResult.Failed
    }

    fun isEntireScreenCaptureForced(): Boolean =
        settingsRepository.isEntireScreenCaptureForced()
}
