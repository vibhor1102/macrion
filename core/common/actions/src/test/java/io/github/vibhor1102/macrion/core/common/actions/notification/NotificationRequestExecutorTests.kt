/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.notification

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class NotificationRequestExecutorTests {
    @Test
    fun clearingDropsDelayedPostsAndLeavesTheServiceNotification() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val executor = NotificationRequestExecutor(context, NotificationIds(), StandardTestDispatcher(testScheduler))
        executor.init(context)

        val first = ActionNotificationRequest(1, 1, "First", "", "Event", NotificationManager.IMPORTANCE_DEFAULT)
        val serviceId = NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID
        manager.notify(serviceId, NotificationCompat.Builder(context, getActionNotificationChannelId(first.importance)!!)
            .setContentTitle("Service")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build())

        executor.postNotification(first)
        runCurrent()
        assertEquals(setOf("First", "Event", "Service"), manager.titles())

        executor.postNotification(first.copy(title = "Delayed"))
        runCurrent()
        assertEquals(setOf("First", "Event", "Service"), manager.titles())

        executor.clear()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(setOf("Service"), manager.titles())

        executor.postNotification(first.copy(actionId = 2, eventId = 2, title = "Next", groupName = "New event"))
        runCurrent()
        assertEquals(setOf("Next", "New event", "Service"), manager.titles())
    }

    @Test
    fun eventsWithTheSameNameKeepTheirOwnNotificationGroups() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val executor = NotificationRequestExecutor(context, NotificationIds(), StandardTestDispatcher(testScheduler))
        executor.init(context)
        val first = ActionNotificationRequest(1, 1, "First", "", "Shared name", NotificationManager.IMPORTANCE_DEFAULT)
        val second = first.copy(actionId = 2, eventId = 2, title = "Second")

        executor.postNotification(first)
        executor.postNotification(second)
        runCurrent()

        val notifications = manager.activeNotifications.map { it.notification }
        assertEquals(
            setOf("ic_notification_vector"),
            notifications.map { context.resources.getResourceEntryName(it.smallIcon.resId) }.toSet(),
        )
        val groups = notifications.groupBy { it.group }
        assertEquals(2, groups.size)
        groups.values.forEach { group ->
            val summary = group.single { it.flags and Notification.FLAG_GROUP_SUMMARY != 0 }
            assertEquals("Shared name", summary.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(2, group.size)
        }
    }

    private fun NotificationManager.titles(): Set<String?> =
        activeNotifications.map { it.notification.extras.getString(android.app.Notification.EXTRA_TITLE) }.toSet()
}
