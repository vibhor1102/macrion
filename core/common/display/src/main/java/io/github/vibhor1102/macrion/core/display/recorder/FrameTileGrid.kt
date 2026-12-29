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

import android.graphics.Rect

/**
 * Immutable snapshot of the 64x64 exact compare-and-copy tile version grid produced for a
 * captured frame. Safe to read after DisplayRecorder releases its mutex.
 */
class FrameTileGrid(
    val width: Int,
    val height: Int,
    val gridW: Int,
    val gridH: Int,
    val tileSize: Int = TILE_SIZE,
    val epoch: Long,
    val frameGeneration: Long,
    val frameMaxVersion: Long,
    val dirtyTiles: Int,
    private val rowMaxVersion: LongArray,
    private val tileVersion: LongArray,
) {
    /**
     * Returns true iff every tile intersecting [roi] is strictly unchanged since [cachedGeneration]
     * within the same [epoch]. Fails closed (returns false) on any epoch mismatch or out-of-range
     * generation.
     */
    fun isRoiCleanSince(roi: Rect, cachedGeneration: Long, cachedEpoch: Long): Boolean {
        if (cachedEpoch != epoch || cachedGeneration <= 0L || cachedGeneration > frameGeneration) {
            return false
        }
        if (roi.width() <= 0 || roi.height() <= 0) return true
        if (frameMaxVersion <= cachedGeneration) return true

        val ty0 = (roi.top / tileSize).coerceIn(0, gridH - 1)
        val ty1 = ((roi.bottom - 1) / tileSize).coerceIn(0, gridH - 1)
        val tx0 = (roi.left / tileSize).coerceIn(0, gridW - 1)
        val tx1 = ((roi.right - 1) / tileSize).coerceIn(0, gridW - 1)

        for (ty in ty0..ty1) {
            if (rowMaxVersion[ty] <= cachedGeneration) continue
            val rowBase = ty * gridW
            for (tx in tx0..tx1) {
                if (tileVersion[rowBase + tx] > cachedGeneration) return false
            }
        }
        return true
    }

    /** Returns a snapshot for a clean frame sharing the same immutable version arrays. */
    fun withFrameGeneration(newFrameGeneration: Long): FrameTileGrid =
        FrameTileGrid(
            width = width,
            height = height,
            gridW = gridW,
            gridH = gridH,
            tileSize = tileSize,
            epoch = epoch,
            frameGeneration = newFrameGeneration,
            frameMaxVersion = frameMaxVersion,
            dirtyTiles = 0,
            rowMaxVersion = rowMaxVersion,
            tileVersion = tileVersion,
        )

    /** Returns a copy of the per-row max tile version array for JNI transfer. */
    fun copyRowMaxVersion(): LongArray = rowMaxVersion.clone()

    /** Returns a copy of the per-tile version array for JNI transfer. */
    fun copyTileVersion(): LongArray = tileVersion.clone()

    companion object {
        const val TILE_SIZE = 64
        const val MAX_GRID_W = 64
    }
}
