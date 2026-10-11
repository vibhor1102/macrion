/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.content.ComponentName
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationListener
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import io.github.vibhor1102.macrion.feature.notifications.R as NotificationR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SharedServiceNotificationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val listener = mockk<ServiceNotificationListener>(relaxed = true)
    private val settings = mockk<SettingsRepository>()
    private val components = mockk<AppComponentsProvider>()
    private val advancedId = NotificationIds.ADVANCED_FOREGROUND_SERVICE_NOTIFICATION_ID

    @Before
    fun setup() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        every { components.scenarioActivityComponentName } returns ComponentName(context.packageName, "Home")
        every { settings.isLegacyNotificationUiEnabled() } returns false
    }

    private fun controller(id: Int = advancedId, callbacks: ServiceNotificationListener = listener) =
        ServiceNotificationController(context, settings, components, callbacks, notificationId = id)

    @Test
    fun `Smart and Advanced build the same custom layout and channel`() {
        val smart = controller(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID)
        val advanced = controller()
        val a = smart.createNotification(context, "Smart", false, true)
        val b = advanced.createNotification(context, "Advanced", false, true)
        assertNotNull(a.contentView)
        assertNotNull(b.contentView)
        assertEquals(a.contentView.layoutId, b.contentView.layoutId)
        assertEquals(a.bigContentView.layoutId, b.bigContentView.layoutId)
        assertEquals(a.channelId, b.channelId)
        assertTrue(b.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(components.scenarioActivityComponentName, shadowOf(b.contentIntent).savedIntent.component)
        smart.destroyNotification(); advanced.destroyNotification()
    }

    @Test
    fun `legacy setting applies the existing actions to Advanced`() {
        every { settings.isLegacyNotificationUiEnabled() } returns true
        val controller = controller()
        val initial = controller.createNotification(context, "Farm", false, true)
        assertNull(initial.contentView)
        assertEquals(listOf(NotificationR.string.notification_button_play, NotificationR.string.notification_button_hide,
            NotificationR.string.notification_button_close_macro).map(context::getString), initial.labels())
        controller.updateNotification(context, true, false)
        val running = current()
        assertEquals(listOf(NotificationR.string.notification_button_stop_run, NotificationR.string.notification_button_show,
            NotificationR.string.notification_button_close_macro).map(context::getString), running.labels())
        running.actions[0].actionIntent.send()
        running.actions[1].actionIntent.send()
        running.actions[2].actionIntent.send()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { listener.onPause() }
        verify(exactly = 1) { listener.onShow() }
        verify(exactly = 1) { listener.onStop() }
        controller.destroyNotification()
    }

    @Test
    fun `handoff keeps updates separate and unregisters the previous action owner`() {
        every { settings.isLegacyNotificationUiEnabled() } returns true
        val smartListener = mockk<ServiceNotificationListener>(relaxed = true)
        val smart = controller(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID, smartListener)
        val advanced = controller()
        manager.notify(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID, smart.createNotification(context, "Smart", false, true))
        manager.notify(advancedId, advanced.createNotification(context, "Advanced", false, true))
        smart.destroyNotification()
        advanced.updateScenarioName(context, "Farm")
        assertTrue(current().extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("Farm"))
        assertTrue(shadowOf(manager).getNotification(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID)
            .extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("Smart"))
        current().actions[0].actionIntent.send()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { listener.onPlay() }
        verify(exactly = 0) { smartListener.onPlay() }
        advanced.destroyNotification()
        current().actions[0].actionIntent.send()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { listener.onPlay() }
    }

    @Test
    fun `destroyed controller cannot post another update`() {
        val controller = controller()
        controller.createNotification(context, "Farm", false, true)
        controller.destroyNotification()
        controller.updateNotification(context, true, false)
        controller.updateScenarioName(context, "Stale")
        assertNull(shadowOf(manager).getNotification(advancedId))
    }

    private fun current(): Notification = checkNotNull(shadowOf(manager).getNotification(advancedId))
    private fun Notification.labels(): List<String> = actions.map { it.title.toString() }
}
