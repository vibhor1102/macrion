/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.ui

import android.content.Intent
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginActionExecutor
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfiguration
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfigurationCodec
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.ResolvedLocalePluginAction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalePluginExecutionViewModelTest {
    private val executor = mockk<LocalePluginActionExecutor>()
    private val codec = mockk<LocalePluginConfigurationCodec>()
    private val viewModel = LocalePluginExecutionViewModel(
        codec = codec,
        executor = executor,
        permissionController = mockk(),
        externalLaunchRepository = mockk(),
        appComponentsProvider = mockk(),
        settingsRepository = mockk(),
    )

    @Test
    fun resolvedActionIsAvailableWhenRebindingPermissionCallbacks() = runTest {
        val action = ResolvedLocalePluginAction.LaunchSmart(mockk())
        val configuration = mockk<LocalePluginConfiguration>()
        every { codec.decode("stored configuration") } returns configuration
        coEvery { executor.resolve(configuration) } returns action

        assertSame(action, viewModel.resolve("stored configuration"))
        assertSame(action, viewModel.resolvedAction)
    }

    @Test
    fun consentIsDispatchedOnlyOnceAndRetainsTheServiceJobAcrossActivityRecreation() {
        val consent = mockk<Intent>()
        val action = ResolvedLocalePluginAction.LaunchSmart(mockk())
        val serviceLaunch = Job()
        every { executor.launchSmart(-1, consent, action, autoRun = true) } returns serviceLaunch

        viewModel.storeProjectionGrant(-1, consent)
        val grant = requireNotNull(viewModel.projectionGrant.value)
        assertTrue(viewModel.launchGrantedSmartScenario(grant, action) { true })
        assertNull(viewModel.projectionGrant.value)
        assertSame(serviceLaunch, viewModel.smartLaunchJob)

        assertFalse(viewModel.launchGrantedSmartScenario(grant, action) { error("Auto-run already consumed") })
        verify(exactly = 1) { executor.launchSmart(any(), any(), any(), any()) }
        serviceLaunch.complete()
    }
}
