/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import io.github.vibhor1102.macrion.core.ui.utils.notificationIconResId
import io.github.vibhor1102.macrion.feature.notifications.model.SERVICE_CHANNEL_ID
import io.github.vibhor1102.macrion.feature.notifications.model.createMacrionServiceNotificationChannel

/** Connection sessions share Macrion's service channel and icon, without scenario playback actions. */
fun createDeviceConnectionNotification(context: Context, title: String, disconnectLabel: String,
    disconnect: PendingIntent, openApp: PendingIntent?): Notification {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(createMacrionServiceNotificationChannel(context))
    return NotificationCompat.Builder(context, SERVICE_CHANNEL_ID)
        .setSmallIcon(notificationIconResId()).setContentTitle(title).setContentIntent(openApp)
        .setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
        .addAction(0, disconnectLabel, disconnect).build()
}
