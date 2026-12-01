/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.notifications.receivers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

import io.github.vibhor1102.macrion.core.base.SafeBroadcastReceiver
import io.github.vibhor1102.macrion.feature.notifications.model.ServiceNotificationAction
import io.github.vibhor1102.macrion.feature.notifications.model.getAllActionsBroadcastIntentFilter
import io.github.vibhor1102.macrion.feature.notifications.model.toServiceNotificationAction


internal class NotificationActionsReceiver(
    private val activeActionScope: () -> Uri?,
    private val onReceived: (ServiceNotificationAction) -> Unit,
): SafeBroadcastReceiver(getAllActionsBroadcastIntentFilter()) {

    override fun onReceive(context: Context, intent: Intent) {
        val scope = activeActionScope() ?: return
        if (intent.data != scope) return

        intent.toServiceNotificationAction()?.let { action ->
            Log.i(TAG, "Notification action received: ${intent.action}")
            onReceived(action)
        }
    }
}

private const val TAG = "NotificationActionsReceiver"