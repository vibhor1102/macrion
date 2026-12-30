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
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class BackupAdditionalFile(val sourcePath: String, val archivePath: String)

internal abstract class ScenarioBackupDataSource<Backup, BackupScenario>(private val appDataDir: File) {

    private val loadedBackups = mutableListOf<Pair<String, Backup>>()

    private val _validBackups: MutableList<BackupScenario> = mutableListOf()
    val validBackups: List<BackupScenario> = _validBackups

    var failureCount = 0
        private set


    protected abstract val serializer: ScenarioBackupSerializer<Backup>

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
            val sourceFile = File(appDataDir, additionalFile.sourcePath)
            val entryName = "$entryPrefix${additionalFile.archivePath}"
            val entry = if (entryName.isAlreadyCompressedImage()) {
                createStoredZipEntry(entryName, sourceFile, context)
            } else {
                ZipEntry(entryName)
            }
            zipStream.putNextEntry(entry)
            sourceFile.inputStream().use { input ->
                input.copyTo(entryOutput)
            }
            zipStream.closeEntry()
        }
    }

    fun loadNormalizedScenario(file: File, archiveName: String): Boolean {
        val backup = java.io.BufferedInputStream(file.inputStream(), 64 * 1024).use {
            serializer.deserializeNormalized(it)
        }
        if (backup == null) {
            Log.w(TAG, "Can't deserialize $archiveName")
            failureCount++
            return false
        }

        loadedBackups.add(archiveName.substringBeforeLast('/') to backup)
        return true
    }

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

private val ALREADY_COMPRESSED_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

private fun String.isAlreadyCompressedImage(): Boolean {
    val extension = substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
    return extension in ALREADY_COMPRESSED_EXTENSIONS
}

private suspend fun createStoredZipEntry(
    entryName: String,
    sourceFile: File,
    context: kotlin.coroutines.CoroutineContext,
): ZipEntry {
    val crc = CRC32()
    val buffer = ByteArray(64 * 1024)
    var totalBytes = 0L
    sourceFile.inputStream().use { input ->
        while (true) {
            context.ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            crc.update(buffer, 0, read)
            totalBytes += read
        }
    }
    return ZipEntry(entryName).apply {
        method = ZipEntry.STORED
        size = totalBytes
        compressedSize = totalBytes
        this.crc = crc.value
    }
}
