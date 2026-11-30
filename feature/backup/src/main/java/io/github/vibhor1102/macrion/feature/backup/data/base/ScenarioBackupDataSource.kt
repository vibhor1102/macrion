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
package io.github.vibhor1102.macrion.feature.backup.data.base

import android.graphics.Point
import android.util.Log

import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class BackupAdditionalFile(val sourcePath: String, val archivePath: String)

internal abstract class ScenarioBackupDataSource<Backup, BackupScenario>(private val appDataDir: File) {

    private val loadedBackups = mutableListOf<Pair<String, Backup>>()

    private val _validBackups: MutableList<BackupScenario> = mutableListOf()
    val validBackups: List<BackupScenario> = _validBackups

    var failureCount = 0
        private set


    protected abstract val serializer: ScenarioBackupSerializer<Backup>

    abstract fun isScenarioBackupFileZipEntry(fileName: String, format: BackupArchiveFormat): Boolean

    protected abstract fun createBackupFromScenario(
        scenario: BackupScenario,
        screenSize: Point,
        format: BackupArchiveFormat,
        portableDatabaseVersion: Int?,
    ): Backup
    protected abstract fun verifyExtractedBackup(backup: Backup, screenSize: Point, archiveFolder: String): BackupScenario?

    protected abstract fun getBackupFileName(scenario: BackupScenario, format: BackupArchiveFormat): String
    protected abstract fun getBackupZipFolderName(scenario: BackupScenario): String
    protected abstract fun getBackupAdditionalFilesPaths(
        scenario: BackupScenario,
        format: BackupArchiveFormat,
    ): Set<BackupAdditionalFile>

    suspend fun addScenarioToZipFile(
        zipStream: ZipOutputStream,
        scenario: BackupScenario,
        screenSize: Point,
        format: BackupArchiveFormat,
        portableDatabaseVersion: Int? = null,
    ) {
        val context = currentCoroutineContext()
        context.ensureActive()
        val entryOutput = zipStream.checkingCancellation(context)
        val backup = createBackupFromScenario(scenario, screenSize, format, portableDatabaseVersion)
        val entryPrefix = "${getBackupZipFolderName(scenario)}/"
        val scenarioJsonName = getBackupFileName(scenario, format)

        zipStream.putNextEntry(ZipEntry(entryPrefix))
        zipStream.putNextEntry(ZipEntry("$entryPrefix$scenarioJsonName"))
        serializer.serialize(backup, entryOutput)

        getBackupAdditionalFilesPaths(scenario, format).forEach { additionalFile ->
            context.ensureActive()
            Log.d(TAG, "Add backup additional file to archive ${additionalFile.archivePath}")
            zipStream.putNextEntry(ZipEntry("$entryPrefix${additionalFile.archivePath}"))
            File(appDataDir, additionalFile.sourcePath).inputStream().use { input ->
                input.copyTo(entryOutput)
            }
        }
    }

    fun extractFromZip(
        zipStream: ZipInputStream,
        fileName: String,
        format: BackupArchiveFormat,
        normalizedScenario: File? = null,
    ): Boolean {
        if (isScenarioBackupFileZipEntry(fileName, format)) {
            val backup = checkNotNull(normalizedScenario).inputStream().use {
                serializer.deserialize(it, BackupArchiveFormat.MACRION_NATIVE)
            }

            if (backup == null) {
                Log.w(TAG, "Can't deserialize $fileName")
                failureCount++
                return false
            }

            loadedBackups.add(fileName.substringBeforeLast('/') to backup)

            return true
        }

        return extractAdditionalFileFromZip(zipStream, fileName, format)
    }

    /**
     * Extract a backup additional file from a zip file.
     *
     * @param zipStream the input stream the get the file from.
     * @param fileName the additional file name.
     */
    protected open fun extractAdditionalFileFromZip(
        zipStream: ZipInputStream,
        fileName: String,
        format: BackupArchiveFormat,
    ): Boolean = false

    /**
     * Verifies if all smart scenario extracted are correctly formed.
     * This should be done after opening the whole zip file because conditions files are checked.
     */
    fun verifyExtractedScenarios(screenSize: Point) {
        loadedBackups.forEach { (archiveFolder, backup) ->
            val scenario = verifyExtractedBackup(backup, screenSize, archiveFolder)
            if (scenario != null) _validBackups.add(scenario)
            else failureCount++
        }
    }
}

private const val TAG = "ScenarioBackupEngine"
