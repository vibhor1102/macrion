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
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveEntry
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupEntryKind
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import io.github.vibhor1102.macrion.feature.backup.data.base.conditionImageName

import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipException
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
     * @param callbacks the import progress callbacks and the consumer of verified scenarios.
     */
    suspend fun restore(
        prepared: BackupImportPlan, screenSize: Point, callbacks: BackupRestoreCallbacks, allowPartial: Boolean = false,
    ) {
        require(!prepared.requiresReview || allowPartial)

        withContext(Dispatchers.IO) {
            val importStagingDir = File(prepared.directory, "restore-${UUID.randomUUID()}")
            if (!importStagingDir.mkdirs()) {
                callbacks.onError(BackupRestoreError.GENERIC)
                return@withContext
            }

            var createdImagePaths = emptyList<String>()
            try {
                val importDumbDataSource = DumbBackupDataSource(importStagingDir)
                val importSmartDataSource = SmartBackupDataSource(importStagingDir)
                var currentProgress = 0
                callbacks.onProgressChanged(currentProgress)

                val archiveFormat = prepared.format
                val input = BufferedInputStream(prepared.source.inputStream(), 64 * 1024)
                ZipInputStream(input.checkingCancellation(coroutineContext)).use { zipStream ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val zipEntry = zipStream.nextEntry ?: break
                        if (zipEntry.isDirectory) continue

                        val name = zipEntry.name
                        val entry = BackupArchiveEntry.recognize(name) ?: continue
                        if (entry.format != archiveFormat) continue
                        when (entry.kind) {
                            BackupEntryKind.MANIFEST -> Unit
                            BackupEntryKind.CONDITION_IMAGE -> {
                                if (name.conditionImageName(entry.format) in prepared.conditionImageNames) {
                                    importSmartDataSource.stageConditionImage(zipStream, name, entry.format, coroutineContext)
                                }
                            }
                            BackupEntryKind.SIMPLE_SCENARIO, BackupEntryKind.SMART_SCENARIO -> {
                                val normalized = prepared.scenarios[name] ?: continue
                                val source = if (entry.kind == BackupEntryKind.SIMPLE_SCENARIO) {
                                    importDumbDataSource
                                } else {
                                    importSmartDataSource
                                }
                                if (source.loadNormalizedScenario(normalized, name)) {
                                    callbacks.onProgressChanged(++currentProgress)
                                }
                            }
                        }
                    }
                }

                callbacks.onVerification()
                importDumbDataSource.verifyExtractedScenarios(screenSize)
                importSmartDataSource.verifyExtractedScenarios(screenSize)
                coroutineContext.ensureActive()
                conditionImageWrites.withLock {
                    val publication = importSmartDataSource.publishVerifiedImages(appDataDir, coroutineContext)
                    createdImagePaths = publication.createdImagePaths
                    coroutineContext.ensureActive()
                    Log.i(TAG, "Inserting extracted scenarios into database")
                    callbacks.onVerified(
                        VerifiedBackupScenarios(
                            simpleScenarios = importDumbDataSource.validBackups,
                            smartScenarios = publication.scenarios,
                            failureCount = importDumbDataSource.failureCount + importSmartDataSource.failureCount,
                            compatWarning = importSmartDataSource.screenCompatWarning,
                        ),
                    )
                }
            } catch (malformed: MalformedBackupArchiveException) {
                Log.e(TAG, "Backup archive is malformed or mixes formats", malformed)
                callbacks.onError(BackupRestoreError.MALFORMED_ARCHIVE)
            } catch (ioEx: IOException) {
                Log.e(TAG, "Error while loading backup archive", ioEx)
                callbacks.onError(
                    if (ioEx is ZipException || ioEx is EOFException) BackupRestoreError.MALFORMED_ARCHIVE
                    else BackupRestoreError.GENERIC,
                )
            } catch (secEx: SecurityException) {
                Log.e(TAG, "Error while loading backup archive, permission is denied", secEx)
                callbacks.onError(BackupRestoreError.GENERIC)
            } catch (iaEx: IllegalArgumentException) {
                Log.e(TAG, "Error while loading backup archive, file is invalid", iaEx)
                callbacks.onError(BackupRestoreError.GENERIC)
            } catch (npEx: NullPointerException) {
                Log.e(TAG, "Error while loading backup archive, file path is null", npEx)
                callbacks.onError(BackupRestoreError.GENERIC)
            } finally {
                // The repository checks Room under the same lock. Re-enter it only after import leaves it.
                try {
                    if (createdImagePaths.isNotEmpty()) withContext(NonCancellable) {
                        discardUnreferencedImages(createdImagePaths)
                    }
                } finally {
                    removeBackupStagingDirectory(importStagingDir)
                }
            }
        }
    }
}

/** Tag for logs. */
private const val TAG = "BackupArchiveRestorer"
