/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.advanced.project

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectImportLimits
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectImportResult
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Explicit, non-executing ZIP archive importer for trusted local Advanced projects.
 *
 * Archive spooling, structural/size validation, and persistence run off the main thread. Existing
 * project files and runtime data directories remain untouched if import validation fails, URI
 * access is denied, or coroutine execution is canceled.
 */
@Singleton
class AdvancedProjectImporter @VisibleForTesting constructor(
    private val repository: AdvancedProjectRepository,
    private val tempDir: File,
    private val contentResolverProvider: (() -> ContentResolver?)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        repository: AdvancedProjectRepository,
        @Dispatcher(HiltCoroutineDispatchers.IO) ioDispatcher: CoroutineDispatcher,
    ) : this(
        repository = repository,
        tempDir = context.cacheDir,
        contentResolverProvider = { context.contentResolver },
        ioDispatcher = ioDispatcher,
    )

    suspend fun importZipFromUri(
        projectId: String,
        uri: Uri,
        name: String? = null,
        entryPoint: String? = null,
        replaceExistingFiles: Boolean = true,
        limits: AdvancedProjectImportLimits = AdvancedProjectImportLimits(),
    ): AdvancedProjectImportResult = withContext(ioDispatcher) {
        val cleanId = try {
            AdvancedProjectPaths.validateProjectId(projectId)
        } catch (invalid: IllegalArgumentException) {
            return@withContext AdvancedProjectImportResult.InvalidArchive(
                projectId,
                invalid.message ?: "Invalid project id",
            )
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "content" && scheme != "file") {
            return@withContext AdvancedProjectImportResult.InvalidArchive(
                cleanId,
                "Unsupported URI scheme '${uri.scheme ?: "none"}'",
            )
        }

        val resolver = contentResolverProvider?.invoke()
            ?: return@withContext AdvancedProjectImportResult.Failed(cleanId, "ContentResolver unavailable")

        val stream = try {
            resolver.openInputStream(uri)
        } catch (denied: SecurityException) {
            return@withContext AdvancedProjectImportResult.PermissionDenied(
                cleanId,
                denied.message ?: "URI read permission denied",
            )
        } catch (missing: FileNotFoundException) {
            return@withContext AdvancedProjectImportResult.Failed(
                cleanId,
                missing.message ?: "Archive URI could not be opened",
            )
        }

        if (stream == null) {
            return@withContext AdvancedProjectImportResult.Failed(cleanId, "Archive URI returned no data stream")
        }

        stream.use { input ->
            importZipStreamLocked(
                cleanId = cleanId,
                input = input,
                nameOverride = name,
                entryPointOverride = entryPoint,
                replaceExistingFiles = replaceExistingFiles,
                limits = limits,
            )
        }
    }

    suspend fun importZipStream(
        projectId: String,
        input: InputStream,
        name: String? = null,
        entryPoint: String? = null,
        replaceExistingFiles: Boolean = true,
        limits: AdvancedProjectImportLimits = AdvancedProjectImportLimits(),
    ): AdvancedProjectImportResult = withContext(ioDispatcher) {
        val cleanId = try {
            AdvancedProjectPaths.validateProjectId(projectId)
        } catch (invalid: IllegalArgumentException) {
            return@withContext AdvancedProjectImportResult.InvalidArchive(
                projectId,
                invalid.message ?: "Invalid project id",
            )
        }

        importZipStreamLocked(
            cleanId = cleanId,
            input = input,
            nameOverride = name,
            entryPointOverride = entryPoint,
            replaceExistingFiles = replaceExistingFiles,
            limits = limits,
        )
    }

    private suspend fun importZipStreamLocked(
        cleanId: String,
        input: InputStream,
        nameOverride: String?,
        entryPointOverride: String?,
        replaceExistingFiles: Boolean,
        limits: AdvancedProjectImportLimits,
    ): AdvancedProjectImportResult {
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            return AdvancedProjectImportResult.Failed(cleanId, "Could not prepare import scratch directory")
        }
        val spooledZip = try {
            File.createTempFile("adv-import-", ".zip", tempDir)
        } catch (io: IOException) {
            return AdvancedProjectImportResult.Failed(cleanId, io.message ?: "Could not create temp archive file")
        }

        return input.use { stream ->
            try {
                spoolBounded(stream, spooledZip, limits.maxArchiveBytes)
                val parsed = parseAndValidateZip(spooledZip, limits)
                val manifest = parsed.manifestJson?.let { parseManifest(it) }
                val resolvedName = nameOverride?.trim()?.takeIf { it.isNotEmpty() }
                    ?: manifest?.name
                    ?: cleanId
                val resolvedEntryPoint = entryPointOverride?.trim()?.takeIf { it.isNotEmpty() }
                    ?: manifest?.entryPoint
                    ?: DEFAULT_ENTRY_POINT

                coroutineContext.ensureActive()

                val project = repository.saveProject(
                    id = cleanId,
                    name = resolvedName,
                    entryPoint = resolvedEntryPoint,
                    files = parsed.files,
                    settingsJson = parsed.settingsJson,
                    replaceExistingFiles = replaceExistingFiles,
                )
                AdvancedProjectImportResult.Success(
                    project = project,
                    importedFileCount = parsed.files.size,
                    totalBytes = parsed.totalBytes,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (denied: SecurityException) {
                AdvancedProjectImportResult.PermissionDenied(cleanId, denied.message ?: "URI read permission denied")
            } catch (invalid: InvalidArchiveException) {
                AdvancedProjectImportResult.InvalidArchive(cleanId, invalid.message ?: "Invalid ZIP archive")
            } catch (invalid: IllegalArgumentException) {
                AdvancedProjectImportResult.InvalidArchive(cleanId, invalid.message ?: "Invalid project archive content")
            } catch (zipError: ZipException) {
                AdvancedProjectImportResult.InvalidArchive(cleanId, zipError.message ?: "Corrupt or truncated ZIP archive")
            } catch (eof: EOFException) {
                AdvancedProjectImportResult.InvalidArchive(cleanId, eof.message ?: "Truncated ZIP archive")
            } catch (io: IOException) {
                AdvancedProjectImportResult.Failed(cleanId, io.message ?: "I/O failure while reading archive")
            } finally {
                spooledZip.delete()
            }
        }
    }

    private suspend fun spoolBounded(
        input: InputStream,
        destination: File,
        maxArchiveBytes: Long,
    ) {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var written = 0L
        FileOutputStream(destination).use { out ->
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read == -1) break
                if (read == 0) continue
                written += read
                if (written > maxArchiveBytes) {
                    throw InvalidArchiveException(
                        "ZIP archive exceeds maximum compressed size ($maxArchiveBytes bytes)",
                    )
                }
                out.write(buffer, 0, read)
            }
        }
        if (written == 0L) {
            throw InvalidArchiveException("ZIP archive is empty")
        }
    }

    private suspend fun parseAndValidateZip(
        archiveFile: File,
        limits: AdvancedProjectImportLimits,
    ): ParsedZipArchive {
        val files = LinkedHashMap<String, ByteArray>()
        val directoryPaths = HashSet<String>()
        val filePaths = HashSet<String>()
        var manifestJson: String? = null
        var settingsJson: String? = null
        var entryCount = 0
        var totalBytes = 0L

        ZipFile(archiveFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                coroutineContext.ensureActive()
                val entry = entries.nextElement()
                entryCount++
                if (entryCount > limits.maxEntries) {
                    throw InvalidArchiveException("ZIP archive exceeds maximum entry count (${limits.maxEntries})")
                }

                val rawName = entry.name
                if (rawName.length > limits.maxPathLength) {
                    throw InvalidArchiveException("Archive path exceeds maximum length (${limits.maxPathLength})")
                }

                if (entry.isDirectory) {
                    val trimmedDir = rawName.removeSuffix("/")
                    if (trimmedDir.isNotEmpty()) {
                        val cleanDir = AdvancedProjectPaths.validateRelativePath(trimmedDir)
                        if (cleanDir in filePaths) {
                            throw InvalidArchiveException("Archive path conflicts as file and directory: '$cleanDir'")
                        }
                        directoryPaths += cleanDir
                    }
                    continue
                }

                val cleanPath = AdvancedProjectPaths.validateRelativePath(rawName)
                if (!filePaths.add(cleanPath)) {
                    throw InvalidArchiveException("Duplicate archive file path: '$cleanPath'")
                }
                if (cleanPath in directoryPaths) {
                    throw InvalidArchiveException("Archive path conflicts as file and directory: '$cleanPath'")
                }

                val entryLimit = when (cleanPath) {
                    MANIFEST_FILE_NAME, SETTINGS_FILE_NAME -> minOf(limits.maxEntryBytes, limits.maxManifestBytes)
                    else -> limits.maxEntryBytes
                }

                val bytes = zip.getInputStream(entry).use { entryStream ->
                    readBoundedEntryBytes(entryStream, cleanPath, entryLimit, totalBytes, limits.maxTotalBytes)
                }
                totalBytes += bytes.size

                when (cleanPath) {
                    MANIFEST_FILE_NAME -> manifestJson = bytes.toString(Charsets.UTF_8)
                    SETTINGS_FILE_NAME -> settingsJson = bytes.toString(Charsets.UTF_8)
                    else -> {
                        if (files.size >= limits.maxFiles) {
                            throw InvalidArchiveException("ZIP archive exceeds maximum project file count (${limits.maxFiles})")
                        }
                        files[cleanPath] = bytes
                    }
                }
            }
        }

        if (files.isEmpty()) {
            throw InvalidArchiveException("ZIP archive contains no project source or template files")
        }

        return ParsedZipArchive(
            files = files,
            manifestJson = manifestJson,
            settingsJson = settingsJson,
            totalBytes = totalBytes,
        )
    }

    private suspend fun readBoundedEntryBytes(
        stream: InputStream,
        entryPath: String,
        maxEntryBytes: Long,
        currentTotalBytes: Long,
        maxTotalBytes: Long,
    ): ByteArray {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val out = ByteArrayOutputStream()
        var entryBytes = 0L
        while (true) {
            coroutineContext.ensureActive()
            val read = stream.read(buffer)
            if (read == -1) break
            if (read == 0) continue
            entryBytes += read
            if (entryBytes > maxEntryBytes) {
                throw InvalidArchiveException("Entry '$entryPath' exceeds maximum size ($maxEntryBytes bytes)")
            }
            if (currentTotalBytes + entryBytes > maxTotalBytes) {
                throw InvalidArchiveException("ZIP unpacked contents exceed maximum size ($maxTotalBytes bytes)")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun parseManifest(rawJson: String): ArchiveManifest {
        val json = try {
            JSONObject(rawJson)
        } catch (error: JSONException) {
            throw InvalidArchiveException("Malformed $MANIFEST_FILE_NAME: ${error.message}")
        }
        return ArchiveManifest(
            name = optRequiredString(json, "name"),
            entryPoint = optRequiredString(json, "entryPoint"),
        )
    }

    private fun optRequiredString(json: JSONObject, key: String): String? {
        if (!json.has(key)) return null
        val value = if (!json.isNull(key)) json.opt(key) as? String else null
        val trimmed = value?.trim()
        if (trimmed.isNullOrEmpty()) {
            throw InvalidArchiveException("Manifest '$key' must be a non-blank string")
        }
        return trimmed
    }

    private data class ArchiveManifest(
        val name: String?,
        val entryPoint: String?,
    )

    private data class ParsedZipArchive(
        val files: Map<String, ByteArray>,
        val manifestJson: String?,
        val settingsJson: String?,
        val totalBytes: Long,
    )

    private class InvalidArchiveException(message: String) : Exception(message)

    private companion object {
        const val DEFAULT_ENTRY_POINT = "main.py"
        const val MANIFEST_FILE_NAME = "project.json"
        const val SETTINGS_FILE_NAME = "settings.json"
        const val IO_BUFFER_SIZE = 8192
    }
}
