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

import android.content.ContentResolver
import android.graphics.Point
import android.net.Uri
import android.util.Log

import io.github.vibhor1102.macrion.feature.backup.data.dumb.DumbBackupDataSource
import io.github.vibhor1102.macrion.feature.backup.data.smart.SmartBackupDataSource
import io.github.vibhor1102.macrion.feature.backup.data.base.UnsupportedBackupSchemaException
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.detectBackupEntryFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** [BackupEngine] internal implementation. */
internal class BackupEngine(private val appDataDir: File, private val contentResolver: ContentResolver) {

    /**
     * Creates a new backup file.
     *
     * @param zipFileUri the uri of the file to write the backup into. Must be retrieved using the DocumentProvider.
     * @param plan the scenarios and compatibility decisions approved before writing.
     * @param screenSize the size of this device screen.
     * @param progress the object notified about the backup progress.
     */
    suspend fun createBackup(
        zipFileUri: Uri,
        plan: BackupExportPlan,
        screenSize: Point,
        progress: BackupProgress,
    ) {
        Log.d(TAG, "Create backup: $zipFileUri for plan: $plan")
        val dumbBackupDataSource = DumbBackupDataSource(appDataDir)
        val smartBackupDataSource = SmartBackupDataSource(appDataDir)

        var currentProgress = 0
        val scenarioCount = plan.dumbScenarios.size + plan.smartScenarios.size
        progress.onProgressChanged(currentProgress, scenarioCount)

        // Create the zip file containing the scenarios and their events conditions.
        withContext(Dispatchers.IO) {
            try {
                val output = contentResolver.openOutputStream(zipFileUri, "wt")
                    ?: throw IOException("The backup provider did not open an output stream")
                ZipOutputStream(output).use { zipStream ->
                    if (plan.format == BackupArchiveFormat.MACRION_NATIVE) {
                        zipStream.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
                        zipStream.write(
                            """{"format":"macrion","containerVersion":1,"databaseVersion":${io.github.vibhor1102.macrion.core.database.DATABASE_VERSION}}"""
                                .toByteArray(),
                        )
                    }

                    plan.dumbScenarios.forEach { dumbScenario ->
                        Log.d(TAG, "Backup dumb scenario ${dumbScenario.scenario.id}")

                        dumbBackupDataSource.addScenarioToZipFile(
                            zipStream,
                            dumbScenario,
                            screenSize,
                            plan.format,
                        )

                        currentProgress++
                        progress.onProgressChanged(currentProgress, scenarioCount)
                    }

                    plan.smartScenarios.forEach { completeScenario ->
                        Log.d(TAG, "Backup smart scenario ${completeScenario.scenario.id}")

                        smartBackupDataSource.addScenarioToZipFile(
                            zipStream,
                            completeScenario,
                            screenSize,
                            plan.format,
                            plan.profile?.portableDatabaseVersion,
                        )

                        currentProgress++
                        progress.onProgressChanged(currentProgress, scenarioCount)
                    }
                }

                progress.onCompleted(
                    plan.dumbScenarios,
                    plan.smartScenarios,
                    0,
                    false,
                    plan.omittedComponentCount,
                )
            } catch (ioEx: IOException) {
                Log.e(TAG, "Error while creating backup archive.")
                progress.onError(BackupError.GENERIC)
            } catch (isEx: IllegalStateException) {
                Log.e(TAG, "Error while creating backup archive, target folder can't be written")
                progress.onError(BackupError.GENERIC)
            } catch (secEx: SecurityException) {
                Log.e(TAG, "Error while creating backup archive, permission is denied")
                progress.onError(BackupError.GENERIC)
            }
        }
    }

    /**
     * Loads a backup file.
     *
     * @param zipFileUri the uri of the file to load the backup from. Must be retrieved using the DocumentProvider.
     * @param screenSize the size of this device screen.
     * @param progress the object notified about the backup import progress.
     */
    suspend fun loadBackup(
        zipFileUri: Uri, screenSize: Point, progress: BackupProgress,
        prepared: BackupImportPlan? = null, allowPartial: Boolean = false,
    ) {
        require(prepared == null || (zipFileUri == Uri.fromFile(prepared.source) && (!prepared.requiresReview || allowPartial)))
        Log.i(TAG, "Load backup: $zipFileUri")

        withContext(Dispatchers.IO) {
            val importStagingDir = File(appDataDir, "backup-import-${UUID.randomUUID()}")
            if (!importStagingDir.mkdirs()) {
                progress.onError(BackupError.GENERIC)
                return@withContext
            }

            try {
                val importDumbDataSource = DumbBackupDataSource(importStagingDir)
                val importSmartDataSource = SmartBackupDataSource(importStagingDir)
                var currentProgress = 0
                progress.onProgressChanged(currentProgress, null)

                val archiveFormat = prepared?.format ?: contentResolver.openInputStream(zipFileUri).let { input ->
                    detectArchiveFormat(input ?: throw MalformedBackupArchiveException(), context = coroutineContext)
                }
                val input = contentResolver.openInputStream(zipFileUri)
                    ?: throw IOException("The backup provider did not open an input stream")
                ZipInputStream(input.checkingCancellation(coroutineContext)).use { zipStream ->
                    generateSequence { zipStream.nextEntry }
                        .forEach { zipEntry ->
                            coroutineContext.ensureActive()
                            if (zipEntry.isDirectory) return@forEach

                            val entryFormat = detectBackupEntryFormat(zipEntry.name)
                            if (zipEntry.name == MACRION_MANIFEST_FILE_NAME) return@forEach
                            if (entryFormat != archiveFormat) return@forEach

                            val scenarioEntry = zipEntry.name.endsWith(".json")
                            if (prepared != null && scenarioEntry && prepared.scenarios[zipEntry.name] == null) return@forEach
                            val normalized = prepared?.scenarios?.get(zipEntry.name)
                            Log.d(TAG, "Extracting file ${zipEntry.name}")
                            when {
                                importDumbDataSource.extractFromZip(zipStream, zipEntry.name, archiveFormat, normalized) -> {
                                    Log.d(TAG, "Dumb scenario file ${zipEntry.name} extracted.")

                                    currentProgress++
                                    progress.onProgressChanged(currentProgress, null)
                                }

                                importSmartDataSource.extractFromZip(zipStream, zipEntry.name, archiveFormat, normalized) -> {
                                    if (importSmartDataSource.isScenarioBackupFileZipEntry(zipEntry.name, archiveFormat)) {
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
                importSmartDataSource.commitValidAdditionalFiles(appDataDir)

                Log.i(TAG, "Backup loading completed: $zipFileUri")
                Log.i(TAG, "Inserting extracted scenarios into database")

                progress.onCompleted(
                    importDumbDataSource.validBackups,
                    importSmartDataSource.validBackups,
                    importDumbDataSource.failureCount + importSmartDataSource.failureCount,
                    importSmartDataSource.screenCompatWarning,
                    0,
                )
            } catch (unsupported: UnsupportedBackupSchemaException) {
                Log.w(TAG, "Backup uses an unsupported schema; nothing imported", unsupported)
                progress.onError(BackupError.UNSUPPORTED_SCHEMA)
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
                importStagingDir.deleteRecursively()
            }
        }
    }
}

/** Tag for logs. */
private const val TAG = "BackupEngine"
