/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder

internal class DurationRecorder {

    private var startedAtMs: Long = 0L
    private var isStarted: Boolean = false

    fun start(timestampMs: Long) {
        startedAtMs = timestampMs
        isStarted = true
    }

    /** Elapsed time between the supplied processing timestamps, or zero after [reset]. */
    fun durationMs(timestampMs: Long): Long = if (isStarted) timestampMs - startedAtMs else 0L

    fun reset() {
        startedAtMs = 0L
        isStarted = false
    }
}
