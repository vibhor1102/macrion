/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list

import android.content.Context
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.feature.backup.ui.BackupRequest
import io.github.vibhor1102.macrion.feature.backup.ui.BackupViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScenarioListHostBackupTests {
    @Test
    fun rebuildingTheHostReopensTheBackupDialogWithItsOriginalSelection() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backup = BackupViewModel(mockk(), mockk())
        val request = BackupRequest.Export(dumbScenarioIds = listOf(3), smartScenarioIds = listOf(7))
        backup.openRequest(context, request)
        val activity = mockk<ComponentActivity>()
        fun host() = ScenarioListHost(
            activity = activity,
            scenarioListViewModel = mockk {
                every { deletion } returns MutableStateFlow(null)
            },
            scenarioCreationViewModel = mockk(),
            scenarioCopyViewModel = mockk(),
            backupViewModel = backup,
            conditionsMigrationViewModel = mockk(),
            permissionsController = mockk(),
            onLaunchScenario = {},
        )

        val originalHost = host()
        assertTrue(originalHost.isShowingBackupDialog())
        originalHost.showLocalePluginBackgroundLaunchHelp {
            throw AssertionError("Background launch help was never displayed")
        }
        assertTrue(originalHost.isShowingBackupDialog())
        originalHost.destroy()

        val recreatedHost = host()
        assertTrue(recreatedHost.isShowingBackupDialog())
        assertEquals(request, backup.activeRequest)
        recreatedHost.destroy()

        backup.reset()
        assertFalse(host().isShowingBackupDialog())
    }
}
