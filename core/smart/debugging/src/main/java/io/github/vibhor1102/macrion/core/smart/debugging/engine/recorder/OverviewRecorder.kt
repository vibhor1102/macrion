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

import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import javax.inject.Inject

internal class DebugReportOverviewRecorder @Inject constructor() {

    private val sessionDurationRecorder = DurationRecorder()
    private val frameProcessingDurationRecorder = DurationRecorder()
    private var totalFrameProcessingDurationMs: Long = 0

    fun sessionDurationMs(timestampMs: Long): Long = sessionDurationRecorder.durationMs(timestampMs)

    val averageFrameProcessingDurationMs: Long
        get() =
            if (frameCount > 0) totalFrameProcessingDurationMs / frameCount
            else 0

    var scenarioId: Long = -1
        private set
    var frameCount: Long = 0
        private set
    var imageEventFulfilledCount: Int = 0
        private set
    var triggerEventFulfilledCount: Int = 0
        private set
    var initialEvents: List<DebugInitialEvent> = emptyList()
        private set


    fun onSessionStart(scenario: Scenario, timestampMs: Long, events: List<Event>) {
        scenarioId = scenario.id.databaseId
        initialEvents = events.map(::DebugInitialEvent)
        sessionDurationRecorder.start(timestampMs)
    }

    fun onFrameProcessingStarted(timestampMs: Long) {
        frameCount += 1
        frameProcessingDurationRecorder.start(timestampMs)
    }

    fun onActionsExecuted(event: Event) {
        when (event) {
            is ScreenEvent -> imageEventFulfilledCount += 1
            is TriggerEvent -> triggerEventFulfilledCount += 1
        }
    }

    fun onFrameProcessingStopped(timestampMs: Long) {
        totalFrameProcessingDurationMs += frameProcessingDurationRecorder.durationMs(timestampMs)
        frameProcessingDurationRecorder.reset()
    }

    fun reset() {
        sessionDurationRecorder.reset()
        frameProcessingDurationRecorder.reset()
        scenarioId = 0
        frameCount = 0
        totalFrameProcessingDurationMs = 0
        imageEventFulfilledCount = 0
        triggerEventFulfilledCount = 0
        initialEvents = emptyList()
    }
}
