/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.advanced.project.PythonProjectSources
import java.io.File

/** Exact draft sources for analysis, separate from both the store and runnable snapshots. */
internal class PythonAnalysisWorkspace(private val directory: File) {
    private var previous: Map<String, String> = emptyMap()

    /** LSP FileChangeType: created=1, changed=2, deleted=3. No authored code executes here. */
    fun synchronize(files: Map<String, String>): Map<String, Int> {
        PythonProjectSources.validatePaths(files.keys)
        val changes = linkedMapOf<String, Int>()
        for (path in previous.keys - files.keys) {
            val file = File(directory, path)
            check(!file.exists() || file.delete()) { "Unable to remove an old Python analysis file" }
            var parent = file.parentFile
            while (parent != null && parent != directory && parent.listFiles()?.isEmpty() == true) {
                if (!parent.delete()) break
                parent = parent.parentFile
            }
            changes[path] = 3
        }
        for ((path, source) in files) {
            if (previous[path] == source) continue
            val file = File(directory, path)
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs()) { "Unable to create an analysis package" }
            file.writeText(source, Charsets.UTF_8)
            changes[path] = if (path in previous) 2 else 1
        }
        previous = files.toMap()
        return changes
    }
}
