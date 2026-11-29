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

import io.github.vibhor1102.macrion.feature.backup.data.ext.readAndCopyEntryFile
import io.github.vibhor1102.macrion.feature.backup.data.ext.writeEntryFile

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class BackupAdditionalFile(val sourcePath: String, val archivePath: String)

internal abstract class ScenarioBackupDataSource<Backup, BackupScenario>(private val appDataDir: File) {

    private val loadedBackups: MutableList<Backup> = mutableListOf()

    private val _validBackups: MutableList<BackupScenario> = mutableListOf()
    val validBackups: List<BackupScenario> = _validBackups

    var failureCount = 0
        private set


    protected abstract val serializer: ScenarioBackupSerializer<Backup>

    abstract fun isScenarioBackupFileZipEntry(fileName: String, format: BackupArchiveFormat): Boolean

    abstract fun isScenarioBackupAdditionalFileZipEntry(fileName: String, format: BackupArchiveFormat): Boolean

    protected abstract fun createBackupFromScenario(
        scenario: BackupScenario,
        screenSize: Point,
        format: BackupArchiveFormat,
        portableDatabaseVersion: Int?,
    ): Backup
    protected abstract fun verifyExtractedBackup(backup: Backup, screenSize: Point): BackupScenario?

    protected abstract fun getBackupFileName(scenario: BackupScenario, format: BackupArchiveFormat): String
    protected abstract fun getBackupZipFolderName(scenario: BackupScenario): String
    protected abstract fun getBackupAdditionalFilesPaths(
        scenario: BackupScenario,
        format: BackupArchiveFormat,
    ): Set<BackupAdditionalFile>

    fun addScenarioToZipFile(
        zipStream: ZipOutputStream,
        scenario: BackupScenario,
        screenSize: Point,
        format: BackupArchiveFormat,
        portableDatabaseVersion: Int? = null,
    ) {
        Log.d(TAG, "Backup scenario $scenario")
        val backup = createBackupFromScenario(scenario, screenSize, format, portableDatabaseVersion)
        val entryPrefix = "${getBackupZipFolderName(scenario)}/"
        val scenarioJsonName = getBackupFileName(scenario, format)

        zipStream.putNextEntry(ZipEntry(entryPrefix))
        zipStream.putNextEntry(ZipEntry("$entryPrefix$scenarioJsonName"))
        serializer.serialize(backup, zipStream)

        getBackupAdditionalFilesPaths(scenario, format).forEach { additionalFile ->
            Log.d(TAG, "Add backup additional file to archive ${additionalFile.archivePath}")
            zipStream.putNextEntry(ZipEntry("$entryPrefix${additionalFile.archivePath}"))
            zipStream.writeEntryFile(File(appDataDir, additionalFile.sourcePath))
        }
    }

    fun extractFromZip(
        zipStream: ZipInputStream,
        fileName: String,
        format: BackupArchiveFormat,
        normalizedScenario: File? = null,
    ): Boolean {
        if (isScenarioBackupFileZipEntry(fileName, format)) {
            val backup = if (normalizedScenario != null) normalizedScenario.inputStream().use {
                serializer.deserialize(it, BackupArchiveFormat.MACRION_NATIVE)
            } else serializer.deserialize(zipStream, format)

            if (backup == null) {
                Log.w(TAG, "Can't deserialize $fileName")
                failureCount++
                return false
            }

            loadedBackups.add(backup)

            return true
        }

        if (!isScenarioBackupAdditionalFileZipEntry(fileName, format)) {
            return false
        }

        return extractAdditionalFileFromZip(zipStream, fileName, format)
    }

    /**
     * Extract a backup additional file from a zip file.
     *
     * @param zipStream the input stream the get the file from.
     * @param fileName the additional file name.
     */
    private fun extractAdditionalFileFromZip(
        zipStream: ZipInputStream,
        fileName: String,
        format: BackupArchiveFormat,
    ): Boolean {
        val startIndex = fileName.lastIndexOf('/') + 1
        if (startIndex <= 0) {
            Log.w(TAG, "Invalid additional file path.")
            return false
        }

        val archiveName = fileName.substring(startIndex)
        val assetName = if (format == BackupArchiveFormat.MACRION_NATIVE) {
            archiveName.withoutMacrionSubExtension()
        } else {
            archiveName
        }
        val additionalFile = resolveContainedFile(appDataDir, assetName)

        if (additionalFile.exists()) {
            Log.d(TAG, "Additional file $fileName already exist, skip it.")
            return true
        }

        zipStream.readAndCopyEntryFile(additionalFile)
        return true
    }

    /**
     * Verifies if all smart scenario extracted are correctly formed.
     * This should be done after opening the whole zip file because conditions files are checked.
     */
    fun verifyExtractedScenarios(screenSize: Point) {
        loadedBackups.forEach { backup ->
            val scenario = verifyExtractedBackup(backup, screenSize)
            if (scenario != null) _validBackups.add(scenario)
            else failureCount++
        }
    }
}

private const val TAG = "ScenarioBackupEngine"
