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
    /** The last frame received from the active [imageReader]. */
    private var lastFrame: Bitmap? = null
    /** Generation corresponding specifically to [lastFrame] (0 when no reusable bitmap is held). */
    private var lastFrameGeneration: Long = 0L
    /** Monotonic identifier incremented on every acquired frame, resize, and close so stale frames never collide. */
    private var frameGeneration: Long = 0L

    val surface: Surface
        get() = imageReader!!.surface

    fun resize(size: Point) {
        val replacement = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
        val previous = imageReader
        imageReader = replacement
        lastFrame = null
        lastFrameGeneration = 0L
        frameGeneration++
        previous?.close()
    }

    fun close() {
        val reader = imageReader
        imageReader = null
        lastFrame = null
        lastFrameGeneration = 0L
        frameGeneration++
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
     * Synchronously borrow the latest direct RGBA_8888 Image plane without copying into a Bitmap.
     *
     * Ownership & lifecycle guarantees:
     * - [borrow] must be non-suspending; the open [Image] is always closed via `use` before return.
     * - In low-RAM mode ([retainLastFrameOnBorrow] = false), any previously retained [lastFrame] is
     *   dropped so a full-screen 10.37 MB Bitmap copy is not kept alive alongside the gralloc plane.
     * - If [borrow] returns `null` (e.g. non-direct buffer, `pixelStride != 4`, rejected tag), returns
     *   [FrameBorrowOutcome.Fallback] converted from that **exact same open [Image]**.
     * - On failure (`UnsupportedOperationException` / `RuntimeException`), clears [lastFrame] and
     *   [lastFrameGeneration] and recycles any unclaimed fallback Bitmap.
     */
    fun <T> withLatestImagePlane(
        retainLastFrameOnBorrow: Boolean = false,
        borrow: (
            buffer: ByteBuffer,
            offset: Int,
            limit: Int,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
        ) -> T?,
    ): FrameBorrowOutcome<T> {
        val reader = imageReader ?: run {
            Log.e(TAG, "Can't borrow latest image, ImageReader is null")
            return FrameBorrowOutcome.NoFrame
        }

        var unclaimedFallback: Bitmap? = null
        try {
            val image = reader.acquireLatestImage() ?: return if (retainLastFrameOnBorrow) {
                lastFrame?.let { FrameBorrowOutcome.Fallback(CapturedFrame(it, lastFrameGeneration)) }
                    ?: FrameBorrowOutcome.NoFrame
            } else {
                FrameBorrowOutcome.NoFrame
            }

            return image.use { openImage ->
                val plane = openImage.planes.firstOrNull() ?: return@use FrameBorrowOutcome.NoFrame
                val rawBuffer = plane.buffer
                val offset = rawBuffer.position()
                val limit = rawBuffer.limit()
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val width = openImage.width
                val height = openImage.height
                val rowBytes = (width - 1L) * pixelStride + BYTES_PER_PIXEL
                require(width > 0 && height > 0 && pixelStride >= BYTES_PER_PIXEL && rowStride >= rowBytes)
                require(offset >= 0 && limit >= offset && (height - 1L) * rowStride + rowBytes <= (limit - offset).toLong()) {
                    "The RGBA plane is shorter than its image dimensions"
                }

                if (rawBuffer.isDirect && pixelStride == BYTES_PER_PIXEL) {
                    val borrowedResult = borrow(rawBuffer, offset, limit, width, height, rowStride, pixelStride)
                    if (borrowedResult != null) {
                        frameGeneration++
                        if (!retainLastFrameOnBorrow) {
                            lastFrame = null
                            lastFrameGeneration = 0L
                        }
                        return@use FrameBorrowOutcome.Borrowed(frameGeneration, borrowedResult)
                    }
                }

                val fallbackBitmap = openImage.toBitmap(reuseRecorderBitmap = retainLastFrameOnBorrow).also {
                    if (!retainLastFrameOnBorrow) unclaimedFallback = it
                }
                frameGeneration++
                if (retainLastFrameOnBorrow) {
                    lastFrame = fallbackBitmap
                    lastFrameGeneration = frameGeneration
                } else {
                    lastFrame = null
                    lastFrameGeneration = 0L
                }
                val result = FrameBorrowOutcome.Fallback(CapturedFrame(fallbackBitmap, frameGeneration))
                unclaimedFallback = null
                result
            }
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
        val chunkRows = minOf(height, FALLBACK_CHUNK_ROWS)
        // Bounded transient chunk buffer (e.g. ~69 KB for 1080x16 instead of retaining 10.37 MB).
        val argb = IntArray(width * chunkRows)
        val packed = if (pixelStride == BYTES_PER_PIXEL && rowStride % BYTES_PER_PIXEL == 0) {
            pixels.asIntBuffer()
        } else null

        var y = 0
        while (y < height) {
            val rowsThisChunk = minOf(chunkRows, height - y)
            var dstIndex = 0
            for (rowOffset in 0 until rowsThisChunk) {
                val rowStart = (y + rowOffset) * rowStride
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

            bitmap.setPixels(argb, 0, width, 0, y, width, rowsThisChunk)
            y += rowsThisChunk
        }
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
private const val FALLBACK_CHUNK_ROWS = 16
private const val TAG = "ImageReaderProxy"
