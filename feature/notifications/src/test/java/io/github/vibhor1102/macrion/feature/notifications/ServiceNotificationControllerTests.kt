/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.notifications

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
}
