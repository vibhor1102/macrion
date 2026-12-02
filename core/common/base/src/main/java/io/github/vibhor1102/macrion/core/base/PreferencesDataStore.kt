/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.base

import android.content.Context
import android.util.Log

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory.create
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen

import java.io.IOException
import kotlin.enums.enumEntries

class PreferencesDataStore(
    context: Context,
    dispatcher: CoroutineDispatcher,
    private val fileName: String,
    migrations: List<DataMigration<Preferences>> = emptyList(),
    onFileCorrupted: (ex: CorruptionException) -> Preferences = { emptyPreferences() },
) {

    private val coroutineScope: CoroutineScope = CoroutineScope(dispatcher + SupervisorJob())

    private val dataStore: DataStore<Preferences> = create(
        scope = coroutineScope,
        produceFile = { context.preferencesDataStoreFile(fileName) },
        migrations = migrations,
        corruptionHandler = ReplaceFileCorruptionHandler { exception ->
            Log.e(TAG, "Preferences file $fileName is corrupted", exception)
            onFileCorrupted(exception)
        }
    )

    val data: Flow<Preferences> = dataStore.data.retryWhen { error, attempt ->
        if (error !is IOException) return@retryWhen false

        if (attempt == 0L) Log.w(TAG, "Can't read preferences file $fileName", error)
        emit(emptyPreferences())
        delay(PREFERENCES_READ_RETRY_MS)
        true
    }

    suspend fun editOrThrow(transform: suspend (MutablePreferences) -> Unit): Preferences =
        dataStore.edit(transform)

    suspend fun edit(transform: suspend (MutablePreferences) -> Unit): Preferences =
        try {
            editOrThrow(transform)
        } catch (ioEx: IOException) {
            Log.e(TAG, "Can't write preferences file $fileName", ioEx)
            emptyPreferences()
        }
}

inline fun <reified T : Enum<T>> Preferences.getEnum(key: Preferences.Key<String>): T? {
    val stored = get(key) ?: return null
    return enumEntries<T>().firstOrNull { it.name == stored }
}

inline fun <reified T : Enum<T>> MutablePreferences.setEnum(key: Preferences.Key<String>, value: T) =
    set(key, value.name)

private const val TAG = "PreferencesDataSource"
private const val PREFERENCES_READ_RETRY_MS = 5_000L
