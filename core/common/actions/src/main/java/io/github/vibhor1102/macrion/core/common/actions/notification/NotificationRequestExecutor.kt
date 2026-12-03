/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.actions.notification

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log

import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationManagerCompat.NotificationWithIdAndTag

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.core.base.notifications.hasNotificationPostingPermission
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.base.notifications.notificationIconResId

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class NotificationRequestExecutor @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val notificationIds: NotificationIds,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
) {

    private val notificationManager: NotificationManagerCompat =
        NotificationManagerCompat.from(context)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    // Access under this executor's lock so clearing IDs and pending notifications is one operation.
    private val pending = mutableMapOf<Int, Notification>()
    private var scheduledPost: Job? = null
    private var lastPostedAt: Long? = null

    fun init(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.apply {
                createActionNotificationChannelGroup(context)
                createActionNotificationChannelLow(context)
                createActionNotificationChannelDefault(context)
                createActionNotificationChannelHigh(context)
            }
        }
    }

    @Synchronized
    fun postNotification(request: ActionNotificationRequest) {
        if (!context.hasNotificationPostingPermission()) return

        val channelId = getActionNotificationChannelId(request.importance) ?: let {
            Log.w(TAG, "Invalid channel id for importance ${request.importance}")
            return
        }

        // Event names are display labels and can be shared by several events.
        val eventKey = request.eventId.tempId?.let { "draft.$it" } ?: request.eventId.databaseId.toString()
        val groupKey = "macrion.action.event.$eventKey"
        pending[notificationIds.getUserNotificationId(request.actionId)] = NotificationCompat.Builder(context, channelId)
            .setContentTitle(request.title)
            .setContentText(request.message)
            .setSmallIcon(notificationIconResId())
            .setCategory(Notification.CATEGORY_REMINDER)
            .setGroup(groupKey)
            .build()

        pending[notificationIds.getSummaryNotificationId(request.eventId)] = NotificationCompat.Builder(context, channelId)
            .setContentTitle(request.groupName)
            .setSmallIcon(notificationIconResId())
            .setGroup(groupKey)
            .setGroupSummary(true)
            .build()

        if (scheduledPost != null) return
        val wait = lastPostedAt?.let { (it + UPDATE_SPACING_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0) } ?: 0
        val post = scope.launch(start = CoroutineStart.LAZY) {
            delay(wait)
            synchronized(this@NotificationRequestExecutor) {
                if (!isActive) return@synchronized
                scheduledPost = null
                deliverPending()
            }
        }
        scheduledPost = post
        post.start()
    }

    @Synchronized
    fun clear() {
        scheduledPost?.cancel()
        scheduledPost = null
        pending.clear()
        lastPostedAt = null

        // Remove only scenario notifications, leaving the accessibility service notification alone.
        notificationIds.resetDynamicIdsCache().forEach(notificationManager::cancel)
    }

    @SuppressLint("MissingPermission")
    private fun deliverPending() {
        try {
            if (context.hasNotificationPostingPermission()) {
                notificationManager.notify(pending.map { (id, notification) -> NotificationWithIdAndTag(id, notification) })
                lastPostedAt = SystemClock.elapsedRealtime()
            }
        } catch (error: SecurityException) {
            Log.w(TAG, "Notification permission was lost before delivery", error)
        } finally {
            pending.clear()
        }
    }
}

/** Space updates to avoid Android's notification rate limit. */
private const val UPDATE_SPACING_MS = 1250L
private const val TAG = "NotificationRequestExecutor"
