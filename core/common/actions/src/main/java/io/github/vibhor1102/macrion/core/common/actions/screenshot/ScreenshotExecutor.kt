/*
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScreenshotExecutor internal constructor(
    private val storage: ScreenshotStorage,
    ioDispatcher: CoroutineDispatcher,
    private val displayRecorder: DisplayRecorder,
    private val settingsRepository: SettingsRepository,
    /**
     * Experimental default-off pipelined write mode. When enabled, rate limiting, slot backpressure,
     * and frame copying remain synchronous while JPEG encoding and storage IPC run asynchronously.
     */
    private val asyncSaveEnabled: Boolean = false,
    private val onAsyncSaveFailed: ((folderUri: String?, error: Exception) -> Unit)? = null,
) {
    @Inject constructor(
        storage: ScreenshotStorage,
        @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
        displayRecorder: DisplayRecorder,
        settingsRepository: SettingsRepository,
    ) : this(
        storage = storage,
        ioDispatcher = ioDispatcher,
        displayRecorder = displayRecorder,
        settingsRepository = settingsRepository,
        asyncSaveEnabled = false,
        onAsyncSaveFailed = null,
    )

    private val saveScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val captureSlots = Semaphore(MAX_IN_FLIGHT_CAPTURES)
    private val captureTimestamps = ArrayDeque<Long>()
    private val inFlightSaves: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    private val _asyncSavesAccepted = AtomicLong(0L)
    private val _asyncSavesSucceeded = AtomicLong(0L)
    private val _asyncSavesFailed = AtomicLong(0L)

    internal val asyncSavesAccepted: Long get() = _asyncSavesAccepted.get()
    internal val asyncSavesSucceeded: Long get() = _asyncSavesSucceeded.get()
    internal val asyncSavesFailed: Long get() = _asyncSavesFailed.get()

    fun resetState() {
        synchronized(captureTimestamps) {
            captureTimestamps.clear()
        }
    }

    /** Wait for all accepted background screenshot saves to finish encoding and writing. */
    internal suspend fun awaitPendingSaves() {
        while (inFlightSaves.isNotEmpty()) {
            inFlightSaves.toList().joinAll()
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
            val saving = saveScope.async(start = CoroutineStart.LAZY) {
                saveScreenshot(screenshot, folderUri, reportAsyncFailure = asyncSaveEnabled)
            }
            inFlightSaves.add(saving)
            saving.invokeOnCompletion {
                inFlightSaves.remove(saving)
                try {
                    screenshot.recycle()
                } finally {
                    captureSlots.release()
                }
            }
            saveOwnsSlot = true
            if (asyncSaveEnabled) _asyncSavesAccepted.incrementAndGet()
            saving.start()
            if (asyncSaveEnabled) return ScreenshotCaptureResult.SAVED
            return saving.await()
        } finally {
            if (!saveOwnsSlot) captureSlots.release()
        }
    }

    private fun saveScreenshot(
        screenshot: Bitmap,
        folderUri: String?,
        reportAsyncFailure: Boolean,
    ): ScreenshotCaptureResult =
        try {
            storage.save(screenshot, folderUri)
            if (reportAsyncFailure) _asyncSavesSucceeded.incrementAndGet()
            ScreenshotCaptureResult.SAVED
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Failed to save screenshot", error)
            if (reportAsyncFailure) {
                _asyncSavesFailed.incrementAndGet()
                onAsyncSaveFailed?.invoke(folderUri, error)
            }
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
