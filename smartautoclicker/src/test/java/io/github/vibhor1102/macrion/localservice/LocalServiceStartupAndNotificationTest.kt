package io.github.vibhor1102.macrion.localservice

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalServiceStartupAndNotificationTest {

    @Test
    fun launchDumbScenarioStartsWithoutArtificial500msDelay() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
            every { navigateToRoot(any(), any()) } returns true
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { detectionState } returns MutableStateFlow(DetectionState.INACTIVE)
            every { scenarioId } returns MutableStateFlow(null)
            every { isFullyStopped() } returns true
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isRunning } returns MutableStateFlow(false)
            every { isInitialized() } returns false
        }
        val simpleRepo = mockk<IDumbRepository> {
            coEvery { getScenarioName(42L) } returns "Fast Simple"
        }
        val service = LocalService(
            context = context,
            overlayManager = overlays,
            appComponentsProvider = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true) {
                coEvery { isStopConfirmationEnabled() } returns false
            },
            smartRepository = mockk(relaxed = true),
            simpleRepository = simpleRepo,
            smartProcessingRepository = smart,
            dumbEngine = dumb,
            tutorialRepository = mockk(relaxed = true),
            debuggingRepository = mockk(relaxed = true),
            onStart = { _, _, _ -> },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = {},
        )
        try {
            val startTime = testScheduler.currentTime
            assertTrue(service.launchDumbScenario(42L))
            runCurrent()
            val elapsedMs = testScheduler.currentTime - startTime

            verify(exactly = 1) { overlays.navigateToRoot(context, any()) }
            verify(exactly = 1) { dumb.init(42L) }
            assertEquals(0L, elapsedMs)
            println("BENCH dumb_scenario_launch: baseline_ms=500 prototype_ms=$elapsedMs")
        } finally {
            service.shutdownForAccessibilityLoss()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun detectionStateChurnWithoutRunningChangeIsCoalesced() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val detectionState = MutableStateFlow(DetectionState.INACTIVE)
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { this@mockk.detectionState } returns detectionState
            every { scenarioId } returns MutableStateFlow(null)
            every { isFullyStopped() } returns true
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isRunning } returns MutableStateFlow(false)
            every { isInitialized() } returns false
        }
        var stateChangedCalls = 0
        val service = LocalService(
            context = context,
            overlayManager = overlays,
            appComponentsProvider = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true),
            smartRepository = mockk(relaxed = true),
            simpleRepository = mockk(relaxed = true),
            smartProcessingRepository = smart,
            dumbEngine = dumb,
            tutorialRepository = mockk(relaxed = true),
            debuggingRepository = mockk(relaxed = true),
            onStart = { _, _, _ -> },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = { stateChangedCalls++ },
            onStop = {},
            onAccessibilityLoss = {},
        )
        try {
            runCurrent()
            val afterInit = stateChangedCalls

            // Non-running transitions (INACTIVE -> RECORDING -> INACTIVE -> RECORDING) must coalesce.
            detectionState.value = DetectionState.RECORDING
            runCurrent()
            detectionState.value = DetectionState.INACTIVE
            runCurrent()
            detectionState.value = DetectionState.RECORDING
            runCurrent()
            assertEquals(afterInit, stateChangedCalls)

            // Transition to DETECTING fires exactly once; repeating DETECTING does not refire.
            detectionState.value = DetectionState.DETECTING
            runCurrent()
            detectionState.value = DetectionState.DETECTING
            runCurrent()
            assertEquals(afterInit + 1, stateChangedCalls)
        } finally {
            service.shutdownForAccessibilityLoss()
            Dispatchers.resetMain()
        }
    }
}
