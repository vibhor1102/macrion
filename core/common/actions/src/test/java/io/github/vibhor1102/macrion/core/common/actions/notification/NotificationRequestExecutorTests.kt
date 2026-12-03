/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.notification

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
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

        val first = request(actionId = 1, eventId = 1, title = "First", groupName = "Event")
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

        executor.postNotification(first.copy(actionId = Identifier(databaseId = 2), eventId = Identifier(databaseId = 2), title = "Next", groupName = "New event"))
        runCurrent()
        assertEquals(setOf("Next", "New event", "Service"), manager.titles())
    }

    @Test
    fun eventsWithTheSameNameKeepTheirOwnNotificationGroups() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val executor = NotificationRequestExecutor(context, NotificationIds(), StandardTestDispatcher(testScheduler))
        executor.init(context)
        val first = request(actionId = 1, eventId = 1, title = "First", groupName = "Shared name")
        val second = first.copy(actionId = Identifier(databaseId = 2), eventId = Identifier(databaseId = 2), title = "Second")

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

    @Test
    fun draftNotificationsHaveDistinctActionsAndDoNotJoinSavedEvents() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val executor = NotificationRequestExecutor(context, NotificationIds(), StandardTestDispatcher(testScheduler))
        executor.init(context)
        val saved = request(actionId = 1, eventId = 1, title = "Saved action", groupName = "Shared name")
        val firstDraft = saved.copy(
            actionId = Identifier(tempId = 1),
            eventId = Identifier(tempId = 1),
            title = "First draft action",
        )
        val secondDraft = firstDraft.copy(actionId = Identifier(tempId = 2), title = "Second draft action")

        executor.postNotification(saved)
        executor.postNotification(firstDraft)
        executor.postNotification(secondDraft)
        runCurrent()

        val groups = manager.activeNotifications.map { it.notification }.groupBy { it.group }
        assertEquals(2, groups.size)
        val savedGroup = groups.getValue("macrion.action.event.1")
        assertEquals(setOf("Saved action", "Shared name"), savedGroup.map { it.title() }.toSet())
        val draftGroup = groups.values.single { it != savedGroup }
        assertEquals(setOf("First draft action", "Second draft action", "Shared name"), draftGroup.map { it.title() }.toSet())
    }

    private fun request(actionId: Long, eventId: Long, title: String, groupName: String) =
        ActionNotificationRequest(
            actionId = Identifier(databaseId = actionId),
            eventId = Identifier(databaseId = eventId),
            title = title,
            message = "",
            groupName = groupName,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        )

    private fun Notification.title(): String? = extras.getString(Notification.EXTRA_TITLE)

    private fun NotificationManager.titles(): Set<String?> =
        activeNotifications.map { it.notification.title() }.toSet()
}
