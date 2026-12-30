/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
class LocalServiceLazyCapabilityTest {

    @Test
    fun idleConstructionQueriesAndDisconnectTouchZeroCapabilities() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val counts = mutableMapOf<String, Int>()
        val service = createLazyService(counts)
        try {
            runCurrent()
            assertFalse(service.isStarted)
            assertFalse(service.isScenarioRunning())
            assertFalse(service.isSmartScreenRecordActive())
            assertNull(service.getSmartScenarioId())
            assertNull(service.getDumbScenarioId())
            assertFalse(service.onKeyEvent(null))

            service.shutdownForAccessibilityLoss()
            runCurrent()

            assertTrue("Expected zero capability instantiations while idle, got: $counts", counts.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun simpleScenarioLaunchNeverInstantiatesSmartOrTutorialOrDebugCapabilities() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val counts = mutableMapOf<String, Int>()
        val service = createLazyService(counts)
        try {
            assertTrue(service.launchDumbScenario(1L))
            advanceTimeBy(501)
            runCurrent()

            assertEquals(1L, service.getDumbScenarioId())
            assertEquals(1, counts["simpleRepository"])
            assertEquals(1, counts["overlayManager"])
            assertEquals(1, counts["settingsRepository"])
            assertEquals(1, counts["dumbEngine"])
            assertNull("Smart repository must stay uninstantiated", counts["smartRepository"])
            assertNull("Smart processing must stay uninstantiated", counts["smartProcessingRepository"])
            assertNull("Tutorial repository must stay uninstantiated", counts["tutorialRepository"])
            assertNull("Debugging repository must stay uninstantiated", counts["debuggingRepository"])
        } finally {
            service.release()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun smartScenarioLaunchNeverInstantiatesSimpleCapabilities() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val counts = mutableMapOf<String, Int>()
        val service = createLazyService(counts)
        try {
            val scenario = Scenario(
                id = Identifier(databaseId = 7L),
                name = "Smart",
                detectionQuality = 1000,
                randomize = false,
            )
            assertTrue(service.launchSmartScenario(1, Intent(), scenario, autoStart = false))
            runCurrent()

            assertEquals(7L, service.getSmartScenarioId())
            assertEquals(1, counts["overlayManager"])
            assertEquals(1, counts["settingsRepository"])
            assertEquals(1, counts["smartProcessingRepository"])
            assertEquals(1, counts["tutorialRepository"])
            assertNull("Debugging repository must stay uninstantiated until playback starts", counts["debuggingRepository"])
            assertNull("Smart repository must stay uninstantiated until scenario switching", counts["smartRepository"])
            assertNull("Simple repository must stay uninstantiated", counts["simpleRepository"])
            assertNull("Dumb engine must stay uninstantiated", counts["dumbEngine"])
        } finally {
            service.release()
            Dispatchers.resetMain()
        }
    }

    private fun createLazyService(counts: MutableMap<String, Int>): LocalService {
        fun <T> tracked(name: String, factory: () -> T): () -> T = {
            counts[name] = (counts[name] ?: 0) + 1
            factory()
        }
        val overlays = mockk<OverlayManager>(relaxed = true).apply {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
            every { navigateToRoot(any(), any()) } returns true
        }
        val smartProcessing = mockk<SmartProcessingRepository>(relaxed = true).apply {
            val scenarioId = MutableStateFlow<Identifier?>(null)
            every { this@apply.scenarioId } returns scenarioId
            every { setScenarioId(any(), any()) } answers { scenarioId.value = firstArg() }
            every { isFullyStopped() } returns true
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val dumb = mockk<DumbEngine>(relaxed = true).apply {
            every { isRunning } returns MutableStateFlow(false)
            every { isInitialized() } returns false
        }
        val simpleRepo = mockk<IDumbRepository>(relaxed = true).apply {
            coEvery { getScenarioName(any()) } returns "Simple"
        }
        val settings = mockk<SettingsRepository>(relaxed = true).apply {
            coEvery { isHomeButtonEnabled() } returns false
            coEvery { isStopConfirmationEnabled() } returns false
        }
        val tutorial = mockk<TutorialRepository>(relaxed = true).apply {
            every { isTutorialStarted() } returns false
        }
        return LocalService.lazy(
            context = ApplicationProvider.getApplicationContext<Application>(),
            overlayManager = tracked("overlayManager") { overlays },
            appComponentsProvider = mockk<AppComponentsProvider>(relaxed = true),
            settingsRepository = tracked("settingsRepository") { settings },
            smartRepository = tracked("smartRepository") { mockk<IRepository>(relaxed = true) },
            simpleRepository = tracked("simpleRepository") { simpleRepo },
            smartProcessingRepository = tracked("smartProcessingRepository") { smartProcessing },
            dumbEngine = tracked("dumbEngine") { dumb },
            tutorialRepository = tracked("tutorialRepository") { tutorial },
            debuggingRepository = tracked("debuggingRepository") { mockk<DebuggingRepository>(relaxed = true) },
            onStart = { _, _, _ -> },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = {},
        )
    }
}
