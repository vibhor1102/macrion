/*
 * Copyright (C) 2026 Kevin Buzeau
 *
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
import androidx.datastore.preferences.core.stringPreferencesKey

import io.github.vibhor1102.macrion.core.base.PreferencesDataStore
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers
import io.github.vibhor1102.macrion.core.base.getEnum
import io.github.vibhor1102.macrion.core.base.setEnum
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScenarioSortSettingsDataSource @Inject constructor(
    @ApplicationContext context: Context,
    @Dispatcher(HiltCoroutineDispatchers.IO) ioDispatcher: CoroutineDispatcher,
) {

    internal companion object {
        private const val PREFERENCES_FILE_NAME = "scenario_sort"

        private val KEY_SORT_TYPE: Preferences.Key<String> =
            stringPreferencesKey("sortType")
        private val KEY_SORT_INVERTED: Preferences.Key<Boolean> =
            booleanPreferencesKey("sortOrderInverted")
        private val KEY_FILTER_SHOW_SMART: Preferences.Key<Boolean> =
            booleanPreferencesKey("filterShowSmart")
        private val KEY_FILTER_SHOW_DUMB: Preferences.Key<Boolean> =
            booleanPreferencesKey("filterShowDumb")
        private val KEY_FILTER_SHOW_ADVANCED: Preferences.Key<Boolean> =
            booleanPreferencesKey("filterShowAdvanced")

        fun readSortConfig(preferences: Preferences): ScenarioSortSettings =
            ScenarioSortSettings(
                type = preferences.getEnum<ScenarioSortType>(KEY_SORT_TYPE) ?: ScenarioSortType.NAME,
                inverted = preferences[KEY_SORT_INVERTED] ?: false,
                showSmartScenario = preferences[KEY_FILTER_SHOW_SMART] ?: true,
                showDumbScenario = preferences[KEY_FILTER_SHOW_DUMB] ?: true,
                showAdvancedScenario = preferences[KEY_FILTER_SHOW_ADVANCED] ?: true,
            )
    }

    private val dataStore: PreferencesDataStore =
        PreferencesDataStore(
            context = context,
            dispatcher = ioDispatcher,
            fileName = PREFERENCES_FILE_NAME,
            migrations = emptyList()
        )

    fun getSortConfig(): Flow<ScenarioSortSettings> =
        dataStore.data.map(::readSortConfig)

    suspend fun setSortType(type: ScenarioSortType) =
        dataStore.edit { preferences ->
            preferences.setEnum(KEY_SORT_TYPE, type)
        }

    suspend fun setSortOrder(invertSortOrder: Boolean) =
        dataStore.edit { preferences ->
            preferences[KEY_SORT_INVERTED] = invertSortOrder
        }

    suspend fun setShowDumb(show: Boolean) =
        dataStore.edit { preferences ->
            preferences[KEY_FILTER_SHOW_DUMB] = show
        }

    suspend fun setShowSmart(show: Boolean) =
        dataStore.edit { preferences ->
            preferences[KEY_FILTER_SHOW_SMART] = show
        }

    suspend fun setShowAdvanced(show: Boolean) =
        dataStore.edit { preferences ->
            preferences[KEY_FILTER_SHOW_ADVANCED] = show
        }
}
