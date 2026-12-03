/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain

import android.content.Intent
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalePluginActionExecutorTest {

    private val smartRepository = mockk<IRepository>()
    private val dumbRepository = mockk<IDumbRepository>()
    private val externalLaunchRepository = mockk<ExternalLaunchRepository>(relaxed = true)
    private val executor = LocalePluginActionExecutor(
        ioDispatcher = UnconfinedTestDispatcher(),
        smartRepository = smartRepository,
        dumbRepository = dumbRepository,
        externalLaunchRepository = externalLaunchRepository,
    )

    @Test
    fun `stop resolves without a scenario and executes stop`() = runTest {
        val action = executor.resolve(LocalePluginConfiguration(operation = LocalePluginOperation.STOP))

        assertSame(ResolvedLocalePluginAction.Stop, action)
        executor.executeStop()
        verify(exactly = 1) { externalLaunchRepository.stopScenarios() }
    }

    @Test
    fun `run current resolves without a scenario and delegates to the live session`() = runTest {
        val action = executor.resolve(LocalePluginConfiguration(operation = LocalePluginOperation.RUN_CURRENT))

        assertSame(ResolvedLocalePluginAction.RunCurrent, action)
        executor.executeRunCurrent()
        verify(exactly = 1) { externalLaunchRepository.runCurrentScenario() }
    }

    @Test
    fun `smart launch resolves and uses atomic replacement with fresh projection`() = runTest {
        val scenario = mockk<Scenario>()
        coEvery { smartRepository.getScenario(42L) } returns scenario

        val action = executor.resolve(
            LocalePluginConfiguration(
                operation = LocalePluginOperation.LAUNCH,
                scenarioId = 42L,
                isSmart = true,
            )
        )

        assertTrue(action is ResolvedLocalePluginAction.LaunchSmart)
        assertSame(scenario, (action as ResolvedLocalePluginAction.LaunchSmart).scenario)
        val projectionData = mockk<Intent>()
        every { externalLaunchRepository.replaceSmartScenario(RESULT_OK, projectionData, scenario, autoStart = false) } returns null
        executor.launchSmart(RESULT_OK, projectionData, action)
        verify(exactly = 1) {
            externalLaunchRepository.replaceSmartScenario(RESULT_OK, projectionData, scenario, autoStart = false)
        }
    }

    @Test
    fun `smart launch forwards autoRun to repository`() = runTest {
        val scenario = mockk<Scenario>()
        val action = ResolvedLocalePluginAction.LaunchSmart(scenario)
        val projectionData = mockk<Intent>()
        every { externalLaunchRepository.replaceSmartScenario(RESULT_OK, projectionData, scenario, autoStart = true) } returns null
        executor.launchSmart(RESULT_OK, projectionData, action, autoRun = true)
        verify(exactly = 1) {
            externalLaunchRepository.replaceSmartScenario(RESULT_OK, projectionData, scenario, autoStart = true)
        }
    }

    @Test
    fun `smart launch reports success when the live session handles the switch`() = runTest {
        val scenario = scenario(42L)
        coEvery { externalLaunchRepository.replaceSmartScenarioWithCurrentProjection(scenario) } returns true

        assertTrue(executor.launchSmartWithCurrentProjection(ResolvedLocalePluginAction.LaunchSmart(scenario)))
        coVerify(exactly = 1) { externalLaunchRepository.replaceSmartScenarioWithCurrentProjection(scenario) }
    }

    @Test
    fun `declined reuse lets the receiver request fresh consent`() = runTest {
        val scenario = scenario(42L)
        coEvery { externalLaunchRepository.replaceSmartScenarioWithCurrentProjection(scenario) } returns false

        assertFalse(executor.launchSmartWithCurrentProjection(ResolvedLocalePluginAction.LaunchSmart(scenario)))
    }

    @Test
    fun `reports when the user is editing the current scenario`() {
        every { externalLaunchRepository.isScenarioConfigurationOpen() } returns true

        assertTrue(executor.isScenarioConfigurationOpen())
    }

    @Test
    fun `dumb launch resolves and uses atomic replacement`() = runTest {
        coEvery { dumbRepository.getScenarioName(7L) } returns "Simple"

        val action = executor.resolve(
            LocalePluginConfiguration(
                operation = LocalePluginOperation.LAUNCH,
                scenarioId = 7L,
                isSmart = false,
            )
        )

        assertTrue(action is ResolvedLocalePluginAction.LaunchDumb)
        assertEquals("Simple", action?.scenarioName)
        executor.launchDumb(action as ResolvedLocalePluginAction.LaunchDumb)
        verify(exactly = 1) { externalLaunchRepository.replaceDumbScenario(7L) }
    }

    @Test
    fun `dumb launch leaves the already running scenario untouched`() {
        every { externalLaunchRepository.isDumbScenarioLoaded(7L) } returns true

        executor.launchDumb(ResolvedLocalePluginAction.LaunchDumb(7L, "Simple"))

        verify(exactly = 0) { externalLaunchRepository.replaceDumbScenario(any()) }
    }

    @Test
    fun `a deleted Simple scenario has no launch target`() = runTest {
        coEvery { dumbRepository.getScenarioName(99L) } returns null

        assertNull(executor.resolve(
            LocalePluginConfiguration(operation = LocalePluginOperation.LAUNCH, scenarioId = 99L, isSmart = false),
        ))
    }

    @Test
    fun `deleted scenarios do not resolve`() = runTest {
        coEvery { smartRepository.getScenario(99L) } returns null

        assertNull(
            executor.resolve(
                LocalePluginConfiguration(
                    operation = LocalePluginOperation.LAUNCH,
                    scenarioId = 99L,
                    isSmart = true,
                )
            )
        )
    }
}

private const val RESULT_OK = -1

private fun scenario(id: Long) = Scenario(
    id = Identifier(databaseId = id),
    name = "Scenario $id",
    detectionQuality = 100,
)
