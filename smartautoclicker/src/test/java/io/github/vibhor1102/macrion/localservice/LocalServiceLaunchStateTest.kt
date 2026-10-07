package io.github.vibhor1102.macrion.localservice

import android.app.Application
import android.app.Notification
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalServiceLaunchStateTest {

    @Test
    fun `fresh launch requires every session resource to be clean`() {
        assertTrue(canLaunchFreshScenario(false, true, false, false, false))

        assertFalse(canLaunchFreshScenario(true, true, false, false, false))
        assertFalse(canLaunchFreshScenario(false, false, false, false, false))
        assertFalse(canLaunchFreshScenario(false, true, true, false, false))
        assertFalse(canLaunchFreshScenario(false, true, false, true, false))
        assertFalse(canLaunchFreshScenario(false, true, false, false, true))
    }

    @Test
    fun `reserved proof blocks real Smart and Dumb launch entry points until capture ownership is released`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        mockkConstructor(ServiceNotificationController::class)
        every { anyConstructed<ServiceNotificationController>().createNotification(any(), any(), any(), any()) } returns Notification()
        val owner = Any()
        try {
            // Exercise both accepted launch paths after release, each from its own fresh service session.
            for (startSmart in listOf(false, true)) {
                val processingCalls = mockk<SmartProcessingRepository>(relaxUnitFun = true)
                // MockK conflates the scenarioId property's JVM getter with getScenarioId(),
                // although their return types differ. Keep the read-side fixture concrete.
                val processing = object : SmartProcessingRepository by processingCalls {
                    override val detectionState = MutableStateFlow(DetectionState.INACTIVE)
                    override fun getScenarioId(): Identifier? = null
                    override fun isFullyStopped() = true
                    override fun isRunning() = false
                }
                val dumb = mockk<DumbEngine>(relaxed = true)
                every { dumb.isRunning } returns MutableStateFlow(false)
                every { dumb.isInitialized() } returns false
                val overlays = mockk<OverlayManager>(relaxed = true)
                var overlayEmpty = true
                every { overlays.isEmpty() } answers { overlayEmpty }
                every { overlays.isStackHidden } returns MutableStateFlow(false)
                every { overlays.backStackTopFlow } returns emptyFlow()
                var startedCount = 0
                val service = LocalService(
                    context = ApplicationProvider.getApplicationContext(),
                    overlayManager = overlays,
                    appComponentsProvider = mockk(relaxed = true),
                    settingsRepository = mockk(relaxed = true),
                    smartRepository = mockk(relaxed = true),
                    smartProcessingRepository = processing,
                    dumbEngine = dumb,
                    tutorialRepository = mockk(relaxed = true),
                    revenueRepository = mockk(relaxed = true),
                    debuggingRepository = mockk(relaxed = true),
                    onStart = { _, _, _ -> startedCount++ },
                    onScenarioChanged = { _, _ -> },
                    onScenarioStateChanged = {}, onStop = {}, onAccessibilityLoss = {},
                )
                val smartScenario = Scenario(Identifier(databaseId = 1L), "Smart", detectionQuality = 0)
                val dumbScenario = DumbScenario(
                    id = Identifier(databaseId = 2L), name = "Dumb", repeatCount = 1,
                    isRepeatInfinite = false, maxDurationMin = 1, isDurationInfinite = false, randomize = false,
                )
                try {
                    assertTrue(ScreenProofReservation.tryAcquire(owner))
                    assertFalse(service.launchSmartScenario(-1, Intent(), smartScenario))
                    assertFalse(service.launchDumbScenario(dumbScenario))
                    // A loaded Advanced overlay makes the shared stack nonempty; legacy Stop and
                    // replacement still must not close its windows or capture while it owns the lease.
                    overlayEmpty = false
                    service.stopScenario()
                    service.replaceDumbScenario(dumbScenario)
                    service.replaceSmartScenario(-1, Intent(), smartScenario)
                    dispatcher.scheduler.runCurrent()
                    assertFalse(service.isStarted)
                    assertNull(service.getSmartScenarioId())
                    assertNull(service.getDumbScenarioId())
                    assertEquals(0, startedCount)
                    verify(exactly = 0) {
                        processingCalls.setScenarioId(any(), any())
                        processingCalls.startScreenRecord(any(), any())
                        processingCalls.stopScreenRecord()
                        dumb.init(any())
                        dumb.release()
                        overlays.navigateTo(any(), any(), any())
                        overlays.closeAll(any())
                    }

                    ScreenProofReservation.release(owner)
                    overlayEmpty = true
                    assertTrue(if (startSmart) service.launchSmartScenario(-1, Intent(), smartScenario)
                        else service.launchDumbScenario(dumbScenario))
                    assertTrue(service.isStarted)
                    assertEquals(1, startedCount)
                    if (!startSmart) assertEquals(2L, service.getDumbScenarioId())
                } finally {
                    // Delayed setup must not initialize a real engine or leave collector jobs in this test.
                    service.release()
                    ScreenProofReservation.release(owner)
                }
            }
        } finally {
            ScreenProofReservation.release(owner)
            dispatcher.scheduler.runCurrent()
            unmockkConstructor(ServiceNotificationController::class)
            Dispatchers.resetMain()
        }
    }
}
