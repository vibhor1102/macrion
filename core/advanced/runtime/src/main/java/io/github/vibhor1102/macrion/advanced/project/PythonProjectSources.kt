/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.project

/** Portable authored files; validation never parses or executes unfinished Python. */
object PythonProjectSources {
    const val ENTRY_POINT = "program.py"
    const val MAX_FILE_BYTES = 512 * 1024
    const val MAX_PROJECT_BYTES = 2 * 1024 * 1024
    const val MAX_FILES = 128
    private val pathPattern = Regex("(?:[A-Za-z_][A-Za-z0-9_]*/){0,7}[A-Za-z_][A-Za-z0-9_]*\\.py")

    fun validatePath(path: String) {
        require(path.length <= 240 && pathPattern.matches(path)) { "Use a relative Python module path: $path" }
        val root = path.substringBefore('/').removeSuffix(".py")
        require(root != "macrion" && !root.startsWith("macrion_") && root != "__pycache__") {
            "The module name $root belongs to Macrion's Python runtime"
        }
    }

    fun validatePaths(paths: Collection<String>) {
        require(paths.size in 1..MAX_FILES && ENTRY_POINT in paths) { "A Python project needs program.py and at most $MAX_FILES files" }
        paths.forEach(::validatePath)
        require(paths.map { it.lowercase(java.util.Locale.ROOT) }.distinct().size == paths.size) { "Duplicate Python file paths" }
        for (path in paths) {
            val module = path.removeSuffix(".py")
            require(paths.none { it.startsWith("$module/") }) { "A Python file and package share the name $module" }
        }
    }

    fun validate(files: Map<String, String>) {
        validatePaths(files.keys)
        var total = 0L
        for ((path, source) in files) {
            val size = source.toByteArray(Charsets.UTF_8).size
            require(size <= MAX_FILE_BYTES) { "Python file $path is too large" }
            total += size
        }
        require(total <= MAX_PROJECT_BYTES) { "The Python project is too large" }
    }
}
