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

import android.content.Context
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProject
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectLoadResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectOverview
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunStatus
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunSummary
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * App-private file-backed storage for trusted local Python automation projects.
 *
 * Each project owns:
 * - `filesDir/advanced_projects/<id>/project.json` (descriptor)
 * - `filesDir/advanced_projects/<id>/settings.json` (optional settings JSON object)
 * - `filesDir/advanced_projects/<id>/project/` (Python modules, entry script, relative templates)
 * - `filesDir/advanced_projects/<id>/data/` (`macro.data_dir`)
 * - `noBackupFilesDir/advanced_logs/<id>/` (`macro.log_dir`)
 *
 * Storing or reading a project never imports, compiles, or executes Python code.
 */
@Singleton
class AdvancedProjectRepository @VisibleForTesting constructor(
    private val projectsRoot: File,
    private val logsRoot: File,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        projectsRoot = File(context.filesDir, PROJECTS_DIR_NAME),
        logsRoot = File(context.noBackupFilesDir, LOGS_DIR_NAME),
    )

    private val storageLock = Any()

    fun saveProject(
        id: String,
        name: String,
        entryPoint: String = DEFAULT_ENTRY_POINT,
        files: Map<String, ByteArray>,
        settingsJson: String? = null,
        replaceExistingFiles: Boolean = true,
    ): AdvancedProject {
        val cleanId = AdvancedProjectPaths.validateProjectId(id)
        val cleanName = name.trim().also { require(it.isNotEmpty()) { "Project name must not be blank" } }
        val cleanEntryPoint = validateEntryPointPath(entryPoint)
        val normalizedSettings = validateSettingsJsonObject(settingsJson)

        val stagedFiles = LinkedHashMap<String, ByteArray>(files.size)
        for ((path, content) in files) {
            val cleanPath = AdvancedProjectPaths.validateRelativePath(path)
            stagedFiles[cleanPath] = content
        }
        validateNoFileDirectoryConflicts(stagedFiles.keys)

        return synchronized(storageLock) {
            require(
                cleanEntryPoint in stagedFiles ||
                    (!replaceExistingFiles && isExistingFile(cleanId, cleanEntryPoint)),
            ) {
                "Entry point '$cleanEntryPoint' is missing from project files"
            }

            val baseDir = projectBaseDir(cleanId).apply { mkdirs() }
            val projectDir = File(baseDir, PROJECT_CONTENT_DIR)
            val dataDir = File(baseDir, DATA_DIR_NAME).apply { mkdirs() }
            val logDir = File(logsRoot, cleanId).apply { mkdirs() }

            val existing = readDescriptor(cleanId)
            val now = clockMs()
            val createdAtMs = existing?.optLong("createdAtMs", now)?.takeIf { it > 0L } ?: now
            val descriptor = JSONObject().apply {
                put("id", cleanId)
                put("name", cleanName)
                put("entryPoint", cleanEntryPoint)
                put("createdAtMs", createdAtMs)
                put("updatedAtMs", now)
            }
            val descriptorFile = File(baseDir, DESCRIPTOR_FILE_NAME)
            val settingsFile = File(baseDir, SETTINGS_FILE_NAME)

            if (replaceExistingFiles) {
                saveReplacingExistingFiles(
                    baseDir = baseDir,
                    projectDir = projectDir,
                    stagedFiles = stagedFiles,
                    settingsFile = settingsFile,
                    normalizedSettings = normalizedSettings,
                    descriptorFile = descriptorFile,
                    descriptorText = descriptor.toString(2),
                )
            } else {
                saveIncrementalFiles(
                    projectDir = projectDir,
                    stagedFiles = stagedFiles,
                    settingsFile = settingsFile,
                    normalizedSettings = normalizedSettings,
                    descriptorFile = descriptorFile,
                    descriptorText = descriptor.toString(2),
                )
            }

            AdvancedProject(
                id = cleanId,
                name = cleanName,
                entryPoint = cleanEntryPoint,
                projectDir = projectDir,
                dataDir = dataDir,
                logDir = logDir,
                settingsJson = normalizedSettings ?: readOptionalSettingsFile(settingsFile),
                createdAtMs = createdAtMs,
                updatedAtMs = now,
            )
        }
    }

    fun listProjects(): List<AdvancedProjectOverview> = synchronized(storageLock) {
        val dirs = projectsRoot.listFiles { file -> file.isDirectory } ?: return emptyList()
        dirs.mapNotNull { dir ->
            val id = runCatching { AdvancedProjectPaths.validateProjectId(dir.name) }.getOrNull() ?: return@mapNotNull null
            val descriptor = readDescriptor(id) ?: return@mapNotNull null
            val storedId = descriptor.optString("id")
            val name = descriptor.optString("name")
            val entryPoint = descriptor.optString("entryPoint")
            if (storedId != id || name.isBlank() || entryPoint.isBlank()) return@mapNotNull null
            AdvancedProjectOverview(
                id = id,
                name = name,
                entryPoint = entryPoint,
                updatedAtMs = descriptor.optLong("updatedAtMs", 0L),
            )
        }.sortedByDescending { it.updatedAtMs }
    }

    fun getProject(projectId: String): AdvancedProject? {
        val cleanId = runCatching { AdvancedProjectPaths.validateProjectId(projectId) }.getOrNull() ?: return null
        return synchronized(storageLock) {
            val baseDir = projectBaseDir(cleanId)
            val descriptor = readDescriptor(cleanId) ?: return null
            if (descriptor.optString("id") != cleanId) return null
            val name = descriptor.optString("name").takeIf { it.isNotBlank() } ?: return null
            val entryPoint = runCatching { validateEntryPointPath(descriptor.optString("entryPoint")) }.getOrNull()
                ?: return null
            val settingsFile = File(baseDir, SETTINGS_FILE_NAME)
            val settingsJson = runCatching { readOptionalSettingsFile(settingsFile) }.getOrNull()
            AdvancedProject(
                id = cleanId,
                name = name,
                entryPoint = entryPoint,
                projectDir = File(baseDir, PROJECT_CONTENT_DIR),
                dataDir = File(baseDir, DATA_DIR_NAME),
                logDir = File(logsRoot, cleanId),
                settingsJson = settingsJson,
                createdAtMs = descriptor.optLong("createdAtMs", 0L),
                updatedAtMs = descriptor.optLong("updatedAtMs", 0L),
            )
        }
    }

    fun loadForRun(projectId: String): AdvancedProjectLoadResult {
        val cleanId = try {
            AdvancedProjectPaths.validateProjectId(projectId)
        } catch (invalid: IllegalArgumentException) {
            return AdvancedProjectLoadResult.Invalid(projectId, invalid.message ?: "Invalid project id")
        }

        return synchronized(storageLock) {
            val baseDir = projectBaseDir(cleanId)
            val descriptorFile = File(baseDir, DESCRIPTOR_FILE_NAME)
            if (!descriptorFile.isFile) {
                return@synchronized AdvancedProjectLoadResult.NotFound(cleanId)
            }
            val descriptor = try {
                JSONObject(descriptorFile.readText(Charsets.UTF_8))
            } catch (error: Exception) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, "Malformed project descriptor: ${error.message}")
            }
            if (descriptor.optString("id") != cleanId) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, "Project id mismatch in descriptor")
            }
            val name = descriptor.optString("name").trim()
            if (name.isEmpty()) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, "Project name is missing")
            }
            val entryPoint = try {
                validateEntryPointPath(descriptor.optString("entryPoint"))
            } catch (error: IllegalArgumentException) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, error.message ?: "Invalid entry point")
            }

            val projectDir = File(baseDir, PROJECT_CONTENT_DIR)
            if (!projectDir.isDirectory) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, "Project directory is missing")
            }
            val entryFile = try {
                AdvancedProjectPaths.resolveProjectFile(projectDir, entryPoint, mustExist = true)
            } catch (error: IllegalArgumentException) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, error.message ?: "Invalid entry point")
            }
            val source = entryFile.readText(Charsets.UTF_8)
            if (source.isBlank()) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, "Entry point script '$entryPoint' is empty")
            }
            if (source.length > MAX_SOURCE_CHARS) {
                return@synchronized AdvancedProjectLoadResult.Invalid(
                    cleanId,
                    "Entry point script exceeds $MAX_SOURCE_CHARS characters",
                )
            }

            val settingsJson = try {
                readOptionalSettingsFile(File(baseDir, SETTINGS_FILE_NAME))
            } catch (error: IllegalArgumentException) {
                return@synchronized AdvancedProjectLoadResult.Invalid(cleanId, error.message ?: "Invalid settings JSON")
            }

            val dataDir = File(baseDir, DATA_DIR_NAME).apply { mkdirs() }
            val logDir = File(logsRoot, cleanId).apply { mkdirs() }
            val project = AdvancedProject(
                id = cleanId,
                name = name,
                entryPoint = entryPoint,
                projectDir = projectDir,
                dataDir = dataDir,
                logDir = logDir,
                settingsJson = settingsJson,
                createdAtMs = descriptor.optLong("createdAtMs", 0L),
                updatedAtMs = descriptor.optLong("updatedAtMs", 0L),
            )
            val script = AdvancedScript(
                id = project.id,
                name = project.name,
                source = source,
                settingsJson = project.settingsJson,
                dataDir = project.dataDir,
                logDir = project.logDir,
                projectDir = project.projectDir,
                entryPoint = project.entryPoint,
            )
            AdvancedProjectLoadResult.Success(
                project = project,
                script = script,
                templateProvider = ProjectTemplateProvider(project.projectDir),
            )
        }
    }

    fun deleteProject(projectId: String): Boolean {
        val cleanId = runCatching { AdvancedProjectPaths.validateProjectId(projectId) }.getOrNull() ?: return false
        return synchronized(storageLock) {
            val baseDeleted = projectBaseDir(cleanId).let { deleteIfPresentSafely(it) }
            val logsDeleted = File(logsRoot, cleanId).let { deleteIfPresentSafely(it) }
            baseDeleted || logsDeleted
        }
    }

    /**
     * Generates a non-colliding valid project ID from a user-visible name or filename so
     * importing a ZIP with the same name as an existing project never silently overwrites it.
     */
    fun nextAvailableProjectId(baseHint: String): String {
        val slug = sanitizeIdSlug(baseHint)
        return synchronized(storageLock) {
            if (isProjectIdFree(slug)) return@synchronized slug
            for (suffix in 2..999) {
                val candidate = "$slug-$suffix"
                if (isProjectIdFree(candidate)) return@synchronized candidate
            }
            val unique = "$slug-${UUID.randomUUID().toString().take(8)}"
            AdvancedProjectPaths.validateProjectId(unique)
        }
    }

    fun hasAcknowledgedTrust(): Boolean = synchronized(storageLock) {
        if (!projectsRoot.isDirectory) return@synchronized false
        val marker = File(projectsRoot, TRUST_ACK_FILE_NAME)
        val rootCanonical = runCatching { projectsRoot.canonicalFile }.getOrNull()
        marker.isFile && !isSymlinkEntry(marker, rootCanonical)
    }

    fun acknowledgeTrust() {
        synchronized(storageLock) {
            if (!projectsRoot.exists() && !projectsRoot.mkdirs() && !projectsRoot.isDirectory) {
                throw IOException("Could not create advanced projects directory '$projectsRoot'")
            }
            val rootCanonical = runCatching { projectsRoot.canonicalFile }.getOrNull()
            val marker = File(projectsRoot, TRUST_ACK_FILE_NAME)
            if (isSymlinkEntry(marker, rootCanonical)) {
                marker.delete()
            }
            writeTextAtomically(marker, "acknowledged\n")
        }
    }

    fun getLastRunSummary(
        projectId: String,
        maxLogChars: Int = DEFAULT_UI_LOG_CHARS,
    ): AdvancedProjectRunSummary? {
        val cleanId = runCatching { AdvancedProjectPaths.validateProjectId(projectId) }.getOrNull() ?: return null
        return synchronized(storageLock) {
            val logDir = File(logsRoot, cleanId)
            val logsRootCanonical = runCatching { logsRoot.canonicalFile }.getOrNull()
            if (!logDir.isDirectory || isSymlinkEntry(logDir, logsRootCanonical)) return@synchronized null
            val logDirCanonical = runCatching { logDir.canonicalFile }.getOrNull() ?: return@synchronized null

            val statusFile = File(logDir, AdvancedProjectRunLogWriter.STATUS_FILE_NAME)
            val logFile = File(logDir, AdvancedProjectRunLogWriter.LOG_FILE_NAME)
            val hasStatus = statusFile.isFile && !isSymlinkEntry(statusFile, logDirCanonical)
            val logText = readBoundedLogText(logFile, logDirCanonical, maxLogChars)
            if (!hasStatus) return@synchronized null

            parseRunSummary(statusFile, logText)
        }
    }

    private fun saveReplacingExistingFiles(
        baseDir: File,
        projectDir: File,
        stagedFiles: Map<String, ByteArray>,
        settingsFile: File,
        normalizedSettings: String?,
        descriptorFile: File,
        descriptorText: String,
    ) {
        val token = UUID.randomUUID().toString()
        val stagingProjectDir = File(baseDir, ".staging-project-$token")
        val backupProjectDir = File(baseDir, ".backup-project-$token")
        val hadSettings = settingsFile.exists()
        val previousSettingsBytes = if (hadSettings) settingsFile.readBytes() else null

        try {
            if (!stagingProjectDir.mkdirs()) {
                throw IOException("Could not create staging directory '$stagingProjectDir'")
            }
            writeStagedFilesInto(stagingProjectDir, stagedFiles)

            val hadProjectDir = projectDir.exists()
            if (hadProjectDir && !projectDir.renameTo(backupProjectDir)) {
                throw IOException("Could not move existing project directory to backup")
            }
            if (!stagingProjectDir.renameTo(projectDir)) {
                if (hadProjectDir) {
                    backupProjectDir.renameTo(projectDir)
                }
                throw IOException("Could not activate staged project directory")
            }

            try {
                if (normalizedSettings != null) {
                    writeTextAtomically(settingsFile, normalizedSettings)
                } else if (settingsFile.exists() && !settingsFile.delete()) {
                    throw IOException("Could not clear settings file")
                }
                writeTextAtomically(descriptorFile, descriptorText)
            } catch (error: Exception) {
                deleteIfPresentSafely(projectDir)
                if (hadProjectDir) {
                    backupProjectDir.renameTo(projectDir)
                }
                restoreSettingsFile(settingsFile, hadSettings, previousSettingsBytes)
                throw error
            }

            deleteIfPresentSafely(backupProjectDir)
        } finally {
            deleteIfPresentSafely(stagingProjectDir)
        }
    }

    private fun saveIncrementalFiles(
        projectDir: File,
        stagedFiles: Map<String, ByteArray>,
        settingsFile: File,
        normalizedSettings: String?,
        descriptorFile: File,
        descriptorText: String,
    ) {
        if (!projectDir.exists() && !projectDir.mkdirs()) {
            throw IOException("Could not create project directory '$projectDir'")
        }
        val resolvedTargets = stagedFiles.mapValues { (relPath, bytes) ->
            validateIncrementalTarget(projectDir, relPath) to bytes
        }.values.map { it.first to it.second }

        val backups = ArrayList<Pair<File, ByteArray?>>(resolvedTargets.size)
        val createdDirs = ArrayList<File>()
        val hadSettings = settingsFile.exists()
        val previousSettingsBytes = if (hadSettings) settingsFile.readBytes() else null
        try {
            for ((targetFile, bytes) in resolvedTargets) {
                recordMissingDirs(projectDir, targetFile.parentFile, createdDirs)
                targetFile.parentFile?.mkdirs()
                val oldBytes = if (targetFile.isFile) targetFile.readBytes() else null
                backups += targetFile to oldBytes
                writeBytesAtomically(targetFile, bytes)
            }
            if (normalizedSettings != null) {
                writeTextAtomically(settingsFile, normalizedSettings)
            }
            writeTextAtomically(descriptorFile, descriptorText)
        } catch (error: Exception) {
            for ((file, oldBytes) in backups.asReversed()) {
                if (oldBytes != null) {
                    runCatching { file.writeBytes(oldBytes) }
                } else {
                    file.delete()
                }
            }
            for (dir in createdDirs.asReversed()) {
                if (dir.isDirectory && dir.listFiles()?.isEmpty() == true) {
                    dir.delete()
                }
            }
            restoreSettingsFile(settingsFile, hadSettings, previousSettingsBytes)
            throw error
        }
    }

    private fun writeStagedFilesInto(projectDir: File, stagedFiles: Map<String, ByteArray>) {
        val resolvedTargets = stagedFiles.mapKeys { (relPath, _) ->
            AdvancedProjectPaths.resolveProjectFile(projectDir, relPath, mustExist = false)
        }
        for ((targetFile, bytes) in resolvedTargets) {
            val parent = targetFile.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw IOException("Could not create parent directory for '${targetFile.name}'")
            }
            if (targetFile.isDirectory) {
                throw IOException("Target path is already a directory: '${targetFile.name}'")
            }
            targetFile.writeBytes(bytes)
        }
    }

    private fun validateNoFileDirectoryConflicts(paths: Collection<String>) {
        val directoryPrefixes = HashSet<String>()
        for (path in paths) {
            var slashIndex = path.indexOf('/')
            while (slashIndex > 0) {
                directoryPrefixes += path.substring(0, slashIndex)
                slashIndex = path.indexOf('/', slashIndex + 1)
            }
        }
        for (path in paths) {
            require(path !in directoryPrefixes) {
                "Project path conflicts as both file and directory: '$path'"
            }
        }
    }

    private fun validateIncrementalTarget(projectDir: File, relPath: String): File {
        val target = AdvancedProjectPaths.resolveProjectFile(projectDir, relPath, mustExist = false)
        require(!target.isDirectory) { "Target path conflicts with existing directory: '$relPath'" }
        var parent = target.parentFile
        val canonicalRoot = projectDir.canonicalFile
        while (parent != null && parent != canonicalRoot) {
            require(!parent.exists() || parent.isDirectory) {
                "Parent path conflicts with existing file for '$relPath'"
            }
            parent = parent.parentFile
        }
        return target
    }

    private fun recordMissingDirs(projectDir: File, parentDir: File?, createdDirs: MutableList<File>) {
        val canonicalRoot = projectDir.canonicalFile
        val missing = ArrayList<File>()
        var cursor = parentDir
        while (cursor != null && cursor != canonicalRoot && !cursor.exists()) {
            missing += cursor
            cursor = cursor.parentFile
        }
        for (dir in missing.asReversed()) {
            if (dir !in createdDirs) createdDirs += dir
        }
    }

    private fun writeTextAtomically(targetFile: File, text: String) {
        writeBytesAtomically(targetFile, text.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomically(targetFile: File, bytes: ByteArray) {
        val parent = targetFile.parentFile ?: throw IOException("Missing parent directory for '$targetFile'")
        val tempFile = File(parent, ".${targetFile.name}.${UUID.randomUUID()}.tmp")
        try {
            tempFile.writeBytes(bytes)
            if (!tempFile.renameTo(targetFile)) {
                throw IOException("Could not replace '${targetFile.name}'")
            }
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun restoreSettingsFile(settingsFile: File, hadSettings: Boolean, previousBytes: ByteArray?) {
        runCatching {
            if (hadSettings && previousBytes != null) {
                settingsFile.writeBytes(previousBytes)
            } else if (!hadSettings && settingsFile.exists()) {
                settingsFile.delete()
            }
        }
    }

    private fun deleteIfPresentSafely(target: File): Boolean {
        val isSymlink = isSymlinkEntry(target, target.parentFile?.canonicalFile)
        if (!target.exists() && !isSymlink) return false
        return deleteTreeSafely(target, target.parentFile?.canonicalFile)
    }

    private fun deleteTreeSafely(target: File, parentCanonical: File?): Boolean {
        if (isSymlinkEntry(target, parentCanonical)) {
            return target.delete()
        }
        if (target.isDirectory) {
            val thisCanonical = target.canonicalFile
            val children = target.listFiles() ?: return false
            var allDeleted = true
            for (child in children) {
                if (!deleteTreeSafely(child, thisCanonical)) {
                    allDeleted = false
                }
            }
            return allDeleted && target.delete()
        }
        return target.delete()
    }

    private fun isSymlinkEntry(entry: File, parentCanonical: File?): Boolean {
        parentCanonical ?: return false
        val expectedCanonical = File(parentCanonical, entry.name)
        return runCatching { entry.canonicalFile != expectedCanonical }.getOrDefault(false)
    }

    private fun projectBaseDir(cleanId: String): File = File(projectsRoot, cleanId)

    private fun isExistingFile(cleanId: String, cleanRelative: String): Boolean {
        val projectDir = File(projectBaseDir(cleanId), PROJECT_CONTENT_DIR)
        if (!projectDir.isDirectory) return false
        return runCatching {
            AdvancedProjectPaths.resolveProjectFile(projectDir, cleanRelative, mustExist = true)
        }.isSuccess
    }

    private fun readDescriptor(cleanId: String): JSONObject? {
        val file = File(projectBaseDir(cleanId), DESCRIPTOR_FILE_NAME)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun readOptionalSettingsFile(file: File): String? {
        if (!file.isFile) return null
        return validateSettingsJsonObject(file.readText(Charsets.UTF_8))
    }

    private fun validateEntryPointPath(entryPoint: String): String {
        val clean = AdvancedProjectPaths.validateRelativePath(entryPoint)
        require(clean.endsWith(".py")) { "Project entry point must be a .py file: '$clean'" }
        return clean
    }

    private fun validateSettingsJsonObject(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        try {
            return JSONObject(trimmed).toString()
        } catch (error: JSONException) {
            throw IllegalArgumentException("Settings must be a JSON object: ${error.message}", error)
        }
    }

    private fun isProjectIdFree(candidate: String): Boolean {
        val clean = runCatching { AdvancedProjectPaths.validateProjectId(candidate) }.getOrNull() ?: return false
        return !projectBaseDir(clean).exists() && !File(logsRoot, clean).exists()
    }

    private fun sanitizeIdSlug(baseHint: String): String {
        val withoutExtension = baseHint.trim().replace(Regex("(?i)\\.zip$"), "")
        val replaced = withoutExtension
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .replace(Regex("\\.{2,}"), "-")
            .replace(Regex("-{2,}"), "-")
            .replace(Regex("^[^A-Za-z0-9]+"), "")
            .replace(Regex("[._-]+$"), "")
        val base = replaced.ifEmpty { DEFAULT_ID_SLUG }.take(MAX_ID_SLUG_LENGTH)
            .replace(Regex("[._-]+$"), "")
            .ifEmpty { DEFAULT_ID_SLUG }
        return AdvancedProjectPaths.validateProjectId(base)
    }

    private fun parseRunSummary(statusFile: File, logText: String?): AdvancedProjectRunSummary {
        val raw = runCatching { statusFile.readText(Charsets.UTF_8) }.getOrNull()
            ?: return AdvancedProjectRunSummary(status = AdvancedProjectRunStatus.UNKNOWN, logText = logText)
        return try {
            val json = JSONObject(raw)
            val status = when (json.optString("status")) {
                "completed" -> AdvancedProjectRunStatus.COMPLETED
                "stopped" -> AdvancedProjectRunStatus.STOPPED
                "failed" -> AdvancedProjectRunStatus.FAILED
                else -> AdvancedProjectRunStatus.UNKNOWN
            }
            val parsedLine = if (json.has("errorLine")) json.optInt("errorLine", -1).takeIf { it > 0 } else null
            AdvancedProjectRunSummary(
                status = status,
                runId = json.optString("runId").takeIf { it.isNotBlank() },
                durationMs = if (json.has("durationMs")) json.optLong("durationMs").takeIf { it >= 0L } else null,
                stopReason = json.optString("stopReason").takeIf { it.isNotBlank() },
                errorType = json.optString("errorType").takeIf { it.isNotBlank() },
                errorMessage = json.optString("errorMessage").takeIf { it.isNotBlank() },
                errorFile = json.optString("errorFile").takeIf { it.isNotBlank() },
                errorLine = parsedLine,
                errorSummary = json.optString("errorSummary").takeIf { it.isNotBlank() },
                logLineCount = json.optInt("logLineCount", 0).coerceAtLeast(0),
                logText = logText,
            )
        } catch (_: Exception) {
            AdvancedProjectRunSummary(status = AdvancedProjectRunStatus.UNKNOWN, logText = logText)
        }
    }

    private fun readBoundedLogText(logFile: File, logDirCanonical: File, maxLogChars: Int): String? {
        if (!logFile.isFile || isSymlinkEntry(logFile, logDirCanonical)) return null
        val text = runCatching { logFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (maxLogChars <= 0 || text.length <= maxLogChars) return text
        val suffix = "\n... [truncated]"
        return text.take((maxLogChars - suffix.length).coerceAtLeast(0)) + suffix
    }

    private companion object {
        const val PROJECTS_DIR_NAME = "advanced_projects"
        const val LOGS_DIR_NAME = "advanced_logs"
        const val PROJECT_CONTENT_DIR = "project"
        const val DATA_DIR_NAME = "data"
        const val DESCRIPTOR_FILE_NAME = "project.json"
        const val SETTINGS_FILE_NAME = "settings.json"
        const val TRUST_ACK_FILE_NAME = ".trust-acknowledged"
        const val DEFAULT_ENTRY_POINT = "main.py"
        const val DEFAULT_ID_SLUG = "project"
        const val MAX_ID_SLUG_LENGTH = 48
        const val DEFAULT_UI_LOG_CHARS = 32_768
        const val MAX_SOURCE_CHARS = 256_000
    }
}
