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

    /** Controls experimental 64x64 exact compare-and-copy tile-version tracking. */
    var experimentalTileGridEnabled: Boolean = true

    /** Allow access to [Image] rendered into the surface view of the [VirtualDisplay] */
    private var imageReader: ImageReader? = null
    /** The last frame received from the active [imageReader]. */
    private var lastFrame: Bitmap? = null
    /** Monotonic identifier incremented on every acquired frame, resize, and close so stale frames never collide. */
    private var frameGeneration: Long = 0L

    /** Native TileVersionGrid handle owned by this proxy. Destroyed on [close]. */
    private var tileGridHandle: Long = 0L
    /** Identity of the last recorder bitmap populated by the tile grid (detects LRU eviction/reset). */
    private var lastRecorderBitmap: Bitmap? = null
    /** Epoch incremented on resize, close, bitmap identity change, or fallback to invalidate stale caches. */
    private var gridEpoch: Long = 0L
    private var gridWidth: Int = 0
    private var gridHeight: Int = 0
    private var gridMaxVersion: Long = 0L
    private var scratchRowMaxVersion: LongArray? = null
    private var scratchTileVersion: LongArray? = null
    /** Immutable snapshot of the tile grid matching [lastFrame], or null when unavailable/disabled. */
    private var lastTileGrid: FrameTileGrid? = null

    /**
     * Reusable ARGB frame buffer for the pure-JVM fallback when native direct-buffer copy is
     * unavailable (e.g. non-direct buffers or JVM tests). Cleared on [resize] and [close].
     */
    private var fallbackArgbPixels: IntArray? = null

    val surface: Surface
        get() = imageReader!!.surface

    fun resize(size: Point) {
        val replacement = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
        val previous = imageReader
        imageReader = replacement
        fallbackArgbPixels = null
        lastFrame = null
        resetTileGridState()
        frameGeneration++
        previous?.close()
    }

    fun close() {
        val reader = imageReader
        imageReader = null
        lastFrame = null
        frameGeneration++
        fallbackArgbPixels = null
        resetTileGridState()
        val handle = tileGridHandle
        tileGridHandle = 0L
        NativeFrameCopy.destroyGrid(handle)
        reader?.close()
    }

    private fun resetTileGridState() {
        lastRecorderBitmap = null
        lastTileGrid = null
        gridWidth = 0
        gridHeight = 0
        gridMaxVersion = 0L
        gridEpoch++
        scratchRowMaxVersion = null
        scratchTileVersion = null
    }

    fun getLastFrame(): Bitmap? = readLastFrame(reuseRecorderBitmap = true)

    fun getLastFrameWithGeneration(): CapturedFrame? {
        val bitmap = readLastFrame(reuseRecorderBitmap = true) ?: return null
        return CapturedFrame(bitmap = bitmap, generation = frameGeneration, tileGrid = lastTileGrid)
    }

    /** A screenshot can acquire a frame while the detector is reading the reusable playback bitmap. */
    fun getLastFrameForScreenshot(): Bitmap? = readLastFrame(reuseRecorderBitmap = false)

    private fun readLastFrame(reuseRecorderBitmap: Boolean): Bitmap? {
        val reader = imageReader ?: run {
            Log.e(TAG, "Can't get last frame, ImageReader is null")
            return null
        }

        val nextGeneration = frameGeneration + 1L
        var unclaimedScreenshot: Bitmap? = null
        try {
            val frame = reader.acquireLatestImage()?.use { image ->
                image.toBitmap(reuseRecorderBitmap, nextGeneration).also {
                    if (!reuseRecorderBitmap) unclaimedScreenshot = it
                }
            } ?: return lastFrame

            // A frame is usable only after its Image has been closed successfully.
            lastFrame = frame
            frameGeneration = nextGeneration
            if (!reuseRecorderBitmap) {
                // Screenshot replaced lastFrame with a one-off bitmap; do not pair it with a stale grid.
                lastTileGrid = null
                lastRecorderBitmap = null
            }
            unclaimedScreenshot = null
            return frame
        } catch (error: UnsupportedOperationException) {
            lastFrame = null
            resetTileGridState()
            Log.e(TAG, "Unsupported screen format", error)
            return null
        } catch (error: RuntimeException) {
            lastFrame = null
            resetTileGridState()
            Log.e(TAG, "Failed to lock image buffer", error)
            throw ScreenCaptureException(error)
        } finally {
            unclaimedScreenshot?.recycle()
        }
    }

    private fun Image.toBitmap(reuseRecorderBitmap: Boolean, nextGeneration: Long): Bitmap {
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
            copyFramePixels(
                bitmap = bitmap,
                rawBuffer = rawBuffer,
                rawOffset = rawOffset,
                pixels = pixels,
                rowBytes = rowBytes,
                rowStride = rowStride,
                pixelStride = pixelStride,
                reuseRecorderBitmap = reuseRecorderBitmap,
                nextGeneration = nextGeneration,
            )
            return bitmap
        } catch (error: Throwable) {
            if (!reuseRecorderBitmap) bitmap.recycle()
            if (reuseRecorderBitmap) resetTileGridState()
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
        reuseRecorderBitmap: Boolean,
        nextGeneration: Long,
    ) {
        if (reuseRecorderBitmap && experimentalTileGridEnabled && pixelStride == BYTES_PER_PIXEL) {
            if (tryCopyWithTileGrid(bitmap, rawBuffer, rawOffset, rowStride, pixelStride, nextGeneration)) {
                return
            }
            resetTileGridState()
        } else if (reuseRecorderBitmap) {
            lastTileGrid = null
            lastRecorderBitmap = null
        }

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

    private fun tryCopyWithTileGrid(
        bitmap: Bitmap,
        rawBuffer: ByteBuffer,
        rawOffset: Int,
        rowStride: Int,
        pixelStride: Int,
        nextGeneration: Long,
    ): Boolean {
        val width = bitmap.width
        val height = bitmap.height
        val gridW = (width + FrameTileGrid.TILE_SIZE - 1) / FrameTileGrid.TILE_SIZE
        val gridH = (height + FrameTileGrid.TILE_SIZE - 1) / FrameTileGrid.TILE_SIZE
        if (gridW <= 0 || gridW > FrameTileGrid.MAX_GRID_W || gridH <= 0) return false

        if (tileGridHandle == 0L) {
            tileGridHandle = NativeFrameCopy.createGrid()
            if (tileGridHandle == 0L) return false
        }

        val needReset = bitmap !== lastRecorderBitmap || gridWidth != width || gridHeight != height
        val rowArray = if (needReset || scratchRowMaxVersion?.size != gridH) {
            LongArray(gridH).also { scratchRowMaxVersion = it }
        } else {
            scratchRowMaxVersion!!
        }
        val tileArray = if (needReset || scratchTileVersion?.size != gridW * gridH) {
            LongArray(gridW * gridH).also { scratchTileVersion = it }
        } else {
            scratchTileVersion!!
        }
        val nextEpoch = if (needReset) gridEpoch + 1L else gridEpoch

        val dirtyTiles = NativeFrameCopy.tryCopyWithGrid(
            handle = tileGridHandle,
            buffer = rawBuffer,
            offset = rawOffset,
            rowStride = rowStride,
            pixelStride = pixelStride,
            bitmap = bitmap,
            frameGen = nextGeneration,
            resetGrid = needReset,
            outRowMaxVersion = rowArray,
            outTileVersion = tileArray,
        )
        if (dirtyTiles < 0) return false

        gridEpoch = nextEpoch
        lastRecorderBitmap = bitmap
        gridWidth = width
        gridHeight = height
        if (dirtyTiles > 0 || lastTileGrid == null) {
            gridMaxVersion = nextGeneration
            lastTileGrid = FrameTileGrid(
                width = width,
                height = height,
                gridW = gridW,
                gridH = gridH,
                epoch = nextEpoch,
                frameGeneration = nextGeneration,
                frameMaxVersion = gridMaxVersion,
                dirtyTiles = dirtyTiles,
                rowMaxVersion = rowArray.clone(),
                tileVersion = tileArray.clone(),
            )
        } else {
            lastTileGrid = lastTileGrid!!.withFrameGeneration(nextGeneration)
        }
        return true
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

/** Thrown when the device's gralloc driver can't lock the screen capture buffer for CPU access. */
class ScreenCaptureException(cause: Throwable) : Exception(cause)

private const val BYTES_PER_PIXEL = 4
private const val TAG = "ImageReaderProxy"
