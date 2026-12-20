/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.data

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal sealed interface DownloadsExportResult {
    data class Saved(val displayName: String) : DownloadsExportResult
    data object Unsupported : DownloadsExportResult
    data object Failed : DownloadsExportResult
}

/**
 * Manages a pending ZIP export inside the platform Downloads collection on Android 10+.
 * Uses scoped MediaStore writes so no broad storage permission is required.
 */
internal class BackupDownloadsDestination(
    private val contentResolver: ContentResolver,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    val isSupported: Boolean
        get() = sdkInt >= Build.VERSION_CODES.Q

    suspend fun withPendingExport(
        fileName: String,
        write: suspend (Uri) -> Boolean,
    ): DownloadsExportResult = withContext(Dispatchers.IO) {
        if (!isSupported) return@withContext DownloadsExportResult.Unsupported

        val uri = insertPendingDownload(fileName) ?: return@withContext DownloadsExportResult.Failed
        var published = false
        try {
            val written = write(uri)
            if (!written) {
                return@withContext DownloadsExportResult.Failed
            }
            val savedName = withContext(NonCancellable) {
                publishPendingDownload(uri, fileName)
            } ?: return@withContext DownloadsExportResult.Failed
            published = true
            DownloadsExportResult.Saved(savedName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Failed while exporting backup to Downloads", error)
            DownloadsExportResult.Failed
        } finally {
            if (!published) {
                withContext(NonCancellable) {
                    deletePendingDownload(uri)
                }
            }
        }
    }

    private fun insertPendingDownload(fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_TYPE_ZIP)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return try {
            contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        } catch (error: SecurityException) {
            Log.e(TAG, "Access denied creating backup in Downloads", error)
            null
        } catch (error: IllegalArgumentException) {
            Log.e(TAG, "Downloads collection rejected backup entry", error)
            null
        } catch (error: IllegalStateException) {
            Log.e(TAG, "Downloads collection unavailable for backup", error)
            null
        }
    }

    private fun publishPendingDownload(uri: Uri, fallbackFileName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        return try {
            val updated = contentResolver.update(uri, values, null, null)
            if (updated <= 0) {
                Log.e(TAG, "Could not finalize pending backup in Downloads")
                null
            } else {
                queryDisplayName(uri) ?: fallbackFileName
            }
        } catch (error: SecurityException) {
            Log.e(TAG, "Access denied finalizing backup in Downloads", error)
            null
        } catch (error: IllegalArgumentException) {
            Log.e(TAG, "Could not finalize pending backup URI", error)
            null
        } catch (error: IllegalStateException) {
            Log.e(TAG, "Downloads collection unavailable while finalizing backup", error)
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
            }
    } catch (error: SecurityException) {
        Log.w(TAG, "Could not read finalized backup filename from Downloads", error)
        null
    } catch (error: IllegalArgumentException) {
        Log.w(TAG, "Could not query finalized backup filename", error)
        null
    }

    private fun deletePendingDownload(uri: Uri) {
        try {
            contentResolver.delete(uri, null, null)
        } catch (error: SecurityException) {
            Log.w(TAG, "Could not remove incomplete backup from Downloads", error)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Could not remove incomplete backup URI", error)
        } catch (error: IllegalStateException) {
            Log.w(TAG, "Downloads collection unavailable while removing incomplete backup", error)
        }
    }
}

private const val MIME_TYPE_ZIP = "application/zip"
private const val TAG = "BackupDownloadsDest"
