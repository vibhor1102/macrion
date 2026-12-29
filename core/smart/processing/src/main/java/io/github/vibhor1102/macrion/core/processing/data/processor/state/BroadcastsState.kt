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
import android.content.Intent
import android.content.IntentFilter

import io.github.vibhor1102.macrion.core.base.SafeBroadcastReceiver
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent

interface IBroadcastsState {
    fun isBroadcastReceived(condition: TriggerCondition.OnBroadcastReceived): Boolean
}

internal class BroadcastsState(
    triggerEvents: List<TriggerEvent>,
    private val onBroadcastReceived: (() -> Unit)? = null,
): IBroadcastsState {

    private val monitoredActions: Set<String> = buildSet {
        triggerEvents.forEach { triggerEvent ->
            triggerEvent.conditions.forEach { triggerCondition ->
                if (triggerCondition is TriggerCondition.OnBroadcastReceived) {
                    add(triggerCondition.intentAction)
                }
            }
        }
    }

    private val pendingLock = Any()
    private var pendingActions = mutableSetOf<String>()
    private var actionsForIteration = emptySet<String>()
    private var preserveSnapshotOnce = false

    private val broadcastFilter: IntentFilter = IntentFilter().apply {
        monitoredActions.forEach(::addAction)
    }

    private val broadcastReceiver = object : SafeBroadcastReceiver(broadcastFilter) {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action !in monitoredActions) return
            synchronized(pendingLock) { pendingActions.add(action) }
            onBroadcastReceived?.invoke()
        }
    }

    fun onProcessingStarted(context: Context) {
        if (monitoredActions.isEmpty()) return
        broadcastReceiver.register(context)
    }

    fun onProcessingStopped() {
        if (monitoredActions.isEmpty()) return
        broadcastReceiver.unregister()
        synchronized(pendingLock) { pendingActions.clear() }
        actionsForIteration = emptySet()
        preserveSnapshotOnce = false
    }

    override fun isBroadcastReceived(condition: TriggerCondition.OnBroadcastReceived): Boolean =
        condition.intentAction in actionsForIteration

    /** Actions snapshotted for the current iteration (empty when no broadcasts arrived). */
    fun getSnapshotActions(): Set<String> = actionsForIteration

    /** Preserve the already-taken snapshot for one immediate same-frame fallback pass. */
    fun preserveSnapshotForNextIteration() {
        if (monitoredActions.isEmpty()) return
        preserveSnapshotOnce = true
    }

    /** Discard a preserved fallback snapshot if the fallback frame is dropped before processing. */
    fun clearPreservedSnapshot() {
        preserveSnapshotOnce = false
    }

    /** All triggers in one iteration see the same broadcasts. New arrivals are held for the next iteration. */
    fun snapshotPendingActions() {
        if (monitoredActions.isEmpty()) return
        if (preserveSnapshotOnce) {
            preserveSnapshotOnce = false
            return
        }
        actionsForIteration = synchronized(pendingLock) {
            if (pendingActions.isEmpty()) emptySet()
            else pendingActions.also { pendingActions = mutableSetOf() }
        }
    }
}
