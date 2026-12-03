/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.viewmodel

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class ScenarioStartResultTest {
    @Test
    fun serviceDisconnectionAndForegroundPermissionDenialHaveDifferentResults() {
        val serviceConnection = mockk<LocalAccessibilityServiceConnection>()
        val viewModel = ScenarioViewModel(mockk(), mockk(), mockk(), mockk(), serviceConnection, mockk())
        val context = mockk<Context> {
            every { packageName } returns "io.github.vibhor1102.macrion.debug"
            every { opPackageName } returns "io.github.vibhor1102.macrion.debug"
            every { getSystemService(AppOpsManager::class.java) } returns mockk(relaxed = true)
        }
        val scenario = mockk<DumbScenario>()
        every {
            context.checkPermission(Manifest.permission.FOREGROUND_SERVICE, any(), any())
        } returns PackageManager.PERMISSION_DENIED
        every { serviceConnection.getLocalService() } returns null

        assertEquals(ScenarioStartResult.ForegroundPermissionDenied, viewModel.loadDumbScenario(context, scenario))
        verify(exactly = 0) { serviceConnection.getLocalService() }

        every {
            context.checkPermission(Manifest.permission.FOREGROUND_SERVICE, any(), any())
        } returns PackageManager.PERMISSION_GRANTED
        assertEquals(ScenarioStartResult.Failed, viewModel.loadDumbScenario(context, scenario))
        verify(exactly = 1) { serviceConnection.getLocalService() }
    }
}
