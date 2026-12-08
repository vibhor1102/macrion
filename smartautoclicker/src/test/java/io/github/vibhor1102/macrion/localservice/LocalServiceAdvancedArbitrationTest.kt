/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.advanced.engine.AdvancedEngine
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRepository
import java.io.File
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalServiceAdvancedArbitrationTest {

    @Test
    fun `advanced mode and smart or simple modes are mutually exclusive and stop cleanly`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isInitialized() } returns false
            every { isRunning } returns MutableStateFlow(false)
        }
        val advState = MutableStateFlow<AdvancedExecutionState>(AdvancedExecutionState.Idle)
        val advanced = mockk<AdvancedEngine>(relaxed = true) {
            every { state } returns advState
            every { isActive() } answers { advState.value.isActive }
            every { isQuiescent() } answers { !advState.value.isActive }
            every {
                start(any(), any(), any(), any(), any(), any(), any())
            } answers {
                advState.value = AdvancedExecutionState.Running("r1", "s1", "FirstScript", 100L)
                true
            }
            coEvery { stopAndAwait(any(), any()) } answers {
                advState.value = AdvancedExecutionState.Stopped("r1", "s1", "FirstScript", AdvancedStopReason.HOST_TEARDOWN, 10L, emptyList())
                true
            }
        }

        var foregroundStarted = false
        var stoppedCallbackCount = 0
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
            onStart = { _, _, notification -> if (notification != null) foregroundStarted = true },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = { stoppedCallbackCount++ },
            onAccessibilityLoss = {},
            advancedEngine = advanced,
        )

        try {
            runCurrent()
            val script = AdvancedScript(id = "s1", name = "FirstScript", source = "pass")
            assertTrue(service.launchAdvancedScript(Activity.RESULT_OK, Intent(), script, AdvancedTemplateProvider { null }))
            runCurrent()

            assertTrue(foregroundStarted)
            assertTrue(service.isScenarioRunning())

            // Smart and Simple launches must be rejected while Advanced owns the session.
            val smartScenario = mockk<Scenario> { every { id } returns Identifier(databaseId = 42L) }
            assertFalse(service.launchDumbScenario(7L))
            assertFalse(service.launchSmartScenario(Activity.RESULT_OK, Intent(), smartScenario))

            service.stopScenario()
            runCurrent()

            coVerify(exactly = 1) { advanced.stopAndAwait(AdvancedStopReason.HOST_TEARDOWN, any()) }
            assertFalse(service.isScenarioRunning())
            assertEqualsCompat(1, stoppedCallbackCount)

            // Once stopped, Simple or Smart can launch normally.
            assertTrue(service.launchDumbScenario(7L))
            service.stopScenario()
            runCurrent()

            // Even after active=false, LocalService must reject an overlapping Advanced start until quiescent.
            every { advanced.isQuiescent() } returns false
            assertFalse(service.launchAdvancedScript(Activity.RESULT_OK, Intent(), script, AdvancedTemplateProvider { null }))
            every { advanced.isQuiescent() } answers { !advState.value.isActive }
        } finally {
            service.release()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `accessibility loss stops active advanced run and triggers service cleanup`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isInitialized() } returns false
            every { isRunning } returns MutableStateFlow(false)
        }
        val advState = MutableStateFlow<AdvancedExecutionState>(
            AdvancedExecutionState.Running("r2", "s2", "RunningScript", 100L),
        )
        val advanced = mockk<AdvancedEngine>(relaxed = true) {
            every { state } returns advState
            every { isActive() } answers { advState.value.isActive }
            every { isQuiescent() } answers { !advState.value.isActive }
        }
        var accessibilityLossCalled = false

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
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = { accessibilityLossCalled = true },
            advancedEngine = advanced,
        )

        try {
            service.shutdownForAccessibilityLoss()
            assertTrue(accessibilityLossCalled)
            verify(exactly = 1) { advanced.stopNowForAccessibilityLoss() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `launchAdvancedProject validates saved project and rejects missing without foreground start`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isInitialized() } returns false
            every { isRunning } returns MutableStateFlow(false)
        }
        val advState = MutableStateFlow<AdvancedExecutionState>(AdvancedExecutionState.Idle)
        val launchedScripts = mutableListOf<AdvancedScript>()
        val advanced = mockk<AdvancedEngine>(relaxed = true) {
            every { state } returns advState
            every { isActive() } answers { advState.value.isActive }
            every { isQuiescent() } answers { !advState.value.isActive }
            every {
                start(any(), any(), any(), any(), any(), any(), any())
            } answers {
                val script = arg<AdvancedScript>(2)
                launchedScripts.add(script)
                advState.value = AdvancedExecutionState.Running("r-proj", script.id, script.name, 100L)
                true
            }
            coEvery { stopAndAwait(any(), any()) } answers {
                advState.value = AdvancedExecutionState.Stopped("r-proj", "proj1", "My Project", AdvancedStopReason.HOST_TEARDOWN, 10L, emptyList())
                true
            }
        }
        val tempRoot = File(context.cacheDir, "adv_proj_test_${System.nanoTime()}").apply { mkdirs() }
        val repo = AdvancedProjectRepository(File(tempRoot, "projects"), File(tempRoot, "logs"))
        repo.saveProject(
            id = "proj1",
            name = "My Project",
            entryPoint = "bot/main.py",
            files = mapOf("bot/main.py" to "print('hi')".toByteArray()),
            settingsJson = """{"mode": "fast"}""",
        )

        var foregroundStartCount = 0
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
            onStart = { _, _, notification -> if (notification != null) foregroundStartCount++ },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = {},
            advancedEngine = advanced,
            advancedProjectRepository = repo,
            ioDispatcher = testDispatcher,
        )

        try {
            runCurrent()
            // Missing or malformed project ID must fail before starting foreground service.
            assertFalse(service.launchAdvancedProject(Activity.RESULT_OK, Intent(), "does_not_exist"))
            assertFalse(service.launchAdvancedProject(Activity.RESULT_OK, Intent(), "../escape"))
            assertEqualsCompat(0, foregroundStartCount)

            assertTrue(service.launchAdvancedProject(Activity.RESULT_OK, Intent(), "proj1"))
            runCurrent()

            assertEqualsCompat(1, foregroundStartCount)
            assertEqualsCompat(1, launchedScripts.size)
            assertEqualsCompat(0, launchedScripts.single().source.indexOf("print('hi')"))
            assertTrue(service.isScenarioRunning())

            service.stopScenario()
            runCurrent()
            assertFalse(service.isScenarioRunning())
        } finally {
            service.release()
            tempRoot.deleteRecursively()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `launchAdvancedProject aborts without starting foreground if accessibility disconnects mid-load`() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val ioQueue = ArrayDeque<Runnable>()
        val ioDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                ioQueue.addLast(block)
            }
        }
        Dispatchers.setMain(mainDispatcher)
        val context = ApplicationProvider.getApplicationContext<Application>()

        val overlays = mockk<OverlayManager>(relaxed = true) {
            every { isEmpty() } returns true
            every { isStackHidden } returns MutableStateFlow(false)
            every { backStackTopFlow } returns flowOf(null)
        }
        val smart = mockk<SmartProcessingRepository>(relaxed = true) {
            every { isFullyStopped() } returns true
            every { scenarioId } returns MutableStateFlow<Identifier?>(null)
            every { detectionState } returns flowOf(DetectionState.INACTIVE)
        }
        val dumb = mockk<DumbEngine>(relaxed = true) {
            every { isInitialized() } returns false
            every { isRunning } returns MutableStateFlow(false)
        }
        val advState = MutableStateFlow<AdvancedExecutionState>(AdvancedExecutionState.Idle)
        val advanced = mockk<AdvancedEngine>(relaxed = true) {
            every { state } returns advState
            every { isActive() } answers { advState.value.isActive }
            every { isQuiescent() } answers { !advState.value.isActive }
        }
        val tempRoot = File(context.cacheDir, "adv_disconnect_test_${System.nanoTime()}").apply { mkdirs() }
        val repo = AdvancedProjectRepository(File(tempRoot, "projects"), File(tempRoot, "logs"))
        repo.saveProject(
            id = "proj_disconnect",
            name = "Disconnect Test",
            entryPoint = "main.py",
            files = mapOf("main.py" to "print('ok')".toByteArray()),
        )

        var foregroundStartCount = 0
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
            onStart = { _, _, notification -> if (notification != null) foregroundStartCount++ },
            onScenarioChanged = { _, _ -> },
            onScenarioStateChanged = {},
            onStop = {},
            onAccessibilityLoss = {},
            advancedEngine = advanced,
            advancedProjectRepository = repo,
            ioDispatcher = ioDispatcher,
        )

        try {
            val pendingLaunch = async { service.launchAdvancedProject(Activity.RESULT_OK, Intent(), "proj_disconnect") }
            runCurrent()

            // Simulate accessibility service disconnection before I/O completes.
            service.shutdownForAccessibilityLoss()

            while (ioQueue.isNotEmpty()) {
                ioQueue.removeFirst().run()
            }
            runCurrent()

            assertFalse(pendingLaunch.await())
            assertEqualsCompat(0, foregroundStartCount)
            verify(exactly = 0) { advanced.start(any(), any(), any(), any(), any(), any(), any()) }
        } finally {
            service.release()
            tempRoot.deleteRecursively()
            Dispatchers.resetMain()
        }
    }

    private fun assertEqualsCompat(expected: Int, actual: Int) {
        org.junit.Assert.assertEquals(expected, actual)
    }
}
