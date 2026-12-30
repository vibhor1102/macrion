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
package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.util.LruCache
import javax.inject.Inject


internal sealed interface BitmapCacheKey {
    data class Condition(val path: String, val width: Int, val height: Int) : BitmapCacheKey
    data class Recorder(val width: Int, val height: Int) : BitmapCacheKey
}

internal class BitmapLRUCache @Inject constructor() : LruCache<BitmapCacheKey, Bitmap>(DEFAULT_CACHE_SIZE_KB) {

    @Volatile
    private var idleCacheSizeKb: Int = DEFAULT_CACHE_SIZE_KB

    override fun sizeOf(key: BitmapCacheKey, bitmap: Bitmap): Int =
        ((bitmap.byteCount.toLong() + 1023) / 1024).toInt()

    fun setTrimIdleUiCache(enabled: Boolean) {
        idleCacheSizeKb = if (enabled) TRIMMED_IDLE_CACHE_SIZE_KB else DEFAULT_CACHE_SIZE_KB
    }

    fun getIdleCacheSizeKb(): Int = idleCacheSizeKb

    fun resizeForWorkingSet(requiredBytes: Long, maxCacheBytes: Long = MAX_CACHE_SIZE_KB.toLong() * 1024L) {
        val capKb = (maxCacheBytes / 1024L).coerceIn(1L, MAX_CACHE_SIZE_KB.toLong())
        val requiredKb = (requiredBytes * WORKING_SET_MARGIN / 1024).toLong()
        resize(requiredKb.coerceIn(1L, capKb).toInt())
    }

    fun resetSize() {
        resize(idleCacheSizeKb)
    }

    fun putImageConditionBitmap(path: String, width: Int, height: Int, bitmap: Bitmap) {
        put(BitmapCacheKey.Condition(path, width, height), bitmap)
    }

    fun getImageConditionBitmap(path: String, width: Int, height: Int): Bitmap? =
        get(BitmapCacheKey.Condition(path, width, height))

    suspend fun getImageConditionBitmapOrDefault(path: String, width: Int, height: Int, insert: suspend () -> Bitmap?) =
        getImageConditionBitmap(path, width, height) ?: insert()?.also {
            putImageConditionBitmap(path, width, height, it)
        }

    fun removeImageConditionBitmaps(paths: Collection<String>) {
        val removedPaths = paths.toHashSet()
        snapshot().keys.filterIsInstance<BitmapCacheKey.Condition>().forEach { key ->
            if (key.path in removedPaths) remove(key)
        }
    }

    fun getDisplayRecorderBitmapOrDefault(width: Int, height: Int, insert: () -> Bitmap?): Bitmap? {
        val key = BitmapCacheKey.Recorder(width, height)
        return get(key) ?: insert()?.also { put(key, it) }
    }
}

private val maxMemoryKb: Long = Runtime.getRuntime().maxMemory() / 1024

/** Cache size when no detection is running, used by the configuration UI. */
private val DEFAULT_CACHE_SIZE_KB: Int = (maxMemoryKb / 8).toInt()
/** Opt-in trimmed idle UI cache size (at most 8 MiB or maxMemory/32). */
private val TRIMMED_IDLE_CACHE_SIZE_KB: Int =
    minOf(maxMemoryKb / 32, 8L * 1024L).coerceAtLeast(1024L).toInt()
/** Upper bound for the detection working set, to avoid being an easy target for the low memory killer. */
private val MAX_CACHE_SIZE_KB: Int = (maxMemoryKb / 4).toInt()
private const val WORKING_SET_MARGIN = 1.1
