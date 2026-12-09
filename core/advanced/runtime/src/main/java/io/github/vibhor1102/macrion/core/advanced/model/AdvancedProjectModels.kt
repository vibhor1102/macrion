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
package io.github.vibhor1102.macrion.core.advanced.model

import java.io.File

/**
 * Saved app-private Python automation project descriptor with explicit entry point and
 * project-scoped settings, persistent data, and non-backed-up log storage.
 *
 * Projects are purely data/source files until explicitly launched by the user; loading or listing
 * a project never executes Python code.
 */
data class AdvancedProject(
    val id: String,
    val name: String,
    val entryPoint: String,
    val projectDir: File,
    val dataDir: File,
    val logDir: File,
    val settingsJson: String? = null,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

data class AdvancedProjectOverview(
    val id: String,
    val name: String,
    val entryPoint: String,
    val updatedAtMs: Long,
)

sealed interface AdvancedProjectLoadResult {
    data class Success(
        val project: AdvancedProject,
        val script: AdvancedScript,
        val templateProvider: AdvancedTemplateProvider,
    ) : AdvancedProjectLoadResult

    data class NotFound(val projectId: String) : AdvancedProjectLoadResult

    data class Invalid(val projectId: String, val message: String) : AdvancedProjectLoadResult
}

data class AdvancedProjectImportLimits(
    val maxArchiveBytes: Long = 5L * 1024L * 1024L,
    val maxFiles: Int = 64,
    val maxEntries: Int = 256,
    val maxEntryBytes: Long = 1024L * 1024L,
    val maxTotalBytes: Long = 4L * 1024L * 1024L,
    val maxManifestBytes: Long = 64L * 1024L,
    val maxPathLength: Int = 240,
)

sealed interface AdvancedProjectImportResult {
    data class Success(
        val project: AdvancedProject,
        val importedFileCount: Int,
        val totalBytes: Long,
    ) : AdvancedProjectImportResult

    data class InvalidArchive(val projectId: String, val message: String) : AdvancedProjectImportResult

    data class PermissionDenied(val projectId: String, val message: String) : AdvancedProjectImportResult

    data class Failed(val projectId: String, val message: String) : AdvancedProjectImportResult
}

enum class AdvancedProjectRunStatus {
    COMPLETED,
    STOPPED,
    FAILED,
    UNKNOWN,
}

data class AdvancedProjectRunSummary(
    val status: AdvancedProjectRunStatus,
    val runId: String? = null,
    val durationMs: Long? = null,
    val stopReason: String? = null,
    val errorType: String? = null,
    val errorMessage: String? = null,
    val errorFile: String? = null,
    val errorLine: Int? = null,
    val errorSummary: String? = null,
    val logLineCount: Int = 0,
    val logText: String? = null,
)
