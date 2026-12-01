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
package io.github.vibhor1102.macrion.feature.notifications.model

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.feature.notifications.R
import java.util.UUID


internal sealed class ServiceNotificationAction {

    abstract val textRes: Int
    abstract val iconRes: Int

    data object Play : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_play
        override val iconRes: Int = R.drawable.ic_notification_play_arrow

    }

    data object Pause : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_pause
        override val iconRes: Int = R.drawable.ic_notification_pause

    }

    data object Show : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_show
        override val iconRes: Int = R.drawable.ic_notification_visible_off

    }

    data object Hide : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_hide
        override val iconRes: Int = R.drawable.ic_notification_visible_on

    }

    data object Config : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_config
        override val iconRes: Int = R.drawable.ic_notification_settings_filled

    }

    data object Switch : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_switch
        override val iconRes: Int = R.drawable.ic_notification_swap_horiz
    }

    data object Stop : ServiceNotificationAction() {
        override val textRes: Int = R.string.notification_button_stop
        override val iconRes: Int = R.drawable.ic_notification_cancel

    }

    data object Dismiss : ServiceNotificationAction() {
        override val textRes: Int = 0
        override val iconRes: Int = 0
    }
}

internal sealed class NotificationActionPendingIntent {
    data class Broadcast(val action: String) : NotificationActionPendingIntent()
    data class Activity(val componentName: ComponentName) : NotificationActionPendingIntent()
}

internal fun getAllActionsBroadcastIntentFilter(): IntentFilter =
    IntentFilter().apply {
        addDataScheme(NOTIFICATION_ACTION_SCHEME)
        addAction(ServiceNotificationAction.Play.getBroadcastAction())
        addAction(ServiceNotificationAction.Pause.getBroadcastAction())
        addAction(ServiceNotificationAction.Show.getBroadcastAction())
        addAction(ServiceNotificationAction.Hide.getBroadcastAction())
        addAction(ServiceNotificationAction.Switch.getBroadcastAction())
        addAction(ServiceNotificationAction.Stop.getBroadcastAction())
        addAction(ServiceNotificationAction.Dismiss.getBroadcastAction())
    }

internal fun Intent.toServiceNotificationAction(): ServiceNotificationAction? =
    when (action) {
        ServiceNotificationAction.Play.getBroadcastAction() -> ServiceNotificationAction.Play
        ServiceNotificationAction.Pause.getBroadcastAction() -> ServiceNotificationAction.Pause
        ServiceNotificationAction.Show.getBroadcastAction() -> ServiceNotificationAction.Show
        ServiceNotificationAction.Hide.getBroadcastAction() -> ServiceNotificationAction.Hide
        ServiceNotificationAction.Switch.getBroadcastAction() -> ServiceNotificationAction.Switch
        ServiceNotificationAction.Stop.getBroadcastAction() -> ServiceNotificationAction.Stop
        ServiceNotificationAction.Dismiss.getBroadcastAction() -> ServiceNotificationAction.Dismiss
        else -> null
    }

internal fun newNotificationActionScope(): Uri =
    Uri.fromParts(NOTIFICATION_ACTION_SCHEME, UUID.randomUUID().toString(), null)

internal fun ServiceNotificationAction.getPendingIntent(
    context: Context,
    appComponentsProvider: AppComponentsProvider,
    actionScope: Uri,
): PendingIntent =
    when (val intent = getIntent(appComponentsProvider)) {
        is NotificationActionPendingIntent.Activity ->
            PendingIntent.getActivity(
                context,
                0,
                Intent.makeMainActivity(intent.componentName),
                PendingIntent.FLAG_IMMUTABLE,
            )

        is NotificationActionPendingIntent.Broadcast ->
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(intent.action).setPackage(context.packageName).setData(actionScope),
                PendingIntent.FLAG_IMMUTABLE,
            )
    }


private fun ServiceNotificationAction.getIntent(appComponentsProvider: AppComponentsProvider): NotificationActionPendingIntent =
    when (this) {
        ServiceNotificationAction.Play -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Pause -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Show -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Hide -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Stop -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Switch -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Dismiss -> NotificationActionPendingIntent.Broadcast(getBroadcastAction())
        ServiceNotificationAction.Config -> NotificationActionPendingIntent.Activity(appComponentsProvider.scenarioActivityComponentName)
    }

private fun ServiceNotificationAction.getBroadcastAction(): String =
    when (this) {
        ServiceNotificationAction.Play -> "io.github.vibhor1102.macrion.PLAY"
        ServiceNotificationAction.Pause -> "io.github.vibhor1102.macrion.PAUSE"
        ServiceNotificationAction.Show -> "io.github.vibhor1102.macrion.SHOW"
        ServiceNotificationAction.Hide -> "io.github.vibhor1102.macrion.HIDE"
        ServiceNotificationAction.Switch -> "io.github.vibhor1102.macrion.SWITCH"
        ServiceNotificationAction.Stop -> "io.github.vibhor1102.macrion.STOP"
        ServiceNotificationAction.Dismiss -> "io.github.vibhor1102.macrion.DISMISS"
        ServiceNotificationAction.Config -> throw IllegalArgumentException("This action doesn't use broadcasts")
    }

private const val NOTIFICATION_ACTION_SCHEME = "macrion-notification"
