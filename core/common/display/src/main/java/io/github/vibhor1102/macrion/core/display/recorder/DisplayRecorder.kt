/*
 * Copyright (C) 2023 Kevin Buzeau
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
import android.graphics.Bitmap
import android.graphics.Point
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the screen capture projection, its virtual display, and the frame reader.
 *
 * [startProjection] installs a user-approved Android capture grant. [startScreenRecord] opens the
 * virtual display and its reader. The mutex serializes display changes, reads, and teardown across
 * the engine and editor. Android delivers projection callbacks on the main thread, so frame reads
 * also check whether the current projection and geometry still match the reader.
 */
@Singleton
class DisplayRecorder @Inject internal constructor(
    @param:ApplicationContext private val context: Context,
    private val mediaProjectionProxy: MediaProjectionProxy,
    private val imageReaderProxy: ImageReaderProxy,
    private val displayConfigManager: DisplayConfigManager,
) {

    /** Synchronization mutex. */
    private val mutex = Mutex()

    /** Virtual display capturing the content of the screen. */
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var captureSession: CaptureSession? = null
    @Volatile private var readerGeometry: ReaderGeometry? = null

    private class CaptureSession {
        @Volatile var content = CapturedContent()
        val stopped = AtomicBoolean(false)
    }

    private data class CapturedContent(val size: Point? = null, val isVisible: Boolean = true, val revision: Long = 0)
    private data class ReaderGeometry(val displaySize: Point, val rotation: Int, val contentRevision: Long)

    /**
     * Start the media projection.
     *
     * Initialize all values required for screen recording and start the thread managing the processing. This method
     * should be called before anything else in this class. Once you are done with the screen recording, you should
     * call [stopProjection] in order to release all resources.
     *
     * Recording the screen requires the media projection permission code and its data intent, they both can be
     * retrieved using the results of the activity intent provided by [MediaProjectionManager.createScreenCaptureIntent]
     * (this Intent shows the dialog warning about screen recording privacy). Any attempt to call this method without
     * the correct screen capture intent result will leads to a crash.
     *
     * If the screen record was already started, this method will have no effect.
     *
     * @param resultCode the result code provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param data the data intent provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param stoppedListener listener called when the projection have been stopped unexpectedly.
     */
    suspend fun startProjection(
        resultCode: Int,
        data: Intent,
        stoppedListener: () -> Unit,
        onContentResize: (Point) -> Unit = {},
        onContentVisibleAgain: () -> Unit = {},
    ) = mutex.withLock {
        if (mediaProjectionProxy.isMediaProjectionStarted()) {
            Log.w(TAG, "Attempting to start media projection while already started.")
            return@withLock
        }

        Log.d(TAG, "Start media projection")

        val session = CaptureSession().also { captureSession = it }
        val started = mediaProjectionProxy.startMediaProjection(
            context,
            resultCode,
            data,
            onContentResize = { size ->
                val content = session.content
                if (!session.stopped.get() && content.size != size) {
                    Log.d(TAG, "Captured content resized to $size")
                    val revision = if (content.size == null) content.revision else content.revision + 1
                    session.content = content.copy(size = size, revision = revision)
                    if (captureSession === session) onContentResize(size)
                }
            },
            onContentVisibilityChanged = { isVisible ->
                val content = session.content
                if (!session.stopped.get() && content.isVisible != isVisible) {
                    session.content = content.copy(isVisible = isVisible, revision = content.revision + 1)
                    if (isVisible && captureSession === session) onContentVisibleAgain()
                }
            },
            stopListener = {
                // Android can end capture before the engine can acquire the recorder lock to clean up.
                if (session.stopped.compareAndSet(false, true) && captureSession === session) stoppedListener()
            },
        )
        if (!started) {
            captureSession = null
            Log.e(TAG, "Failed to start media projection")
            stoppedListener()
        }
    }

    /**
     * Start the screen record.
     * Call this on the processing thread. Returns whether a virtual display is available.
     *
     * @param sourceDisplay the display configuration to use for the initial reader.
     */
    suspend fun startScreenRecord(sourceDisplay: DisplayConfig): Boolean = mutex.withLock {
        if (!mediaProjectionProxy.isMediaProjectionStarted()) return@withLock false
        val session = captureSession?.takeUnless { it.stopped.get() } ?: return@withLock false
        if (virtualDisplay != null) {
            Log.w(TAG, "Attempting to start screen record while already started.")
            return@withLock true
        }

        val displaySize = sourceDisplay.sizePx
        if (displaySize.x <= 0 || displaySize.y <= 0) return@withLock false
        Log.i(TAG, "Start screen record with display size $displaySize")

        val geometry = ReaderGeometry(Point(displaySize), sourceDisplay.rotation, session.content.revision)
        synchronized(listenerLock) { imageReaderProxy.resize(displaySize) }
        try {
            val createdDisplay = mediaProjectionProxy.createVirtualDisplay(
                displaySize = displaySize,
                densityDpi = context.resources.configuration.densityDpi,
                surface = imageReaderProxy.surface,
            ) ?: return@withLock false
            if (session.stopped.get()) {
                try {
                    createdDisplay.release()
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Failed to release virtual display after projection stopped during start", error)
                }
                return@withLock false
            }
            virtualDisplay = createdDisplay
        } finally {
            if (virtualDisplay == null) {
                try {
                    synchronized(listenerLock) { imageReaderProxy.close() }
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Failed to close the reader after virtual display setup failed", error)
                }
            }
        }
        readerGeometry = geometry
        true
    }

    /** Resize the reader using the same physical display configuration used to calculate [displaySize]. */
    suspend fun resizeDisplay(
        sourceDisplay: DisplayConfig,
        displaySize: Point = sourceDisplay.sizePx,
    ): Unit = mutex.withLock {
        val vDisplay = checkNotNull(virtualDisplay) { "The virtual display is unavailable" }
        val session = checkNotNull(captureSession?.takeUnless { it.stopped.get() }) {
            "The screen projection has stopped"
        }
        readerGeometry = null
        val geometry = ReaderGeometry(Point(sourceDisplay.sizePx), sourceDisplay.rotation, session.content.revision)

        Log.i(TAG, "Resizing virtual display to $displaySize")

        synchronized(listenerLock) { imageReaderProxy.resize(displaySize) }
        vDisplay.surface = imageReaderProxy.surface
        vDisplay.resize(
            displaySize.x,
            displaySize.y,
            context.resources.configuration.densityDpi,
        )
        check(!session.stopped.get()) { "The screen projection stopped during resize" }
        readerGeometry = geometry
    }

    fun isCaptureAreaIncompatible(): Boolean {
        val capturedSize = captureSession?.content?.size ?: return false
        val displaySize = displayConfigManager.displayConfig.sizePx
        // MediaProjection can report the new dimensions before DisplayManager reports the rotation.
        val isRotatedDisplaySize = capturedSize.x == displaySize.y && capturedSize.y == displaySize.x
        return capturedSize != displaySize && !isRotatedDisplaySize
    }

    fun isCaptureGeometryReady(): Boolean {
        val display = displayConfigManager.displayConfig
        val geometry = readerGeometry ?: return false
        val session = captureSession?.takeUnless { it.stopped.get() } ?: return false
        val content = session.content
        return content.isVisible && geometry.contentRevision == content.revision &&
            geometry.displaySize == display.sizePx && geometry.rotation == display.rotation &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || content.size == display.sizePx)
    }

    suspend fun validateScreenCapture(): Boolean = try {
        waitForFrame(SCREEN_CAPTURE_VALIDATION_TIMEOUT_MS, SCREEN_CAPTURE_VALIDATION_RETRY_DELAY_MS) {
            acquireLatestBitmap()
        }
        // An empty frame queue is normal while a display is starting or content is hidden.
        true
    } catch (captureError: ScreenCaptureException) {
        Log.e(TAG, "Screen capture is not supported on this device", captureError)
        false
    }

    /** Synchronizes listener registration, reader resize, and close across IO and main threads. */
    private val listenerLock = Any()

    /** Register an optional lock-free callback fired when a new screen frame arrives in the reader. */
    fun setOnFrameAvailableListener(listener: (() -> Unit)?) {
        synchronized(listenerLock) {
            imageReaderProxy.setOnFrameAvailableListener(listener)
        }
    }

    /** @return the last image of the screen, or null if none is available yet. */
    suspend fun acquireLatestBitmap(): Bitmap? = mutex.withLock { acquireLatestBitmapLocked() }

    /** @return the last image of the screen with its monotonic generation id, or null if unavailable. */
    suspend fun acquireLatestFrame(): CapturedFrame? = mutex.withLock { acquireLatestFrameLocked() }

    /**
     * Synchronously borrow the latest direct RGBA_8888 Image plane for non-suspending native
     * evaluation without copying into a Bitmap.
     *
     * Safety invariants:
     * - [borrow] is strictly non-suspending: the open Image can never be held across coroutine
     *   suspensions or ActionExecutor calls (preserving `maxImages = 2` starvation safety).
     * - `ImageReaderProxy.withLatestImagePlane` closes the Image inside `finally` before returning
     *   and before releasing [mutex].
     * - If [borrow] returns `null` or [needsSameImageFallback] returns `true`, returns
     *   [FrameBorrowOutcome.Fallback] converted from that exact same open Image.
     */
    suspend fun <T> withBorrowedFrame(
        needsSameImageFallback: (T) -> Boolean = { false },
        retainBitmapForReplay: (T) -> Boolean = { false },
        borrow: (
            buffer: java.nio.ByteBuffer,
            offset: Int,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ) -> T?,
    ): FrameBorrowOutcome<T> = mutex.withLock {
        if (!isCaptureGeometryReady()) return@withLock FrameBorrowOutcome.NoFrame
        val outcome = imageReaderProxy.withLatestImagePlane(needsSameImageFallback, retainBitmapForReplay, borrow)
        if (!isCaptureGeometryReady()) FrameBorrowOutcome.NoFrame else outcome
    }

    private fun acquireLatestBitmapLocked(): Bitmap? = acquireLatestFrameLocked()?.bitmap

    private fun acquireLatestFrameLocked(): CapturedFrame? {
        if (!isCaptureGeometryReady()) return null
        return imageReaderProxy.getLastFrameWithGeneration()?.takeIf { isCaptureGeometryReady() }
    }

    /** Returns a bitmap owned by the caller, independent of subsequent screen frames. */
    suspend fun takeScreenshot(): Bitmap? {
        var unclaimedCopy: Bitmap? = null
        try {
            val screenshot = waitForFrame(SCREEN_CAPTURE_SCREENSHOT_TIMEOUT_MS, SCREENSHOT_RETRY_DELAY_MS) {
                mutex.withLock { copyScreenshotFrameLocked().also { unclaimedCopy = it } }
            }
            currentCoroutineContext().ensureActive()
            if (screenshot != null) unclaimedCopy = null
            return screenshot
        } finally {
            // A timeout or cancellation can win before the polling scope returns its copy.
            unclaimedCopy?.recycle()
        }
    }

    private fun copyScreenshotFrameLocked(): Bitmap? {
        // The next acquisition can overwrite the reader's source bitmap.
        if (!isScreenshotGeometryReady()) return null
        val frame = imageReaderProxy.getLastFrameForScreenshot() ?: return null
        val copy = frame.copy(frame.config ?: Bitmap.Config.ARGB_8888, false) ?: return null
        if (isScreenshotGeometryReady()) return copy

        copy.recycle()
        return null
    }

    private fun isScreenshotGeometryReady(): Boolean =
        isCaptureGeometryReady() && displayConfigManager.isDisplayRotationCurrent()

    /**
     * Stop the screen recording.
     * This method should not be called from the main thread, but the processing thread.
     */
    suspend fun stopScreenRecord() = mutex.withLock { releaseScreenRecord() }

    private fun releaseScreenRecord() {
        Log.d(TAG, "Stop screen record")
        readerGeometry = null
        val display = virtualDisplay
        virtualDisplay = null
        try {
            display?.release()
        } finally {
            synchronized(listenerLock) { imageReaderProxy.close() }
        }
    }

    /**
     * Stop the media projection previously started with [startProjection].
     *
     * This method will free/close any resources related to screen recording. If a detection was started, it will be
     * stopped. If the screen record wasn't started, this method will have no effect.
     */
    suspend fun stopProjection() = mutex.withLock {
        Log.d(TAG, "Stop media projection")

        try {
            releaseScreenRecord()
        } finally {
            captureSession = null
            mediaProjectionProxy.stopMediaProjection()
        }
    }
}

/** A captured screen bitmap paired with a monotonic generation ID that changes on every new frame or reader reset. */
data class CapturedFrame(val bitmap: Bitmap, val generation: Long)

/** How long to wait for a screenshot frame, in milliseconds. */
private const val SCREEN_CAPTURE_SCREENSHOT_TIMEOUT_MS = 2_000L
private const val SCREENSHOT_RETRY_DELAY_MS = 40L
/** How long to wait for the first valid frame when validating screen capture support, in milliseconds. */
private const val SCREEN_CAPTURE_VALIDATION_TIMEOUT_MS = 2_000L
/** Polling interval between frame acquisition attempts during screen capture validation, in milliseconds. */
private const val SCREEN_CAPTURE_VALIDATION_RETRY_DELAY_MS = 20L

/** Tag for logs. */
private const val TAG = "DisplayRecorder"

private suspend fun waitForFrame(
    timeoutMs: Long,
    retryDelayMs: Long,
    readFrame: suspend () -> Bitmap?,
): Bitmap? = withTimeoutOrNull(timeoutMs) {
    var frame = readFrame()
    while (frame == null) {
        delay(retryDelayMs)
        frame = readFrame()
    }
    frame
}
