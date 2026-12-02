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
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.vibhor1102.macrion.core.common.permissions.PermissionUiState
import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.display.recorder.MediaProjectionRequest
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.externallaunch.R
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginDirectLaunchTracker
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginLaunchFailureStore
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.ResolvedLocalePluginAction
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.notification.LocalePluginNotificationController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class LocalePluginExecutionActivity : ComponentActivity() {

    companion object {
        private const val STATE_PROJECTION_REQUESTED = "taskerProjectionRequested"

        private const val EXTRA_CONFIGURATION_JSON =
            "io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.CONFIGURATION_JSON"
        private const val EXTRA_REQUEST_ID =
            "io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.REQUEST_ID"
        private const val EXTRA_FROM_FALLBACK =
            "io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.FROM_FALLBACK"

        fun createIntent(
            context: Context,
            configurationJson: String,
            requestId: String? = null,
        ): Intent =
            Intent(context, LocalePluginExecutionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_CONFIGURATION_JSON, configurationJson)
                .apply {
                    requestId?.let { putExtra(EXTRA_REQUEST_ID, it) }
                }

        fun createFallbackIntent(
            context: Context,
            configurationJson: String,
            requestId: String,
        ): Intent =
            createIntent(context, configurationJson, requestId)
                .putExtra(EXTRA_FROM_FALLBACK, true)
    }

    @Inject internal lateinit var notifications: LocalePluginNotificationController
    @Inject internal lateinit var directLaunchTracker: LocalePluginDirectLaunchTracker
    @Inject internal lateinit var launchFailureStore: LocalePluginLaunchFailureStore
    private val viewModel: LocalePluginExecutionViewModel by viewModels()
    private val mediaProjectionRequest = MediaProjectionRequest()
    private var configurationJson: String? = null
    private var requestId: String? = null
    private var launchedFromFallback = false
    private var projectionRequested = false
    private var isRecreated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isRecreated = savedInstanceState != null
        projectionRequested = savedInstanceState?.getBoolean(STATE_PROJECTION_REQUESTED) == true
        configurationJson = intent.getStringExtra(EXTRA_CONFIGURATION_JSON)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
        launchedFromFallback = intent.getBooleanExtra(EXTRA_FROM_FALLBACK, false)
        setContent {
            MacrionTheme {
                PermissionsHost(viewModel.permissionController)
            }
        }
        mediaProjectionRequest.registerForActivityResult(this)
        if (projectionRequested && viewModel.projectionGrant.value == null && viewModel.smartLaunchJob == null) {
            bindProjectionResult(launchRequest = false)
        }
        // Rebind before ActivityResult can deliver an in-flight permission response to the old callbacks.
        val permissionAction = viewModel.resolvedAction
        if (isRecreated && permissionAction != null && isCurrentRequest() &&
            viewModel.permissionController.uiState.value != PermissionUiState.Idle
        ) {
            handleResolvedAction(permissionAction)
        } else {
            handleLaunchIntent()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PROJECTION_REQUESTED, projectionRequested)
        super.onSaveInstanceState(outState)
    }

    private fun handleLaunchIntent() {
        lifecycleScope.launch {
            val accepted = requestId?.let { claimLaunch(it) } ?: true
            if (!accepted) {
                finishAndRemoveTask()
                return@launch
            }

            requestId?.let { id ->
                notifications.cancelLaunchFallback()
                launchFailureStore.consumeLaunchPending(id)
                launchFailureStore.consumeFallbackPending(id)
                if (!launchedFromFallback) launchFailureStore.clearDirectLaunchFailure(id)
            }
            val startedLaunch = viewModel.smartLaunchJob
            if (startedLaunch != null) {
                startedLaunch.join()
                close()
            } else {
                handleResolvedAction(viewModel.resolve(configurationJson))
            }
        }
    }

    private suspend fun claimLaunch(id: String): Boolean {
        val claimed = if (launchedFromFallback) {
            directLaunchTracker.claimFallbackLaunch(id)
        } else {
            directLaunchTracker.claimDirectLaunch(id)
        }
        if (claimed || !directLaunchTracker.canRecoverLaunch()) return claimed

        val stored = (launchedFromFallback && launchFailureStore.consumeFallbackPending(id)) ||
            launchFailureStore.consumeLaunchPending(id)
        return stored && directLaunchTracker.claimRecoveredLaunch(id)
    }

    private fun handleResolvedAction(action: ResolvedLocalePluginAction?) {
        if (!isCurrentRequest()) {
            close()
            return
        }
        when (action) {
            null -> fail(R.string.locale_plugin_error_invalid)
            ResolvedLocalePluginAction.Stop -> {
                viewModel.executeStop()
                close()
            }
            ResolvedLocalePluginAction.RunCurrent -> {
                viewModel.executeRunCurrent()
                close()
            }
            is ResolvedLocalePluginAction.LaunchDumb -> requestPermissions {
                if (isCurrentRequest()) {
                    viewModel.launchDumb(action)
                    close()
                }
            }
            is ResolvedLocalePluginAction.LaunchSmart -> handleSmartAction(action)
        }
    }

    private fun handleSmartAction(action: ResolvedLocalePluginAction.LaunchSmart) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val startedLaunch = viewModel.smartLaunchJob
                if (startedLaunch != null) {
                    startedLaunch.join()
                    close()
                    return@repeatOnLifecycle
                }

                val grant = viewModel.projectionGrant.filterNotNull().first()
                if (!isCurrentRequest()) {
                    close()
                    return@repeatOnLifecycle
                }
                if (viewModel.launchGrantedSmartScenario(grant, action, ::consumeAutoRun)) {
                    // Keep the consent initiator visible until the service is promoted.
                    viewModel.smartLaunchJob?.join()
                    close()
                }
            }
        }

        if (projectionRequested || viewModel.projectionGrant.value != null) return
        requestPermissions {
            val id = requestId
            if (!launchedFromFallback && id != null) directLaunchTracker.markAwaitingProjection(id)
            bindProjectionResult(launchRequest = true)
        }
    }

    private fun bindProjectionResult(launchRequest: Boolean) {
        projectionRequested = true
        mediaProjectionRequest.showMediaProjectionWarning(
            context = this,
            forceEntireScreen = viewModel.isEntireScreenCaptureForced(),
            onSuccess = viewModel::storeProjectionGrant,
            onFailure = {
                projectionRequested = false
                consumeAutoRun()
                close()
            },
            onError = {
                projectionRequested = false
                handleProjectionLaunchError()
            },
            launchRequest = launchRequest,
        )
    }

    private fun consumeAutoRun(): Boolean =
        requestId?.let(directLaunchTracker::consumeAutoRun) ?: false

    private fun requestPermissions(onGranted: () -> Unit) {
        viewModel.requestPermissions(
            activity = this,
            onAllGranted = { if (isCurrentRequest()) onGranted() else close() },
            onMandatoryDenied = {
                if (isCurrentRequest()) fail(R.string.locale_plugin_error_permissions)
                else close()
            },
            resumeExisting = isRecreated,
        )
    }

    private fun fail(messageRes: Int) {
        notifications.showError(messageRes)
        close()
    }

    private fun handleProjectionLaunchError() {
        val id = requestId
        directLaunchTracker.clearAwaitingProjection(id)
        id?.let { directLaunchTracker.consumeAutoRun(it) }
        val configuration = configurationJson
        val action = viewModel.resolvedAction as? ResolvedLocalePluginAction.LaunchSmart
        if (!isCurrentRequest()) {
            close()
            return
        }
        if (launchedFromFallback || id == null || configuration == null || action == null) {
            fail(R.string.locale_plugin_error_projection)
            return
        }

        lifecycleScope.launch {
            launchFailureStore.markProjectionLaunchFailed(id) { directLaunchTracker.isCurrentExecution(id) }
            if (directLaunchTracker.isCurrentExecution(id)) {
                notifications.showLaunchFallback(configuration, action.scenario.name, id)
            }
            close()
        }
    }

    override fun onDestroy() {
        // A back press or system finish does not necessarily reach close(). Do not leave the
        // process-wide launch serializer stuck after this translucent helper disappears.
        if (!isChangingConfigurations) directLaunchTracker.markExecutionClosed(requestId)
        super.onDestroy()
    }

    private fun close() {
        directLaunchTracker.markExecutionClosed(requestId)
        finishAndRemoveTask()
    }

    private fun isCurrentRequest(): Boolean =
        !isFinishing && !isDestroyed && (requestId == null || directLaunchTracker.isCurrentExecution(requestId))
}
