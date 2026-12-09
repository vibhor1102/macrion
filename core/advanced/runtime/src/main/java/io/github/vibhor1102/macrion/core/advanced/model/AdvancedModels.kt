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

import android.graphics.Bitmap
import java.io.File

/**
 * User-authored Python automation script configuration for one explicit run.
 * Source is treated purely as user code and is never executed at load or parse time.
 */
data class AdvancedScript(
    val id: String,
    val name: String,
    val source: String,
    val settingsJson: String? = null,
    val dataDir: File? = null,
    val logDir: File? = null,
    val projectDir: File? = null,
    val entryPoint: String? = null,
)

/** Supplies immutable template bitmaps by template identifier or file key. */
fun interface AdvancedTemplateProvider {
    fun loadTemplate(name: String): Bitmap?
}

enum class AdvancedStopReason(val wireName: String) {
    USER_STOP("user_stop"),
    SCRIPT_STOP("script_stop"),
    PROJECTION_REVOKED("projection_revoked"),
    ACCESSIBILITY_LOST("accessibility_lost"),
    GESTURE_FAILED("gesture_failed"),
    CAPTURE_INCOMPATIBLE("capture_incompatible"),
    TIMEOUT("timeout"),
    HOST_TEARDOWN("host_teardown"),
}

sealed class AdvancedRunError(open val message: String) {
    data class PermissionDenied(override val message: String) : AdvancedRunError(message)
    data class ProjectionFailed(override val message: String) : AdvancedRunError(message)
    data class NativeDetectorUnavailable(override val message: String) : AdvancedRunError(message)
    data class PythonRuntimeError(
        val errorType: String,
        override val message: String,
        val line: Int? = null,
        val traceback: String? = null,
        val file: String? = null,
    ) : AdvancedRunError(message)
    data class StartupTimeout(override val message: String) : AdvancedRunError(message)
    data class InternalError(override val message: String) : AdvancedRunError(message)
}

sealed interface AdvancedExecutionState {
    val isActive: Boolean
        get() = this is Starting || this is Running || this is Stopping

    data object Idle : AdvancedExecutionState

    data class Starting(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
    ) : AdvancedExecutionState

    data class Running(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val startedAtMs: Long,
        val lastLog: String? = null,
    ) : AdvancedExecutionState

    data class Stopping(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val reason: AdvancedStopReason,
    ) : AdvancedExecutionState

    data class Completed(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val durationMs: Long,
        val logs: List<String>,
    ) : AdvancedExecutionState

    data class Stopped(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val reason: AdvancedStopReason,
        val durationMs: Long,
        val logs: List<String>,
    ) : AdvancedExecutionState

    data class Failed(
        val runId: String,
        val scriptId: String,
        val scriptName: String,
        val error: AdvancedRunError,
        val durationMs: Long,
        val logs: List<String>,
    ) : AdvancedExecutionState
}
