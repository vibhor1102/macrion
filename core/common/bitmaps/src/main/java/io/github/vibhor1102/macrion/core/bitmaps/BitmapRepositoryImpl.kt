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
import android.util.Log
import androidx.core.graphics.createBitmap
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.PrintWriter
import javax.inject.Inject

internal class BitmapRepositoryImpl @Inject constructor(
    private val bitmapLRUCache: BitmapLRUCache,
    private val conditionBitmapsDataSource: ConditionBitmapsDataSource,
) : BitmapRepository {

    // Keep a decode in progress from filling the cache after its image has been removed.
    private val conditionFiles = Mutex()

    override suspend fun createImageConditionBitmap(bitmap: Bitmap): String =
        conditionBitmapsDataSource.createConditionBitmap(bitmap)

    override suspend fun conditionImageFilesExist(paths: Set<String>): Boolean =
        conditionBitmapsDataSource.filesExist(paths)

    override suspend fun getImageConditionBitmap(path: String, width: Int, height: Int): Bitmap? =
        bitmapLRUCache.getImageConditionBitmap(path, width, height) ?: conditionFiles.withLock {
            bitmapLRUCache.getImageConditionBitmapOrDefault(path, width, height) {
                conditionBitmapsDataSource.loadBitmap(path, width, height)
            }
        }

    override suspend fun <R> withUncachedConditionBitmap(
        path: String,
        width: Int,
        height: Int,
        block: suspend (Bitmap) -> R,
    ): R? {
        val bitmap = conditionFiles.withLock {
            conditionBitmapsDataSource.loadBitmap(path, width, height)
        } ?: return null
        return try {
            block(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    override fun setTrimIdleUiCache(enabled: Boolean) {
        bitmapLRUCache.setTrimIdleUiCache(enabled)
    }

    override fun getDisplayRecorderBitmap(width: Int, height: Int): Bitmap =
        bitmapLRUCache.getDisplayRecorderBitmapOrDefault(width, height) {
            createBitmap(width, height)
        } ?: throw IllegalStateException("Can't create display recorder bitmap with size $width/$height")

    override suspend fun deleteImageConditionBitmaps(paths: List<String>) {
        conditionFiles.withLock {
            try {
                conditionBitmapsDataSource.deleteBitmaps(paths)
            } finally {
                bitmapLRUCache.removeImageConditionBitmaps(paths)
            }
        }
    }

    override suspend fun migrateImageConditionBitmap(path: String, width: Int, height: Int): MigratedConditionBitmap? =
        conditionBitmapsDataSource.migrateLegacyBitmap(path, width, height)

    override fun clearCache() {
        bitmapLRUCache.evictAll()
    }

    override fun resizeCacheForDetection(requiredBytes: Long) {
        bitmapLRUCache.resizeForWorkingSet(requiredBytes)
        Log.i(TAG, "Cache resized for detection: required=${requiredBytes / 1024}kB, max=${bitmapLRUCache.maxSize()}kB")
    }

    override fun resizeCacheForDetection(requiredBytes: Long, maxCacheBytes: Long) {
        bitmapLRUCache.resizeForWorkingSet(requiredBytes, maxCacheBytes)
        Log.i(
            TAG,
            "Cache resized for detection: required=${requiredBytes / 1024}kB, " +
                "cap=${maxCacheBytes / 1024}kB, max=${bitmapLRUCache.maxSize()}kB",
        )
    }

    override fun resetCacheSize() {
        bitmapLRUCache.resetSize()
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* BitmapManager:")
            append(contentPrefix)
                .append("- cacheSize=[${bitmapLRUCache.size()}/${bitmapLRUCache.maxSize()}]; ")
                .append("hit/miss=[${bitmapLRUCache.hitCount()}/${bitmapLRUCache.missCount()}]; ")
                .println()
        }
    }
}

private const val TAG = "BitmapRepository"
