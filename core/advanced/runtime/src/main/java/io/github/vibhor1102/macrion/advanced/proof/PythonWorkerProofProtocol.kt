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
package io.github.vibhor1102.macrion.advanced.proof

/** Private IPC for runtime proofs and the saved-program alpha, not the final macro API. */
object PythonWorkerProofProtocol {
    const val HELLO = 1
    const val RUN = 2
    const val STOP = 3
    const val CAPABILITY_RESULT = 4

    const val READY = 101
    const val OUTPUT = 102
    const val COMPLETED = 103
    const val ERROR = 104
    const val CAPABILITY_REQUEST = 105
    const val CAPABILITY_CANCEL = 106
    const val RUN_STOPPED = 107

    const val SESSION_ID = "session_id"
    const val PROGRAM = "program"
    const val PID = "pid"
    const val MESSAGE = "message"
    const val REQUEST_ID = "request_id"
    const val OPERATION = "operation"
    const val PAYLOAD = "payload"
    const val STATUS = "status"
    const val SOURCE = "source"
    const val SNAPSHOT = "snapshot"
    const val PROJECT_DIRECTORY = "project_directory"

    const val STATUS_OK = "ok"
    const val STATUS_ERROR = "error"
    const val STATUS_CANCELLED = "cancelled"

    const val PROGRAM_COMPLETED = "completed"
    const val PROGRAM_STUCK = "stuck"
    const val PROGRAM_ERROR = "error"
    const val PROGRAM_BATTLE_RECOVERY = "battle_recovery"
    const val PROGRAM_GROUP_WAIT = "group_wait"
    const val PROGRAM_GROUP_CONCURRENT = "group_concurrent"
    const val PROGRAM_STALE_ACTIVATION = "stale_activation"
    const val PROGRAM_SCREEN_ROUNDTRIP = "screen_roundtrip"
    const val PROGRAM_AUTHORED = "authored"

    const val WORKER_PROCESS_SUFFIX = ":python"
    const val PYTHON_MODULE = "macrion_worker_proof"
    const val ROUTINE_PYTHON_MODULE = "macrion_routine_proof"
    const val SCREEN_PYTHON_MODULE = "macrion_screen_proof"
    const val AUTHORED_PYTHON_MODULE = "macrion_authored_program"

    // Keep the private Binder payload comfortably below its transaction budget.
    const val MAX_SOURCE_LENGTH = 128_000
    const val MAX_SNAPSHOT_LENGTH = 64_000

    val routinePrograms: Set<String> = setOf(
        PROGRAM_BATTLE_RECOVERY, PROGRAM_GROUP_WAIT, PROGRAM_GROUP_CONCURRENT, PROGRAM_STALE_ACTIVATION,
    )
    val programs: Set<String> = setOf(
        PROGRAM_COMPLETED, PROGRAM_STUCK, PROGRAM_ERROR, PROGRAM_SCREEN_ROUNDTRIP, PROGRAM_AUTHORED,
    ) + routinePrograms
}
