/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui

import android.content.Intent
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class QSTileLauncherViewModelTest {
    @Test
    fun simpleLaunchWaitsForLookupAndDispatchBeforeReturning() = runTest {
        val scenarios = mockk<IDumbRepository>()
        val launches = mockk<ExternalLaunchRepository>(relaxed = true)
        val viewModel = QSTileLauncherViewModel(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            qsTileRepository = launches,
            permissionController = mockk(),
            smartRepository = mockk(),
            dumbRepository = scenarios,
            settingsRepository = mockk(),
            appComponentsProvider = mockk(),
        )
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<String>()
        coEvery { scenarios.getScenarioName(42L) } coAnswers {
            lookupStarted.complete(Unit)
            releaseLookup.await()
        }

        val request = prepareSimpleLaunch(viewModel)
        val launcher = launch { viewModel.launchSimpleScenario(request) }
        lookupStarted.await()
        assertFalse(launcher.isCompleted)
        verify(exactly = 0) { launches.launchDumbScenario(any()) }

        releaseLookup.complete("Simple")
        launcher.join()
        verify(exactly = 1) { launches.launchDumbScenario(42L) }
    }

    @Test
    fun failedSimpleLookupCanBeRetriedFromTheTile() = runTest {
        val scenarios = mockk<IDumbRepository>()
        val launches = mockk<ExternalLaunchRepository>(relaxed = true)
        val viewModel = QSTileLauncherViewModel(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            qsTileRepository = launches,
            permissionController = mockk(),
            smartRepository = mockk(),
            dumbRepository = scenarios,
            settingsRepository = mockk(),
            appComponentsProvider = mockk(),
        )
        coEvery { scenarios.getScenarioName(42L) } throws IllegalStateException("Cannot read scenario")

        assertEquals(TileLaunchResult.Failed, viewModel.launchSimpleScenario(prepareSimpleLaunch(viewModel)))
        verify(exactly = 0) { launches.launchDumbScenario(any()) }

        coEvery { scenarios.getScenarioName(42L) } returns "Simple"
        every { launches.launchDumbScenario(42L) } returns true
        assertEquals(TileLaunchResult.Accepted, viewModel.launchSimpleScenario(prepareSimpleLaunch(viewModel)))
        verify(exactly = 1) { launches.launchDumbScenario(42L) }
    }

    @Test
    fun aRecreatedActivityCanDispatchTheSameSimpleRequestOnce() = runTest {
        val scenarios = mockk<IDumbRepository>()
        val launches = mockk<ExternalLaunchRepository>()
        val viewModel = QSTileLauncherViewModel(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            qsTileRepository = launches,
            permissionController = mockk(),
            smartRepository = mockk(),
            dumbRepository = scenarios,
            settingsRepository = mockk(),
            appComponentsProvider = mockk(),
        )
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<String>()
        coEvery { scenarios.getScenarioName(42L) } coAnswers {
            lookupStarted.complete(Unit)
            releaseLookup.await()
        }
        every { launches.launchDumbScenario(42L) } returns true
        val request = prepareSimpleLaunch(viewModel)

        val firstActivity = launch { viewModel.launchSimpleScenario(request) }
        lookupStarted.await()
        firstActivity.cancelAndJoin()
        assertSame(request, viewModel.simpleLaunch.value)
        verify(exactly = 0) { launches.launchDumbScenario(any()) }

        releaseLookup.complete("Simple")
        assertEquals(TileLaunchResult.Accepted, viewModel.launchSimpleScenario(request))
        assertEquals(TileLaunchResult.Superseded, viewModel.launchSimpleScenario(request))
        assertNull(viewModel.simpleLaunch.value)
        verify(exactly = 1) { launches.launchDumbScenario(42L) }
    }

    private fun prepareSimpleLaunch(viewModel: QSTileLauncherViewModel): QSTileLauncherViewModel.SimpleLaunch {
        viewModel.storeSimpleLaunch(42L)
        return requireNotNull(viewModel.simpleLaunch.value)
    }

    @Test
    fun captureGrantRemainsAvailableWhenTheFirstActivityStopsDuringLookup() = runTest {
        val scenarios = mockk<IRepository>()
        val launches = mockk<ExternalLaunchRepository>(relaxed = true)
        val viewModel = QSTileLauncherViewModel(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            qsTileRepository = launches,
            permissionController = mockk(),
            smartRepository = scenarios,
            dumbRepository = mockk(),
            settingsRepository = mockk(),
            appComponentsProvider = mockk(),
        )
        val data = mockk<Intent>()
        val scenario = mockk<Scenario>()
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        coEvery { scenarios.getScenario(42L) } coAnswers {
            lookupStarted.complete(Unit)
            releaseLookup.await()
            scenario
        }

        viewModel.storeProjectionGrant(-1, data, 42L)
        val grant = requireNotNull(viewModel.projectionGrant.value)
        val firstActivity = launch { viewModel.launchGrantedScenario(grant) }
        lookupStarted.await()
        firstActivity.cancelAndJoin()

        assertSame(grant, viewModel.projectionGrant.value)
        verify(exactly = 0) { launches.launchSmartScenario(any(), any(), any()) }

        every { launches.launchSmartScenario(-1, data, scenario) } returns true
        releaseLookup.complete(Unit)
        assertEquals(TileLaunchResult.Accepted, viewModel.launchGrantedScenario(grant))
        assertNull(viewModel.projectionGrant.value)
        assertEquals(TileLaunchResult.Superseded, viewModel.launchGrantedScenario(grant))
        verify(exactly = 1) { launches.launchSmartScenario(-1, data, scenario) }
    }

    @Test
    fun serviceRejectionFinishesTheAttemptWithoutReusingTheGrant() = runTest {
        val scenarios = mockk<IRepository>()
        val launches = mockk<ExternalLaunchRepository>()
        val viewModel = QSTileLauncherViewModel(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            qsTileRepository = launches,
            permissionController = mockk(),
            smartRepository = scenarios,
            dumbRepository = mockk(),
            settingsRepository = mockk(),
            appComponentsProvider = mockk(),
        )
        val data = mockk<Intent>()
        val scenario = mockk<Scenario>()
        coEvery { scenarios.getScenario(42L) } returns scenario
        every { launches.launchSmartScenario(-1, data, scenario) } returns false

        viewModel.storeProjectionGrant(-1, data, 42L)
        val grant = requireNotNull(viewModel.projectionGrant.value)

        assertEquals(TileLaunchResult.Failed, viewModel.launchGrantedScenario(grant))
        assertNull(viewModel.projectionGrant.value)
        assertEquals(TileLaunchResult.Superseded, viewModel.launchGrantedScenario(grant))
        verify(exactly = 1) { launches.launchSmartScenario(-1, data, scenario) }
    }
}
