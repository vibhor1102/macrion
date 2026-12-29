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
package io.github.vibhor1102.macrion.core.display.recorder

import android.graphics.Bitmap
import java.nio.ByteBuffer

internal object NativeFrameCopy {

    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary("macrion_display_copy")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun tryCopy(
        buffer: ByteBuffer,
        offset: Int,
        rowStride: Int,
        pixelStride: Int,
        bitmap: Bitmap,
    ): Boolean {
        if (!loaded || !buffer.isDirect) return false
        return copyRgbaToBitmap(buffer, offset, rowStride, pixelStride, bitmap)
    }

    fun createGrid(): Long = if (loaded) createTileGrid() else 0L

    fun destroyGrid(handle: Long) {
        if (loaded && handle != 0L) destroyTileGrid(handle)
    }

    fun tryCopyWithGrid(
        handle: Long,
        buffer: ByteBuffer,
        offset: Int,
        rowStride: Int,
        pixelStride: Int,
        bitmap: Bitmap,
        frameGen: Long,
        resetGrid: Boolean,
        outRowMaxVersion: LongArray,
        outTileVersion: LongArray,
    ): Int {
        if (!loaded || handle == 0L || !buffer.isDirect) return -1
        return copyRgbaToBitmapWithGrid(
            handle = handle,
            srcBuffer = buffer,
            srcOffset = offset,
            rowStride = rowStride,
            pixelStride = pixelStride,
            bitmap = bitmap,
            frameGen = frameGen,
            resetGrid = resetGrid,
            outRowMaxVersion = outRowMaxVersion,
            outTileVersion = outTileVersion,
        )
    }

    @JvmStatic
    private external fun copyRgbaToBitmap(
        srcBuffer: ByteBuffer,
        srcOffset: Int,
        rowStride: Int,
        pixelStride: Int,
        bitmap: Bitmap,
    ): Boolean

    @JvmStatic
    private external fun createTileGrid(): Long

    @JvmStatic
    private external fun destroyTileGrid(handle: Long)

    @JvmStatic
    private external fun copyRgbaToBitmapWithGrid(
        handle: Long,
        srcBuffer: ByteBuffer,
        srcOffset: Int,
        rowStride: Int,
        pixelStride: Int,
        bitmap: Bitmap,
        frameGen: Long,
        resetGrid: Boolean,
        outRowMaxVersion: LongArray,
        outTileVersion: LongArray,
    ): Int
}
