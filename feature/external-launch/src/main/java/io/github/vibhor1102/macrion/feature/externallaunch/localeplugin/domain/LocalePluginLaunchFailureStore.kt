/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.vibhor1102.macrion.core.base.PreferencesDataStore
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps one pending explanation for a direct automation launch which did not open its Activity.
 *
 * A lock-screen launch deliberately uses a notification and must not create this state. The value is
 * tied to its launch attempt so that a late Activity start, or a tap on its fallback notification,
 * can remove only its own warning.
 */
@Singleton
class LocalePluginLaunchFailureStore @Inject constructor(
    @ApplicationContext context: Context,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
) {

    private val dataStore = PreferencesDataStore(
        context = context,
        dispatcher = ioDispatcher,
        fileName = PREFERENCES_FILE_NAME,
    )

    internal suspend fun markProjectionLaunchFailed(requestId: String, isCurrent: () -> Boolean) {
        dataStore.edit { preferences ->
            if (!isCurrent()) return@edit
            preferences[KEY_PENDING_FAILURE_REQUEST_ID] = requestId
            preferences[KEY_PENDING_FALLBACK_REQUEST_ID] = requestId
        }
    }

    suspend fun clearDirectLaunchFailure(requestId: String) {
        dataStore.edit { preferences ->
            if (preferences[KEY_PENDING_FAILURE_REQUEST_ID] == requestId) {
                preferences.remove(KEY_PENDING_FAILURE_REQUEST_ID)
            }
        }
    }

    internal suspend fun markLaunchPending(requestId: String, isCurrent: () -> Boolean) {
        dataStore.edit { preferences ->
            if (!isCurrent()) return@edit
            preferences.remove(KEY_PENDING_FALLBACK_REQUEST_ID)
            preferences[KEY_PENDING_LAUNCH_REQUEST_ID] = requestId
            preferences[KEY_PENDING_LAUNCH_TIMESTAMP] = System.currentTimeMillis()
        }
    }

    internal suspend fun replacePendingLaunchWithFallback(
        requestId: String,
        failed: Boolean,
        isCurrent: () -> Boolean,
    ) {
        dataStore.edit { preferences ->
            if (!isCurrent() || preferences[KEY_PENDING_LAUNCH_REQUEST_ID] != requestId) return@edit
            preferences.remove(KEY_PENDING_LAUNCH_REQUEST_ID)
            preferences.remove(KEY_PENDING_LAUNCH_TIMESTAMP)
            if (failed) preferences[KEY_PENDING_FAILURE_REQUEST_ID] = requestId
            preferences[KEY_PENDING_FALLBACK_REQUEST_ID] = requestId
        }
    }

    internal suspend fun clearPendingLaunches(shouldClear: () -> Boolean) {
        dataStore.edit { preferences ->
            if (!shouldClear()) return@edit
            preferences.remove(KEY_PENDING_LAUNCH_REQUEST_ID)
            preferences.remove(KEY_PENDING_LAUNCH_TIMESTAMP)
            preferences.remove(KEY_PENDING_FALLBACK_REQUEST_ID)
        }
    }

    internal suspend fun consumeLaunchPending(requestId: String): Boolean =
        consumePending { preferences ->
            if (preferences[KEY_PENDING_LAUNCH_REQUEST_ID] != requestId) return@consumePending false

            val timestamp = preferences[KEY_PENDING_LAUNCH_TIMESTAMP]
            val now = System.currentTimeMillis()
            preferences.remove(KEY_PENDING_LAUNCH_REQUEST_ID)
            preferences.remove(KEY_PENDING_LAUNCH_TIMESTAMP)
            timestamp != null && timestamp in (now - PENDING_LAUNCH_MAX_AGE_MS)..now
        }

    internal suspend fun consumeFallbackPending(requestId: String): Boolean =
        consumePending { preferences ->
            if (preferences[KEY_PENDING_FALLBACK_REQUEST_ID] != requestId) return@consumePending false

            preferences.remove(KEY_PENDING_FALLBACK_REQUEST_ID)
            true
        }

    /** Recovery can claim a pending launch only after its removal commits. */
    private suspend fun consumePending(consume: (MutablePreferences) -> Boolean): Boolean {
        var consumed = false
        return try {
            dataStore.editOrThrow { preferences -> consumed = consume(preferences) }
            consumed
        } catch (error: IOException) {
            Log.w(TAG, "Could not consume the pending Tasker launch", error)
            false
        }
    }

    /** Keep the failure pending until its explanation is dismissed or the same launch recovers. */
    suspend fun pendingDirectLaunchFailure(): String? =
        dataStore.data.first()[KEY_PENDING_FAILURE_REQUEST_ID]
}

private const val PREFERENCES_FILE_NAME = "locale_plugin_launch_failures"
private const val TAG = "LocalePluginLaunchStore"

private val KEY_PENDING_FAILURE_REQUEST_ID: Preferences.Key<String> =
    stringPreferencesKey("pendingDirectLaunchFailureRequestId")

private val KEY_PENDING_FALLBACK_REQUEST_ID: Preferences.Key<String> =
    stringPreferencesKey("pendingFallbackRequestId")

private val KEY_PENDING_LAUNCH_REQUEST_ID: Preferences.Key<String> =
    stringPreferencesKey("pendingLaunchRequestId")

private val KEY_PENDING_LAUNCH_TIMESTAMP: Preferences.Key<Long> =
    longPreferencesKey("pendingLaunchTimestamp")

private const val PENDING_LAUNCH_MAX_AGE_MS = 10_000L
