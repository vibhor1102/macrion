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

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject


internal class ImageReaderProxy @Inject constructor(
    private val bitmapRepository: BitmapRepository,
) {

    /** Allow access to [Image] rendered into the surface view of the [VirtualDisplay] */
    private var imageReader: ImageReader? = null
    /** Optional callback fired when a new screen frame arrives in the active [imageReader]. */
    @Volatile
    private var onFrameAvailableListener: (() -> Unit)? = null
    private var hasAttachedAndroidListener: Boolean = false
    /** Main-looper handler so listener registration works safely from IO worker threads. */
    private val imageAvailableHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    /** The last frame received from the active [imageReader]. */
    private var lastFrame: Bitmap? = null
    /** Generation corresponding specifically to [lastFrame] (0 when no reusable bitmap is held). */
    private var lastFrameGeneration: Long = 0L
    /** Monotonic identifier incremented on every acquired frame, resize, and close so stale frames never collide. */
    private var frameGeneration: Long = 0L

    /**
     * Reusable ARGB frame buffer for the pure-JVM fallback when native direct-buffer copy is
     * unavailable (e.g. non-direct buffers or JVM tests). Cleared on [resize] and [close].
     */
    private var fallbackArgbPixels: IntArray? = null

    val surface: Surface
        get() = imageReader!!.surface

    fun setOnFrameAvailableListener(listener: (() -> Unit)?) {
        onFrameAvailableListener = listener
        val reader = imageReader ?: return
        if (listener != null) {
            reader.setOnImageAvailableListener({ onFrameAvailableListener?.invoke() }, imageAvailableHandler)
            hasAttachedAndroidListener = true
        } else if (hasAttachedAndroidListener) {
            reader.setOnImageAvailableListener(null, null)
            hasAttachedAndroidListener = false
        }
    }

    fun resize(size: Point) {
        val replacement = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
        val listener = onFrameAvailableListener
        val previousHadListener = hasAttachedAndroidListener
        if (listener != null) {
            replacement.setOnImageAvailableListener({ onFrameAvailableListener?.invoke() }, imageAvailableHandler)
            hasAttachedAndroidListener = true
        } else {
            hasAttachedAndroidListener = false
        }
        val previous = imageReader
        imageReader = replacement
        fallbackArgbPixels = null
        lastFrame = null
        lastFrameGeneration = 0L
        frameGeneration++
        if (previous != null && previousHadListener) {
            previous.setOnImageAvailableListener(null, null)
        }
        previous?.close()
    }

    fun close() {
        val reader = imageReader
        val hadListener = hasAttachedAndroidListener
        imageReader = null
        hasAttachedAndroidListener = false
        lastFrame = null
        lastFrameGeneration = 0L
        frameGeneration++
        fallbackArgbPixels = null
        if (reader != null && hadListener) {
            reader.setOnImageAvailableListener(null, null)
        }
        reader?.close()
    }

    fun getLastFrame(): Bitmap? = readLastFrame(reuseRecorderBitmap = true)

    fun getLastFrameWithGeneration(): CapturedFrame? {
        val bitmap = readLastFrame(reuseRecorderBitmap = true) ?: return null
        return CapturedFrame(bitmap = bitmap, generation = lastFrameGeneration)
    }

    /** A screenshot can acquire a frame while the detector is reading the reusable playback bitmap. */
    fun getLastFrameForScreenshot(): Bitmap? = readLastFrame(reuseRecorderBitmap = false)

    /**
     * Synchronously borrow the latest direct RGBA_8888 plane without copying into a Bitmap.
     * Guaranteed to close the Image in finally; validates plane bounds before calling [borrow].
     * Returns [FrameBorrowOutcome.Fallback] with a Bitmap converted from that same open Image if
     * [borrow] returns null or [needsSameImageFallback] returns true. When [retainBitmapForReplay]
     * returns true on a successful borrow, converts the same open Image into [lastFrame] before
     * closing it so subsequent empty-queue polls on a static display never stall or replay
     * superseded pixels.
     */
    fun <T> withLatestImagePlane(
        needsSameImageFallback: (T) -> Boolean = { false },
        retainBitmapForReplay: (T) -> Boolean = { false },
        borrow: (
            buffer: ByteBuffer,
            offset: Int,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ) -> T?,
    ): FrameBorrowOutcome<T> {
        val reader = imageReader ?: return FrameBorrowOutcome.NoFrame
        var unclaimedFallback: Bitmap? = null
        try {
            return reader.acquireLatestImage()?.use { image ->
                if (image.format != PixelFormat.RGBA_8888 || image.planes.isEmpty()) {
                    lastFrame = null
                    lastFrameGeneration = 0L
                    return@use FrameBorrowOutcome.NoFrame
                }
                val plane = image.planes[0]
                val rawBuffer = plane.buffer
                val rawOffset = rawBuffer.position()
                val rowBytes = (image.width - 1L) * plane.pixelStride + BYTES_PER_PIXEL
                val boundsValid = image.width > 0 &&
                    image.height > 0 &&
                    plane.pixelStride >= BYTES_PER_PIXEL &&
                    plane.rowStride >= rowBytes &&
                    (image.height - 1L) * plane.rowStride + rowBytes <= rawBuffer.remaining()
                val borrowed = if (boundsValid) {
                    borrow(
                        rawBuffer,
                        rawOffset,
                        image.width,
                        image.height,
                        plane.rowStride,
                        plane.pixelStride,
                    )
                } else {
                    null
                }
                if (borrowed != null && !needsSameImageFallback(borrowed)) {
                    if (retainBitmapForReplay(borrowed)) {
                        val bitmap = image.toBitmap(reuseRecorderBitmap = true)
                        unclaimedFallback = bitmap
                        lastFrame = bitmap
                        frameGeneration++
                        lastFrameGeneration = frameGeneration
                        unclaimedFallback = null
                    } else {
                        // Retire any superseded bitmap so an empty queue cannot replay an older frame.
                        lastFrame = null
                        lastFrameGeneration = 0L
                        frameGeneration++
                    }
                    FrameBorrowOutcome.Borrowed(frameGeneration, borrowed)
                } else {
                    val bitmap = image.toBitmap(reuseRecorderBitmap = true)
                    unclaimedFallback = bitmap
                    lastFrame = bitmap
                    frameGeneration++
                    lastFrameGeneration = frameGeneration
                    unclaimedFallback = null
                    FrameBorrowOutcome.Fallback(CapturedFrame(bitmap, lastFrameGeneration))
                }
            } ?: lastFrame?.let { FrameBorrowOutcome.Fallback(CapturedFrame(it, lastFrameGeneration)) }
                ?: FrameBorrowOutcome.NoFrame
        } catch (error: UnsupportedOperationException) {
            lastFrame = null
            lastFrameGeneration = 0L
            Log.e(TAG, "Unsupported screen format", error)
            return FrameBorrowOutcome.NoFrame
        } catch (error: RuntimeException) {
            lastFrame = null
            lastFrameGeneration = 0L
            Log.e(TAG, "Failed to lock image buffer", error)
            throw ScreenCaptureException(error)
        } finally {
            unclaimedFallback?.recycle()
        }
    }

    private fun readLastFrame(reuseRecorderBitmap: Boolean): Bitmap? {
        val reader = imageReader ?: run {
            Log.e(TAG, "Can't get last frame, ImageReader is null")
            return null
        }

        var unclaimedScreenshot: Bitmap? = null
        try {
            val frame = reader.acquireLatestImage()?.use { image ->
                image.toBitmap(reuseRecorderBitmap).also {
                    if (!reuseRecorderBitmap) unclaimedScreenshot = it
                }
            } ?: return lastFrame

            // A frame is usable only after its Image has been closed successfully.
            lastFrame = frame
            frameGeneration++
            lastFrameGeneration = frameGeneration
            unclaimedScreenshot = null
            return frame
        } catch (error: UnsupportedOperationException) {
            lastFrame = null
            lastFrameGeneration = 0L
            Log.e(TAG, "Unsupported screen format", error)
            return null
        } catch (error: RuntimeException) {
            lastFrame = null
            lastFrameGeneration = 0L
            Log.e(TAG, "Failed to lock image buffer", error)
            throw ScreenCaptureException(error)
        } finally {
            unclaimedScreenshot?.recycle()
        }
    }

    private fun Image.toBitmap(reuseRecorderBitmap: Boolean): Bitmap {
        val plane = planes[0]
        val rawBuffer = plane.buffer
        val rawOffset = rawBuffer.position()
        val pixels = rawBuffer.slice().order(ByteOrder.BIG_ENDIAN)
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowBytes = (width - 1L) * pixelStride + BYTES_PER_PIXEL
        require(pixelStride >= BYTES_PER_PIXEL && rowStride >= rowBytes)
        require((height - 1L) * rowStride + rowBytes <= pixels.remaining()) {
            "The RGBA plane is shorter than its image dimensions"
        }

        val bitmap = if (reuseRecorderBitmap) bitmapRepository.getDisplayRecorderBitmap(width, height)
            else Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            require(bitmap.width == width && bitmap.height == height)
            copyFramePixels(bitmap, rawBuffer, rawOffset, pixels, rowBytes, rowStride, pixelStride)
            return bitmap
        } catch (error: Throwable) {
            if (!reuseRecorderBitmap) bitmap.recycle()
            throw error
        }
    }

    private fun copyFramePixels(
        bitmap: Bitmap,
        rawBuffer: ByteBuffer,
        rawOffset: Int,
        pixels: ByteBuffer,
        rowBytes: Long,
        rowStride: Int,
        pixelStride: Int,
    ) {
        if (pixelStride == BYTES_PER_PIXEL && rowStride.toLong() == rowBytes) {
            try {
                bitmap.copyPixelsFromBuffer(pixels.duplicate())
                return
            } catch (error: RuntimeException) {
                Log.w(TAG, "Failed to copy a packed screen frame. Using row copies.", error)
            }
        }

        if (NativeFrameCopy.tryCopy(rawBuffer, rawOffset, rowStride, pixelStride, bitmap)) {
            return
        }

        copyRgbaRowsWithSetPixels(pixels, rowStride, pixelStride, bitmap)
    }

    private fun copyRgbaRowsWithSetPixels(pixels: ByteBuffer, rowStride: Int, pixelStride: Int, bitmap: Bitmap) {
        val width = bitmap.width
        val height = bitmap.height
        val totalPixels = width * height
        val argb = fallbackArgbPixels?.takeIf { it.size == totalPixels }
            ?: IntArray(totalPixels).also { fallbackArgbPixels = it }
        val packed = if (pixelStride == BYTES_PER_PIXEL && rowStride % BYTES_PER_PIXEL == 0) {
            pixels.asIntBuffer()
        } else null

        var dstIndex = 0
        for (y in 0 until height) {
            val rowStart = y * rowStride
            if (packed != null) {
                packed.position(rowStart / BYTES_PER_PIXEL)
                packed.get(argb, dstIndex, width)
            } else {
                for (x in 0 until width) {
                    argb[dstIndex + x] = pixels.getInt(rowStart + x * pixelStride)
                }
            }

            // ImageReader supplies RGBA bytes. Bitmap.setPixels takes ARGB integers.
            for (x in 0 until width) {
                val rgba = argb[dstIndex + x]
                argb[dstIndex + x] = (rgba ushr 8) or (rgba shl 24)
            }
            dstIndex += width
        }

        // Single JNI transition for the whole frame instead of one setPixels call per row.
        bitmap.setPixels(argb, 0, width, 0, 0, width, height)
    }
}

/** Result of a synchronous zero-copy frame borrow attempt. */
sealed interface FrameBorrowOutcome<out T> {
    data class Borrowed<T>(val generation: Long, val value: T) : FrameBorrowOutcome<T>
    data class Fallback(val frame: CapturedFrame) : FrameBorrowOutcome<Nothing>
    data object NoFrame : FrameBorrowOutcome<Nothing>
}

/** Thrown when the device's gralloc driver can't lock the screen capture buffer for CPU access. */
class ScreenCaptureException(cause: Throwable) : Exception(cause)

private const val BYTES_PER_PIXEL = 4
private const val TAG = "ImageReaderProxy"
