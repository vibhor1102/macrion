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
package io.github.vibhor1102.macrion.core.settings.engine

import android.util.Log
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings
import io.github.vibhor1102.macrion.core.settings.engine.data.ScenarioSortSettingsDataSource
import io.github.vibhor1102.macrion.core.settings.engine.data.SettingsDataSource
import io.github.vibhor1102.macrion.core.settings.engine.data.SettingsDataSource.Companion.DEFAULT_MAX_TOLERATED_DIFFERENCE
import io.github.vibhor1102.macrion.core.settings.engine.data.SettingsDataSource.Companion.DEFAULT_SCREENSHOT_RATE_LIMIT_PER_MINUTE

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

// Cache preferences used by synchronous callers. Flow-only callers observe DataStore directly.
@Singleton
internal class SettingsRepositoryImpl @Inject constructor(
    @Dispatcher(HiltCoroutineDispatchers.IO) ioDispatcher: CoroutineDispatcher,
    private val dataSource: SettingsDataSource,
    private val scenarioSortSettingsDatasource: ScenarioSortSettingsDataSource,
) : SettingsRepository {

    private val coroutineScope: CoroutineScope = CoroutineScope(ioDispatcher + SupervisorJob())

    // DataStore makes each edit atomic. Submit edits from this repository in the order callers made them.
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        coroutineScope.launch {
            for (write in writes) {
                try {
                    write()
                } catch (error: Exception) {
                    if (error !is IOException && error !is SecurityException) throw error
                    Log.w(TAG, "Could not write settings", error)
                }
            }
        }
    }

    private fun enqueueWrite(write: suspend () -> Unit) {
        writes.trySend(write)
    }

    private val _showOverlaysOnLockScreen = dataSource.showOverlaysOnLockScreen()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)
    override val showOverlaysOnLockScreenFlow: Flow<Boolean> = _showOverlaysOnLockScreen
    override fun showOverlaysOnLockScreen(): Boolean = _showOverlaysOnLockScreen.value
    override fun setShowOverlaysOnLockScreen(show: Boolean) {
        enqueueWrite { dataSource.setShowOverlaysOnLockScreen(show) }
    }

    private val _isLegacyNotificationUiEnabledFlow: StateFlow<Boolean> = dataSource.isLegacyNotificationUiEnabled()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)
    override val isLegacyNotificationUiEnabledFlow: Flow<Boolean> = _isLegacyNotificationUiEnabledFlow

    private val _isEntireScreenCaptureForcedFlow: StateFlow<Boolean> = dataSource.isEntireScreenCaptureForced()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)
    override val isEntireScreenCaptureForcedFlow: Flow<Boolean> = _isEntireScreenCaptureForcedFlow

    override val isFilterScenarioUiEnabledFlow: Flow<Boolean> =
        dataSource.isFilterScenarioUiEnabled().distinctUntilChanged()

    override val isScenarioSwitcherEnabledFlow: Flow<Boolean> =
        dataSource.isScenarioSwitcherEnabled().distinctUntilChanged()

    override val isHomeButtonEnabledFlow: Flow<Boolean> =
        dataSource.isHomeButtonEnabled().distinctUntilChanged()

    override suspend fun isHomeButtonEnabled(): Boolean =
        isHomeButtonEnabledFlow.first()

    override val isStopConfirmationEnabledFlow: Flow<Boolean> =
        dataSource.isStopConfirmationEnabled().distinctUntilChanged()

    override suspend fun isStopConfirmationEnabled(): Boolean =
        isStopConfirmationEnabledFlow.first()

    private val _isInputBlockWorkaroundEnabledFlow: StateFlow<Boolean> = dataSource.isInputBlockWorkaroundEnabled()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)
    override val isInputBlockWorkaroundEnabledFlow: Flow<Boolean> = _isInputBlockWorkaroundEnabledFlow

    private val _isNativeSemanticDetectionEnabledFlow: StateFlow<Boolean> = dataSource.isNativeSemanticDetectionEnabled()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)
    override val isNativeSemanticDetectionEnabledFlow: Flow<Boolean> = _isNativeSemanticDetectionEnabledFlow

    private val _toolbarScalePercentFlow: StateFlow<Int> = dataSource.toolbarScalePercent()
        .stateIn(coroutineScope, SharingStarted.Eagerly, 100)
    override val toolbarScalePercentFlow: Flow<Int> = _toolbarScalePercentFlow

    override fun getToolbarScalePercent(): Int = _toolbarScalePercentFlow.value

    override fun setToolbarScalePercent(percent: Int) {
        enqueueWrite { dataSource.setToolbarScalePercent(percent) }
    }

    private val _areAdvancedSettingsEnabledFlow: StateFlow<Boolean> = dataSource.areAdvancedSettingsEnabled()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)
    override val areAdvancedSettingsEnabledFlow: Flow<Boolean> = _areAdvancedSettingsEnabledFlow

    override fun areAdvancedSettingsEnabled(): Boolean = _areAdvancedSettingsEnabledFlow.value

    override fun enableAdvancedSettings() {
        enqueueWrite { dataSource.setAdvancedSettingsEnabled(true) }
    }

    override fun disableAdvancedSettingsAndRestoreDefaults() {
        enqueueWrite { dataSource.setAdvancedSettingsEnabled(false, restoreDefaults = true) }
    }

    override val hasSeenAdvancedWarningFlow: Flow<Boolean> = dataSource.hasSeenAdvancedWarning()
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)

    private val _maxToleratedDifferenceFlow: StateFlow<Int> = dataSource.effectiveMaxToleratedDifference()
        .stateIn(coroutineScope, SharingStarted.Eagerly, DEFAULT_MAX_TOLERATED_DIFFERENCE)
    override val maxToleratedDifferenceFlow: Flow<Int> = _maxToleratedDifferenceFlow

    override fun getMaxToleratedDifference(): Int = _maxToleratedDifferenceFlow.value

    override fun setMaxToleratedDifference(difference: Int) {
        enqueueWrite { dataSource.setMaxToleratedDifference(difference) }
    }

    private val _screenshotRateLimitPerMinuteFlow: StateFlow<Int> = dataSource.effectiveScreenshotRateLimitPerMinute()
        .stateIn(coroutineScope, SharingStarted.Eagerly, DEFAULT_SCREENSHOT_RATE_LIMIT_PER_MINUTE)
    override val screenshotRateLimitPerMinuteFlow: Flow<Int> = _screenshotRateLimitPerMinuteFlow

    override fun getScreenshotRateLimitPerMinute(): Int = _screenshotRateLimitPerMinuteFlow.value

    override fun setScreenshotRateLimitPerMinute(limit: Int) {
        enqueueWrite { dataSource.setScreenshotRateLimitPerMinute(limit) }
    }

    override val toolbarAutoHideSettings: Flow<ToolbarAutoHideSettings> = dataSource.toolbarAutoHideSettings()
        .distinctUntilChanged()

    override fun configureToolbarAutoHide(delaySeconds: Int?) {
        enqueueWrite { dataSource.configureToolbarAutoHide(delaySeconds) }
    }

    override fun toggleToolbarAutoHide() {
        enqueueWrite { dataSource.toggleToolbarAutoHide() }
    }

    override val allowPreviewHandleEditingFlow: Flow<Boolean> =
        dataSource.allowPreviewHandleEditing()

    override fun togglePreviewHandleEditing() {
        enqueueWrite { dataSource.togglePreviewHandleEditing() }
    }

    override val scenarioSortSettings: Flow<ScenarioSortSettings> = scenarioSortSettingsDatasource.getSortConfig()



    override fun toggleFilterScenarioUi() {
        enqueueWrite { dataSource.toggleFilterScenarioUi() }
    }

    override fun toggleScenarioSwitcher() {
        enqueueWrite { dataSource.toggleScenarioSwitcher() }
    }

    override fun toggleHomeButton() {
        enqueueWrite { dataSource.toggleHomeButton() }
    }

    override fun toggleStopConfirmation() {
        enqueueWrite { dataSource.toggleStopConfirmation() }
    }


    override fun isLegacyNotificationUiEnabled(): Boolean =
        _isLegacyNotificationUiEnabledFlow.value

    override fun toggleLegacyNotificationUi() {
        enqueueWrite { dataSource.toggleLegacyNotificationUi() }
    }


    override fun isEntireScreenCaptureForced(): Boolean =
        _isEntireScreenCaptureForcedFlow.value

    override fun toggleForceEntireScreenCapture() {
        enqueueWrite { dataSource.toggleForceEntireScreenCapture() }
    }


    override fun isInputBlockWorkaroundEnabled(): Boolean =
        _isInputBlockWorkaroundEnabledFlow.value

    override fun toggleInputBlockWorkaround() {
        enqueueWrite { dataSource.toggleInputBlockWorkaround() }
    }

    override fun isNativeSemanticDetectionEnabled(): Boolean =
        _isNativeSemanticDetectionEnabledFlow.value

    override fun toggleNativeSemanticDetection() {
        enqueueWrite { dataSource.toggleNativeSemanticDetection() }
    }

    override fun setScenarioSortType(type: ScenarioSortType) {
        enqueueWrite { scenarioSortSettingsDatasource.setSortType(type) }
    }

    override fun setScenarioSortOrder(invertSortOrder: Boolean) {
        enqueueWrite { scenarioSortSettingsDatasource.setSortOrder(invertSortOrder) }
    }

    override fun setScenarioSortShowDumb(show: Boolean) {
        enqueueWrite { scenarioSortSettingsDatasource.setShowDumb(show) }
    }

    override fun setScenarioSortShowSmart(show: Boolean) {
        enqueueWrite { scenarioSortSettingsDatasource.setShowSmart(show) }
    }
}

private const val TAG = "SettingsRepository"
