/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.settings.engine

import android.os.Build
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import io.github.vibhor1102.macrion.core.settings.engine.data.ScenarioSortSettingsDataSource
import io.github.vibhor1102.macrion.core.settings.engine.data.SettingsDataSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SettingsRepositoryColdStartTest {

    @Test
    fun singleDataStoreCollectorServesAllCachedGetters() = runTest {
        val upstreamCollectors = AtomicInteger(0)
        val backing = MutableStateFlow<Preferences>(emptyPreferences())
        val trackedFlow = backing.onStart { upstreamCollectors.incrementAndGet() }

        val dataSource = mockk<SettingsDataSource>(relaxed = true) {
            every { preferences } returns trackedFlow
            every { readToolbarScalePercent(any()) } answers {
                firstArg<Preferences>()[SettingsDataSource.KEY_TOOLBAR_SCALE_PERCENT] ?: 100
            }
            every { readEffectiveMaxToleratedDifference(any()) } answers {
                firstArg<Preferences>()[SettingsDataSource.KEY_MAX_TOLERATED_DIFFERENCE]
                    ?: SettingsDataSource.DEFAULT_MAX_TOLERATED_DIFFERENCE
            }
            every { readShowOverlaysOnLockScreen(any()) } returns false
            every { readAreAdvancedSettingsEnabled(any()) } returns false
            every { readEffectiveScreenshotRateLimitPerMinute(any()) } returns SettingsDataSource.DEFAULT_SCREENSHOT_RATE_LIMIT_PER_MINUTE
            every { readIsLegacyNotificationUiEnabled(any()) } returns false
            every { readIsEntireScreenCaptureForced(any()) } returns false
            every { readIsInputBlockWorkaroundEnabled(any()) } returns false
            every { readHasSeenAdvancedWarning(any()) } returns false
        }
        val sortSettings = mockk<ScenarioSortSettingsDataSource> {
            every { getSortConfig() } returns emptyFlow()
        }

        val repo = SettingsRepositoryImpl(StandardTestDispatcher(testScheduler), dataSource, sortSettings)
        runCurrent()

        assertEquals(
            "SettingsRepositoryImpl should attach a single DataStore collector (previously 9)",
            1,
            upstreamCollectors.get(),
        )
        assertFalse(repo.showOverlaysOnLockScreen())
        assertEquals(100, repo.getToolbarScalePercent())
        assertEquals(SettingsDataSource.DEFAULT_MAX_TOLERATED_DIFFERENCE, repo.getMaxToleratedDifference())

        val updated: MutablePreferences = mutablePreferencesOf(
            SettingsDataSource.KEY_TOOLBAR_SCALE_PERCENT to 125,
            SettingsDataSource.KEY_MAX_TOLERATED_DIFFERENCE to 35,
        )
        backing.value = updated
        runCurrent()

        assertEquals(125, repo.getToolbarScalePercent())
        assertEquals(35, repo.getMaxToleratedDifference())
        assertEquals(1, upstreamCollectors.get())
    }
}
