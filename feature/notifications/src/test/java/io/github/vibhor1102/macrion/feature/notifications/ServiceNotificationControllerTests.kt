/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class ServiceNotificationControllerTests {

    @Test
    fun previousNotificationCannotStopOrDismissTheReplacement() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val components = mockk<AppComponentsProvider> {
            every { scenarioActivityComponentName } returns ComponentName(context.packageName, "ScenarioActivity")
        }
        val settings = mockk<SettingsRepository> {
            every { isLegacyNotificationUiEnabled() } returns true
        }
        val listener = mockk<ServiceNotificationListener>(relaxed = true)
        val controller = ServiceNotificationController(context, settings, components, listener)

        val first = controller.createNotification(context, "First", isRunning = false, isMenuVisible = true)
        controller.destroyNotification()
        try {
            val replacement = controller.createNotification(
                context, "Replacement", isRunning = false, isMenuVisible = true,
            )
            assertNotEquals(first.actions.last().actionIntent, replacement.actions.last().actionIntent)

            first.actions.last().actionIntent.send()
            first.deleteIntent.send()
            shadowOf(Looper.getMainLooper()).idle()

            verify(exactly = 0) { listener.onStop() }
            verify(exactly = 0) { listener.onDismiss() }

            replacement.actions.last().actionIntent.send()
            replacement.deleteIntent.send()
            shadowOf(Looper.getMainLooper()).idle()

            verify(exactly = 1) { listener.onStop() }
            verify(exactly = 1) { listener.onDismiss() }
        } finally {
            controller.destroyNotification()
        }
    }

    @Test
    fun lossOfNotificationPermissionDoesNotDiscardTheLatestScenarioName() {
        val platformNotifications = mockk<NotificationManager>(relaxed = true) {
            every { areNotificationsEnabled() } returns true
        }
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val context = object : ContextWrapper(appContext) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) platformNotifications else super.getSystemService(name)
        }
        val components = mockk<AppComponentsProvider> {
            every { scenarioActivityComponentName } returns ComponentName(context.packageName, "ScenarioActivity")
        }
        val settings = mockk<SettingsRepository> {
            every { isLegacyNotificationUiEnabled() } returns true
        }
        val delivered = mutableListOf<Notification>()
        var attempts = 0
        every { platformNotifications.notify(isNull(), any(), any()) } answers {
            if (++attempts == 1) throw SecurityException("Posting is no longer allowed")
            delivered += thirdArg<Notification>()
        }
        val controller = ServiceNotificationController(context, settings, components, mockk(relaxed = true))
        controller.createNotification(context, "First", isRunning = false, isMenuVisible = true)
        try {
            controller.updateScenarioName(context, "Replacement")
            controller.updateNotification(context, isRunning = true, isMenuVisible = true)

            assertEquals(2, attempts)
            assertEquals(
                context.getString(R.string.notification_title, "Replacement"),
                delivered.single().extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            )
        } finally {
            controller.destroyNotification()
        }
    }

    @Test
    fun identicalUpdatesAreDeduplicatedWhileChangedUpdatesDeliver() {
        val platformNotifications = mockk<NotificationManager>(relaxed = true) {
            every { areNotificationsEnabled() } returns true
        }
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val context = object : ContextWrapper(appContext) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) platformNotifications else super.getSystemService(name)
        }
        val components = mockk<AppComponentsProvider> {
            every { scenarioActivityComponentName } returns ComponentName(context.packageName, "ScenarioActivity")
        }
        val settings = mockk<SettingsRepository> {
            every { isLegacyNotificationUiEnabled() } returns true
        }
        val controller = ServiceNotificationController(context, settings, components, mockk(relaxed = true))
        controller.createNotification(context, "Alpha", isRunning = false, isMenuVisible = true)
        try {
            // Identical to initial startForeground state: 0 notify IPCs.
            controller.updateNotification(context, isRunning = false, isMenuVisible = true)
            controller.updateScenarioName(context, "Alpha")
            verify(exactly = 0) { platformNotifications.notify(isNull(), any(), any()) }

            // Changed running state: 1 notify IPC; repeats skipped.
            controller.updateNotification(context, isRunning = true, isMenuVisible = true)
            controller.updateNotification(context, isRunning = true, isMenuVisible = true)
            controller.updateNotification(context, isRunning = true, isMenuVisible = true)
            verify(exactly = 1) { platformNotifications.notify(isNull(), any(), any()) }

            // Changed menu visibility: 1 more notify IPC.
            controller.updateNotification(context, isRunning = true, isMenuVisible = false)
            verify(exactly = 2) { platformNotifications.notify(isNull(), any(), any()) }
        } finally {
            controller.destroyNotification()
        }
    }

    @Test
    fun suppressedUpdateDuringPermissionLossIsDeliveredOnNextIdenticalUpdate() {
        var notificationsEnabled = false
        val platformNotifications = mockk<NotificationManager>(relaxed = true) {
            every { areNotificationsEnabled() } answers { notificationsEnabled }
        }
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        val context = object : ContextWrapper(appContext) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) platformNotifications else super.getSystemService(name)
        }
        val components = mockk<AppComponentsProvider> {
            every { scenarioActivityComponentName } returns ComponentName(context.packageName, "ScenarioActivity")
        }
        val settings = mockk<SettingsRepository> {
            every { isLegacyNotificationUiEnabled() } returns true
        }
        val controller = ServiceNotificationController(context, settings, components, mockk(relaxed = true))
        controller.createNotification(context, "Alpha", isRunning = false, isMenuVisible = true)
        try {
            // Suppressed while permission is denied; notificationState updates but lastDeliveredState stays stale.
            controller.updateNotification(context, isRunning = true, isMenuVisible = true)
            verify(exactly = 0) { platformNotifications.notify(isNull(), any(), any()) }

            // Permission restored; an update with the same state MUST now be delivered.
            notificationsEnabled = true
            controller.updateNotification(context, isRunning = true, isMenuVisible = true)
            verify(exactly = 1) { platformNotifications.notify(isNull(), any(), any()) }
        } finally {
            controller.destroyNotification()
        }
    }
}
