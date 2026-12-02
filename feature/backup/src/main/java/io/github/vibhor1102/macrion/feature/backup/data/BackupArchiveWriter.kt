/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.data

import android.content.ContentResolver
import android.graphics.Point
import android.net.Uri
import android.util.Log
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.dumb.DumbBackupDataSource
import io.github.vibhor1102.macrion.feature.backup.data.smart.SmartBackupDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds a complete ZIP in app cache before opening the document selected for export. */
internal class BackupArchiveWriter(
    private val appDataDir: File,
    private val cacheDir: File,
    private val contentResolver: ContentResolver,
) {
    suspend fun write(
        zipFileUri: Uri,
        plan: BackupExportPlan,
        screenSize: Point,
        progress: BackupProgress,
    ) = withContext(Dispatchers.IO) {
        var stagedArchive: File? = null
        try {
            val archive = File.createTempFile(BACKUP_EXPORT_PREFIX, ".zip", cacheDir)
            stagedArchive = archive
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                writeEntries(zip, plan, screenSize, progress)
            }

            coroutineContext.ensureActive()
            // Once the provider opens the document for writing, cancellation cannot roll it back.
            // Finish publishing the staged archive even if the dialog closes during the copy.
            withContext(NonCancellable) {
                archive.inputStream().use { input ->
                    val output = contentResolver.openOutputStream(zipFileUri, "wt")
                        ?: throw IOException("The backup provider did not open an output stream")
                    output.use { input.copyTo(it) }
                }
            }
            coroutineContext.ensureActive()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            Log.e(TAG, "Could not write the backup archive", error)
            progress.onError(BackupError.GENERIC)
            return@withContext
        } catch (error: IllegalStateException) {
            Log.e(TAG, "Could not create the backup archive", error)
            progress.onError(BackupError.GENERIC)
            return@withContext
        } catch (error: SecurityException) {
            Log.e(TAG, "Access denied while writing the backup archive", error)
            progress.onError(BackupError.GENERIC)
            return@withContext
        } finally {
            try {
                if (stagedArchive != null && !stagedArchive.delete()) {
                    Log.w(TAG, "Could not remove the staged backup archive")
                }
            } catch (error: SecurityException) {
                Log.w(TAG, "Could not remove the staged backup archive", error)
            }
        }

        progress.onCompleted(plan.dumbScenarios, plan.smartScenarios, 0, false, plan.omittedComponentCount)
    }

    private suspend fun writeEntries(
        zip: ZipOutputStream,
        plan: BackupExportPlan,
        screenSize: Point,
        progress: BackupProgress,
    ) {
        val dumbBackupDataSource = DumbBackupDataSource(appDataDir)
        val smartBackupDataSource = SmartBackupDataSource(appDataDir)
        val scenarioCount = plan.dumbScenarios.size + plan.smartScenarios.size
        var written = 0
        Log.d(TAG, "Exporting $scenarioCount scenarios as ${plan.format}")
        progress.onProgressChanged(written, scenarioCount)

        if (plan.format == BackupArchiveFormat.MACRION_NATIVE) {
            zip.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
            zip.write("""{"format":"macrion","containerVersion":1,"databaseVersion":$DATABASE_VERSION}""".toByteArray())
        }

        for (scenario in plan.dumbScenarios) {
            dumbBackupDataSource.addScenarioToZipFile(zip, scenario, screenSize, plan.format)
            progress.onProgressChanged(++written, scenarioCount)
        }

        for (scenario in plan.smartScenarios) {
            smartBackupDataSource.addScenarioToZipFile(
                zip, scenario, screenSize, plan.format, plan.profile?.portableDatabaseVersion,
            )
            progress.onProgressChanged(++written, scenarioCount)
        }
    }
}

private const val TAG = "BackupArchiveWriter"
