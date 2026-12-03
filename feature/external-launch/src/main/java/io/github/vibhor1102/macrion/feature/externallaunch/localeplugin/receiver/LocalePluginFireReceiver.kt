/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.receiver

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.StringRes
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main
import io.github.vibhor1102.macrion.feature.externallaunch.R
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginActionExecutor
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginCommandAdmission
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfiguration
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfigurationCodec
import io.github.vibhor1102.macrion.core.common.actions.external.LocalePluginProtocol
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginDeviceState
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginDirectLaunchTracker
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginLaunchFailureStore
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginOperation
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.ResolvedLocalePluginAction
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.notification.LocalePluginNotificationController
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.ui.LocalePluginExecutionActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import io.github.vibhor1102.macrion.core.ui.R as UiR

@AndroidEntryPoint
class LocalePluginFireReceiver : BroadcastReceiver() {

    @Inject internal lateinit var codec: LocalePluginConfigurationCodec
    @Inject internal lateinit var executor: LocalePluginActionExecutor
    @Inject internal lateinit var notifications: LocalePluginNotificationController
    @Inject internal lateinit var deviceState: LocalePluginDeviceState
    @Inject internal lateinit var directLaunchTracker: LocalePluginDirectLaunchTracker
    @Inject internal lateinit var launchFailureStore: LocalePluginLaunchFailureStore
    @Inject internal lateinit var commandAdmission: LocalePluginCommandAdmission
    @Inject @Dispatcher(Main) internal lateinit var mainDispatcher: CoroutineDispatcher
    @Inject @Dispatcher(IO) internal lateinit var ioDispatcher: CoroutineDispatcher

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LocalePluginProtocol.ACTION_FIRE_SETTING) return
        val pendingResult = goAsync()
        // Enter the shared admission queue on the broadcast thread, before any async verification.
        CoroutineScope(mainDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                handleFire(context, LocalePluginProtocol.readConfigurationJson(intent))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not handle the Tasker command", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    internal suspend fun handleFire(context: Context, configurationJson: String?) {
        val command = commandAdmission.inArrivalOrder {
            val configuration = withContext(ioDispatcher) { codec.decode(configurationJson) }
            if (configuration == null || configurationJson == null) {
                notifications.showError(R.string.locale_plugin_error_invalid)
                return@inArrivalOrder null
            }

            when (configuration.operation) {
                LocalePluginOperation.STOP -> {
                    directLaunchTracker.stopPendingLaunches()
                    notifications.cancelLaunchFallback()
                    executor.executeStop()
                    // Clear the stopped request on disk before admitting a newer launch.
                    launchFailureStore.clearPendingLaunches { true }
                    null
                }
                LocalePluginOperation.RUN_CURRENT -> {
                    runCurrent()
                    null
                }
                LocalePluginOperation.LAUNCH -> {
                    val requestId = UUID.randomUUID().toString()
                    directLaunchTracker.registerLaunch(requestId)
                    AdmittedLaunch(configurationJson, configuration, requestId)
                }
            }
        }

        if (command != null) resolveAndLaunch(context, command)
    }

    private fun runCurrent() {
        val awaitingId = directLaunchTracker.getAwaitingProjectionRequestId()
        if (awaitingId != null) {
            Log.i(TAG, "RunCurrent received while awaiting media projection for $awaitingId; armed auto-run")
            directLaunchTracker.markAutoRunPending(awaitingId)
        } else {
            notifications.cancelLaunchFallback()
            executor.executeRunCurrent()
        }
    }

    private suspend fun resolveAndLaunch(context: Context, launch: AdmittedLaunch) {
        val (configurationJson, configuration, requestId) = launch
        val action = try {
            executor.resolve(configuration)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not look up the Tasker scenario", error)
            reportLaunchProblem(requestId, UiR.string.toast_scenario_launch_failed)
            return
        }
        if (!directLaunchTracker.isLatest(requestId)) return

        val scenarioName = action?.scenarioName
        if (scenarioName == null) {
            reportLaunchProblem(requestId, R.string.locale_plugin_error_missing_scenario)
            return
        }

        launchFailureStore.markLaunchPending(requestId) { directLaunchTracker.isLatest(requestId) }
        if (!directLaunchTracker.isLatest(requestId)) return

        if (deferForOpenScenarioConfiguration(configurationJson, scenarioName, requestId)) return

        val launched = when (action) {
            is ResolvedLocalePluginAction.LaunchDumb -> {
                if (executor.areBasePermissionsReady(context)) {
                    executor.launchDumb(action)
                    true
                } else false
            }
            is ResolvedLocalePluginAction.LaunchSmart -> executor.launchSmartWithCurrentProjection(action)
            else -> error("Scenario resolution returned a command without a launch target")
        }
        if (!directLaunchTracker.isLatest(requestId)) return
        if (launched) {
            notifications.cancelLaunchFallback()
            return
        }
        requestUserCompletion(context, configurationJson, scenarioName, requestId)
    }

    private suspend fun reportLaunchProblem(requestId: String, @StringRes message: Int) {
        if (!directLaunchTracker.isLatest(requestId)) return
        notifications.cancelLaunchFallback()
        notifications.showError(message)
        launchFailureStore.clearPendingLaunches { directLaunchTracker.isLatest(requestId) }
    }

    /**
     * Do not replace a scenario while the user is editing it. The notification is an explicit,
     * user-controlled way to apply the requested launch after they finish their work.
     */
    private suspend fun deferForOpenScenarioConfiguration(
        configurationJson: String,
        scenarioName: String,
        requestId: String,
    ): Boolean {
        if (!executor.isScenarioConfigurationOpen()) return false

        Log.i(TAG, "Using notification fallback because the user is editing the current scenario")
        showPendingLaunchFallback(configurationJson, scenarioName, requestId)
        return true
    }

    private suspend fun requestUserCompletion(
        context: Context,
        configurationJson: String,
        scenarioName: String,
        requestId: String,
    ) {
        if (directLaunchTracker.hasAnotherInFlightRequest(requestId)) {
            Log.i(TAG, "Using notification fallback because another Locale launch is awaiting completion")
            showPendingLaunchFallback(configurationJson, scenarioName, requestId)
            return
        }

        if (!deviceState.canAttemptDirectLaunch()) {
            Log.i(TAG, "Using notification fallback because the device is locked or not interactive")
            showPendingLaunchFallback(configurationJson, scenarioName, requestId)
            return
        }

        directLaunchTracker.markDirectLaunchPending(requestId)
        if (!tryStartExecutionActivity(context, configurationJson, requestId)) {
            Log.w(TAG, "Direct Locale launch could not be sent; using notification fallback")
            showDirectLaunchFallback(configurationJson, scenarioName, requestId)
            return
        }

        delay(DIRECT_LAUNCH_FALLBACK_DELAY_MS)
        if (!directLaunchTracker.consumeOpened(requestId) && directLaunchTracker.isLatest(requestId)) {
            Log.w(TAG, "Direct Locale launch did not open in time; using notification fallback")
            showDirectLaunchFallback(configurationJson, scenarioName, requestId)
        }
    }

    private suspend fun showDirectLaunchFallback(
        configurationJson: String,
        scenarioName: String,
        requestId: String,
    ) {
        if (!directLaunchTracker.isLatest(requestId)) return
        Log.i(TAG, "Recording failed direct launch and showing notification fallback")
        // No Activity acknowledgement will arrive for this attempt in the normal fallback case.
        // Remove it from the tracker now so repeated blocked launches cannot grow the pending set.
        // A late Activity can still clear the persisted warning using its request id.
        directLaunchTracker.abandon(requestId)
        showPendingLaunchFallback(configurationJson, scenarioName, requestId, failed = true)
    }

    private suspend fun showPendingLaunchFallback(
        configurationJson: String,
        scenarioName: String,
        requestId: String,
        failed: Boolean = false,
    ) {
        launchFailureStore.replacePendingLaunchWithFallback(requestId, failed) {
            directLaunchTracker.isLatest(requestId)
        }
        if (directLaunchTracker.isLatest(requestId)) {
            notifications.showLaunchFallback(configurationJson, scenarioName, requestId)
        }
    }

    private fun tryStartExecutionActivity(
        context: Context,
        configurationJson: String,
        requestId: String,
    ): Boolean =
        runCatching {
            PendingIntent.getActivity(
                context,
                requestId.hashCode(),
                LocalePluginExecutionActivity.createIntent(context, configurationJson, requestId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ).send(
                context,
                0,
                null,
                null,
                null,
                null,
                backgroundActivityStartOptions(),
            )
        }.onFailure { throwable ->
            Log.w(TAG, "Can't directly open Locale plugin execution activity", throwable)
        }.isSuccess

    private data class AdmittedLaunch(
        val configurationJson: String,
        val configuration: LocalePluginConfiguration,
        val requestId: String,
    )

    @Suppress("DEPRECATION") // Android 14–15 require this compatibility mode; Android 16 uses ALLOW_ALWAYS.
    private fun backgroundActivityStartOptions(): Bundle? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            return ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS,
                )
            }.toBundle()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                )
            }.toBundle()
        }

        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ActivityOptions.makeBasic().apply {
                setPendingIntentBackgroundActivityLaunchAllowed(true)
            }.toBundle()
        }

        return null
    }
}

private const val DIRECT_LAUNCH_FALLBACK_DELAY_MS = 1500L
private const val TAG = "LocalePluginFireReceiver"
