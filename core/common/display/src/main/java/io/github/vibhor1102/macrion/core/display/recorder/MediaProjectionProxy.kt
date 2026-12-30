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
package io.github.vibhor1102.macrion.core.display.recorder

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.delay
import javax.inject.Inject

internal class MediaProjectionProxy @Inject constructor() {

    private data class ActiveProjection(
        val projection: MediaProjection,
        val callback: MediaProjection.Callback,
    )

    // The recorder serializes start and stop. The callback also reads this on Android's main thread.
    @Volatile private var activeProjection: ActiveProjection? = null

    fun isMediaProjectionStarted(): Boolean = activeProjection != null

    suspend fun startMediaProjection(
        context: Context,
        resultCode: Int,
        data: Intent,
        onContentResize: (Point) -> Unit,
        onContentVisibilityChanged: (Boolean) -> Unit,
        stopListener: () -> Unit,
    ): Boolean {
        Log.i(TAG, "Get MediaProjection")

        val projection = getMediaProjectionWithRetryDelay(context.getAndroidMediaProjectionManager(), resultCode, data)
            ?: return false

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (activeProjection?.callback !== this) return
                Log.i(TAG, "Projection stopped")
                stopListener()
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (activeProjection?.callback === this && width > 0 && height > 0) {
                    onContentResize(Point(width, height))
                }
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (activeProjection?.callback === this) onContentVisibilityChanged(isVisible)
            }
        }
        activeProjection = ActiveProjection(projection, callback)
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        return true
    }

    fun createVirtualDisplay(displaySize: Point, densityDpi: Int, surface: Surface): VirtualDisplay? {
        val active = activeProjection ?: run {
            Log.e(TAG, "Can't create virtual display, MediaProjection is null")
            return null
        }

        return try {
            active.projection.createVirtualDisplay(VIRTUAL_DISPLAY_NAME, displaySize.x, displaySize.y, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
        } catch (sEx: SecurityException) {
            Log.e(TAG, "Can't create VirtualDisplay, screencast permission is no longer valid", sEx)
            active.callback.onStop()
            null
        }
    }

    fun stopMediaProjection() {
        Log.i(TAG, "Stop MediaProjection")

        val active = activeProjection ?: return
        activeProjection = null
        try {
            active.projection.unregisterCallback(active.callback)
        } finally {
            active.projection.stop()
        }
    }

    internal suspend fun getMediaProjectionWithRetryDelay(
        projectionManager: MediaProjectionManager,
        resultCode: Int,
        data: Intent,
        retryDelayMs: (attempt: Int) -> Long = ::projectionRetryDelayMs,
    ): MediaProjection? {
        // On some devices the foreground service takes longer to become ready for projection.
        repeat(GET_PROJECTION_RETRY_MAX_COUNT + 1) { attempt ->
            try {
                return projectionManager.getMediaProjection(resultCode, data)
            } catch (error: SecurityException) {
                if (attempt == GET_PROJECTION_RETRY_MAX_COUNT) {
                    Log.e(TAG, "Failed to get MediaProjection after $attempt retries", error)
                    return null
                }

                val delayMs = retryDelayMs(attempt)
                Log.w(TAG, "Foreground service is not started yet, retrying in ${delayMs}ms...")
                delay(delayMs)
            }
        }
        return null
    }
}

private fun Context.getAndroidMediaProjectionManager(): MediaProjectionManager =
    (getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)

/** Exponential backoff starting at 16ms instead of a flat 500ms sleep on every attempt. */
internal fun projectionRetryDelayMs(attempt: Int): Long =
    PROJECTION_RETRY_BACKOFF_MS[attempt.coerceIn(0, PROJECTION_RETRY_BACKOFF_MS.lastIndex)]

private val PROJECTION_RETRY_BACKOFF_MS = longArrayOf(16L, 32L, 64L, 128L, 250L, 500L, 500L, 500L, 500L, 500L)
private const val GET_PROJECTION_RETRY_MAX_COUNT = 10

/** Name of the virtual display generating [Image]. */
@VisibleForTesting internal const val VIRTUAL_DISPLAY_NAME = "Macrion"

/** Tag for logs. */
private const val TAG = "MediaProjectionProxy"
