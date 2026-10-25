/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScreenshotExecutorTests {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val mockDisplayRecorder = mock<DisplayRecorder>()
    private val mockSettingsRepository = mock<SettingsRepository>()
    private val snapshots = mutableListOf<Bitmap>()

    private lateinit var executor: ScreenshotExecutor
    private lateinit var provider: ScreenshotMediaProvider
    private lateinit var directory: File
    private lateinit var takePixels: () -> Bitmap?

    @Before
    fun setUp() = runTest {
        directory = File(context.cacheDir, "screenshot-test-${UUID.randomUUID()}").also { check(it.mkdirs()) }
        provider = ScreenshotMediaProvider(directory)
        provider.attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        takePixels = {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { snapshots.add(it) }
        }
        whenever(mockDisplayRecorder.takeScreenshotCopy()).thenAnswer { takePixels() }
        executor = ScreenshotExecutor(context, mockDisplayRecorder, mockSettingsRepository)
    }

    @After fun tearDown() {
        snapshots.filterNot { it.isRecycled }.forEach { it.recycle() }
        directory.deleteRecursively()
    }

    @Test
    fun captureScreenshot_underLimit_waitsForPublicationAndUsesUniqueNames() = runTest {
        whenever(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(3)

        repeat(3) { assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(null, null)) }
        assertEquals(3, provider.rows.size)
        assertTrue(provider.rows.values.all { !it.pending && it.file.isFile })
        assertTrue(provider.rows.values.all { it.relativePath == "Pictures/Macrion" })
        assertEquals(3, provider.rows.values.map { it.name }.distinct().size)
        assertTrue(snapshots.all { it.isRecycled })
        verify(mockDisplayRecorder, never()).takeScreenshot()
    }

    @Test
    fun captureScreenshot_exceedsLimit_returnsRateLimited() = runTest {
        whenever(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(2)

        repeat(2) { assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(null, null)) }
        assertEquals(ScreenshotCaptureResult.RATE_LIMITED, executor.captureScreenshot(null, null))
        assertEquals(2, provider.rows.size)
        verify(mockDisplayRecorder, times(2)).takeScreenshotCopy()
    }

    @Test
    fun captureScreenshot_afterReset_allowsNewCaptures() = runTest {
        whenever(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(2)

        repeat(2) { assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(null, null)) }
        assertEquals(ScreenshotCaptureResult.RATE_LIMITED, executor.captureScreenshot(null, null))

        executor.resetState()

        assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(null, null))
    }

    @Test
    fun captureScreenshot_limitZero_disablesLimit() = runTest {
        whenever(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(0)

        repeat(25) { assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(null, null)) }
    }

    @Test fun missingOrFailedPixelsNeverReportASavedFile() = runTest {
        takePixels = { null }
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        takePixels = { throw IllegalStateException("Capture ended") }
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        assertTrue(provider.rows.isEmpty())
    }

    @Test fun storageAndEncodingFailuresRemoveUnpublishedRows() = runTest {
        provider.failInsert = true
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        assertTrue(provider.rows.isEmpty())
        provider.failInsert = false
        provider.failOpen = true
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        assertTrue(provider.rows.isEmpty())
        provider.failOpen = false
        provider.failPublish = true
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        assertTrue(provider.rows.isEmpty())
        provider.failPublish = false
        val failedBitmap = mock<Bitmap>()
        whenever(failedBitmap.compress(eq(Bitmap.CompressFormat.JPEG), eq(90), any())).thenReturn(false)
        takePixels = { failedBitmap }
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        assertTrue(provider.rows.isEmpty())
        assertEquals(3, provider.deleted.size)
        assertTrue(snapshots.all { it.isRecycled })
        verify(failedBitmap).recycle()
    }

    @Test fun failedCleanupCannotTurnAnIoFailureIntoAnAppException() = runTest {
        provider.failOpen = true
        provider.failDelete = true
        assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
        assertTrue(snapshots.single().isRecycled)
    }

    @Test fun unavailableCustomDestinationUsesExistingDefaultFallback() = runTest {
        assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot("content://invalid/not-a-tree", "Display label"))
        assertEquals(1, provider.rows.size)
        assertEquals("Pictures/Macrion", provider.rows.values.single().relativePath)
    }

    @Test fun customFolderWritesThroughDocumentsProviderWithoutDefaultCopies() = runTest {
        val documents = registerDocumentsProvider()
        assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(documents.tree.toString(), "Reports"))
        assertEquals(1, documents.files.size)
        assertTrue(documents.files.values.single().isFile)
        assertTrue(provider.rows.isEmpty())
        assertTrue(snapshots.single().isRecycled)
    }

    @Test fun failedCustomWriteIsRemovedBeforeDefaultFallback() = runTest {
        val documents = registerDocumentsProvider()
        documents.failOpen = true
        assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(documents.tree.toString(), "Reports"))
        assertTrue(documents.files.isEmpty())
        assertEquals(1, documents.deleted.size)
        assertEquals(1, provider.rows.size)
        assertFalse(provider.rows.values.single().pending)
        assertTrue(snapshots.single().isRecycled)
    }

    private fun registerDocumentsProvider(): ScreenshotDocumentsProvider = ScreenshotDocumentsProvider(directory).also {
        it.attachInfo(context, ProviderInfo().apply {
            authority = ScreenshotDocumentsProvider.AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        })
        ShadowContentResolver.registerProviderInternal(ScreenshotDocumentsProvider.AUTHORITY, it)
    }

    @Test fun cancellationBeforePixelsDoesNotCreateAFile() = runTest {
        takePixels = { throw CancellationException("Stopped") }
        val failure = runCatching { executor.captureScreenshot(null, null) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(provider.rows.isEmpty())
    }

    @Test fun stopDrainsAnAlreadyStartedWriteBeforeReleasingItsBitmap() = runTest {
        provider.blockWrite = true
        val job = launch { executor.captureScreenshot(null, null) }
        try {
            withContext(Dispatchers.IO) { assertTrue(provider.writeStarted.await(5, TimeUnit.SECONDS)) }
            job.cancel()
            assertFalse(job.isCompleted)
            assertFalse(snapshots.single().isRecycled)
        } finally {
            provider.finishWrite.countDown()
            job.join()
        }
        assertTrue(provider.rows.values.single().let { !it.pending && it.file.isFile })
        assertTrue(snapshots.single().isRecycled)
    }

    @Test @Config(sdk = [Build.VERSION_CODES.P])
    fun legacyStorageUsesDistinctFilesAndRemovesEncodingFailures() = runTest {
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Macrion")
        val before = folder.listFiles().orEmpty().toSet()
        try {
            repeat(2) { assertEquals(ScreenshotCaptureResult.SAVED, executor.captureScreenshot(null, null)) }
            val saved = folder.listFiles().orEmpty().toSet() - before
            assertEquals(2, saved.size)
            val failedBitmap = mock<Bitmap>()
            whenever(failedBitmap.compress(eq(Bitmap.CompressFormat.JPEG), eq(90), any())).thenReturn(false)
            takePixels = { failedBitmap }
            assertEquals(ScreenshotCaptureResult.FAILED, executor.captureScreenshot(null, null))
            assertEquals(saved, folder.listFiles().orEmpty().toSet() - before)
            verify(failedBitmap).recycle()
        } finally {
            (folder.listFiles().orEmpty().toSet() - before).forEach { it.delete() }
        }
    }
}

