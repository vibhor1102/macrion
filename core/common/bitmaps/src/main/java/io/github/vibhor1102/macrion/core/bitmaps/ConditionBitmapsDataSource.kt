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
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.Log
import androidx.core.graphics.createBitmap

import io.github.vibhor1102.macrion.core.base.FILE_EXTENSION_PNG
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers
import io.github.vibhor1102.macrion.core.base.extensions.hasSameContents
import io.github.vibhor1102.macrion.core.base.extensions.safeDelete

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

internal class ConditionBitmapsDataSource @Inject constructor(
    @param:Dispatcher(HiltCoroutineDispatchers.IO) private val ioDispatcher: CoroutineDispatcher,
    private val appDataDir: File,
) {

    internal val dispatcher: CoroutineDispatcher get() = ioDispatcher

    private data class CachedDimensions(
        val fileLength: Long,
        val lastModified: Long,
        val width: Int,
        val height: Int,
    )

    private val imageWriteMutex = Mutex()
    private val dimensionsCache = ConcurrentHashMap<String, CachedDimensions>()

    /** Convert raw pixels and keep the source available until the database has committed the new path. */
    suspend fun migrateLegacyBitmap(path: String, width: Int, height: Int): MigratedConditionBitmap? {
        var unclaimedFile: File? = null
        try {
            val result = withContext(ioDispatcher) {
                val bitmap = loadLegacyBitmap(path, width, height, coroutineContext) ?: return@withContext null
                try {
                    imageWriteMutex.withLock {
                        val staged = File.createTempFile("legacy-condition-", FILE_EXTENSION_PNG, appDataDir)
                        try {
                            writeBitmap(bitmap, staged)
                            coroutineContext.ensureActive()
                            val publication = publishMigratedBitmap(staged, bitmap.getBitmapIdentifier())
                            if (publication.wasCreated) unclaimedFile = File(appDataDir, publication.path)
                            publication
                        } finally {
                            staged.safeDelete()
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            }
            currentCoroutineContext().ensureActive()
            unclaimedFile = null
            return result
        } finally {
            unclaimedFile?.let { file ->
                withContext(NonCancellable + ioDispatcher) { file.safeDelete() }
            }
        }
    }

    private fun publishMigratedBitmap(staged: File, preferredId: Int): MigratedConditionBitmap {
        // Probe filenames in the same order on retries. A matching name can belong to a different image.
        var id = preferredId
        while (true) {
            val target = File(appDataDir, "$CONDITION_FILE_PREFIX$id$FILE_EXTENSION_PNG")
            if (target.createNewFile()) {
                if (!staged.renameTo(target)) {
                    target.delete()
                    throw IOException("Could not publish migrated condition image ${target.name}")
                }
                return MigratedConditionBitmap(target.name, wasCreated = true)
            }
            if (staged.hasSameContents(target)) return MigratedConditionBitmap(target.name, wasCreated = false)
            id++
        }
    }

    /** A captured image belongs to one draft until that draft is saved. */
    suspend fun createConditionBitmap(bitmap: Bitmap): String {
        var unclaimedFile: File? = null
        try {
            val path = withContext(ioDispatcher) {
                imageWriteMutex.withLock {
                    val file = reserveConditionBitmap()
                    unclaimedFile = file
                    writeBitmap(bitmap, file)
                    file.name
                }
            }
            currentCoroutineContext().ensureActive()
            unclaimedFile = null
            return path
        } finally {
            unclaimedFile?.let { file ->
                withContext(NonCancellable + ioDispatcher) { file.safeDelete() }
            }
        }
    }

    private fun reserveConditionBitmap(): File {
        while (true) {
            val path = "$CONDITION_FILE_PREFIX${Random.nextInt()}$FILE_EXTENSION_PNG"
            val file = File(appDataDir, path)
            if (file.createNewFile()) return file
        }
    }

    private fun writeBitmap(bitmap: Bitmap, file: File) {
        Log.d(TAG, "Saving ${file.name}")
        val destination = AtomicFile(file)
        val output = destination.startWrite()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                throw IOException("Could not encode condition bitmap ${file.name}")
            }
        } catch (error: Throwable) {
            destination.failWrite(output)
            throw error
        }
        destination.finishWrite(output)
        if (!file.isFile || file.length() == 0L) {
            throw IOException("Could not save condition bitmap ${file.name}")
        }
    }

    suspend fun filesExist(paths: Set<String>): Boolean = withContext(ioDispatcher) {
        paths.all { path -> File(appDataDir, path).isFile }
    }

    suspend fun loadBitmap(path: String, targetWidth: Int, targetHeight: Int): Bitmap? {
        if (!path.endsWith(FILE_EXTENSION_PNG) || targetWidth < 0 || targetHeight < 0) return null

        var unclaimedBitmap: Bitmap? = null
        try {
            withContext(ioDispatcher) {
                unclaimedBitmap = decodeConditionPng(path, targetWidth, targetHeight)
            }
            currentCoroutineContext().ensureActive()
            return unclaimedBitmap.also { unclaimedBitmap = null }
        } finally {
            unclaimedBitmap?.recycle()
        }
    }

    private fun decodeConditionPng(path: String, targetWidth: Int, targetHeight: Int): Bitmap? {
        val file = File(appDataDir, path)
        if (!file.isFile) {
            Log.e(TAG, "Condition bitmap is missing: $path")
            return null
        }

        return try {
            val fileLength = file.length()
            val lastModified = file.lastModified()
            val fullSizeRequested = targetWidth == 0 && targetHeight == 0

            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            val fileWidth: Int
            val fileHeight: Int
            if (fullSizeRequested) {
                // Single-pass decode when full resolution is explicitly requested.
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
                if (bitmap == null) {
                    Log.w(TAG, "Could not decode condition bitmap pixels: $path")
                    return null
                }
                dimensionsCache[path] = CachedDimensions(fileLength, lastModified, bitmap.width, bitmap.height)
                return bitmap
            }

            val cached = dimensionsCache[path]?.takeIf {
                it.fileLength == fileLength && it.lastModified == lastModified
            }
            if (cached != null) {
                fileWidth = cached.width
                fileHeight = cached.height
            } else {
                options.inJustDecodeBounds = true
                BitmapFactory.decodeFile(file.absolutePath, options)
                fileWidth = options.outWidth
                fileHeight = options.outHeight
                if (fileWidth <= 0 || fileHeight <= 0) {
                    Log.w(TAG, "Invalid condition bitmap dimensions: $path")
                    return null
                }
                dimensionsCache[path] = CachedDimensions(fileLength, lastModified, fileWidth, fileHeight)
            }

            options.apply {
                inSampleSize = calculateBitmapInSampleSize(fileWidth, fileHeight, targetWidth, targetHeight)
                inJustDecodeBounds = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            val bitmap = BitmapFactory.decodeFile(file.absolutePath, options)
            if (bitmap == null) {
                dimensionsCache.remove(path)
                Log.w(TAG, "Could not decode condition bitmap pixels: $path")
                return null
            }

            Log.d(TAG, "Bitmap loaded: onDisk=[$fileWidth/$fileHeight], " +
                    "requested=[$targetWidth/$targetHeight], actual=[${bitmap.width}/${bitmap.height}]")
            bitmap
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not read condition bitmap: $path", error)
            null
        }
    }

    suspend fun deleteBitmaps(paths: List<String>): Unit = withContext(ioDispatcher) {
        paths.forEach { path ->
            dimensionsCache.remove(path)
            val file = File(appDataDir, path)
            if (!file.isFile) return@forEach

            if (!file.delete()) {
                Log.w(TAG, "Could not delete condition image $path")
            }
        }
    }

    /** Load a bitmap from pre 3.4.0 format (raw pixel data). */
    private fun loadLegacyBitmap(path: String, width: Int, height: Int, context: CoroutineContext): Bitmap? {
        val file = File(appDataDir, path)
        if (!file.isFile) {
            Log.e(TAG, "Invalid path $path, bitmap file can't be found.")
            return null
        }

        return FileInputStream(file).channel.use { channel ->
            Log.d(TAG, "Loading $path")
            // Legacy images contain uncompressed ARGB_8888 pixels. Check the minimum size before allocating.
            if (width <= 0 || height <= 0 || channel.size() / 4 < width.toLong() * height) {
                Log.e(TAG, "Can't load image, size is invalid")
                return null
            }

            val bitmap = try {
                createBitmap(width, height)
            } catch (invalidSize: IllegalArgumentException) {
                Log.e(TAG, "Can't allocate legacy image", invalidSize)
                return null
            }
            var decoded = false
            try {
                val pixels = ByteBuffer.allocateDirect(bitmap.byteCount)
                while (pixels.hasRemaining()) {
                    context.ensureActive()
                    if (channel.read(pixels) == -1) {
                        Log.e(TAG, "Can't load image, pixel data is incomplete")
                        return null
                    }
                }
                pixels.flip()
                bitmap.copyPixelsFromBuffer(pixels)
                decoded = true
                bitmap
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (invalidPixels: RuntimeException) {
                Log.e(TAG, "Can't decode legacy image", invalidPixels)
                null
            } finally {
                if (!decoded) bitmap.recycle()
            }
        }
    }

    private fun Bitmap.getBitmapIdentifier(): Int =
        ByteBuffer.allocateDirect(byteCount).let { buffer ->
            copyPixelsToBuffer(buffer)
            buffer.position(0)
            buffer.hashCode()
        }
}

private const val TAG = "ConditionBitmapsDataSource"
