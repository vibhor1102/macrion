/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.data.processor.state

import android.content.Context
import android.os.SystemClock

import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener

internal class ProcessingState(
    screenEvents: List<ScreenEvent>,
    triggerEvents: List<TriggerEvent>,
    counters: List<Counter>,
    private val progressListener: SmartProcessingListener?,
    elapsedTimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val onCounterChangedCallback: ((String) -> Unit)? = null,
    private val onBroadcastReceivedCallback: (() -> Unit)? = null,
    private val onEventEnabledCallback: ((Event) -> Unit)? = null,
    private val onEventDisabledCallback: ((Event) -> Unit)? = null,
    private val eventsState: EventsState = EventsState(screenEvents, triggerEvents),
    private val broadcastsState: BroadcastsState = BroadcastsState(triggerEvents, onBroadcastReceivedCallback),
    private val countersState: CountersState = CountersState(counters, progressListener, onCounterChangedCallback),
    internal val timersState: TimersState = TimersState(triggerEvents, elapsedTimeMs),
    internal val cooldownState: CooldownsState = CooldownsState(elapsedTimeMs),
    internal val conditionLimitersState: ConditionLimitersState = ConditionLimitersState(),
) : IBroadcastsState by broadcastsState, ICountersState by countersState, ITimersState by timersState,
    IEventsState by eventsState, ICooldownsState by cooldownState, IConditionLimitersState by conditionLimitersState {

    init {
        eventsState.setEventStateListener(object : EventStateListener {
            override fun onEventEnabled(event: Event): Unit = this@ProcessingState.onEventEnabled(event)
            override fun onEventDisabled(event: Event): Unit = this@ProcessingState.onEventDisabled(event)
        })
    }

    fun onProcessingStarted(context: Context) {
        broadcastsState.onProcessingStarted(context)
        timersState.onProcessingStarted()
        conditionLimitersState.clearConditionLimitersState()
    }

    fun onProcessingStopped() {
        broadcastsState.onProcessingStopped()
        timersState.onProcessingStopped()
        conditionLimitersState.clearConditionLimitersState()
    }

    fun snapshotPendingBroadcasts() = broadcastsState.snapshotPendingActions()

    fun preserveBroadcastSnapshotForFallback() = broadcastsState.preserveSnapshotForNextIteration()

    fun clearPreservedBroadcastSnapshot() = broadcastsState.clearPreservedSnapshot()

    fun getSnapshotBroadcastActions(): Set<String> = broadcastsState.getSnapshotActions()

    private fun onEventEnabled(event: Event) {
        event.conditions.forEach { condition ->
            if (condition is TriggerCondition.OnTimerReached) timersState.setTimerStartToNow(condition)
        }

        onEventEnabledCallback?.invoke(event)
        progressListener?.onEventStateChanged(event = event, newValue = true)
    }

    private fun onEventDisabled(event: Event) {
        event.conditions.forEach { condition ->
            if (condition is TriggerCondition.OnTimerReached) timersState.setTimerToDisabled(condition.id)
        }

        if (event is ScreenEvent) cooldownState.removeCooldown(event)
        conditionLimitersState.invalidateConditionResults(event.conditions.map { it.id })
        onEventDisabledCallback?.invoke(event)
        progressListener?.onEventStateChanged(event = event, newValue = false)
    }
}
