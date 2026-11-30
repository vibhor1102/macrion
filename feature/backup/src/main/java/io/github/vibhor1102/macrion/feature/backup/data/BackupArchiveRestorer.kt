/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.backup.data

import android.graphics.Point
import android.util.Log

import io.github.vibhor1102.macrion.feature.backup.data.dumb.DumbBackupDataSource
import io.github.vibhor1102.macrion.feature.backup.data.smart.SmartBackupDataSource
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.detectBackupEntryFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException

import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipInputStream

/** Restores a reviewed backup snapshot into app storage. */
internal class BackupArchiveRestorer(
    private val appDataDir: File,
    private val conditionImageWrites: ConditionImageWrites,
    private val discardUnreferencedImages: suspend (List<String>) -> Unit,
) {

    /**
     * Restores the archive snapshot and normalized scenarios produced by import analysis.
     *
     * @param prepared the snapshot selected for restore after any required review.
     * @param screenSize the size of this device screen.
     * @param progress the object notified about the backup import progress.
     */
    suspend fun restore(
        prepared: BackupImportPlan, screenSize: Point, progress: BackupProgress, allowPartial: Boolean = false,
    ) {
        require(!prepared.requiresReview || allowPartial)

        withContext(Dispatchers.IO) {
            val importStagingDir = File(prepared.directory, "restore-${UUID.randomUUID()}")
            if (!importStagingDir.mkdirs()) {
                progress.onError(BackupError.GENERIC)
                return@withContext
            }

            var createdImagePaths = emptyList<String>()
            try {
                val importDumbDataSource = DumbBackupDataSource(importStagingDir)
                val importSmartDataSource = SmartBackupDataSource(importStagingDir)
                var currentProgress = 0
                progress.onProgressChanged(currentProgress, null)

                val archiveFormat = prepared.format
                val input = prepared.source.inputStream()
                ZipInputStream(input.checkingCancellation(coroutineContext)).use { zipStream ->
                    generateSequence { zipStream.nextEntry }
                        .forEach { zipEntry ->
                            coroutineContext.ensureActive()
                            if (zipEntry.isDirectory) return@forEach

                            val entryFormat = detectBackupEntryFormat(zipEntry.name)
                            if (zipEntry.name == MACRION_MANIFEST_FILE_NAME) return@forEach
                            if (entryFormat != archiveFormat) return@forEach

                            val normalized = prepared.scenarios[zipEntry.name]
                            val scenarioEntry = zipEntry.name.endsWith(".json")
                            if (scenarioEntry && normalized == null) return@forEach
                            Log.d(TAG, "Extracting file ${zipEntry.name}")
                            when {
                                importDumbDataSource.extractFromZip(zipStream, zipEntry.name, archiveFormat, normalized) -> {
                                    Log.d(TAG, "Dumb scenario file ${zipEntry.name} extracted.")

                                    currentProgress++
                                    progress.onProgressChanged(currentProgress, null)
                                }

                                importSmartDataSource.extractFromZip(zipStream, zipEntry.name, archiveFormat, normalized) -> {
                                    if (scenarioEntry) {
                                        Log.d(TAG, "Smart scenario file ${zipEntry.name} extracted")

                                        currentProgress++
                                        progress.onProgressChanged(currentProgress, null)
                                    }
                                }

                                else -> Log.w(TAG, "Nothing found to handle zip entry ${zipEntry.name}")
                            }
                        }
                }

                progress.onVerification?.invoke()
                importDumbDataSource.verifyExtractedScenarios(screenSize)
                importSmartDataSource.verifyExtractedScenarios(screenSize)
                coroutineContext.ensureActive()
                conditionImageWrites.withLock {
                    val publication = importSmartDataSource.publishVerifiedImages(appDataDir, coroutineContext)
                    createdImagePaths = publication.createdImagePaths
                    coroutineContext.ensureActive()
                    Log.i(TAG, "Inserting extracted scenarios into database")
                    progress.onCompleted(
                        importDumbDataSource.validBackups,
                        publication.scenarios,
                        importDumbDataSource.failureCount + importSmartDataSource.failureCount,
                        importSmartDataSource.screenCompatWarning,
                        0,
                    )
                }
            } catch (malformed: MalformedBackupArchiveException) {
                Log.e(TAG, "Backup archive is malformed or mixes formats", malformed)
                progress.onError(BackupError.MALFORMED_ARCHIVE)
            } catch (ioEx: IOException) {
                Log.e(TAG, "Error while loading backup archive", ioEx)
                progress.onError(BackupError.GENERIC)
            } catch (secEx: SecurityException) {
                Log.e(TAG, "Error while loading backup archive, permission is denied", secEx)
                progress.onError(BackupError.GENERIC)
            } catch (iaEx: IllegalArgumentException) {
                Log.e(TAG, "Error while loading backup archive, file is invalid", iaEx)
                progress.onError(BackupError.GENERIC)
            } catch (npEx: NullPointerException) {
                Log.e(TAG, "Error while loading backup archive, file path is null", npEx)
                progress.onError(BackupError.GENERIC)
            } finally {
                // The repository checks Room under the same lock. Re-enter it only after import leaves it.
                try {
                    if (createdImagePaths.isNotEmpty()) withContext(NonCancellable) {
                        discardUnreferencedImages(createdImagePaths)
                    }
                } finally {
                    try {
                        if (!importStagingDir.deleteRecursively()) Log.w(TAG, "Could not remove backup staging files")
                    } catch (error: SecurityException) {
                        Log.w(TAG, "Could not remove backup staging files", error)
                    }
                }
            }
        }
    }
}

/** Tag for logs. */
private const val TAG = "BackupArchiveRestorer"
