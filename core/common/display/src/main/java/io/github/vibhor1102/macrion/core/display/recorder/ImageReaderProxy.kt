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
    /** Monotonic identifier incremented on every acquired frame, resize, and close so stale frames never collide. */
    private var frameGeneration: Long = 0L

    /**
     * A pixels row in an image.
     * Kept to avoid instantiating a new array at each image. It is reset at each [resize] call.
     */
    private var copyImageRow: IntArray? = null

    val surface: Surface
        get() = imageReader!!.surface

    fun resize(size: Point) {
        val row = IntArray(size.x)
        val replacement = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
        val previous = imageReader
        imageReader = replacement
        copyImageRow = row
        lastFrame = null
        frameGeneration++
        previous?.close()
    }

    fun close() {
        val reader = imageReader
        imageReader = null
        lastFrame = null
        frameGeneration++
        copyImageRow = null
        reader?.close()
    }

    fun getLastFrame(): Bitmap? = readLastFrame(reuseRecorderBitmap = true)

    fun getLastFrameWithGeneration(): CapturedFrame? {
        val bitmap = readLastFrame(reuseRecorderBitmap = true) ?: return null
        return CapturedFrame(bitmap = bitmap, generation = frameGeneration)
    }

    /** A screenshot can acquire a frame while the detector is reading the reusable playback bitmap. */
    fun getLastFrameForScreenshot(): Bitmap? = readLastFrame(reuseRecorderBitmap = false)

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
            unclaimedScreenshot = null
            return frame
        } catch (error: UnsupportedOperationException) {
            lastFrame = null
            Log.e(TAG, "Unsupported screen format", error)
            return null
        } catch (error: RuntimeException) {
            lastFrame = null
            Log.e(TAG, "Failed to lock image buffer", error)
            throw ScreenCaptureException(error)
        } finally {
            unclaimedScreenshot?.recycle()
        }
    }

    private fun Image.toBitmap(reuseRecorderBitmap: Boolean): Bitmap {
        val plane = planes[0]
        val pixels = plane.buffer.slice().order(ByteOrder.BIG_ENDIAN)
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
            copyFramePixels(bitmap, pixels, rowBytes, rowStride, pixelStride)
            return bitmap
        } catch (error: Throwable) {
            if (!reuseRecorderBitmap) bitmap.recycle()
            throw error
        }
    }

    private fun copyFramePixels(
        bitmap: Bitmap,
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

        val row = copyImageRow?.takeIf { it.size == bitmap.width }
            ?: IntArray(bitmap.width).also { copyImageRow = it }
        copyRgbaRows(pixels, rowStride, pixelStride, row, bitmap)
    }

    private fun copyRgbaRows(pixels: ByteBuffer, rowStride: Int, pixelStride: Int, row: IntArray, bitmap: Bitmap) {
        val packed = if (pixelStride == BYTES_PER_PIXEL && rowStride % BYTES_PER_PIXEL == 0) {
            pixels.asIntBuffer()
        } else null

        for (y in 0 until bitmap.height) {
            val rowStart = y * rowStride
            if (packed != null) {
                packed.position(rowStart / BYTES_PER_PIXEL)
                packed.get(row)
            } else {
                for (x in row.indices) row[x] = pixels.getInt(rowStart + x * pixelStride)
            }

            // ImageReader supplies RGBA bytes. Bitmap.setPixels takes ARGB integers.
            for (x in row.indices) {
                val rgba = row[x]
                row[x] = (rgba ushr 8) or (rgba shl 24)
            }
            bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
        }
    }
}

/** Thrown when the device's gralloc driver can't lock the screen capture buffer for CPU access. */
class ScreenCaptureException(cause: Throwable) : Exception(cause)

private const val BYTES_PER_PIXEL = 4
private const val TAG = "ImageReaderProxy"
