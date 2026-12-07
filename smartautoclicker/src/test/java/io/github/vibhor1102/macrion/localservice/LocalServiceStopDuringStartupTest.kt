/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalServiceStopDuringStartupTest {
    @Test
    fun `a failed start and an interrupted start both allow a retry after teardown`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val overlays = mockk<OverlayManager>(relaxed = true)
        every { overlays.isEmpty() } returns true
        every { overlays.isStackHidden } returns MutableStateFlow(false)
        every { overlays.backStackTopFlow } returns flowOf(null)
        val smart = mockk<SmartProcessingRepository>(relaxed = true)
        every { smart.isFullyStopped() } returns true
        every { smart.scenarioId } returns MutableStateFlow<Identifier?>(null)
        every { smart.detectionState } returns flowOf(DetectionState.INACTIVE)
        val dumb = mockk<DumbEngine>(relaxed = true)
        every { dumb.isRunning } returns MutableStateFlow(false)
        val scenarioId = 1L
        var attemptOnStop = false
        var rejectStart = true
        var savedName: String? = "Simple"
        val remembered = mutableListOf<Long>()
        var launchedDuringStop: Boolean? = null
        lateinit var service: LocalService
        service = LocalService(
            context = ApplicationProvider.getApplicationContext<Application>(),
            overlayManager = overlays,
            appComponentsProvider = mockk(),
            settingsRepository = mockk(),
            smartRepository = mockk(),
            simpleRepository = mockk {
                coEvery { getScenarioName(scenarioId) } answers { savedName }
            },
            smartProcessingRepository = smart,
            dumbEngine = dumb,
            tutorialRepository = mockk(),
            debuggingRepository = mockk(),
            onStart = { _, _, _ -> if (rejectStart) throw SecurityException("Start denied") },
            onScenarioChanged = { id, _ -> remembered.add(id) },
            onScenarioStateChanged = {
                if (attemptOnStop) {
                    attemptOnStop = false
                    launchedDuringStop = service.launchDumbScenario(scenarioId)
                }
            },
            onStop = {},
            onAccessibilityLoss = {},
        )
        try {
            runCurrent()
            assertFalse(service.launchDumbScenario(scenarioId))
            runCurrent()
            assertFalse(service.isStarted)
            assertEquals(null, service.getDumbScenarioId())

            rejectStart = false
            assertTrue(service.launchDumbScenario(scenarioId))
            runCurrent()
            attemptOnStop = true

            service.stopScenario()
            runCurrent()

            assertEquals(false, launchedDuringStop)
            verify(exactly = 0) { dumb.init(any()) }
            assertTrue(service.launchDumbScenario(scenarioId))
            advanceTimeBy(501)

            verify(exactly = 1) { overlays.navigateToRoot(any(), any()) }
            verify(exactly = 0) { dumb.init(any()) }
            assertFalse(service.isStarted)

            every { overlays.navigateToRoot(any(), any()) } returns true
            assertTrue(service.launchDumbScenario(scenarioId))
            advanceTimeBy(501)
            assertEquals(scenarioId, service.getDumbScenarioId())
            verify(exactly = 1) { dumb.init(scenarioId) }
            assertEquals(listOf(scenarioId), remembered)

            service.stopScenario()
            runCurrent()
            assertTrue(service.launchDumbScenario(scenarioId))
            savedName = null
            advanceTimeBy(501)

            assertFalse(service.isStarted)
            verify(exactly = 2) { overlays.navigateToRoot(any(), any()) }
            verify(exactly = 1) { dumb.init(scenarioId) }
            assertEquals(listOf(scenarioId), remembered)
        } finally {
            service.release()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun queuedPlaybackAndStopCannotAffectAReplacementSession() = runTest {
        withQueuedReplacement { service, stops ->
            service.runCurrentScenario()
            service.stopScenario()
            runCurrent()

            assertEquals(1, stops())
            assertEquals(2L, service.getDumbScenarioId())
        }
    }

    @Test
    fun tileStopAppliesOnlyToTheSelectedScenarioInTheCurrentSession() = runTest {
        withQueuedReplacement { service, stops ->
            service.stopScenarioIfLoaded(scenarioId = 1L, isSmart = false)
            runCurrent()
            assertEquals(1, stops())
            assertEquals(2L, service.getDumbScenarioId())

            service.stopScenarioIfLoaded(scenarioId = 1L, isSmart = false)
            service.stopScenarioIfLoaded(scenarioId = 2L, isSmart = true)
            runCurrent()
            assertEquals(1, stops())
            assertEquals(2L, service.getDumbScenarioId())

            service.stopScenarioIfLoaded(scenarioId = 2L, isSmart = false)
            runCurrent()
            assertEquals(2, stops())
            assertFalse(service.isStarted)
        }
    }

    @Test
    fun externalStopAlsoStopsTheAlreadyQueuedReplacement() = runTest {
        withQueuedReplacement { service, stops ->
            service.stopScenarioAfterPendingChanges()
            runCurrent()

            assertEquals(2, stops())
            assertFalse(service.isStarted)
        }
    }

    @Test
    fun aDeletedReplacementLeavesTheLoadedSimpleScenarioInPlace() = runTest {
        withQueuedReplacement(replacementExists = false) { service, stops ->
            runCurrent()

            assertEquals(0, stops())
            assertEquals(1L, service.getDumbScenarioId())
        }
    }

    @Test
    fun aDeletedSmartReplacementLeavesTheLoadedSimpleScenarioInPlace() = runTest {
        withQueuedReplacement(queueReplacement = { service, scenarioId ->
            service.replaceSmartScenario(Activity.RESULT_OK, Intent(), scenarioId)
        }) { service, stops ->
            runCurrent()

            assertEquals(0, stops())
            assertEquals(1L, service.getDumbScenarioId())
        }
    }

    private fun TestScope.withQueuedReplacement(
        replacementExists: Boolean = true,
        queueReplacement: (LocalService, Long) -> Unit = LocalService::replaceDumbScenario,
        check: (LocalService, () -> Int) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val overlays = mockk<OverlayManager>(relaxed = true)
        every { overlays.isEmpty() } returns true
        every { overlays.isStackHidden } returns MutableStateFlow(false)
        every { overlays.backStackTopFlow } returns flowOf(null)
        val smart = mockk<SmartProcessingRepository>(relaxed = true)
        every { smart.isFullyStopped() } returns true
        every { smart.scenarioId } returns MutableStateFlow<Identifier?>(null)
        every { smart.detectionState } returns flowOf(DetectionState.INACTIVE)
        val dumb = mockk<DumbEngine>(relaxed = true)
        every { dumb.isRunning } returns MutableStateFlow(false)
        val first = 1L
        val replacement = 2L
        var stopped = 0
        val service = LocalService(
            context = ApplicationProvider.getApplicationContext<Application>(),
            overlayManager = overlays,
            appComponentsProvider = mockk(),
            settingsRepository = mockk(),
            smartRepository = mockk { coEvery { getScenario(replacement) } returns null },
            simpleRepository = mockk {
                coEvery { getScenarioName(first) } returns "Original"
                coEvery { getScenarioName(replacement) } returns "Replacement".takeIf { replacementExists }
            },
            smartProcessingRepository = smart,
            dumbEngine = dumb,
            tutorialRepository = mockk(),
            debuggingRepository = mockk(),
            onStart = { _, _, _ -> },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = { stopped++ },
            onAccessibilityLoss = {},
        )
        try {
            assertTrue(service.launchDumbScenario(first))
            queueReplacement(service, replacement)
            check(service) { stopped }
            verify(exactly = 0) { dumb.startDumbScenario() }
        } finally {
            service.release()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aFailedOverlayCloseStillStopsScreenCaptureAndReleasesTheService() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
            every { closeAll(any()) } throws IllegalStateException("Could not detach overlay")
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isRunning } returns MutableStateFlow(false)
        }
        val scenarioId = 1L
        var stopped = false
        val service = LocalService(
            context = ApplicationProvider.getApplicationContext<Application>(),
            overlayManager = overlays,
            appComponentsProvider = mockk(),
            settingsRepository = mockk(),
            smartRepository = mockk(),
            simpleRepository = mockk(),
            smartProcessingRepository = smart,
            dumbEngine = dumb,
            tutorialRepository = mockk(),
            debuggingRepository = mockk(),
            onStart = { _, _, _ -> },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = { stopped = true },
            onAccessibilityLoss = {},
        )
        try {
            assertTrue(service.launchDumbScenario(scenarioId))
            service.stopScenario()
            runCurrent()

            verify(exactly = 1) { smart.stopScreenRecord() }
            assertTrue(stopped)
            assertFalse(service.isStarted)
        } finally {
            service.release()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aFailedSmartOverlayReportsTheClosedScenarioBeforeProcessingStarts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scenario = Scenario(Identifier(databaseId = 42), "Tutorial", 600)
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
            every { navigateToRoot(any(), any()) } returns false
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val tutorial = mockk<TutorialRepository>(relaxed = true)
        val service = LocalService(
            context = context,
            overlayManager = overlays,
            appComponentsProvider = mockk {
                every { scenarioActivityComponentName } returns ComponentName(context.packageName, "ScenarioActivity")
            },
            settingsRepository = mockk(relaxed = true),
            smartRepository = mockk(),
            simpleRepository = mockk(),
            smartProcessingRepository = smart,
            dumbEngine = mockk<DumbEngine>(relaxed = true) {
                every { isRunning } returns MutableStateFlow(false)
            },
            tutorialRepository = tutorial,
            debuggingRepository = mockk(relaxed = true),
            onStart = { _, _, _ -> },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = {},
        )
        try {
            assertTrue(service.launchSmartScenario(Activity.RESULT_OK, Intent(), scenario))
            runCurrent()

            assertFalse(service.isStarted)
            verify(exactly = 0) { smart.startScreenRecord(any(), any()) }
            verify(exactly = 1) { tutorial.onSmartScenarioClosed(42) }
        } finally {
            service.shutdownForAccessibilityLoss()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun notificationPauseCancelsAutoPlayWhileCaptureIsStarting() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val phase = MutableStateFlow(DetectionPhase.PROJECTION_TRANSITION)
        val scenario = Scenario(Identifier(databaseId = 1L), "Smart", 600)
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
            every { navigateToRoot(any(), any()) } returns true
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
            every { detectionPhase } returns phase
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isRunning } returns MutableStateFlow(false)
        }
        val appComponents = mockk<AppComponentsProvider> {
            every { scenarioActivityComponentName } returns ComponentName(context.packageName, "ScenarioActivity")
        }
        var notification: Notification? = null
        val service = LocalService(
            context = context,
            overlayManager = overlays,
            appComponentsProvider = appComponents,
            settingsRepository = mockk(relaxed = true) {
                every { isLegacyNotificationUiEnabled() } returns true
            },
            smartRepository = mockk(),
            simpleRepository = mockk(),
            smartProcessingRepository = smart,
            dumbEngine = dumb,
            tutorialRepository = mockk(relaxed = true),
            debuggingRepository = mockk(relaxed = true),
            onStart = { _, _, foreground -> notification = foreground },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = {},
        )
        try {
            assertTrue(service.launchSmartScenario(Activity.RESULT_OK, Intent(), scenario, autoStart = true))
            runCurrent()
            verify { smart.startScreenRecord(Activity.RESULT_OK, any()) }

            val playAction = checkNotNull(notification).actions.first().actionIntent
            val playIntent = shadowOf(playAction).savedIntent
            context.sendBroadcast(Intent(playIntent).setAction("io.github.vibhor1102.macrion.PAUSE"))
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            phase.value = DetectionPhase.RECORDING
            runCurrent()
            coVerify(exactly = 0) { smart.startDetection(any(), any(), any(), any()) }

            playAction.send()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            coVerify(exactly = 1) { smart.startDetection(context, false, false, any()) }
        } finally {
            service.shutdownForAccessibilityLoss()
            Dispatchers.resetMain()
        }
    }

}
