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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Validate one archive and deliver each recognized JSON entry to the caller as it is read. */
internal fun detectArchiveFormat(
    inputStream: InputStream,
    validateSchemas: Boolean = true,
    context: CoroutineContext = EmptyCoroutineContext,
    onEntry: (name: String, entryFormat: BackupArchiveFormat?, json: JsonObject?) -> Unit = { _, _, _ -> },
): BackupArchiveFormat {
    var archiveFormat: BackupArchiveFormat? = null
    var nativeManifestFound = false
    var scenarioEntryFound = false
    val seen = mutableSetOf<String>()

    ZipInputStream(inputStream.checkingCancellation(context)).use { zipStream ->
        generateSequence {
            context.ensureActive()
            zipStream.nextEntry
        }
            .forEach { zipEntry ->
                val name = zipEntry.name
                if (!seen.add(name)) throw MalformedBackupArchiveException()
                if (zipEntry.isDirectory) return@forEach

                val entryFormat = detectBackupEntryFormat(name)
                archiveFormat = mergeDetectedFormat(archiveFormat, entryFormat)
                val json = if (entryFormat != null && name.endsWith(".json")) {
                    zipStream.checkingCancellation(context).readBackupJson()
                } else null

                if (json != null && entryFormat != null) {
                    if (name == MACRION_MANIFEST_FILE_NAME) {
                        validateNativeManifest(json, allowFuture = !validateSchemas)
                        nativeManifestFound = true
                    } else {
                        validateScenarioEntryFormat(json, entryFormat, isDumb = name.startsWith("dumb-"), validateSchema = validateSchemas)
                        scenarioEntryFound = true
                    }
                }
                context.ensureActive()
                onEntry(name, entryFormat, json)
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
    json: JsonObject,
    format: BackupArchiveFormat,
    isDumb: Boolean,
    validateSchema: Boolean,
) {
    val declaredFormat = json.getString("format")
    if (
        (format == BackupArchiveFormat.MACRION_NATIVE && declaredFormat != MACRION_FORMAT_NAME) ||
        (format == BackupArchiveFormat.KLICKR_COMPATIBLE && declaredFormat == MACRION_FORMAT_NAME)
    ) {
        throw MalformedBackupArchiveException()
    }
    if (validateSchema) validateBackupSchema(json, format, isDumb)
}

private fun validateNativeManifest(manifest: JsonObject, allowFuture: Boolean) {
    if (
        manifest.getString("format") != MACRION_FORMAT_NAME ||
        (if (allowFuture) (manifest.getInt("containerVersion") ?: 0) < 1 else manifest.getInt("containerVersion") != 1) ||
        (manifest.getInt("databaseVersion") ?: -1) < 0
    ) {
        throw MalformedBackupArchiveException()
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun InputStream.readBackupJson(): JsonObject = try {
    Json.decodeFromStream<JsonObject>(this)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: RuntimeException) {
    throw MalformedBackupArchiveException()
}

/** Stop copying or decompressing at the next read after a backup operation is cancelled. */
internal fun InputStream.checkingCancellation(context: CoroutineContext): InputStream =
    object : FilterInputStream(this) {
        override fun read(): Int {
            context.ensureActive()
            return super.read()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            context.ensureActive()
            return super.read(buffer, offset, length)
        }
    }
