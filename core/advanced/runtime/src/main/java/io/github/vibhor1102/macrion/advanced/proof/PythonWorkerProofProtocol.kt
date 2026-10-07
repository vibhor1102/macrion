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

/** Private IPC for bundled runtime proofs, not the future macro API. */
object PythonWorkerProofProtocol {
    const val HELLO = 1
    const val RUN = 2
    const val STOP = 3

    const val READY = 101
    const val OUTPUT = 102
    const val COMPLETED = 103
    const val ERROR = 104

    const val SESSION_ID = "session_id"
    const val PROGRAM = "program"
    const val PID = "pid"
    const val MESSAGE = "message"

    const val PROGRAM_COMPLETED = "completed"
    const val PROGRAM_STUCK = "stuck"
    const val PROGRAM_ERROR = "error"
    const val PROGRAM_BATTLE_RECOVERY = "battle_recovery"
    const val PROGRAM_GROUP_WAIT = "group_wait"
    const val PROGRAM_GROUP_CONCURRENT = "group_concurrent"
    const val PROGRAM_STALE_ACTIVATION = "stale_activation"

    const val WORKER_PROCESS_SUFFIX = ":python"
    const val PYTHON_MODULE = "macrion_worker_proof"
    const val ROUTINE_PYTHON_MODULE = "macrion_routine_proof"

    val routinePrograms: Set<String> = setOf(
        PROGRAM_BATTLE_RECOVERY, PROGRAM_GROUP_WAIT, PROGRAM_GROUP_CONCURRENT, PROGRAM_STALE_ACTIVATION,
    )
    val programs: Set<String> = setOf(PROGRAM_COMPLETED, PROGRAM_STUCK, PROGRAM_ERROR) + routinePrograms
}
