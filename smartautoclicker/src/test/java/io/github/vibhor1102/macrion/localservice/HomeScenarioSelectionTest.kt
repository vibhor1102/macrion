/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import android.app.Application
import android.app.Notification
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HomeScenarioSelectionTest {
    private val first = Scenario(Identifier(databaseId = 1), "First", detectionQuality = 0)
    private val second = Scenario(Identifier(databaseId = 2), "Second", detectionQuality = 0)

    @Test fun `selecting the running macro reveals it without stopping or restarting`() = runTest {
        fixture { service, calls, overlays, _, phase ->
            phase.value = DetectionState.DETECTING
            assertTrue(service.selectSmartScenarioFromHome(first) == true)
            verify(exactly = 1) { overlays.revealLoadedMacro() }
            verify(exactly = 0) { calls.stopDetection(); calls.stopScreenRecord(); overlays.closeAll(any()) }
            coVerify(exactly = 0) { calls.setScenarioIdAndMarkAsUsed(any()) }
            assertEquals(DetectionState.DETECTING, phase.value)
        }
    }

    @Test fun `switching Smart macros stops the run but retains capture`() = runTest {
        fixture { service, calls, overlays, repository, phase ->
            phase.value = DetectionState.DETECTING
            coEvery { repository.getScenario(2) } returns second
            assertTrue(service.selectSmartScenarioFromHome(second) == true)
            verify(exactly = 1) { calls.stopDetection(); overlays.revealLoadedMacro() }
            coVerify(exactly = 1) { calls.setScenarioIdAndMarkAsUsed(second.id) }
            verify(exactly = 0) { calls.stopScreenRecord(); overlays.closeAll(any()) }
            assertEquals(2L, service.getSmartScenarioId())
        }
    }

    @Test fun `an editor draft blocks switching but can still be revealed with its own macro`() = runTest {
        fixture { service, calls, overlays, _, _ ->
            every { overlays.hasOverlayAboveRoot() } returns true
            assertFalse(service.selectSmartScenarioFromHome(second) == true)
            assertTrue(service.selectSmartScenarioFromHome(first) == true)
            verify(exactly = 0) { calls.stopDetection(); overlays.closeAll(any()) }
        }
    }

    @Test fun `missing destination leaves the existing capture and macro loaded`() = runTest {
        fixture { service, calls, overlays, repository, _ ->
            coEvery { repository.getScenario(2) } returns null
            assertFalse(service.selectSmartScenarioFromHome(second) == true)
            assertEquals(1L, service.getSmartScenarioId())
            verify(exactly = 0) { calls.stopScreenRecord(); overlays.closeAll(any()) }
        }
    }

    private suspend fun TestScope.fixture(block: suspend (LocalService, SmartProcessingRepository,
        OverlayManager, IRepository, MutableStateFlow<DetectionState>) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        mockkConstructor(ServiceNotificationController::class)
        every { anyConstructed<ServiceNotificationController>().createNotification(any(), any(), any(), any()) } returns Notification()
        val calls = mockk<SmartProcessingRepository>(relaxUnitFun = true)
        val phase = MutableStateFlow(DetectionState.INACTIVE)
        var id: Identifier? = null
        val processing = object : SmartProcessingRepository by calls {
            override val detectionState = phase
            override fun getScenarioId() = id
            override fun isFullyStopped() = id == null
            override fun isRunning() = phase.value == DetectionState.DETECTING
            override fun isScreenRecordActive() = id != null
            override fun setScenarioId(identifier: Identifier, markAsUsed: Boolean) { id = identifier }
        }
        every { calls.startScreenRecord(any(), any()) } answers { phase.value = DetectionState.RECORDING }
        every { calls.stopDetection() } answers { phase.value = DetectionState.RECORDING }
        coEvery { calls.setScenarioIdAndMarkAsUsed(any()) } coAnswers { id = firstArg() }
        val dumb = mockk<DumbEngine>(relaxed = true)
        every { dumb.isRunning } returns MutableStateFlow(false)
        every { dumb.isInitialized() } returns false
        val overlays = mockk<OverlayManager>(relaxed = true)
        every { overlays.isEmpty() } returns true
        every { overlays.isStackHidden } returns MutableStateFlow(false)
        every { overlays.backStackTopFlow } returns emptyFlow()
        every { overlays.hasOverlayAboveRoot() } returns false
        val repository = mockk<IRepository>(relaxed = true)
        val service = LocalService(ApplicationProvider.getApplicationContext(), overlays,
            mockk(relaxed = true), mockk(relaxed = true), repository, processing, dumb,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            onStart = { _, _, _ -> }, onScenarioChanged = { _, _ -> }, onScenarioStateChanged = {},
            onStop = {}, onAccessibilityLoss = {})
        try {
            assertTrue(service.launchSmartScenario(-1, Intent(), first))
            runCurrent()
            block(service, calls, overlays, repository, phase)
        } finally {
            service.release()
            unmockkConstructor(ServiceNotificationController::class)
            Dispatchers.resetMain()
        }
    }
}
