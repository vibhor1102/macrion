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
package io.github.vibhor1102.macrion.core.smart.debugging.data.mapping

import io.github.vibhor1102.macrion.core.smart.debugging.debugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.initialEventState
import io.github.vibhor1102.macrion.core.smart.debugging.initialEventStates
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportOverview as ProtoDebugReportOverview


internal fun DebugReportOverview.toProtobuf(): ProtoDebugReportOverview =
    debugReportOverview {
        scenarioId = this@toProtobuf.scenarioId
        durationMs = this@toProtobuf.duration.inWholeMilliseconds
        frameCount = this@toProtobuf.frameCount
        averageFrameProcessingDurationMs = this@toProtobuf.averageFrameProcessingDuration.inWholeMilliseconds
        imageEventFulfilledCount = this@toProtobuf.imageEventFulfilledCount
        triggerEventFulfilledCount = this@toProtobuf.triggerEventFulfilledCount
        countersName.addAll(this@toProtobuf.counterNames)
        activeDetectionDurationNs = this@toProtobuf.activeDetectionDuration.inWholeNanoseconds
        executionLimiterWaitDurationNs = this@toProtobuf.executionLimiterWaitDuration.inWholeNanoseconds
        this@toProtobuf.initialEvents?.let { snapshot ->
            initialEventStates = initialEventStates {
                events.addAll(snapshot.map { event ->
                    initialEventState {
                        eventId = event.id
                        eventName = event.name
                        event.screenPriority?.let { screenPriority = it }
                        enabledOnStart = event.enabledOnStart
                    }
                })
            }
        }
    }

internal fun ProtoDebugReportOverview.toDomain(): DebugReportOverview =
    DebugReportOverview(
        scenarioId = scenarioId,
        duration = durationMs.milliseconds,
        frameCount = frameCount,
        averageFrameProcessingDuration = averageFrameProcessingDurationMs.milliseconds,
        imageEventFulfilledCount = imageEventFulfilledCount,
        triggerEventFulfilledCount = triggerEventFulfilledCount,
        counterNames = countersNameList.toSet(),
        activeDetectionDuration = activeDetectionDurationNs.nanoseconds,
        executionLimiterWaitDuration = executionLimiterWaitDurationNs.nanoseconds,
        initialEvents = if (hasInitialEventStates()) initialEventStates.eventsList.map { event ->
            DebugInitialEvent(
                id = event.eventId,
                name = event.eventName,
                screenPriority = event.screenPriority.takeIf { event.hasScreenPriority() },
                enabledOnStart = event.enabledOnStart,
            )
        } else null,
    )
