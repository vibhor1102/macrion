package io.github.vibhor1102.macrion.feature.backup.data

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbActionEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbActionType
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbActionWithSubActions
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class BackupDownloadsDestinationTests {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun unsupportedAndroidVersionReturnsUnsupportedWithoutTouchingContentResolver() = runTest {
        val resolver = mockk<ContentResolver>(relaxed = true)
        val destination = BackupDownloadsDestination(resolver, sdkInt = Build.VERSION_CODES.P)

        val result = destination.withPendingExport("Macrion-Backup.macrion.zip") {
            throw AssertionError("Writer must not run on unsupported Android versions")
        }

        assertFalse(destination.isSupported)
        assertEquals(DownloadsExportResult.Unsupported, result)
        verify(exactly = 0) { resolver.insert(any<Uri>(), any()) }
    }

    @Test
    fun successfulExportMarksPendingZeroAndReturnsActualDisplayName() = runTest {
        val insertedUri = Uri.parse("content://media/external/downloads/42")
        val insertedValues = slot<ContentValues>()
        val publishValues = slot<ContentValues>()
        val cursor = MatrixCursor(arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)).apply {
            addRow(arrayOf("Macrion-Backup.macrion (1).zip"))
        }
        val resolver = mockk<ContentResolver>()
        every { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, capture(insertedValues)) } returns insertedUri
        every { resolver.update(insertedUri, capture(publishValues), null, null) } returns 1
        every {
            resolver.query(insertedUri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
        } returns cursor

        val destination = BackupDownloadsDestination(resolver, sdkInt = Build.VERSION_CODES.Q)
        val result = destination.withPendingExport("Macrion-Backup.macrion.zip") { uri ->
            assertEquals(insertedUri, uri)
            true
        }

        assertEquals(1, insertedValues.captured.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals("Macrion-Backup.macrion.zip", insertedValues.captured.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("application/zip", insertedValues.captured.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(Environment.DIRECTORY_DOWNLOADS, insertedValues.captured.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(0, publishValues.captured.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(DownloadsExportResult.Saved("Macrion-Backup.macrion (1).zip"), result)
        verify(exactly = 0) { resolver.delete(any(), any(), any()) }
    }

    @Test
    fun failedWriteDeletesPendingDownload() = runTest {
        val insertedUri = Uri.parse("content://media/external/downloads/43")
        val resolver = mockk<ContentResolver>()
        every { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, any()) } returns insertedUri
        every { resolver.delete(insertedUri, null, null) } returns 1

        val result = BackupDownloadsDestination(resolver, sdkInt = Build.VERSION_CODES.Q)
            .withPendingExport("Macrion-Backup.macrion.zip") { false }

        assertEquals(DownloadsExportResult.Failed, result)
        verify(exactly = 0) { resolver.update(any(), any(), any(), any()) }
        verify(exactly = 1) { resolver.delete(insertedUri, null, null) }
    }

    @Test
    fun cancelledWriteDeletesPendingDownloadAndRethrowsCancellation() = runTest {
        val insertedUri = Uri.parse("content://media/external/downloads/44")
        val resolver = mockk<ContentResolver>()
        every { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, any()) } returns insertedUri
        every { resolver.delete(insertedUri, null, null) } returns 1

        var cancelled = false
        try {
            BackupDownloadsDestination(resolver, sdkInt = Build.VERSION_CODES.Q)
                .withPendingExport("Macrion-Backup.macrion.zip") { throw CancellationException("User closed dialog") }
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        verify(exactly = 0) { resolver.update(any(), any(), any(), any()) }
        verify(exactly = 1) { resolver.delete(insertedUri, null, null) }
    }

    @Test
    fun publishFailureDeletesPendingDownload() = runTest {
        val insertedUri = Uri.parse("content://media/external/downloads/45")
        val resolver = mockk<ContentResolver>()
        every { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, any()) } returns insertedUri
        every { resolver.update(insertedUri, any(), null, null) } returns 0
        every { resolver.delete(insertedUri, null, null) } returns 1

        val result = BackupDownloadsDestination(resolver, sdkInt = Build.VERSION_CODES.Q)
            .withPendingExport("Macrion-Backup.macrion.zip") { true }

        assertEquals(DownloadsExportResult.Failed, result)
        verify(exactly = 1) { resolver.delete(insertedUri, null, null) }
    }

    @Test
    fun insertReturningNullOrThrowingSecurityExceptionReturnsFailed() = runTest {
        val nullResolver = mockk<ContentResolver>()
        every { nullResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, any()) } returns null
        assertEquals(
            DownloadsExportResult.Failed,
            BackupDownloadsDestination(nullResolver, sdkInt = Build.VERSION_CODES.Q)
                .withPendingExport("Macrion-Backup.macrion.zip") { true },
        )

        val denyingResolver = mockk<ContentResolver>()
        every { denyingResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, any()) } throws SecurityException("Denied")
        assertEquals(
            DownloadsExportResult.Failed,
            BackupDownloadsDestination(denyingResolver, sdkInt = Build.VERSION_CODES.Q)
                .withPendingExport("Macrion-Backup.macrion.zip") { true },
        )
    }

    @Test
    fun downloadsExportZipRoundTripsThroughImportPreparer() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val targetFile = tempFolder.newFile("downloads-export.zip")
        val pendingUri = Uri.parse("content://$TEST_AUTHORITY/downloads/1")
        Robolectric.buildContentProvider(FakeDownloadsProvider::class.java).create(TEST_AUTHORITY)
        FakeDownloadsProvider.backingFile = targetFile
        FakeDownloadsProvider.pendingUri = pendingUri
        FakeDownloadsProvider.isPending = null
        FakeDownloadsProvider.deleted = false

        val resolver = context.contentResolver
        // Route MediaStore.Downloads.EXTERNAL_CONTENT_URI to FakeDownloadsProvider so the test
        // verifies real ZIP bytes written and read back without relying on ShadowMediaStore internals.
        val routedResolver = mockk<ContentResolver>()
        every { routedResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, any()) } answers {
            resolver.insert(pendingUri, secondArg())
        }
        every { routedResolver.update(pendingUri, any(), null, null) } answers {
            resolver.update(pendingUri, secondArg(), null, null)
        }
        every {
            routedResolver.query(pendingUri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
        } answers {
            resolver.query(pendingUri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
        }
        every { routedResolver.openOutputStream(pendingUri, any()) } answers {
            resolver.openOutputStream(pendingUri, secondArg())
        }
        every { routedResolver.delete(pendingUri, null, null) } answers {
            resolver.delete(pendingUri, null, null)
        }

        val scenario = DumbScenarioWithActions(
            scenario = DumbScenarioEntity(
                id = 1L,
                name = "Downloads Fallback Test",
                repeatCount = 1,
                isRepeatInfinite = false,
                maxDurationMin = 1,
                isDurationInfinite = true,
                randomize = false,
            ),
            dumbActions = listOf(
                DumbActionEntity(
                    id = 2L,
                    dumbScenarioId = 1L,
                    name = "Tap",
                    type = DumbActionType.CLICK,
                    repeatCount = 1,
                    isRepeatInfinite = false,
                    repeatDelay = 0L,
                    pressDuration = 50L,
                    x = 120,
                    y = 240,
                ),
            ),
            stats = null,
        ).let { s ->
            s.copy(dumbActionsWithSubActions = s.dumbActions.map { DumbActionWithSubActions(it, emptyList()) })
        }

        val routedWriter = BackupArchiveWriter(tempFolder.newFolder("app"), tempFolder.newFolder("cache-write"), routedResolver)
        val result = BackupDownloadsDestination(routedResolver, sdkInt = Build.VERSION_CODES.Q)
            .withPendingExport("Macrion-Backup.macrion.zip") { uri ->
                routedWriter.write(
                    uri,
                    BackupExportPlan(listOf(scenario), emptyList(), BackupArchiveFormat.MACRION_NATIVE),
                    Point(1080, 1920),
                ) { _, _ -> }
            }

        assertEquals(DownloadsExportResult.Saved("Macrion-Backup.macrion.zip"), result)
        assertEquals(0, FakeDownloadsProvider.isPending)
        assertFalse(FakeDownloadsProvider.deleted)
        assertTrue(targetFile.length() > 0L)

        // Verify the finalized ZIP can be opened, prepared, and restored by the real import pipeline.
        val preparer = BackupImportPreparer(tempFolder.newFolder("cache-read"), resolver)
        val restorer = BackupArchiveRestorer(
            appDataDir = tempFolder.newFolder("restore-app"),
            conditionImageWrites = ConditionImageWrites(),
            discardUnreferencedImages = {},
        )
        preparer.prepare(pendingUri).use { importPlan ->
            assertEquals(emptyList<ImportIssue>(), importPlan.issues)
            assertFalse(importPlan.requiresReview)
            assertEquals(1, importPlan.recoverableCount)
            assertEquals(0, importPlan.excludedCount)

            var restored: VerifiedBackupScenarios? = null
            restorer.restore(
                importPlan,
                Point(1080, 1920),
                callbacks = BackupRestoreCallbacks(
                    onError = { throw AssertionError("Unexpected restore error: $it") },
                    onProgressChanged = {},
                    onVerification = {},
                    onVerified = { restored = it },
                ),
                allowPartial = false,
            )
            val verified = checkNotNull(restored)
            assertEquals(0, verified.failureCount)
            assertEquals(1, verified.simpleScenarios.size)
            assertEquals("Downloads Fallback Test", verified.simpleScenarios.single().scenario.name)
            assertEquals(1, verified.simpleScenarios.single().dumbActions.size)
        }
    }

    private class FakeDownloadsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            isPending = values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING)
            displayName = values?.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            return pendingUri
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            isPending = values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING)
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleted = true
            backingFile.delete()
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)).apply {
            addRow(arrayOf(displayName))
        }

        override fun getType(uri: Uri): String = "application/zip"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val pfdMode = if (mode.contains('w')) {
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            } else {
                ParcelFileDescriptor.MODE_READ_ONLY
            }
            return ParcelFileDescriptor.open(backingFile, pfdMode)
        }

        companion object {
            lateinit var backingFile: File
            lateinit var pendingUri: Uri
            var isPending: Int? = null
            var displayName: String? = null
            var deleted: Boolean = false
        }
    }
}

private const val TEST_AUTHORITY = "io.github.vibhor1102.macrion.feature.backup.test.downloads"
