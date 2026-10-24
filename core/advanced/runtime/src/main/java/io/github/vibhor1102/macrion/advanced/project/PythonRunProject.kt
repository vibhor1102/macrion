/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.project

import java.io.File
import java.util.UUID

/** One disposable source snapshot. Keep it until the worker and its managed routines have drained. */
class PythonRunProject private constructor(val directory: File) : AutoCloseable {
    override fun close() { check(!directory.exists() || directory.deleteRecursively()) { "Unable to remove the Python run snapshot" } }

    companion object {
        private const val DIRECTORY = "advanced-python-runs"

        /** Call on I/O; never point the worker at editable host revisions. */
        fun create(privateDirectory: File, files: Map<String, String>): PythonRunProject {
            val owned = files.toMap()
            PythonProjectSources.validate(owned)
            val root = File(privateDirectory, DIRECTORY).canonicalFile
            check(root.isDirectory || root.mkdirs()) { "Unable to create the Python run directory" }
            val directory = File(root, UUID.randomUUID().toString())
            check(directory.mkdir()) { "Unable to create a Python run snapshot" }
            try {
                for ((path, source) in owned) {
                    val file = File(directory, path)
                    check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs()) { "Unable to create a Python package" }
                    file.writeText(source, Charsets.UTF_8)
                }
                return PythonRunProject(directory)
            } catch (failure: Exception) {
                directory.deleteRecursively()
                throw failure
            }
        }

        /** IPC names only an app-private, freshly staged run, never arbitrary host/user paths. */
        fun resolve(privateDirectory: File, path: String): File {
            val directory = File(path)
            val root = File(privateDirectory, DIRECTORY).canonicalFile
            require(directory.isAbsolute && directory.parentFile?.canonicalFile == root &&
                runCatching { UUID.fromString(directory.name).toString() == directory.name }.getOrDefault(false) &&
                directory.canonicalFile == directory.absoluteFile && directory.isDirectory) { "Invalid Python run snapshot" }
            return directory
        }
    }
}
