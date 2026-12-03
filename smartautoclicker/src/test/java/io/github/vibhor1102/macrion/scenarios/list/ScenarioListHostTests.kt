/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list

import android.content.Context
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.feature.backup.ui.BackupRequest
import io.github.vibhor1102.macrion.feature.backup.ui.BackupViewModel
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioCreationViewModel
import io.github.vibhor1102.macrion.scenarios.creation.ScenarioTypeSelection
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyState
import io.github.vibhor1102.macrion.scenarios.list.copy.ScenarioCopyViewModel
import io.github.vibhor1102.macrion.scenarios.migration.ConditionsMigrationViewModel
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
class ScenarioListHostTests {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val activity = mockk<ComponentActivity>()

    @Test
    fun rebuildingTheHostReopensTheBackupDialogWithItsOriginalSelection() {
        val backup = BackupViewModel(mockk(), mockk())
        val request = BackupRequest.Export(dumbScenarioIds = listOf(3), smartScenarioIds = listOf(7))
        backup.openRequest(context, request)

        val originalHost = host(backup = backup)
        assertTrue(originalHost.isShowingBackupDialog())
        originalHost.showLocalePluginBackgroundLaunchHelp {
            throw AssertionError("Background launch help was never displayed")
        }
        assertTrue(originalHost.isShowingBackupDialog())
        originalHost.destroy()

        val recreatedHost = host(backup = backup)
        assertTrue(recreatedHost.isShowingBackupDialog())
        assertEquals(request, backup.activeRequest)
        recreatedHost.destroy()

        backup.reset()
        assertFalse(host(backup = backup).isShowingBackupDialog())
    }

    @Test
    fun recreatingHomeReopensAnUnsavedCreationDraft() {
        val creation = ScenarioCreationViewModel(context, mockk(), mockk(), mockk())
        creation.open()
        creation.setName("Unsaved title")
        creation.setSelectedType(ScenarioTypeSelection.DUMB)
        host(creation = creation).destroy()

        val recreated = host(creation = creation)

        assertTrue(recreated.hasActiveDialog())
        assertEquals("Unsaved title", creation.state.value?.name)
        assertEquals(ScenarioTypeSelection.DUMB, creation.state.value?.type)
        recreated.destroy()
    }

    @Test
    fun recreatingHomeReopensACopyWithTheSameSourceAndName() {
        val copy = ScenarioCopyViewModel(mockk(), mockk())
        copy.open(scenarioId = 25, isSmart = true, defaultName = "Original")
        copy.setCopyName("Renamed copy")
        host(copy = copy).destroy()

        val recreated = host(copy = copy)

        assertTrue(recreated.hasActiveDialog())
        assertEquals(ScenarioCopyState(25, true, "Renamed copy"), copy.state.value)
        recreated.destroy()
    }

    @Test
    fun recreatingHomeRestoresTheMigrationDialogWithoutASecondCount() {
        val migration = mockk<ConditionsMigrationViewModel> {
            every { hasUnacknowledgedMigration() } returns true
        }
        host(migration = migration).destroy()

        val recreated = host(migration = migration)

        assertTrue(recreated.hasActiveDialog())
        recreated.destroy()
    }

    private fun host(
        backup: BackupViewModel = mockk { every { activeRequest } returns null },
        creation: ScenarioCreationViewModel = mockk { every { state } returns MutableStateFlow(null) },
        copy: ScenarioCopyViewModel = mockk { every { state } returns MutableStateFlow(null) },
        migration: ConditionsMigrationViewModel = mockk { every { hasUnacknowledgedMigration() } returns false },
    ) = ScenarioListHost(
        activity = activity,
        scenarioListViewModel = mockk { every { deletion } returns MutableStateFlow(null) },
        scenarioCreationViewModel = creation,
        scenarioCopyViewModel = copy,
        backupViewModel = backup,
        conditionsMigrationViewModel = migration,
        permissionsController = mockk(),
        onLaunchScenario = {},
    )
}
