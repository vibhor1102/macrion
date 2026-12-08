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

import java.io.File

/**
 * Project-identity and project-relative path validation helpers for app-private script storage.
 *
 * Note: this validates host-managed descriptors, entry points, and template keys against
 * traversal or malformed inputs; it is not an OS-level sandbox for trusted in-process Python code.
 */
internal object AdvancedProjectPaths {

    private val PROJECT_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    fun validateProjectId(projectId: String): String {
        val trimmed = projectId.trim()
        require(trimmed.isNotEmpty() && !trimmed.contains("..") && PROJECT_ID_REGEX.matches(trimmed)) {
            "Invalid project id: '$projectId'"
        }
        return trimmed
    }

    fun validateRelativePath(relativePath: String): String {
        val normalized = relativePath.trim()
        require(normalized.isNotEmpty()) { "Relative path must not be blank" }
        require(!normalized.contains('\u0000')) { "Relative path must not contain NUL bytes" }
        require(!normalized.contains('\\')) { "Relative path must use forward slashes" }
        require(!normalized.startsWith('/')) { "Absolute paths are not allowed: '$relativePath'" }
        require(!SCHEME_REGEX.containsMatchIn(normalized)) { "URI or drive paths are not allowed: '$relativePath'" }

        val segments = normalized.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." }) {
            "Path escapes or contains invalid segments: '$relativePath'"
        }
        return segments.joinToString("/")
    }

    fun resolveProjectFile(projectDir: File, relativePath: String, mustExist: Boolean = false): File {
        val cleanRelative = validateRelativePath(relativePath)
        val canonicalRoot = projectDir.canonicalFile
        val canonicalTarget = File(canonicalRoot, cleanRelative).canonicalFile
        val rootPath = canonicalRoot.path
        val rootPrefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        require(canonicalTarget != canonicalRoot && canonicalTarget.path.startsWith(rootPrefix)) {
            "Resolved path escapes project directory: '$relativePath'"
        }
        if (mustExist) {
            require(canonicalTarget.isFile) { "Project file does not exist: '$cleanRelative'" }
        }
        return canonicalTarget
    }
}
