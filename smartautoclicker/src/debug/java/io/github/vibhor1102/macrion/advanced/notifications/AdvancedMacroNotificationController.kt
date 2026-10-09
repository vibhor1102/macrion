/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofState
import io.github.vibhor1102.macrion.core.ui.utils.notificationIconResId

/** One ongoing notification belongs to capture ownership, rather than one individual Python run. */
internal class AdvancedMacroNotificationController(context: Context) {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)
    private var displayed: Pair<AdvancedMacroNotificationState, String>? = null

    /** Always returns a foreground notification, even when Android suppresses its drawer delivery. */
    fun create(state: OverlayMacroProofState, sessionToken: String): Notification {
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.advanced_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ))
        val model = state.toNotificationState()
        displayed = model to sessionToken
        return build(model, sessionToken)
    }

    @SuppressLint("MissingPermission")
    fun update(state: OverlayMacroProofState, sessionToken: String) {
        val previous = displayed ?: return
        val model = state.toNotificationState()
        val next = model to sessionToken
        if (next == previous) return
        displayed = next
        // Keep foreground metadata current even when Android hides it from the drawer.
        manager.notify(NOTIFICATION_ID, build(model, sessionToken))
    }

    fun destroy() {
        displayed = null
        manager.cancel(NOTIFICATION_ID)
    }

    private fun build(state: AdvancedMacroNotificationState, sessionToken: String): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(notificationIconResId())
            .setContentTitle(state.macroName.ifBlank { context.getString(R.string.advanced_notification_unnamed) })
            .setContentText(context.getString(when (state.phase) {
                AdvancedMacroNotificationPhase.LOADING -> R.string.advanced_notification_loading
                AdvancedMacroNotificationPhase.RUNNING -> R.string.advanced_notification_running
                AdvancedMacroNotificationPhase.STOPPING -> R.string.advanced_notification_stopping
                AdvancedMacroNotificationPhase.CLOSING -> R.string.advanced_notification_closing
                AdvancedMacroNotificationPhase.UNLOADED, AdvancedMacroNotificationPhase.READY ->
                    R.string.advanced_notification_loaded
            }))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)

        state.macroId?.let { macroId ->
            builder.setContentIntent(AdvancedMacroNotificationIntents.contentPendingIntent(context, macroId, sessionToken))
            state.actions.forEach { action ->
                val (icon, label) = when (action) {
                    AdvancedMacroNotificationAction.PLAY -> R.drawable.ic_play_arrow to R.string.advanced_notification_play
                    AdvancedMacroNotificationAction.STOP_RUN -> R.drawable.ic_stop to R.string.advanced_notification_stop
                    AdvancedMacroNotificationAction.CLOSE_OVERLAY -> R.drawable.ic_cancel to R.string.advanced_notification_close
                }
                builder.addAction(icon, context.getString(label),
                    AdvancedMacroNotificationIntents.actionPendingIntent(context, macroId, sessionToken, action))
            }
        }
        return builder.build()
    }

    companion object {
        // Accessibility uses 1, diagnostic screen capture uses 2, user action notifications start at 100.
        const val NOTIFICATION_ID = 3
        private const val CHANNEL_ID = "macrion_advanced_overlay"
    }
}