/** Exercise ContentResolver's normal insert/open/publish/delete path without a device gallery. */
private class ScreenshotMediaProvider(private val directory: File) : ContentProvider() {
    data class Row(val file: File, val name: String, val relativePath: String, var pending: Boolean)
    val rows = linkedMapOf<Uri, Row>()
    val deleted = mutableListOf<Uri>()
    var failInsert = false
    var failOpen = false
    var failPublish = false
    var failDelete = false
    var blockWrite = false
    val writeStarted = CountDownLatch(1)
    val finishWrite = CountDownLatch(1)
    private var nextId = 0

    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (failInsert) return null
        val entry = Uri.withAppendedPath(uri, (++nextId).toString())
        val data = requireNotNull(values)
        rows[entry] = Row(File(directory, "$nextId.jpg"), data.getAsString(MediaStore.Images.Media.DISPLAY_NAME),
            data.getAsString(MediaStore.Images.Media.RELATIVE_PATH), data.getAsInteger(MediaStore.Images.Media.IS_PENDING) == 1)
        return entry
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (failOpen) throw FileNotFoundException("Output unavailable")
        if (blockWrite) {
            writeStarted.countDown()
            check(finishWrite.await(5, TimeUnit.SECONDS)) { "Test did not release screenshot write" }
        }
        val row = rows[uri] ?: throw FileNotFoundException("Missing screenshot row")
        return ParcelFileDescriptor.open(row.file,
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        if (failPublish) return 0
        val row = rows[uri] ?: return 0
        row.pending = values?.getAsInteger(MediaStore.Images.Media.IS_PENDING) != 0
        return 1
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        if (failDelete) throw SecurityException("Provider refused cleanup")
        val row = rows.remove(uri) ?: return 0
        row.file.delete()
        deleted.add(uri)
        return 1
    }
}

/** Uses the platform's real tree/document dispatch for custom-folder writes and cleanup. */
private class ScreenshotDocumentsProvider(private val directory: File) : DocumentsProvider() {
    val tree: Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root")
    val files = linkedMapOf<String, File>()
    val deleted = mutableListOf<String>()
    var failOpen = false
    private var nextId = 0
    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?) = MatrixCursor(arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE)).apply {
            addRow(arrayOf(documentId, documentId, if (documentId == "root") DocumentsContract.Document.MIME_TYPE_DIR else "image/jpeg"))
        }
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
    override fun isChildDocument(parentDocumentId: String, documentId: String) = parentDocumentId == "root" && documentId in files
    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        check(parentDocumentId == "root")
        val id = "image-${++nextId}"
        files[id] = File(directory, "custom-$id.jpg")
        return id
    }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (failOpen) throw FileNotFoundException("Custom destination unavailable")
        val file = files[documentId] ?: throw FileNotFoundException("Missing screenshot document")
        return ParcelFileDescriptor.open(file,
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
    }
    override fun deleteDocument(documentId: String) {
        files.remove(documentId)?.delete()
        deleted.add(documentId)
    }
    companion object { const val AUTHORITY = "io.github.vibhor1102.macrion.test.screenshots" }
}
