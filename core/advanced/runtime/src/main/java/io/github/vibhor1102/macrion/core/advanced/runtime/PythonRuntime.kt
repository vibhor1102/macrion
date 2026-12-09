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
package io.github.vibhor1102.macrion.core.advanced.runtime

import androidx.annotation.Keep
import org.json.JSONObject

/**
 * Capability bridge passed into Python scripts.
 * All methods return JSON envelopes so errors and stop signals cross the boundary cleanly.
 */
@Keep
interface AdvancedCapabilityBridge {
    @Keep fun getScreenInfoJson(): String
    @Keep fun captureFrameJson(): String
    @Keep fun releaseFrame(frameId: String): Boolean
    @Keep fun findImageJson(requestJson: String): String
    @Keep fun findImagesJson(requestJson: String): String
    @Keep fun findColorJson(requestJson: String): String
    @Keep fun findTextJson(requestJson: String): String
    @Keep fun findNumberJson(requestJson: String): String
    @Keep fun readPixelJson(requestJson: String): String
    @Keep fun tapJson(requestJson: String): String
    @Keep fun swipeJson(requestJson: String): String
    @Keep fun multiSwipeJson(requestJson: String): String
    @Keep fun globalActionJson(action: String): String
    @Keep fun setTextJson(requestJson: String): String
    @Keep fun saveFrameJson(requestJson: String): String
    @Keep fun launchAppJson(packageName: String): String
    @Keep fun notifyRoutineStarted() {}
    @Keep fun notifyRoutineFinished() {}
}

data class PythonRunOutcome(
    val status: String,
    val reason: String? = null,
    val errorType: String? = null,
    val errorMessage: String? = null,
    val traceback: String? = null,
    val errorLine: Int? = null,
    val errorFile: String? = null,
    val logs: List<String> = emptyList(),
) {
    companion object {
        fun fromJson(raw: String): PythonRunOutcome {
            val json = JSONObject(raw)
            val logsArray = json.optJSONArray("logs")
            val logs = buildList {
                if (logsArray != null) {
                    for (i in 0 until logsArray.length()) {
                        add(logsArray.optString(i))
                    }
                }
            }
            return PythonRunOutcome(
                status = json.optString("status", "error"),
                reason = json.optString("reason").takeIf { !json.isNull("reason") && it.isNotEmpty() },
                errorType = json.optString("error_type").takeIf { !json.isNull("error_type") && it.isNotEmpty() },
                errorMessage = json.optString("error_message").takeIf { !json.isNull("error_message") && it.isNotEmpty() },
                traceback = json.optString("traceback").takeIf { !json.isNull("traceback") && it.isNotEmpty() },
                errorLine = if (json.has("error_line") && !json.isNull("error_line")) json.optInt("error_line") else null,
                errorFile = json.optString("error_file").takeIf { !json.isNull("error_file") && it.isNotEmpty() },
                logs = logs,
            )
        }
    }
}

/** Abstraction over the embedded Python interpreter so lifecycle tests can run on JVM or Android. */
interface PythonRuntime {
    fun runScript(
        runId: String,
        scriptName: String,
        source: String,
        bridge: AdvancedCapabilityBridge,
        settingsJson: String? = null,
        dataDirPath: String? = null,
        logDirPath: String? = null,
        projectDirPath: String? = null,
        onLog: (String) -> Unit = {},
    ): PythonRunOutcome

    fun stopScript(runId: String, reason: String, interrupt: Boolean = true)

    fun isInitialized(): Boolean
}
