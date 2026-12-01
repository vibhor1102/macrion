/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScreenshotExecutor @Inject constructor(
    @param:ApplicationContext context: Context,
    private val displayRecorder: DisplayRecorder,
    private val settingsRepository: SettingsRepository,
) {
    private val storage = ScreenshotStorage(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val captureTimestamps = ArrayDeque<Long>()

    fun resetState() {
        synchronized(captureTimestamps) {
            captureTimestamps.clear()
        }
    }

    suspend fun captureScreenshot(folderUri: String?): Boolean {
        val limit = settingsRepository.getScreenshotRateLimitPerMinute()
        if (limit > 0) {
            val now = SystemClock.elapsedRealtime()
            synchronized(captureTimestamps) {
                while (captureTimestamps.isNotEmpty() && (now - captureTimestamps.first()) > 60_000L) {
                    captureTimestamps.removeFirst()
                }
                if (captureTimestamps.size >= limit) {
                    Log.w(TAG, "Screenshot rate limit ($limit/min) reached. Cannot capture screenshot.")
                    return false
                }
                captureTimestamps.addLast(now)
            }
        }

        val screenshot = try {
            displayRecorder.takeScreenshot()
        } catch (error: ScreenCaptureException) {
            Log.w(TAG, "Cannot capture screenshot: display frame could not be read", error)
            return true
        }
        if (screenshot == null) {
            Log.w(TAG, "Cannot capture screenshot: DisplayRecorder returned null frame")
            return true
        }

        scope.launch {
            try {
                storage.save(screenshot, folderUri)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save screenshot", e)
            } finally {
                screenshot.recycle()
            }
        }
        return true
    }
}

private const val TAG = "ScreenshotExecutor"
