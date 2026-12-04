/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.settings.engine.data

import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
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
    @OptIn(ExperimentalCoroutinesApi::class)
    fun unrelatedChangesDoNotEmitToolbarAutoHideSettings() = runTest {
        val settings = SettingsDataSource(ApplicationProvider.getApplicationContext(), StandardTestDispatcher(testScheduler))
        val updates = Channel<ToolbarAutoHideSettings>(Channel.UNLIMITED)
        backgroundScope.launch {
            settings.toolbarAutoHideSettings().collect { updates.send(it) }
        }

        assertEquals(ToolbarAutoHideSettings(), updates.receive())
        settings.setAdvancedSettingsEnabled(true)
        runCurrent()
        assertTrue(updates.tryReceive().isFailure)
        settings.configureToolbarAutoHide(120)

        assertEquals(ToolbarAutoHideSettings(enabled = true, delaySeconds = 120), updates.receive())
    }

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
        assertFalse(settings.toolbarAutoHideSettings().first().enabled)

        settings.toggleToolbarAutoHide()
        assertTrue(settings.toolbarAutoHideSettings().first().enabled)

        List(10) { async { settings.toggleToolbarAutoHide() } }.awaitAll()
        assertTrue(settings.toolbarAutoHideSettings().first().enabled)

        settings.toggleToolbarAutoHide()
        assertFalse(settings.toolbarAutoHideSettings().first().enabled)
    }

    @Test
    fun configuringAutoHideEnablesTheChosenDelayAndDisablingKeepsIt() = runTest {
        val settings = SettingsDataSource(ApplicationProvider.getApplicationContext(), Dispatchers.IO)
        assertEquals(ToolbarAutoHideSettings(), settings.toolbarAutoHideSettings().first())

        settings.configureToolbarAutoHide(120)
        assertEquals(ToolbarAutoHideSettings(enabled = true, delaySeconds = 120), settings.toolbarAutoHideSettings().first())

        settings.configureToolbarAutoHide(null)
        assertEquals(ToolbarAutoHideSettings(enabled = false, delaySeconds = 120), settings.toolbarAutoHideSettings().first())

        settings.toggleToolbarAutoHide()
        assertEquals(ToolbarAutoHideSettings(enabled = true, delaySeconds = 120), settings.toolbarAutoHideSettings().first())
    }

    @Test
    fun enablingAdvancedSettingsRecordsTheWarningAcknowledgement() = runTest {
        val settings = SettingsDataSource(ApplicationProvider.getApplicationContext(), Dispatchers.IO)
        assertFalse(settings.hasSeenAdvancedWarning().first())

        settings.setAdvancedSettingsEnabled(true)
        assertTrue(settings.areAdvancedSettingsEnabled().first())
        assertTrue(settings.hasSeenAdvancedWarning().first())

        settings.setAdvancedSettingsEnabled(false, restoreDefaults = true)
        assertTrue(settings.hasSeenAdvancedWarning().first())
    }
}
