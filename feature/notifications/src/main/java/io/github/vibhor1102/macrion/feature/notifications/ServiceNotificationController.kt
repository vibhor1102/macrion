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
package io.github.vibhor1102.macrion.feature.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log

import androidx.core.app.NotificationManagerCompat
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider

import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.core.base.notifications.hasNotificationPostingPermission
import io.github.vibhor1102.macrion.feature.notifications.model.SERVICE_CHANNEL_ID
import io.github.vibhor1102.macrion.feature.notifications.model.ServiceNotificationState
import io.github.vibhor1102.macrion.feature.notifications.model.createMacrionServiceNotificationChannel
import io.github.vibhor1102.macrion.feature.notifications.model.newNotificationActionScope
import io.github.vibhor1102.macrion.feature.notifications.receivers.NightModeReceiver
import io.github.vibhor1102.macrion.feature.notifications.receivers.NotificationActionsReceiver
import io.github.vibhor1102.macrion.feature.notifications.ui.ServiceNotificationBuilder
import io.github.vibhor1102.macrion.feature.notifications.ui.newServiceNotificationBuilder


class ServiceNotificationController(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val appComponentsProvider: AppComponentsProvider,
    listener: ServiceNotificationListener,
) {

    private val notificationManager: NotificationManagerCompat =
        NotificationManagerCompat.from(context)
    private var notificationActionScope: Uri? = null
    private val notificationActionReceiver: NotificationActionsReceiver =
        NotificationActionsReceiver({ notificationActionScope }, listener::notifyAction)
    private val nightModeReceiver: NightModeReceiver =
        NightModeReceiver(::updateNotification)

    private var notificationState: ServiceNotificationState? = null
    private var lastDeliveredState: ServiceNotificationState? = null
    private var notificationBuilder: ServiceNotificationBuilder? = null


    fun createNotification(context: Context, scenarioName: String?, isRunning: Boolean, isMenuVisible: Boolean): Notification {
        Log.i(TAG, "Create notification")

        nightModeReceiver.register(context)
        notificationActionReceiver.register(context, exported = false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(createMacrionServiceNotificationChannel(context))
        }

        val state = ServiceNotificationState(
            scenarioName = scenarioName ?: "",
            isScenarioRunning = isRunning,
            isMenuVisible = isMenuVisible,
            isNightMode = nightModeReceiver.isNightModeEnabled,
        )

        val actionScope = newNotificationActionScope()
        notificationActionScope = actionScope
        notificationState = state
        // The returned Notification is delivered immediately via startForeground().
        lastDeliveredState = state
        val builder = context.newServiceNotificationBuilder(
            channelId = SERVICE_CHANNEL_ID,
            initialState = state,
            appComponentsProvider = appComponentsProvider,
            actionScope = actionScope,
            forceLegacy = settingsRepository.isLegacyNotificationUiEnabled(),
        )
        notificationBuilder = builder
        return builder.build()
    }

    fun updateNotification(context: Context, isRunning: Boolean, isMenuVisible: Boolean) {
        val state = notificationState ?: return

        updateNotificationState(
            context,
            state.copy(isScenarioRunning = isRunning, isMenuVisible = isMenuVisible)
        )
    }

    fun updateScenarioName(context: Context, scenarioName: String) {
        val state = notificationState ?: return

        updateNotificationState(
            context,
            state.copy(scenarioName = scenarioName),
        )
    }

    private fun updateNotification(context: Context, isNightModeEnabled: Boolean) {
        val state = notificationState ?: return

        updateNotificationState(
            context,
            state.copy(isNightMode = isNightModeEnabled)
        )
    }

    @SuppressLint("MissingPermission")
    private fun updateNotificationState(context: Context, state: ServiceNotificationState) {
        // Keep the model current even when Android currently suppresses notification delivery. If permission is later
        // restored, the next regular update must use the scenario name and state that were last selected.
        notificationState = state
        val builder = notificationBuilder ?: return
        if (!context.hasNotificationPostingPermission()) return
        // Compare against the last state actually accepted by notify(), not notificationState, so a suppressed
        // or failed update is still delivered once posting permission returns.
        if (state == lastDeliveredState) return

        Log.i(TAG, "Updating notification: $state")

        builder.updateState(context, state)
        try {
            notificationManager.notify(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID, builder.build())
            lastDeliveredState = state
        } catch (error: SecurityException) {
            lastDeliveredState = null
            Log.w(TAG, "Notification permission changed before the foreground update", error)
        }
    }

    fun destroyNotification() {
        notificationActionScope = null
        notificationState = null
        lastDeliveredState = null
        notificationBuilder = null
        try {
            nightModeReceiver.unregister()
        } finally {
            notificationActionReceiver.unregister()
        }

        Log.i(TAG, "Notification destroyed")
    }
}

/** Tag for logs. */
private const val TAG = "ServiceNotificationManager"
