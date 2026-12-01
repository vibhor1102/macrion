/*
 * Copyright (C) 2026 Kevin Buzeau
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

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import javax.inject.Inject

internal class EventOccurrencesRecorder @Inject constructor() {

    private val eventDurationRecorder: DurationRecorder = DurationRecorder()
    private val eventOccurrences: MutableMap<Identifier, Int> = mutableMapOf()

    fun onEventProcessingStarted(timestampMs: Long) {
        eventDurationRecorder.start(timestampMs)
    }

    fun onEventFulfilled(eventId: Identifier) {
        eventOccurrences[eventId] = getEventOccurrences(eventId) + 1
    }

    fun discardCurrentTiming() {
        eventDurationRecorder.reset()
    }

    fun reset() {
        eventOccurrences.clear()
        discardCurrentTiming()
    }

    fun getEventOccurrences(id: Identifier): Int = eventOccurrences[id] ?: 0
    fun getEventDurationMs(timestampMs: Long): Long = eventDurationRecorder.durationMs(timestampMs)
}