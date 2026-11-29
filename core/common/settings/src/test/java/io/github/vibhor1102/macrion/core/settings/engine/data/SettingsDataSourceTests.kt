/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.settings.engine.data

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SettingsDataSourceTests {

    @Test
    fun disablingAndRestoringDefaultsClearsSavedAdvancedOverrides() = runTest {
        val settings = SettingsDataSource(ApplicationProvider.getApplicationContext(), Dispatchers.IO)
        settings.setAdvancedSettingsEnabled(true)
        settings.setShowOverlaysOnLockScreen(true)
        settings.setMaxToleratedDifference(35)
        settings.setScreenshotRateLimitPerMinute(25)

        settings.setAdvancedSettingsEnabled(false, restoreDefaults = true)
        assertFalse(settings.areAdvancedSettingsEnabled().first())
        settings.setAdvancedSettingsEnabled(true)

        assertFalse(settings.showOverlaysOnLockScreen().first())
        assertEquals(20, settings.effectiveMaxToleratedDifference().first())
        assertEquals(10, settings.effectiveScreenshotRateLimitPerMinute().first())
    }

    @Test
    fun disablingAdvancedSettingsUsesDefaultsAndRetainsConfiguredValues() = runTest {
        val settings = SettingsDataSource(ApplicationProvider.getApplicationContext(), Dispatchers.IO)
        settings.setMaxToleratedDifference(35)
        settings.setScreenshotRateLimitPerMinute(25)

        assertEquals(20, settings.effectiveMaxToleratedDifference().first())
        assertEquals(10, settings.effectiveScreenshotRateLimitPerMinute().first())

        settings.setAdvancedSettingsEnabled(true)
        assertEquals(35, settings.effectiveMaxToleratedDifference().first())
        assertEquals(25, settings.effectiveScreenshotRateLimitPerMinute().first())

        settings.setAdvancedSettingsEnabled(false)
        assertEquals(20, settings.effectiveMaxToleratedDifference().first())
        assertEquals(10, settings.effectiveScreenshotRateLimitPerMinute().first())

        settings.setAdvancedSettingsEnabled(true)
        assertEquals(35, settings.effectiveMaxToleratedDifference().first())
        assertEquals(25, settings.effectiveScreenshotRateLimitPerMinute().first())
    }

    @Test
    fun toolbarToggleUsesTheSameDefaultAsReadsAndKeepsEveryConcurrentEdit() = runTest {
        val settings = SettingsDataSource(ApplicationProvider.getApplicationContext(), Dispatchers.IO)
        assertFalse(settings.isToolbarAutoHideEnabled().first())

        settings.toggleToolbarAutoHide()
        assertTrue(settings.isToolbarAutoHideEnabled().first())

        List(10) { async { settings.toggleToolbarAutoHide() } }.awaitAll()
        assertTrue(settings.isToolbarAutoHideEnabled().first())

        settings.toggleToolbarAutoHide()
        assertFalse(settings.isToolbarAutoHideEnabled().first())
    }
}
