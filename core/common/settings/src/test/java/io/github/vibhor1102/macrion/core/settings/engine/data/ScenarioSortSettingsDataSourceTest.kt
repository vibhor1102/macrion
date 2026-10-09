/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.settings.engine.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import org.junit.Assert.assertEquals
import org.junit.Test

class ScenarioSortSettingsDataSourceTest {

    @Test
    fun `new preferences show every mode in name order`() {
        assertEquals(
            ScenarioSortSettings(ScenarioSortType.NAME, false, true, true, true),
            ScenarioSortSettingsDataSource.readSortConfig(emptyPreferences()),
        )
    }

    @Test
    fun `existing preferences retain their filters and show newly supported advanced macros`() {
        val existingPreferences = preferencesOf(
            stringPreferencesKey("sortType") to ScenarioSortType.RECENT.name,
            booleanPreferencesKey("sortOrderInverted") to true,
            booleanPreferencesKey("filterShowSmart") to false,
            booleanPreferencesKey("filterShowDumb") to true,
        )

        assertEquals(
            ScenarioSortSettings(ScenarioSortType.RECENT, true, false, true, true),
            ScenarioSortSettingsDataSource.readSortConfig(existingPreferences),
        )
    }

    @Test
    fun `stored advanced visibility is read independently of other mode filters`() {
        for (showAdvanced in listOf(false, true)) {
            val preferences = preferencesOf(
                booleanPreferencesKey("filterShowSmart") to true,
                booleanPreferencesKey("filterShowDumb") to false,
                booleanPreferencesKey("filterShowAdvanced") to showAdvanced,
            )

            assertEquals(
                ScenarioSortSettings(ScenarioSortType.NAME, false, true, false, showAdvanced),
                ScenarioSortSettingsDataSource.readSortConfig(preferences),
            )
        }
    }
}
