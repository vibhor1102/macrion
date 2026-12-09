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

import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedRunError
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Persists a concise, bounded last-run status and human-readable diagnostic log into the
 * project's app-private `logDir` so authors can diagnose script errors or check Stop outcomes
 * without logcat or host-path leaks.
 */
internal object AdvancedProjectRunLogWriter {

    const val STATUS_FILE_NAME = "last-run-status.json"
    const val LOG_FILE_NAME = "last-run.log"
    private const val MAX_LOG_CHARS = 64 * 1024

    fun write(script: AdvancedScript, terminalState: AdvancedExecutionState) {
        val logDir = script.logDir ?: return
        if (Files.isSymbolicLink(logDir.toPath())) return
        if (!logDir.exists() && !logDir.mkdirs() && !logDir.isDirectory) return
        if (!logDir.isDirectory) return

        val statusJson = buildStatusJson(script, terminalState)
        val humanLog = buildHumanLog(script, terminalState)

        writeAtomically(File(logDir, STATUS_FILE_NAME), statusJson.toString(2) + "\n")
        writeAtomically(File(logDir, LOG_FILE_NAME), truncateLog(humanLog))
    }

    private fun buildStatusJson(script: AdvancedScript, terminalState: AdvancedExecutionState): JSONObject =
        JSONObject().apply {
            val entryPoint = script.entryPoint ?: "${script.name}.py"
            put("scriptId", script.id)
            put("scriptName", script.name)
            put("entryPoint", entryPoint)
            when (terminalState) {
                is AdvancedExecutionState.Completed -> {
                    put("runId", terminalState.runId)
                    put("status", "completed")
                    put("durationMs", terminalState.durationMs)
                    put("logLineCount", terminalState.logs.size)
                }
                is AdvancedExecutionState.Stopped -> {
                    put("runId", terminalState.runId)
                    put("status", "stopped")
                    put("stopReason", terminalState.reason.wireName)
                    put("durationMs", terminalState.durationMs)
                    put("logLineCount", terminalState.logs.size)
                }
                is AdvancedExecutionState.Failed -> {
                    put("runId", terminalState.runId)
                    put("status", "failed")
                    put("durationMs", terminalState.durationMs)
                    put("logLineCount", terminalState.logs.size)
                    val err = terminalState.error
                    if (err is AdvancedRunError.PythonRuntimeError) {
                        put("errorType", err.errorType)
                        put("errorMessage", err.message)
                        if (err.file != null) put("errorFile", err.file)
                        if (err.line != null) put("errorLine", err.line)
                        val loc = formatLocation(err.file, err.line)
                        val summary = if (loc != null) "${err.errorType} in $loc: ${err.message}" else "${err.errorType}: ${err.message}"
                        put("errorSummary", summary)
                    } else {
                        put("errorType", err.javaClass.simpleName)
                        put("errorMessage", err.message)
                        put("errorSummary", "${err.javaClass.simpleName}: ${err.message}")
                    }
                }
                else -> {
                    put("status", "unknown")
                }
            }
        }

    private fun buildHumanLog(script: AdvancedScript, terminalState: AdvancedExecutionState): String = buildString {
        val entryPoint = script.entryPoint ?: "${script.name}.py"
        when (terminalState) {
            is AdvancedExecutionState.Completed -> {
                appendLine("run_id: ${terminalState.runId}")
                appendLine("script: ${script.name}")
                appendLine("entry_point: $entryPoint")
                appendLine("status: completed")
                appendLine("duration_ms: ${terminalState.durationMs}")
                appendScriptLogs(terminalState.logs)
            }
            is AdvancedExecutionState.Stopped -> {
                appendLine("run_id: ${terminalState.runId}")
                appendLine("script: ${script.name}")
                appendLine("entry_point: $entryPoint")
                appendLine("status: stopped")
                appendLine("stop_reason: ${terminalState.reason.wireName}")
                appendLine("duration_ms: ${terminalState.durationMs}")
                appendLine("note: stopped by request or host lifecycle guard (not a script error)")
                appendScriptLogs(terminalState.logs)
            }
            is AdvancedExecutionState.Failed -> {
                appendLine("run_id: ${terminalState.runId}")
                appendLine("script: ${script.name}")
                appendLine("entry_point: $entryPoint")
                appendLine("status: failed")
                appendLine("duration_ms: ${terminalState.durationMs}")
                val err = terminalState.error
                if (err is AdvancedRunError.PythonRuntimeError) {
                    appendLine("error_type: ${err.errorType}")
                    formatLocation(err.file, err.line)?.let { appendLine("location: $it") }
                    appendLine("error_message: ${err.message}")
                    err.traceback?.takeIf { it.isNotBlank() }?.let { tb ->
                        appendLine()
                        appendLine("--- traceback ---")
                        appendLine(tb.trimEnd())
                    }
                } else {
                    appendLine("error_type: ${err.javaClass.simpleName}")
                    appendLine("error_message: ${err.message}")
                }
                appendScriptLogs(terminalState.logs)
            }
            else -> appendLine("status: unknown")
        }
    }

    private fun StringBuilder.appendScriptLogs(logs: List<String>) {
        if (logs.isEmpty()) return
        appendLine()
        appendLine("--- script output ---")
        logs.forEach { appendLine(it) }
    }

    private fun formatLocation(file: String?, line: Int?): String? = when {
        file != null && line != null -> "$file:$line"
        file != null -> file
        line != null -> "line $line"
        else -> null
    }

    private fun truncateLog(content: String): String {
        if (content.length <= MAX_LOG_CHARS) return content
        val marker = "[truncated]\n"
        return marker + content.takeLast((MAX_LOG_CHARS - marker.length).coerceAtLeast(0))
    }

    private fun writeAtomically(target: File, content: String) {
        if (Files.isSymbolicLink(target.toPath())) {
            throw IOException("Refusing to write diagnostic log through symlink: ${target.name}")
        }
        val tmp = File(target.parentFile, ".tmp-${target.name}-${UUID.randomUUID()}")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                if (target.exists() && !target.delete()) {
                    throw IOException("Could not replace ${target.name}")
                }
                if (!tmp.renameTo(target)) {
                    throw IOException("Could not move ${target.name} into place")
                }
            }
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }
}
