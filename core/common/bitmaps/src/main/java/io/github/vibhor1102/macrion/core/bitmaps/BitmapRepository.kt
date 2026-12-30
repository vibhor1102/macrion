/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.FILE_EXTENSION_PNG

/** Manages the bitmaps for the application. */
interface BitmapRepository : Dumpable {

    /**
     * Save a new PNG owned by the draft that captured it.
     * The caller keeps the input bitmap and must keep its pixels stable until the save finishes.
     */
    suspend fun createImageConditionBitmap(bitmap: Bitmap): String

    /** Check that each path still has a file on disk without decoding the images. */
    suspend fun conditionImageFilesExist(paths: Set<String>): Boolean

    /**
     * Load a bitmap.
     * If it was already loaded, returns immediately with the value from the cache. If not, load it from the persistent
     * memory.
     *
     * @param path the path of the bitmap.
     * @param width the requested width for sampling. Zero requests the full image.
     * @param height the requested height for sampling. Zero requests the full image.
     *
     * @return the loaded bitmap, or null if the file cannot be decoded or a dimension is negative.
     */
    suspend fun getImageConditionBitmap(path: String, width: Int, height: Int) : Bitmap?

    /**
     * Decode a fresh unshared condition bitmap for [block] without inserting it into the JVM LRU cache,
     * and recycle it immediately after [block] returns or throws.
     *
     * Used by the opt-in single-tier native template ownership mode so decoded 4 B/px ARGB bitmaps
     * never remain duplicated in JVM memory after native preparation.
     *
     * Default falls back to [getImageConditionBitmap] without recycling so existing test fakes and
     * callers remain safe and never recycle shared bitmaps.
     */
    suspend fun <R> withUncachedConditionBitmap(
        path: String,
        width: Int,
        height: Int,
        block: suspend (Bitmap) -> R,
    ): R? = getImageConditionBitmap(path, width, height)?.let { block(it) }

    /**
     * Opt-in mode to trim the idle UI bitmap cache when detection stops.
     * Default is a no-op so existing behavior stays untouched.
     */
    fun setTrimIdleUiCache(enabled: Boolean) {}

    /**
     * Get the bitmap for the display recorder
     *
     * @param width the width of the bitmap.
     * @param height the height of the bitmap.
     *
     * @return the loaded bitmap, or null if the path is invalid
     */
    fun getDisplayRecorderBitmap(width: Int, height: Int): Bitmap

    /**
     * Delete the specified bitmaps from the persistent memory.
     *
     * @param paths the paths of the bitmaps to be deleted.
     */
    suspend fun deleteImageConditionBitmaps(paths: List<String>)

    /**
     * Convert the legacy bitmap and retain the source for existing references and retries.
     *
     * @param path the path of the bitmap to be migrated.
     * @param width the width of the bitmap.
     * @param height the height of the bitmap.
     *
     * @return the PNG path and whether this conversion created the file, or null on decode failure.
     */
    suspend fun migrateImageConditionBitmap(path: String, width: Int, height: Int): MigratedConditionBitmap?

    /** Clear the cache of bitmaps. */
    fun clearCache()

    /**
     * Resize the cache to hold the bitmaps used during a detection session.
     * The final size is bounded to keep the memory footprint reasonable.
     *
     * @param requiredBytes the total size of the bitmaps accessed on each detection loop.
     */
    fun resizeCacheForDetection(requiredBytes: Long)

    /**
     * Resize the cache for detection while enforcing an explicit upper bound [maxCacheBytes]
     * (used when sharing the total memory ceiling with the native prepared-template cache).
     */
    fun resizeCacheForDetection(requiredBytes: Long, maxCacheBytes: Long) =
        resizeCacheForDetection(requiredBytes.coerceAtMost(maxCacheBytes))

    /** Restore the default cache size, used when no detection is running. */
    fun resetCacheSize()
}

/** A reused PNG may already have owners and is never reclaimed by a failed conversion. */
data class MigratedConditionBitmap(val path: String, val wasCreated: Boolean)

/** The prefix appended to all bitmap file names. */
const val CONDITION_FILE_PREFIX = "Condition_"
/** File extension for all image conditions */
const val CONDITION_FILE_EXTENSION = FILE_EXTENSION_PNG

/**
 * Computes the largest power-of-two subsampling factor that keeps both decoded dimensions
 * at or above the requested target dimensions (matching [android.graphics.BitmapFactory.Options.inSampleSize]).
 */
fun calculateBitmapInSampleSize(
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
): Int {
    if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) return 1

    var inSampleSize = 1
    if (sourceHeight > targetHeight || sourceWidth > targetWidth) {
        val halfHeight = sourceHeight / 2
        val halfWidth = sourceWidth / 2
        while (halfHeight / inSampleSize >= targetHeight && halfWidth / inSampleSize >= targetWidth) {
            inSampleSize *= 2
        }
    }

    return inSampleSize
}

/**
 * Estimates the ARGB_8888 byte size of the bitmap produced by decoding a PNG of
 * [sourceWidth]x[sourceHeight] for the requested [targetWidth]x[targetHeight] target.
 *
 * Uses ceil division by `inSampleSize` so the cache budget never underestimates the
 * decoded bitmap size when a scale factor sits between powers of two.
 */
fun estimateDecodedConditionBitmapBytes(
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
): Long {
    if (sourceWidth <= 0 || sourceHeight <= 0) return 0L
    val sampleSize = calculateBitmapInSampleSize(sourceWidth, sourceHeight, targetWidth, targetHeight)
    val decodedWidth = (sourceWidth + sampleSize - 1) / sampleSize
    val decodedHeight = (sourceHeight + sampleSize - 1) / sampleSize
    return decodedWidth.toLong() * decodedHeight * 4L
}
