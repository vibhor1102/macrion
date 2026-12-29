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
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

// Share a single DataStore collector across all synchronous cached preferences.
// Write consumer starts lazily on the first edit to avoid an idle coroutine on cold start.
@Singleton
internal class SettingsRepositoryImpl @Inject constructor(
    @Dispatcher(HiltCoroutineDispatchers.IO) ioDispatcher: CoroutineDispatcher,
    private val dataSource: SettingsDataSource,
    private val scenarioSortSettingsDatasource: ScenarioSortSettingsDataSource,
) : SettingsRepository {

    private val coroutineScope: CoroutineScope = CoroutineScope(ioDispatcher + SupervisorJob())

    // DataStore makes each edit atomic. Submit edits from this repository in the order callers made them.
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val writeConsumerStarted = AtomicBoolean(false)

    private fun startWriteConsumer() {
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
        if (writeConsumerStarted.compareAndSet(false, true)) {
            startWriteConsumer()
        }
        writes.trySend(write)
    }

    private val preferencesState: StateFlow<Preferences> = dataSource.preferences
        .stateIn(coroutineScope, SharingStarted.Eagerly, emptyPreferences())

    override val showOverlaysOnLockScreenFlow: Flow<Boolean> = preferencesState
        .map(dataSource::readShowOverlaysOnLockScreen)
        .distinctUntilChanged()
    override fun showOverlaysOnLockScreen(): Boolean =
        dataSource.readShowOverlaysOnLockScreen(preferencesState.value)
    override fun setShowOverlaysOnLockScreen(show: Boolean) {
        enqueueWrite { dataSource.setShowOverlaysOnLockScreen(show) }
    }

    override val isLegacyNotificationUiEnabledFlow: Flow<Boolean> = preferencesState
        .map(dataSource::readIsLegacyNotificationUiEnabled)
        .distinctUntilChanged()

    override val isEntireScreenCaptureForcedFlow: Flow<Boolean> = preferencesState
        .map(dataSource::readIsEntireScreenCaptureForced)
        .distinctUntilChanged()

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

    override val isInputBlockWorkaroundEnabledFlow: Flow<Boolean> = preferencesState
        .map(dataSource::readIsInputBlockWorkaroundEnabled)
        .distinctUntilChanged()

    override val toolbarScalePercentFlow: Flow<Int> = preferencesState
        .map(dataSource::readToolbarScalePercent)
        .distinctUntilChanged()

    override fun getToolbarScalePercent(): Int =
        dataSource.readToolbarScalePercent(preferencesState.value)

    override fun setToolbarScalePercent(percent: Int) {
        enqueueWrite { dataSource.setToolbarScalePercent(percent) }
    }

    override val areAdvancedSettingsEnabledFlow: Flow<Boolean> = preferencesState
        .map(dataSource::readAreAdvancedSettingsEnabled)
        .distinctUntilChanged()

    override fun areAdvancedSettingsEnabled(): Boolean =
        dataSource.readAreAdvancedSettingsEnabled(preferencesState.value)

    override fun enableAdvancedSettings() {
        enqueueWrite { dataSource.setAdvancedSettingsEnabled(true) }
    }

    override fun disableAdvancedSettingsAndRestoreDefaults() {
        enqueueWrite { dataSource.setAdvancedSettingsEnabled(false, restoreDefaults = true) }
    }

    override val hasSeenAdvancedWarningFlow: Flow<Boolean> = preferencesState
        .map(dataSource::readHasSeenAdvancedWarning)
        .distinctUntilChanged()

    override val maxToleratedDifferenceFlow: Flow<Int> = preferencesState
        .map(dataSource::readEffectiveMaxToleratedDifference)
        .distinctUntilChanged()

    override fun getMaxToleratedDifference(): Int =
        dataSource.readEffectiveMaxToleratedDifference(preferencesState.value)

    override fun setMaxToleratedDifference(difference: Int) {
        enqueueWrite { dataSource.setMaxToleratedDifference(difference) }
    }

    override val screenshotRateLimitPerMinuteFlow: Flow<Int> = preferencesState
        .map(dataSource::readEffectiveScreenshotRateLimitPerMinute)
        .distinctUntilChanged()

    override fun getScreenshotRateLimitPerMinute(): Int =
        dataSource.readEffectiveScreenshotRateLimitPerMinute(preferencesState.value)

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
        dataSource.readIsLegacyNotificationUiEnabled(preferencesState.value)

    override fun toggleLegacyNotificationUi() {
        enqueueWrite { dataSource.toggleLegacyNotificationUi() }
    }


    override fun isEntireScreenCaptureForced(): Boolean =
        dataSource.readIsEntireScreenCaptureForced(preferencesState.value)

    override fun toggleForceEntireScreenCapture() {
        enqueueWrite { dataSource.toggleForceEntireScreenCapture() }
    }


    override fun isInputBlockWorkaroundEnabled(): Boolean =
        dataSource.readIsInputBlockWorkaroundEnabled(preferencesState.value)

    override fun toggleInputBlockWorkaround() {
        enqueueWrite { dataSource.toggleInputBlockWorkaround() }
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
