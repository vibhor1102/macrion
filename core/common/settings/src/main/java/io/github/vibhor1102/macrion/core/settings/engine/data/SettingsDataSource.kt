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
package io.github.vibhor1102.macrion.core.settings.engine.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey

import io.github.vibhor1102.macrion.core.base.PreferencesDataStore
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.workarounds.isImpactedByInputBlock
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

import javax.inject.Inject
import javax.inject.Singleton


@Singleton
internal class SettingsDataSource @Inject constructor(
    @ApplicationContext context: Context,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
) {

    internal companion object {
        const val PREFERENCES_FILE_NAME = "settings"
        private val defaultToolbarAutoHideSettings = ToolbarAutoHideSettings()
        const val DEFAULT_MAX_TOLERATED_DIFFERENCE = 20
        const val DEFAULT_SCREENSHOT_RATE_LIMIT_PER_MINUTE = 10

        val KEY_SHOW_OVERLAYS_ON_LOCK_SCREEN = booleanPreferencesKey("showOverlaysOnLockScreen")

        val KEY_TOOLBAR_SCALE_PERCENT: Preferences.Key<Int> =
            intPreferencesKey("toolbarScalePercent")
        private val FILTER_SCENARIO_UI = TogglePreference("isFilterScenarioUiEnabled", default = true)
        private val SCENARIO_SWITCHER = TogglePreference("isScenarioSwitcherEnabled", default = false)
        private val HOME_BUTTON = TogglePreference("isHomeButtonEnabled", default = false)
        private val STOP_CONFIRMATION = TogglePreference("isStopConfirmationEnabled", default = false)
        private val LEGACY_NOTIFICATION_UI = TogglePreference("isLegacyNotificationUiEnabled", default = false)
        private val FORCE_ENTIRE_SCREEN = TogglePreference("forceEntireScreen", default = false)
        private val INPUT_BLOCK_WORKAROUND = TogglePreference("inputBlockWorkaround", default = false)
        val KEY_ARE_ADVANCED_SETTINGS_ENABLED: Preferences.Key<Boolean> =
            booleanPreferencesKey("areAdvancedSettingsEnabled")
        val KEY_HAS_SEEN_ADVANCED_WARNING: Preferences.Key<Boolean> =
            booleanPreferencesKey("hasSeenAdvancedWarning")
        val KEY_MAX_TOLERATED_DIFFERENCE: Preferences.Key<Int> =
            intPreferencesKey("maxToleratedDifference")
        private val TOOLBAR_AUTO_HIDE = TogglePreference("isToolbarAutoHideEnabled", default = defaultToolbarAutoHideSettings.enabled)
        private val PREVIEW_HANDLE_EDITING = TogglePreference("allowPreviewHandleEditing", default = true)
        val KEY_TOOLBAR_AUTO_HIDE_DELAY_SECONDS: Preferences.Key<Int> =
            intPreferencesKey("toolbarAutoHideDelaySeconds")
        val KEY_SCREENSHOT_RATE_LIMIT_PER_MINUTE: Preferences.Key<Int> =
            intPreferencesKey("screenshotRateLimitPerMinute")
    }

    private val dataStore: PreferencesDataStore =
        PreferencesDataStore(
            context = context,
            dispatcher = ioDispatcher,
            fileName = PREFERENCES_FILE_NAME,
        )

    internal val preferences: Flow<Preferences> = dataStore.data

    internal fun showOverlaysOnLockScreen(): Flow<Boolean> =
        preferences.map(::readShowOverlaysOnLockScreen)

    internal fun readShowOverlaysOnLockScreen(preferences: Preferences): Boolean =
        preferences[KEY_ARE_ADVANCED_SETTINGS_ENABLED] == true &&
            preferences[KEY_SHOW_OVERLAYS_ON_LOCK_SCREEN] == true

    internal suspend fun setShowOverlaysOnLockScreen(show: Boolean) = dataStore.editOrThrow {
        it[KEY_SHOW_OVERLAYS_ON_LOCK_SCREEN] = show
    }

    internal fun isFilterScenarioUiEnabled(): Flow<Boolean> =
        observe(FILTER_SCENARIO_UI)

    internal suspend fun toggleFilterScenarioUi() =
        toggle(FILTER_SCENARIO_UI)

    internal fun isScenarioSwitcherEnabled(): Flow<Boolean> =
        observe(SCENARIO_SWITCHER)

    internal suspend fun toggleScenarioSwitcher() =
        toggle(SCENARIO_SWITCHER)

    internal fun isHomeButtonEnabled(): Flow<Boolean> =
        observe(HOME_BUTTON)

    internal suspend fun toggleHomeButton() =
        toggle(HOME_BUTTON)

    internal fun isStopConfirmationEnabled(): Flow<Boolean> =
        observe(STOP_CONFIRMATION)

    internal suspend fun toggleStopConfirmation() =
        toggle(STOP_CONFIRMATION)

    internal fun isLegacyNotificationUiEnabled(): Flow<Boolean> =
        observe(LEGACY_NOTIFICATION_UI)

    internal fun readIsLegacyNotificationUiEnabled(preferences: Preferences): Boolean =
        LEGACY_NOTIFICATION_UI.read(preferences)

    internal suspend fun toggleLegacyNotificationUi() =
        toggle(LEGACY_NOTIFICATION_UI)

    internal fun isEntireScreenCaptureForced(): Flow<Boolean> =
        observe(FORCE_ENTIRE_SCREEN)

    internal fun readIsEntireScreenCaptureForced(preferences: Preferences): Boolean =
        FORCE_ENTIRE_SCREEN.read(preferences)

    internal suspend fun toggleForceEntireScreenCapture() =
        toggle(FORCE_ENTIRE_SCREEN)

    internal fun isInputBlockWorkaroundEnabled(): Flow<Boolean> =
        observe(INPUT_BLOCK_WORKAROUND)

    internal fun readIsInputBlockWorkaroundEnabled(preferences: Preferences): Boolean =
        INPUT_BLOCK_WORKAROUND.read(preferences)

    internal suspend fun toggleInputBlockWorkaround() {
        if (!isImpactedByInputBlock()) return
        toggle(INPUT_BLOCK_WORKAROUND)
    }

    internal fun toolbarScalePercent(): Flow<Int> =
        preferences.map(::readToolbarScalePercent)

    internal fun readToolbarScalePercent(preferences: Preferences): Int =
        preferences[KEY_TOOLBAR_SCALE_PERCENT] ?: 100

    internal suspend fun setToolbarScalePercent(percent: Int) =
        dataStore.editOrThrow { preferences ->
            preferences[KEY_TOOLBAR_SCALE_PERCENT] = percent.coerceIn(50, 150)
        }

    internal fun areAdvancedSettingsEnabled(): Flow<Boolean> =
        preferences.map(::readAreAdvancedSettingsEnabled)

    internal fun readAreAdvancedSettingsEnabled(preferences: Preferences): Boolean =
        preferences[KEY_ARE_ADVANCED_SETTINGS_ENABLED] ?: false

    internal suspend fun setAdvancedSettingsEnabled(enabled: Boolean, restoreDefaults: Boolean = false) =
        dataStore.editOrThrow { preferences ->
            preferences[KEY_ARE_ADVANCED_SETTINGS_ENABLED] = enabled
            if (enabled) preferences[KEY_HAS_SEEN_ADVANCED_WARNING] = true
            else preferences[KEY_SHOW_OVERLAYS_ON_LOCK_SCREEN] = false
            if (restoreDefaults) {
                preferences[KEY_MAX_TOLERATED_DIFFERENCE] = DEFAULT_MAX_TOLERATED_DIFFERENCE
                preferences[KEY_SCREENSHOT_RATE_LIMIT_PER_MINUTE] = DEFAULT_SCREENSHOT_RATE_LIMIT_PER_MINUTE
            }
        }

    internal fun hasSeenAdvancedWarning(): Flow<Boolean> =
        preferences.map(::readHasSeenAdvancedWarning)

    internal fun readHasSeenAdvancedWarning(preferences: Preferences): Boolean =
        preferences[KEY_HAS_SEEN_ADVANCED_WARNING] ?: false

    internal fun effectiveMaxToleratedDifference(): Flow<Int> =
        preferences.map(::readEffectiveMaxToleratedDifference)

    internal fun readEffectiveMaxToleratedDifference(preferences: Preferences): Int {
        val configured = preferences[KEY_MAX_TOLERATED_DIFFERENCE]
            .takeIf { preferences[KEY_ARE_ADVANCED_SETTINGS_ENABLED] == true }
        return configured ?: DEFAULT_MAX_TOLERATED_DIFFERENCE
    }

    internal suspend fun setMaxToleratedDifference(difference: Int) =
        dataStore.editOrThrow { preferences ->
            preferences[KEY_MAX_TOLERATED_DIFFERENCE] = difference.coerceIn(DEFAULT_MAX_TOLERATED_DIFFERENCE, 50)
        }

    internal fun toolbarAutoHideSettings(): Flow<ToolbarAutoHideSettings> = dataStore.data.map { preferences ->
        ToolbarAutoHideSettings(
            enabled = preferences[TOOLBAR_AUTO_HIDE.key] ?: defaultToolbarAutoHideSettings.enabled,
            delaySeconds = preferences[KEY_TOOLBAR_AUTO_HIDE_DELAY_SECONDS] ?: defaultToolbarAutoHideSettings.delaySeconds,
        )
    }.distinctUntilChanged()

    internal suspend fun configureToolbarAutoHide(delaySeconds: Int?) =
        dataStore.editOrThrow { preferences ->
            preferences[TOOLBAR_AUTO_HIDE.key] = delaySeconds != null
            if (delaySeconds != null) preferences[KEY_TOOLBAR_AUTO_HIDE_DELAY_SECONDS] = delaySeconds
        }

    internal suspend fun toggleToolbarAutoHide() =
        toggle(TOOLBAR_AUTO_HIDE)

    internal fun allowPreviewHandleEditing(): Flow<Boolean> =
        observe(PREVIEW_HANDLE_EDITING)

    internal suspend fun togglePreviewHandleEditing() =
        toggle(PREVIEW_HANDLE_EDITING)

    internal fun effectiveScreenshotRateLimitPerMinute(): Flow<Int> =
        preferences.map(::readEffectiveScreenshotRateLimitPerMinute)

    internal fun readEffectiveScreenshotRateLimitPerMinute(preferences: Preferences): Int {
        val configured = preferences[KEY_SCREENSHOT_RATE_LIMIT_PER_MINUTE]
            .takeIf { preferences[KEY_ARE_ADVANCED_SETTINGS_ENABLED] == true }
        return configured ?: DEFAULT_SCREENSHOT_RATE_LIMIT_PER_MINUTE
    }

    internal suspend fun setScreenshotRateLimitPerMinute(limit: Int) =
        dataStore.editOrThrow { preferences ->
            preferences[KEY_SCREENSHOT_RATE_LIMIT_PER_MINUTE] = limit.coerceAtLeast(0)
        }

    private fun observe(setting: TogglePreference): Flow<Boolean> =
        preferences.map { setting.read(it) }

    private suspend fun toggle(setting: TogglePreference): Preferences =
        dataStore.editOrThrow { preferences -> preferences[setting.key] = !setting.read(preferences) }

    private class TogglePreference(name: String, private val default: Boolean) {
        val key = booleanPreferencesKey(name)

        fun read(preferences: Preferences): Boolean = preferences[key] ?: default
    }
}
