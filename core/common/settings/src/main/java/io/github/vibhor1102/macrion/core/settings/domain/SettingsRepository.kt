/*
 * Copyright (C) 2026 Kevin Buzeau
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.settings.domain

import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings
import kotlinx.coroutines.flow.Flow

interface SettingsRepository {

    val showOverlaysOnLockScreenFlow: Flow<Boolean>
    fun showOverlaysOnLockScreen(): Boolean
    fun setShowOverlaysOnLockScreen(show: Boolean)

    val isLegacyNotificationUiEnabledFlow: Flow<Boolean>
    fun isLegacyNotificationUiEnabled(): Boolean
    fun toggleLegacyNotificationUi()

    val isEntireScreenCaptureForcedFlow: Flow<Boolean>
    fun isEntireScreenCaptureForced(): Boolean
    fun toggleForceEntireScreenCapture()

    val isFilterScenarioUiEnabledFlow: Flow<Boolean>
    fun toggleFilterScenarioUi()

    val isScenarioSwitcherEnabledFlow: Flow<Boolean>
    fun toggleScenarioSwitcher()

    val isHomeButtonEnabledFlow: Flow<Boolean>
    suspend fun isHomeButtonEnabled(): Boolean
    fun toggleHomeButton()

    val isStopConfirmationEnabledFlow: Flow<Boolean>
    suspend fun isStopConfirmationEnabled(): Boolean
    fun toggleStopConfirmation()

    val isInputBlockWorkaroundEnabledFlow: Flow<Boolean>
    fun isInputBlockWorkaroundEnabled(): Boolean
    fun toggleInputBlockWorkaround()

    /**
     * Opt-in (default-off) experiment: keep the active native detector, loaded OCR models,
     * prepared template cache, scaled ImageReader, and decoded condition bitmaps warm across
     * pause/resume, preview, and scenario switches while MediaProjection remains active.
     */
    fun isWarmDetectionSessionEnabled(): Boolean = false

    val toolbarScalePercentFlow: Flow<Int>
    fun getToolbarScalePercent(): Int
    fun setToolbarScalePercent(percent: Int)

    val areAdvancedSettingsEnabledFlow: Flow<Boolean>
    fun areAdvancedSettingsEnabled(): Boolean
    fun enableAdvancedSettings()
    fun disableAdvancedSettingsAndRestoreDefaults()

    val hasSeenAdvancedWarningFlow: Flow<Boolean>

    val maxToleratedDifferenceFlow: Flow<Int>
    fun getMaxToleratedDifference(): Int
    fun setMaxToleratedDifference(difference: Int)

    val screenshotRateLimitPerMinuteFlow: Flow<Int>
    fun getScreenshotRateLimitPerMinute(): Int
    fun setScreenshotRateLimitPerMinute(limit: Int)

    val toolbarAutoHideSettings: Flow<ToolbarAutoHideSettings>
    /** A null delay disables auto-hide while preserving the last selected delay. */
    fun configureToolbarAutoHide(delaySeconds: Int?)
    fun toggleToolbarAutoHide()

    val allowPreviewHandleEditingFlow: Flow<Boolean>
    fun togglePreviewHandleEditing()

    val scenarioSortSettings: Flow<ScenarioSortSettings>
    fun setScenarioSortType(type: ScenarioSortType)
    fun setScenarioSortOrder(invertSortOrder: Boolean)
    fun setScenarioSortShowDumb(show: Boolean)
    fun setScenarioSortShowSmart(show: Boolean)
}
