/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.ui

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionAccessibilityService
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionOverlay
import io.github.vibhor1102.macrion.core.display.recorder.PendingProjectionGrant
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginActionExecutor
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfigurationCodec
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.ResolvedLocalePluginAction
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import javax.inject.Inject

@HiltViewModel
internal class LocalePluginExecutionViewModel @Inject constructor(
    private val codec: LocalePluginConfigurationCodec,
    private val executor: LocalePluginActionExecutor,
    val permissionController: PermissionsController,
    private val externalLaunchRepository: ExternalLaunchRepository,
    private val appComponentsProvider: AppComponentsProvider,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    private val pendingProjection = PendingProjectionGrant<Unit>()
    val projectionGrant = pendingProjection.grant
    var resolvedAction: ResolvedLocalePluginAction? = null
        private set
    var smartLaunchJob: Job? = null
        private set

    suspend fun resolve(configurationJson: String?): ResolvedLocalePluginAction? {
        val configuration = codec.decode(configurationJson) ?: return null
        return try {
            executor.resolve(configuration).also { resolvedAction = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not resolve the Tasker launch", error)
            null
        }
    }

    fun requestPermissions(
        activity: Context,
        onAllGranted: () -> Unit,
        onMandatoryDenied: () -> Unit,
        resumeExisting: Boolean,
    ) {
        permissionController.startPermissionsUiFlow(
            activity = activity,
            permissions = listOf(
                PermissionOverlay(),
                PermissionAccessibilityService(
                    componentName = appComponentsProvider.macrionServiceComponentName,
                    isServiceRunning = { externalLaunchRepository.isAccessibilityServiceStarted() },
                ),
            ),
            onAllGranted = onAllGranted,
            onMandatoryDenied = onMandatoryDenied,
            resumeExisting = resumeExisting,
        )
    }

    fun launchDumb(action: ResolvedLocalePluginAction.LaunchDumb) = executor.launchDumb(action)

    fun storeProjectionGrant(resultCode: Int, data: Intent) {
        pendingProjection.record(Unit, resultCode, data)
    }

    fun launchGrantedSmartScenario(
        grant: PendingProjectionGrant.Grant<Unit>,
        action: ResolvedLocalePluginAction.LaunchSmart,
        autoRun: () -> Boolean,
    ): Boolean {
        if (!pendingProjection.consume(grant)) return false
        smartLaunchJob = executor.launchSmart(grant.resultCode, grant.data, action, autoRun = autoRun())
        return true
    }

    fun executeStop() = executor.executeStop()

    fun executeRunCurrent() = executor.executeRunCurrent()

    fun isEntireScreenCaptureForced(): Boolean = settingsRepository.isEntireScreenCaptureForced()
}

private const val TAG = "LocalePluginExecution"
