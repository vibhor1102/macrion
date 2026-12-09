/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.viewmodel

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class ScenarioStartResultTest {
    private val serviceConnection = mockk<LocalAccessibilityServiceConnection>()
    private val quality = mockk<QualityRepository> {
        coEvery { shouldShowTroubleshooting() } returns false
    }
    private val simpleRepository = mockk<IDumbRepository>()
    private val model = ScenarioViewModel(quality, mockk(), mockk(), mockk(), serviceConnection, mockk(), simpleRepository)
    private val context = mockk<Context> {
        every { packageName } returns "io.github.vibhor1102.macrion.debug"
        every { opPackageName } returns "io.github.vibhor1102.macrion.debug"
        every { getSystemService(AppOpsManager::class.java) } returns mockk(relaxed = true)
    }

    @Test
    fun serviceDisconnectionAndForegroundPermissionDenialHaveDifferentResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            coEvery { simpleRepository.getScenarioName(42L) } returns "Simple"
            every { context.checkPermission(Manifest.permission.FOREGROUND_SERVICE, any(), any()) } returns
                PackageManager.PERMISSION_DENIED
            every { serviceConnection.getLocalService() } returns null

            assertEquals(ScenarioStartResult.ForegroundPermissionDenied, model.launchSimpleScenario(context, readyLaunch()))
            verify(exactly = 0) { serviceConnection.getLocalService() }

            every { context.checkPermission(Manifest.permission.FOREGROUND_SERVICE, any(), any()) } returns
                PackageManager.PERMISSION_GRANTED
            assertEquals(ScenarioStartResult.Failed, model.launchSimpleScenario(context, readyLaunch()))
            verify(exactly = 1) { serviceConnection.getLocalService() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aDeletedOrUnreadableScenarioDoesNotReachTheService() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            coEvery { simpleRepository.getScenarioName(42L) } returns null
            assertEquals(ScenarioStartResult.Failed, model.launchSimpleScenario(context, readyLaunch()))
            assertNull(model.launchRequest.value)

            coEvery { simpleRepository.getScenarioName(42L) } throws IllegalStateException("Could not read scenario")
            assertEquals(ScenarioStartResult.Failed, model.launchSimpleScenario(context, readyLaunch()))
            assertNull(model.launchRequest.value)
            verify(exactly = 0) { serviceConnection.getLocalService() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun activityCancellationLeavesTheReadyRequestAvailableToLaunchOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val service = mockk<LocalAccessibilityService> {
                every { launchDumbScenario(42L) } returns true
            }
            every { serviceConnection.getLocalService() } returns service
            every { context.checkPermission(Manifest.permission.FOREGROUND_SERVICE, any(), any()) } returns
                PackageManager.PERMISSION_GRANTED
            coEvery { simpleRepository.getScenarioName(42L) } coAnswers { awaitCancellation() }
            val ready = readyLaunch()

            val lookup = launch { model.launchSimpleScenario(context, ready) }
            runCurrent()
            lookup.cancelAndJoin()
            assertSame(ready, model.launchRequest.value)
            verify(exactly = 0) { service.launchDumbScenario(any()) }

            coEvery { simpleRepository.getScenarioName(42L) } returns "Simple"
            assertEquals(ScenarioStartResult.Accepted, model.launchSimpleScenario(context, ready))
            assertNull(model.launchSimpleScenario(context, ready))
            verify(exactly = 1) { service.launchDumbScenario(42L) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun advancedProjectLaunchRoutesThroughServiceAndStopNonAdvancedPreservesActiveAdvancedRun() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val service = mockk<LocalAccessibilityService>(relaxed = true) {
                every { isAdvancedScenarioRunning() } returns true
                coEvery { launchAdvancedProject(42, any(), "proj_a") } returns true
            }
            every { serviceConnection.getLocalService() } returns service
            every { context.checkPermission(Manifest.permission.FOREGROUND_SERVICE, any(), any()) } returns
                PackageManager.PERMISSION_GRANTED

            model.stopNonAdvancedScenario()
            verify(exactly = 0) { service.stopScenario() }

            every { service.isAdvancedScenarioRunning() } returns false
            model.stopNonAdvancedScenario()
            verify(exactly = 1) { service.stopScenario() }

            val result = model.launchAdvancedProject(context, 42, Intent(), "proj_a")
            assertEquals(ScenarioStartResult.Accepted, result)
            coVerify(exactly = 1) { service.launchAdvancedProject(42, any(), "proj_a") }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.readyLaunch(): ScenarioLaunchRequest {
        assertTrue(model.beginLaunch(42L, isSmart = false))
        model.onPermissionsGranted(requireNotNull(model.launchRequest.value))
        runCurrent()
        return requireNotNull(model.launchRequest.value).also {
            assertEquals(ScenarioLaunchRequest.Step.Ready, it.step)
        }
    }
}
