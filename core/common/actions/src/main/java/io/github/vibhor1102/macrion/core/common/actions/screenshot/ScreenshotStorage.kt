/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

internal class ScreenshotStorage internal constructor(
    private val context: Context,
    /** Experimental default-off 64 KiB buffering around ContentResolver/file JPEG writes. */
    private val bufferedWriteEnabled: Boolean = false,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
    ) : this(context = context, bufferedWriteEnabled = false)

    private val resolver get() = context.contentResolver

    fun save(bitmap: Bitmap, folderUri: String?) {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val basename = "Screenshot_$timestamp"
        val filename = "$basename.jpg"

        if (!folderUri.isNullOrBlank()) {
            try {
                saveToCustomFolder(bitmap, folderUri.toUri(), filename)
                return
            } catch (error: Exception) {
                Log.w(TAG, "Could not save to the selected folder. Using Pictures/Macrion.", error)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(bitmap, filename)
        } else {
            saveLegacyFile(bitmap, basename)
        }
    }

    private fun saveToCustomFolder(bitmap: Bitmap, treeUri: Uri, filename: String) {
        val directory = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val document = DocumentsContract.createDocument(resolver, directory, JPEG_MIME_TYPE, filename)
            ?: throw IOException("The provider did not create a screenshot document")

        try {
            writeJpeg(bitmap, document)
        } catch (error: Exception) {
            removeFailedScreenshot { DocumentsContract.deleteDocument(resolver, document) }
            throw error
        }
    }

    private fun saveToMediaStore(bitmap: Bitmap, filename: String) {
        val pendingValues = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, JPEG_MIME_TYPE)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Macrion")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pendingValues)
            ?: throw IOException("MediaStore did not create a screenshot")

        try {
            writeJpeg(bitmap, uri)
            val publishedValues = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            if (resolver.update(uri, publishedValues, null, null) != 1) {
                throw IOException("MediaStore did not publish the screenshot")
            }
        } catch (error: Exception) {
            removeFailedScreenshot { resolver.delete(uri, null, null) == 1 }
            throw error
        }
    }

    private fun saveLegacyFile(bitmap: Bitmap, basename: String) {
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val directory = pictures.resolve("Macrion")
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Could not create $directory")

        var file = directory.resolve("$basename.jpg")
        var suffix = 1
        while (!file.createNewFile()) file = directory.resolve("${basename}_${suffix++}.jpg")

        try {
            file.outputStream().use { compressJpeg(bitmap, it) }
        } catch (error: Exception) {
            removeFailedScreenshot { file.delete() }
            throw error
        }

        try {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(JPEG_MIME_TYPE), null)
        } catch (error: RuntimeException) {
            Log.w(TAG, "The saved screenshot could not be indexed", error)
        }
    }

    private fun writeJpeg(bitmap: Bitmap, uri: Uri) {
        val output = resolver.openOutputStream(uri) ?: throw IOException("The provider did not open the screenshot")
        output.use { compressJpeg(bitmap, it) }
    }

    private fun compressJpeg(bitmap: Bitmap, output: OutputStream) {
        val target = if (bufferedWriteEnabled) BufferedOutputStream(output, JPEG_WRITE_BUFFER_BYTES) else output
        val encoded = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, target)
        if (!encoded) throw IOException("Could not encode screenshot")
        if (bufferedWriteEnabled) target.flush()
    }

    private inline fun removeFailedScreenshot(remove: () -> Boolean) {
        try {
            if (!remove()) Log.w(TAG, "The provider could not remove an incomplete screenshot")
        } catch (error: Exception) {
            Log.w(TAG, "Could not remove an incomplete screenshot", error)
        }
    }
}

private const val JPEG_MIME_TYPE = "image/jpeg"
private const val JPEG_WRITE_BUFFER_BYTES = 64 * 1024
private const val TAG = "ScreenshotStorage"
