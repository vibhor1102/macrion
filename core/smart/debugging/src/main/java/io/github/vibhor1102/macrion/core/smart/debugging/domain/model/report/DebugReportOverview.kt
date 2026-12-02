/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report

import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent

import kotlin.time.Duration

/**
 * Overview of the detection session.
 *
 * @param duration The duration of the detection session.
 * @param frameCount The number of frames processed during the session.
 * @param averageFrameProcessingDuration The average duration of a frame processing.
 * @param imageEventFulfilledCount The number of image events that have been triggered during the session.
 * @param triggerEventFulfilledCount The number of image events that have been triggered during the session.
 * @param counterNames The names of all counters available in the scenario that was ran to made this report.
 * @param activeDetectionDuration Time spent actively processing scenario loops.
 * @param executionLimiterWaitDuration Time spent suspended by the user-configured Execution Limiter.
 */
data class DebugReportOverview(
    val scenarioId: Long,
    val duration: Duration,
    val frameCount: Long,
    val averageFrameProcessingDuration: Duration,
    val imageEventFulfilledCount: Int,
    val triggerEventFulfilledCount: Int,
    val counterNames: Set<String>,
    val activeDetectionDuration: Duration = Duration.ZERO,
    val executionLimiterWaitDuration: Duration = Duration.ZERO,
    val initialEvents: List<DebugInitialEvent>? = null,
)

data class DebugInitialEvent(
    val id: Long,
    val name: String,
    val screenPriority: Int?,
    val enabledOnStart: Boolean,
) {
    internal constructor(event: Event) : this(
        id = event.id.databaseId,
        name = event.name,
        screenPriority = (event as? ScreenEvent)?.priority,
        enabledOnStart = event.enabledOnStart,
    )
}
