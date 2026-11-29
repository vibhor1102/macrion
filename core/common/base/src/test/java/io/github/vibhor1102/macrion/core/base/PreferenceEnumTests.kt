/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.base

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreferenceEnumTests {
    private enum class SortMode { NAME, RECENT }

    @Test
    fun knownValuesRoundTripAndUnknownValuesRemainAvailableToNewerVersions() {
        val key = stringPreferencesKey("sortMode")
        val preferences = mutablePreferencesOf(key to "FUTURE_MODE")

        assertNull(preferences.getEnum<SortMode>(key))
        assertEquals("FUTURE_MODE", preferences[key])

        preferences.setEnum(key, SortMode.RECENT)
        assertEquals(SortMode.RECENT, preferences.getEnum<SortMode>(key))
    }
}
