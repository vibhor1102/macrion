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
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import androidx.core.net.toUri
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScreenshotExecutor @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val displayRecorder: DisplayRecorder,
    private val settingsRepository: SettingsRepository,
) {
    private val captureTimestamps = ArrayDeque<Long>()

    fun resetState() {
        synchronized(captureTimestamps) {
            captureTimestamps.clear()
        }
    }

    suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult = withContext(Dispatchers.IO) {
        val limit = settingsRepository.getScreenshotRateLimitPerMinute()
        if (limit > 0) {
            val now = SystemClock.elapsedRealtime()
            synchronized(captureTimestamps) {
                while (captureTimestamps.isNotEmpty() && (now - captureTimestamps.first()) > 60_000L) {
                    captureTimestamps.removeFirst()
                }
                if (captureTimestamps.size >= limit) {
                    Log.w(TAG, "Screenshot rate limit ($limit/min) reached. Cannot capture screenshot.")
                    return@withContext ScreenshotCaptureResult.RATE_LIMITED
                }
                captureTimestamps.addLast(now)
            }
        }

        val snapshot = try {
            displayRecorder.takeScreenshotCopy()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire owned screenshot pixels", e)
            return@withContext ScreenshotCaptureResult.FAILED
        } ?: run {
            Log.w(TAG, "Cannot capture screenshot: DisplayRecorder returned null frame")
            return@withContext ScreenshotCaptureResult.FAILED
        }

        try {
            currentCoroutineContext().ensureActive()
            // Once a write starts, finish publishing or removing its partial
            // file before Stop can release this host action's execution turn.
            withContext(NonCancellable) {
                if (saveBitmap(snapshot, folderUri)) ScreenshotCaptureResult.SAVED else ScreenshotCaptureResult.FAILED
            }
        } finally {
            snapshot.recycle()
        }
    }

    private fun saveBitmap(bitmap: Bitmap, folderUri: String?): Boolean {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val fileName = "Screenshot_${timeStamp}_${UUID.randomUUID()}.jpg"

        if (!folderUri.isNullOrBlank()) {
            val savedToCustom = saveToCustomFolder(bitmap, folderUri, fileName)
            if (savedToCustom) return true
            Log.w(TAG, "Saving to custom folder failed or was denied, falling back to default Pictures/Macrion")
        }

        return saveToDefaultFolder(bitmap, fileName)
    }

    private fun saveToCustomFolder(bitmap: Bitmap, folderUri: String, fileName: String): Boolean {
        var created: Uri? = null
        var saved = false
        return try {
            val treeUri = folderUri.toUri()
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val newDocUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                "image/jpeg",
                fileName,
            ) ?: return false
            created = newDocUri
            writeJpeg(bitmap, context.contentResolver.openOutputStream(newDocUri))
            saved = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "Error saving screenshot to custom folder URI: $folderUri", e)
            false
        } finally {
            if (!saved) created?.let { uri ->
                try {
                    if (!DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                        Log.w(TAG, "Provider did not remove an incomplete screenshot")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove incomplete custom screenshot", e)
                }
            }
        }
    }

    private fun saveToDefaultFolder(bitmap: Bitmap, fileName: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Macrion")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            var created: Uri? = null
            var saved = false
            return try {
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Cannot create screenshot in MediaStore")
                created = uri
                writeJpeg(bitmap, context.contentResolver.openOutputStream(uri))
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                if (context.contentResolver.update(uri, values, null, null) <= 0) {
                    throw IOException("Cannot publish screenshot in MediaStore")
                }
                saved = true
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error writing screenshot via MediaStore", e)
                false
            } finally {
                if (!saved) created?.let { uri ->
                    try {
                        context.contentResolver.delete(uri, null, null)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to remove incomplete MediaStore screenshot", e)
                    }
                }
            }
        } else {
            val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val macrionDir = File(picturesDir, "Macrion")
            val file = File(macrionDir, fileName)
            var saved = false
            return try {
                if (!macrionDir.isDirectory && !macrionDir.mkdirs()) {
                    throw IOException("Cannot create screenshot directory")
                }
                writeJpeg(bitmap, FileOutputStream(file))
                saved = true
                try {
                    MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
                } catch (e: Exception) {
                    // The file is already saved; gallery indexing is best effort.
                    Log.w(TAG, "Could not request gallery indexing for saved screenshot", e)
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Error saving screenshot file on pre-Q device", e)
                false
            } finally {
                if (!saved) try {
                    if (file.exists() && !file.delete()) Log.w(TAG, "Could not remove incomplete screenshot file")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove incomplete screenshot file", e)
                }
            }
        }
    }

    private fun writeJpeg(bitmap: Bitmap, stream: OutputStream?) {
        (stream ?: throw IOException("Cannot open screenshot output stream")).use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) {
                throw IOException("Could not encode screenshot as JPEG")
            }
        }
    }
}

private const val TAG = "ScreenshotExecutor"
