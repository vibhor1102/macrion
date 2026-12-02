/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PreferencesDataStoreTests {
    @Test
    fun anExistingCollectorSeesPreferencesAfterATransientReadFailure() = runTest {
        val key = intPreferencesKey("toolbarScalePercent")
        var readAttempts = 0
        val migration = object : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences): Boolean {
                if (++readAttempts == 1) throw IOException("Temporarily could not read")
                return true
            }

            override suspend fun migrate(currentData: Preferences): Preferences = preferencesOf(key to 125)

            override suspend fun cleanUp() = Unit
        }
        val store = PreferencesDataStore(
            context = ApplicationProvider.getApplicationContext<Context>(),
            dispatcher = StandardTestDispatcher(testScheduler),
            fileName = "preferences-read-recovery-test",
            migrations = listOf(migration),
        )

        assertEquals(listOf(null, 125), store.data.map { it[key] }.take(2).toList())
        assertEquals(2, readAttempts)
    }
}
