/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Point
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.notifications.AdvancedMacroNotificationIntents
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedOverlayLauncherViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val viewModels = ViewModelStore()
    private var reservation: Any? = null
    private val permissionsGranted = slot<() -> Unit>()
    private lateinit var context: Context
    private lateinit var permissions: PermissionsController
    private lateinit var quality: QualityRepository
    private lateinit var macroId: String

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        context = ApplicationProvider.getApplicationContext<Application>()
        macroId = AdvancedMacroStore(File(context.filesDir, "advanced-macros-alpha"))
            .create(AdvancedMacroDraft("Launcher test", "pass\n")).id
        permissions = mockk()
        every { permissions.startPermissionsUiFlow(any(), any(), capture(permissionsGranted), any()) } answers {
            permissionsGranted.captured.invoke()
        }
        quality = mockk()
        every { quality.startTroubleshootingUiFlowIfNeeded(any(), any()) } answers { secondArg<() -> Unit>().invoke() }
        mockkObject(ScreenProofReservation)
        every { ScreenProofReservation.canStart(any()) } returns true
        every { ScreenProofReservation.tryAcquire(any(), any()) } answers {
            if (reservation == null) { reservation = firstArg(); true } else false
        }
        every { ScreenProofReservation.isOwnedBy(any()) } answers { reservation === firstArg<Any>() }
        every { ScreenProofReservation.release(any()) } answers { if (reservation === firstArg<Any>()) reservation = null }
    }

    @After
    fun teardown() {
        viewModels.clear()
        dispatcher.scheduler.runCurrent()
        unmockkObject(ScreenProofReservation)
        Dispatchers.resetMain()
    }

    private fun launcher(token: String? = null): AdvancedOverlayLauncherViewModel {
        val extras = mutableMapOf<String, Any?>(AdvancedAlphaNavigation.EXTRA_MACRO_ID to macroId)
        if (token != null) extras[AdvancedMacroNotificationIntents.EXTRA_SESSION_TOKEN] = token
        val components = mockk<AppComponentsProvider>()
        every { components.macrionServiceComponentName } returns ComponentName(context, "AccessibilityService")
        return AdvancedOverlayLauncherViewModel(context, SavedStateHandle(extras), permissions, quality,
            components, mockk(relaxed = true), dispatcher).also {
            viewModels.put("launcher", it)
            dispatcher.scheduler.runCurrent()
        }
    }

    private fun host(state: MutableStateFlow<OverlayMacroProofState>) = mockk<AdvancedOverlayLauncherHost>(relaxed = true).also {
        every { it.state } returns state
        every { it.loadGeneral(any(), any(), any(), any(), any(), any()) } answers {
            state.value = OverlayMacroProofState(phase = OverlayMacroProofPhase.LOADING,
                macroId = macroId, sessionToken = "new-session", generalOverlay = true)
            true
        }
    }

    @Test
    fun `projection result during Activity recreation waits for the next binding and loads once`() {
        val launcher = launcher()
        val oldOwner = Any()
        val oldState = MutableStateFlow(OverlayMacroProofState())
        val oldHost = host(oldState)
        launcher.attachHost(oldOwner, oldHost, Point(1080, 2400))
        launcher.beginLoad()
        assertTrue(launcher.reserveProjection(Point(1080, 2400)))
        val reserved = reservation
        launcher.detachHost(oldOwner)
        launcher.projectionResult(Activity.RESULT_OK, Intent("granted"), Point(1080, 2400))
        assertSame(reserved, reservation)
        assertEquals(AdvancedOverlayLoadStage.AWAITING_HOST, launcher.loadState.value.stage)
        verify(exactly = 0) { oldHost.loadGeneral(any(), any(), any(), any(), any(), any()) }

        val newOwner = Any()
        val state = MutableStateFlow(OverlayMacroProofState())
        val service = host(state)
        launcher.attachHost(newOwner, service, Point(1080, 2400))
        assertEquals(AdvancedOverlayLoadStage.LOADING, launcher.loadState.value.stage)
        launcher.projectionResult(Activity.RESULT_OK, Intent("duplicate"), Point(1080, 2400))
        verify(exactly = 1) { service.loadGeneral(any(), any(), any(), any(), macroId, any()) }
        state.value = state.value.copy(phase = OverlayMacroProofPhase.LOADED)
        dispatcher.scheduler.runCurrent()
        assertEquals(AdvancedOverlayLoadStage.LOADED, launcher.loadState.value.stage)
        viewModels.clear()
        assertSame(reserved, reservation)
    }

    @Test
    fun `late destruction of the old Activity cannot detach the replacement Activity binding`() {
        val launcher = launcher()
        val oldOwner = Any()
        val newOwner = Any()
        val service = host(MutableStateFlow(OverlayMacroProofState()))
        launcher.attachHost(oldOwner, service, Point(1080, 2400))
        launcher.attachHost(newOwner, service, Point(1080, 2400))
        launcher.detachHost(oldOwner)
        assertTrue(launcher.hostConnected)
        launcher.beginLoad()
        assertTrue(launcher.reserveProjection(Point(1080, 2400)))
        launcher.projectionResult(Activity.RESULT_OK, Intent(), Point(1080, 2400))
        verify(exactly = 1) { service.loadGeneral(any(), any(), any(), any(), any(), any()) }
        launcher.detachHost(newOwner)
        assertFalse(launcher.hostConnected)
    }

    @Test
    fun `notification entry controls only its exact session and never loads a replacement`() {
        val launcher = launcher("notification-session")
        val state = MutableStateFlow(OverlayMacroProofState(phase = OverlayMacroProofPhase.LOADED,
            macroId = macroId, sessionToken = "notification-session", generalOverlay = true))
        val service = host(state)
        launcher.attachHost(Any(), service, Point(1080, 2400))
        assertTrue(launcher.ownsSession(state.value))
        launcher.closeSession()
        verify(exactly = 1) { service.close() }
        state.value = state.value.copy(sessionToken = "replacement-session")
        dispatcher.scheduler.runCurrent()
        assertFalse(launcher.ownsSession(state.value))
        launcher.closeSession()
        state.value = OverlayMacroProofState()
        dispatcher.scheduler.runCurrent()
        launcher.beginLoad()
        assertFalse(launcher.canLoad(state.value))
        assertFalse(launcher.reserveProjection(Point(1080, 2400)))
        verify(exactly = 1) { service.close() }
        verify(exactly = 0) { service.loadGeneral(any(), any(), any(), any(), any(), any()) }
        assertNull(reservation)
    }

    @Test
    fun `departed launchers ignore delayed permission completion and release pending consent`() {
        val launcher = launcher()
        val service = host(MutableStateFlow(OverlayMacroProofState()))
        launcher.attachHost(Any(), service, Point(1080, 2400))
        launcher.beginLoad()
        assertTrue(launcher.reserveProjection(Point(1080, 2400)))
        viewModels.clear()
        assertNull(reservation)
        permissionsGranted.captured.invoke()
        launcher.projectionResult(Activity.RESULT_OK, Intent(), Point(1080, 2400))
        assertEquals(AdvancedOverlayLoadStage.IDLE, launcher.loadState.value.stage)
        verify(exactly = 0) { service.loadGeneral(any(), any(), any(), any(), any(), any()) }
    }
    @Test
    fun `home selection loads automatically once and denied capture waits for explicit retry`() {
        val launcher = launcher()
        launcher.beginAutomaticLoad() // Cannot consume the attempt before the host connects.
        assertEquals(AdvancedOverlayLoadStage.IDLE, launcher.loadState.value.stage)
        val service = host(MutableStateFlow(OverlayMacroProofState()))
        launcher.attachHost(Any(), service, Point(1080, 2400))
        launcher.beginAutomaticLoad()
        assertTrue(launcher.reserveProjection(Point(1080, 2400)))
        launcher.projectionResult(Activity.RESULT_CANCELED, null, Point(1080, 2400))
        assertTrue(launcher.canLoad(launcher.hostState.value))
        launcher.beginAutomaticLoad()
        verify(exactly = 1) { permissions.startPermissionsUiFlow(any(), any(), any(), any()) }
        launcher.beginLoad()
        verify(exactly = 2) { permissions.startPermissionsUiFlow(any(), any(), any(), any()) }
        verify(exactly = 0) { service.loadGeneral(any(), any(), any(), any(), any(), any()) }
    }

}
