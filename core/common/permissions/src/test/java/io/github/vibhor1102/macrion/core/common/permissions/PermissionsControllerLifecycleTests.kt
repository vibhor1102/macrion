package io.github.vibhor1102.macrion.core.common.permissions

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.content.ComponentName
import android.app.NotificationManager
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionPostNotification
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionAccessibilityService
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionOverlay
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PermissionsControllerLifecycleTests {
    @Test fun recreationRebindsCallbacksAndKeepsThePendingPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("permissions", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = PermissionsController()
        var oldCompletions = 0
        var newCompletions = 0
        controller.startPermissionsUiFlow(context, listOf(PermissionPostNotification()), { oldCompletions++ }, { oldCompletions++ })
        val pending = controller.uiState.value as PermissionUiState.Request
        controller.startPermissionsUiFlow(context, listOf(PermissionPostNotification()), { newCompletions++ }, { newCompletions++ }, resumeExisting = true)
        assertSame(pending, controller.uiState.value)
        controller.onPermissionResult(pending, false)
        val denial = controller.uiState.value as PermissionUiState.MandatoryDenied
        controller.onMandatoryDeniedDismissed(denial)
        assertEquals(0, oldCompletions)
        assertEquals(1, newCompletions)
        controller.onPermissionResult(pending, true)
        assertEquals(1, newCompletions)
        assertEquals(PermissionUiState.Idle, controller.uiState.value)
    }

    @Test fun previousPermissionResultCannotCompleteItsReplacement() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = PermissionsController()
        val permission = PermissionPostNotification()
        var completions = 0
        controller.startPermissionsUiFlow(context, listOf(permission), { fail("Previous request completed") })
        val previous = controller.uiState.value as PermissionUiState.Request
        controller.startPermissionsUiFlow(context, listOf(permission), { completions++ })
        val active = controller.uiState.value as PermissionUiState.Request

        controller.onPermissionResult(previous, true)
        assertSame(active, controller.uiState.value)
        assertEquals(0, completions)
        controller.onPermissionResult(active, true)
        assertEquals(1, completions)
    }

    @Test fun completionCanStartAnotherPermissionRequest() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = PermissionsController()
        val permission = PermissionPostNotification()
        var completions = 0
        controller.startPermissionsUiFlow(context, listOf(permission), {
            controller.startPermissionsUiFlow(context, listOf(permission), { completions++ })
        })
        val first = controller.uiState.value as PermissionUiState.Request
        controller.onPermissionResult(first, true)

        val second = controller.uiState.value as PermissionUiState.Request
        assertNotSame(first, second)
        controller.onPermissionResult(second, true)
        assertEquals(1, completions)
    }

    @Test fun oldDenialCannotAcknowledgeAReplacementDenial() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = PermissionsController()
        val permission = PermissionPostNotification()
        var denials = 0
        controller.startPermissionsUiFlow(context, listOf(permission), { fail("Not granted") }, { fail("Replaced") })
        controller.onPermissionResult(controller.uiState.value as PermissionUiState.Request, false)
        val previous = controller.uiState.value as PermissionUiState.MandatoryDenied

        controller.startPermissionsUiFlow(context, listOf(permission), { fail("Not granted") }, { denials++ })
        controller.onPermissionResult(controller.uiState.value as PermissionUiState.Request, false)
        val active = controller.uiState.value as PermissionUiState.MandatoryDenied
        controller.onMandatoryDeniedDismissed(previous)
        assertSame(active, controller.uiState.value)
        assertEquals(0, denials)

        controller.onMandatoryDeniedDismissed(active)
        assertEquals(PermissionUiState.Idle, controller.uiState.value)
        assertEquals(1, denials)
    }

    @Test fun aPermissionGrantedDuringAnEarlierPromptIsSkippedAfterRecreation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val notification = PermissionPostNotification()
        var accessibilityConnected = false
        val accessibility = PermissionAccessibilityService(
            ComponentName(context.packageName, "TestAccessibilityService"),
            isServiceRunning = { accessibilityConnected },
        )
        val controller = PermissionsController()
        val permissions = listOf(notification, accessibility)
        var completions = 0

        controller.startPermissionsUiFlow(context, permissions, { fail("Original Activity completed") })
        val firstRequest = controller.uiState.value as PermissionUiState.Request
        assertEquals(notification, firstRequest.permission)

        accessibilityConnected = true
        controller.startPermissionsUiFlow(context, permissions, { completions++ }, resumeExisting = true)
        assertSame(firstRequest, controller.uiState.value)
        controller.onPermissionResult(firstRequest, true)

        assertEquals(PermissionUiState.Idle, controller.uiState.value)
        assertEquals(1, completions)
    }

    @Test fun launchPermissionsKeepRequiredChecksInOrderAndNotificationsOptional() {
        val component = ComponentName("test.macrion", "TestAccessibilityService")
        val serviceRunning = { true }
        val required = listOf(PermissionOverlay(), PermissionAccessibilityService(component, serviceRunning))

        assertEquals(
            required + PermissionPostNotification(optional = true),
            scenarioLaunchPermissions(component, serviceRunning),
        )
        assertEquals(required, scenarioLaunchPermissions(component, serviceRunning, requestOptionalNotifications = false))
    }

    @Test fun notificationSettingsOpenForTheRunningPackage() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        var launchedIntent: Intent? = null
        val context = object : ContextWrapper(app) {
            override fun getPackageName(): String = "io.github.vibhor1102.macrion.debug"
            override fun startActivity(intent: Intent) {
                launchedIntent = intent
            }
        }

        assertTrue(PermissionPostNotification().startRequestFlowIfNeeded(context))
        val settings = requireNotNull(launchedIntent)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, settings.action)
        assertEquals(context.packageName, settings.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test fun grantingOnePermissionDoesNotPublishIdleWhileAnotherIsPending() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = PermissionsController()
        val first = PermissionPostNotification()
        val second = PermissionOverlay()
        val observed = mutableListOf<PermissionUiState>()
        val collecting = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            controller.uiState.collect { observed += it }
        }
        try {
            controller.startPermissionsUiFlow(context, listOf(first, second), { fail("Second permission is pending") })
            val firstRequest = controller.uiState.value as PermissionUiState.Request
            controller.onPermissionResult(firstRequest, true)
            val secondRequest = controller.uiState.value as PermissionUiState.Request
            assertEquals(second, secondRequest.permission)
            assertEquals(listOf(PermissionUiState.Idle, firstRequest, secondRequest), observed)
        } finally {
            collecting.cancel()
        }
    }

    @Test fun clearPendingFlowResetsStateAndIgnoresStalePermissionResults() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val controller = PermissionsController()
        val permission = PermissionPostNotification()
        var completions = 0

        controller.startPermissionsUiFlow(context, listOf(permission), { completions++ })
        val pending = controller.uiState.value as PermissionUiState.Request

        controller.clearPendingFlow()
        assertEquals(PermissionUiState.Idle, controller.uiState.value)

        controller.onPermissionResult(pending, true)
        assertEquals(0, completions)
        assertEquals(PermissionUiState.Idle, controller.uiState.value)
    }
}
