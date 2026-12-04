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

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScreenshotExecutor @Inject constructor(
    private val storage: ScreenshotStorage,
    @param:Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val displayRecorder: DisplayRecorder,
    private val settingsRepository: SettingsRepository,
) {
    private val saveScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val captureSlots = Semaphore(MAX_IN_FLIGHT_CAPTURES)
    private val captureTimestamps = ArrayDeque<Long>()

    fun resetState() {
        synchronized(captureTimestamps) {
            captureTimestamps.clear()
        }
    }

    suspend fun captureScreenshot(folderUri: String?): ScreenshotCaptureResult {
        captureSlots.acquire()
        var saveOwnsSlot = false
        try {
            currentCoroutineContext().ensureActive()
            if (!reserveCapture()) return ScreenshotCaptureResult.RATE_LIMITED
            val screenshot = try {
                displayRecorder.takeScreenshot()
            } catch (error: ScreenCaptureException) {
                Log.w(TAG, "Cannot capture screenshot: display frame could not be read", error)
                return ScreenshotCaptureResult.FAILED
            }
            if (screenshot == null) {
                Log.w(TAG, "Cannot capture screenshot: DisplayRecorder returned null frame")
                return ScreenshotCaptureResult.FAILED
            }

            // Playback can stop while a provider is still writing the captured image.
            val saving = saveScope.async { saveScreenshot(screenshot, folderUri) }
            saving.invokeOnCompletion {
                try {
                    screenshot.recycle()
                } finally {
                    captureSlots.release()
                }
            }
            saveOwnsSlot = true
            return saving.await()
        } finally {
            if (!saveOwnsSlot) captureSlots.release()
        }
    }

    private fun saveScreenshot(screenshot: Bitmap, folderUri: String?): ScreenshotCaptureResult =
        try {
            storage.save(screenshot, folderUri)
            ScreenshotCaptureResult.SAVED
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Failed to save screenshot", error)
            ScreenshotCaptureResult.FAILED
        }

    private fun reserveCapture(): Boolean {
        val limit = settingsRepository.getScreenshotRateLimitPerMinute()
        if (limit <= 0) return true

        return synchronized(captureTimestamps) {
            val now = SystemClock.elapsedRealtime()
            while (captureTimestamps.isNotEmpty() && (now - captureTimestamps.first()) > 60_000L) {
                captureTimestamps.removeFirst()
            }
            if (captureTimestamps.size >= limit) {
                Log.w(TAG, "Screenshot rate limit ($limit/min) reached. Cannot capture screenshot.")
                return@synchronized false
            }
            captureTimestamps.addLast(now)
            true
        }
    }
}

private const val MAX_IN_FLIGHT_CAPTURES = 2
private const val TAG = "ScreenshotExecutor"
