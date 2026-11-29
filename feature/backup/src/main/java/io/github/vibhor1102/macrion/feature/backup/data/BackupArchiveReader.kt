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

import io.github.vibhor1102.macrion.core.base.extensions.getInt
import io.github.vibhor1102.macrion.core.base.extensions.getString
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_FORMAT_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import io.github.vibhor1102.macrion.feature.backup.data.base.detectBackupEntryFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.mergeDetectedFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.validateBackupSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.InputStream
import java.util.zip.ZipInputStream

internal fun detectArchiveFormat(inputStream: InputStream, validateSchemas: Boolean = true): BackupArchiveFormat {
    var archiveFormat: BackupArchiveFormat? = null
    var nativeManifestFound = false
    var scenarioEntryFound = false

    ZipInputStream(inputStream).use { zipStream ->
        generateSequence { zipStream.nextEntry }
            .forEach { zipEntry ->
                if (zipEntry.isDirectory) return@forEach

                val entryFormat = detectBackupEntryFormat(zipEntry.name)
                archiveFormat = mergeDetectedFormat(archiveFormat, entryFormat)
                if (entryFormat != null && zipEntry.name.endsWith(".json") &&
                    zipEntry.name != MACRION_MANIFEST_FILE_NAME) {
                    scenarioEntryFound = true
                    validateScenarioEntryFormat(zipStream, entryFormat, isDumb = zipEntry.name.startsWith("dumb-"), validateSchema = validateSchemas)
                }

                if (zipEntry.name == MACRION_MANIFEST_FILE_NAME) {
                    validateNativeManifest(zipStream, allowFuture = !validateSchemas)
                    nativeManifestFound = true
                }
            }
    }

    val detectedFormat = archiveFormat ?: throw MalformedBackupArchiveException()
    if (!scenarioEntryFound || (
            detectedFormat == BackupArchiveFormat.MACRION_NATIVE && !nativeManifestFound
        )) {
        throw MalformedBackupArchiveException()
    }
    return detectedFormat
}

private fun validateScenarioEntryFormat(
    zipStream: ZipInputStream,
    format: BackupArchiveFormat,
    isDumb: Boolean,
    validateSchema: Boolean,
) {
    val json = try {
        Json.parseToJsonElement(zipStream.readBytes().toString(Charsets.UTF_8)).jsonObject
    } catch (error: RuntimeException) {
        throw MalformedBackupArchiveException()
    }
    val declaredFormat = json.getString("format")
    if (
        (format == BackupArchiveFormat.MACRION_NATIVE && declaredFormat != MACRION_FORMAT_NAME) ||
        (format == BackupArchiveFormat.KLICKR_COMPATIBLE && declaredFormat == MACRION_FORMAT_NAME)
    ) {
        throw MalformedBackupArchiveException()
    }
    if (validateSchema) validateBackupSchema(json, format, isDumb)
}

private fun validateNativeManifest(zipStream: ZipInputStream, allowFuture: Boolean = false) {
    val manifest = try {
        Json.parseToJsonElement(zipStream.readBytes().toString(Charsets.UTF_8)).jsonObject
    } catch (error: RuntimeException) {
        throw MalformedBackupArchiveException()
    }

    if (
        manifest.getString("format") != MACRION_FORMAT_NAME ||
        (if (allowFuture) (manifest.getInt("containerVersion") ?: 0) < 1 else manifest.getInt("containerVersion") != 1) ||
        (manifest.getInt("databaseVersion") ?: -1) < 0
    ) {
        throw MalformedBackupArchiveException()
    }
}
