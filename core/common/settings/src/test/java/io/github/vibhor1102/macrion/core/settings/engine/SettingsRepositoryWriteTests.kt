/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.settings.engine

import android.os.Build
import androidx.datastore.preferences.core.emptyPreferences
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings
import io.github.vibhor1102.macrion.core.settings.engine.data.ScenarioSortSettingsDataSource
import io.github.vibhor1102.macrion.core.settings.engine.data.SettingsDataSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SettingsRepositoryWriteTests {

    @Test
    fun resetWaitsForAnEarlierEditToFinish() = runTest {
        val allowWriteToFinish = CompletableDeferred<Unit>()
        val dataSource = fakeDataSource().apply {
            coEvery { setMaxToleratedDifference(35) } coAnswers {
                allowWriteToFinish.await()
                emptyPreferences()
            }
            coEvery { setAdvancedSettingsEnabled(false, restoreDefaults = true) } returns emptyPreferences()
        }
        val settings = settingsRepository(StandardTestDispatcher(testScheduler), dataSource)

        settings.setMaxToleratedDifference(35)
        settings.disableAdvancedSettingsAndRestoreDefaults()
        runCurrent()

        coVerify(exactly = 1) { dataSource.setMaxToleratedDifference(35) }
        coVerify(exactly = 0) { dataSource.setAdvancedSettingsEnabled(false, restoreDefaults = true) }

        allowWriteToFinish.complete(Unit)
        runCurrent()

        coVerify(exactly = 1) { dataSource.setAdvancedSettingsEnabled(false, restoreDefaults = true) }
    }

    @Test
    fun aFailedWriteDoesNotDiscardLaterEdits() = runTest {
        val dataSource = fakeDataSource().apply {
            coEvery { setToolbarScalePercent(115) } throws IOException("Storage temporarily unavailable")
            coEvery { setToolbarScalePercent(120) } throws SecurityException("Storage access denied")
            coEvery { setToolbarScalePercent(125) } returns emptyPreferences()
        }
        val settings = settingsRepository(StandardTestDispatcher(testScheduler), dataSource)

        settings.setToolbarScalePercent(115)
        settings.setToolbarScalePercent(120)
        settings.setToolbarScalePercent(125)
        runCurrent()

        coVerify(exactly = 1) { dataSource.setToolbarScalePercent(125) }
    }

    private fun fakeDataSource(): SettingsDataSource = mockk {
        val booleanPreferences = emptyFlow<Boolean>()
        val integerPreferences = emptyFlow<Int>()
        every { showOverlaysOnLockScreen() } returns booleanPreferences
        every { isLegacyNotificationUiEnabled() } returns booleanPreferences
        every { isEntireScreenCaptureForced() } returns booleanPreferences
        every { isFilterScenarioUiEnabled() } returns booleanPreferences
        every { isScenarioSwitcherEnabled() } returns booleanPreferences
        every { isHomeButtonEnabled() } returns booleanPreferences
        every { isStopConfirmationEnabled() } returns booleanPreferences
        every { isInputBlockWorkaroundEnabled() } returns booleanPreferences
        every { toolbarScalePercent() } returns integerPreferences
        every { areAdvancedSettingsEnabled() } returns booleanPreferences
        every { hasSeenAdvancedWarning() } returns booleanPreferences
        every { effectiveMaxToleratedDifference() } returns integerPreferences
        every { effectiveScreenshotRateLimitPerMinute() } returns integerPreferences
        every { toolbarAutoHideSettings() } returns emptyFlow<ToolbarAutoHideSettings>()
        every { allowPreviewHandleEditing() } returns booleanPreferences
    }

    private fun settingsRepository(dispatcher: CoroutineDispatcher, dataSource: SettingsDataSource): SettingsRepositoryImpl {
        val sortSettings = mockk<ScenarioSortSettingsDataSource> {
            every { getSortConfig() } returns emptyFlow()
        }
        return SettingsRepositoryImpl(dispatcher, dataSource, sortSettings)
    }
}
