/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui

import android.content.Intent
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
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
        val scenario = mockk<DumbScenario>()
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<DumbScenario>()
        coEvery { scenarios.getDumbScenario(42L) } coAnswers {
            lookupStarted.complete(Unit)
            releaseLookup.await()
        }

        val launcher = launch { viewModel.launchDumbScenario(42L) }
        lookupStarted.await()
        assertFalse(launcher.isCompleted)
        verify(exactly = 0) { launches.launchDumbScenario(any()) }

        releaseLookup.complete(scenario)
        launcher.join()
        verify(exactly = 1) { launches.launchDumbScenario(scenario) }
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
        val scenario = mockk<DumbScenario>()
        coEvery { scenarios.getDumbScenario(42L) } throws IllegalStateException("Cannot read scenario")

        assertEquals(TileLaunchResult.Failed, viewModel.launchDumbScenario(42L))
        verify(exactly = 0) { launches.launchDumbScenario(any()) }

        coEvery { scenarios.getDumbScenario(42L) } returns scenario
        every { launches.launchDumbScenario(scenario) } returns true
        assertEquals(TileLaunchResult.Accepted, viewModel.launchDumbScenario(42L))
        verify(exactly = 1) { launches.launchDumbScenario(scenario) }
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
