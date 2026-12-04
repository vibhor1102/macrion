/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.domain

import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult


/** Listener upon smart scenario processing.*/
interface SmartProcessingListener {

    /** Let asynchronous listeners catch up between frames without dropping partial results. */
    suspend fun awaitNextFrameCapacity() = Unit

    /**
     * The processing session have started.
     *
     * @param scenario the [Scenario] running for the processing session.
     * @param counters the list of [Counter] to be processed for this scenario.
     * @param generateLiveEvents tells if the live debugging events should be generated.
     * @param generateReport tells if the debug report should be generated.
     * @param events all events and their conditions in the loaded scenario.
     */
    fun onSessionStarted(
        scenario: Scenario,
        counters: List<Counter>,
        generateLiveEvents: Boolean,
        generateReport: Boolean,
        events: List<Event>,
    ) = Unit


    /** Processing has begun for one captured frame, including its trigger and screen events. */
    fun onFrameProcessingStarted() = Unit

    /** The processing of an [Event] on the current screen frame has begun. */
    fun onEventProcessingStarted(event: Event) = Unit

    /**
     * A [Event] conditions have been processed but its actions haven't been executed.
     *
     * @param event the event fulfilled
     * @param fulfilled true if event conditions are fulfilled, false if not.
     * @param results the results for each Condition processed for the event
     */
    fun onEventProcessingCompleted(event: Event, fulfilled: Boolean, results: List<ProcessedConditionResult>)

    /**
     * A [Event] have been fulfilled and its actions are done being executed..
     *
     * @param event the event fulfilled
     * @param results the results for each Condition processed for the event?
     */
    fun onEventActionsExecuted(
        event: Event,
        results: List<ProcessedConditionResult>,
        timing: EventOccurrenceTiming? = null,
        failedActionIndices: List<Int> = emptyList(),
    ) = Unit

    /** A fulfilled event ended before its full action list finished. */
    fun onEventActionsInterrupted(
        event: Event,
        results: List<ProcessedConditionResult>,
        timing: EventOccurrenceTiming?,
        completedActionCount: Int,
        failedActionIndices: List<Int> = emptyList(),
    ) = Unit

    /** Processing has finished for the current frame. */
    fun onFrameProcessingCompleted() = Unit

    /**
     * The processing of the [Event] list has been cancelled.
     * This can be caused by the scenario being stopped, or when the device has been rotated.
     */
    fun onEventsProcessingCancelled() = Unit

    /** The processing of an [ScreenCondition] for the current [ScreenEvent] has begun. */
    fun onScreenConditionProcessingStarted() = Unit

    /**
     * The processing of an [ScreenCondition.Image] for the current [ScreenEvent] has completed.
     * This will be called even if the condition is not fulfilled.
     *
     * @param result the result of the detection for the processed condition.
     */
    fun onScreenConditionProcessingCompleted(result: ProcessedConditionResult.Screen) = Unit

    /**
     * The value of a counter have changed.
     *
     * @param counterName the name of the counter.
     * @param previousValue the value of the counter before the change
     * @param newValue the value of the counter after the change.
     */
    fun onCounterValueChanged(counterName: String, previousValue: Double, newValue: Double) = Unit

    /**
     * The state of an event has been changed.
     *
     * @param event the event that have been changed.
     * @param newValue the value of the event state after the change.
     */
    fun onEventStateChanged(event: Event, newValue: Boolean) = Unit

    /** The processing session have ended.*/
    fun onSessionEnded() = Unit
}

/** Monotonic, session-relative boundaries for one fulfilled event occurrence. */
data class EventOccurrenceTiming(
    val detectedAtNs: Long,
    val actionsCompletedAtNs: Long,
)
