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
package io.github.vibhor1102.macrion.core.domain.model.condition

import androidx.annotation.CallSuper

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Completable
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable

sealed class Condition : Identifiable, Completable {

    abstract val eventId: Identifier
    abstract val name: String
    open val computeRate: Double get() = 0.0

    @CallSuper
    override fun isComplete(): Boolean =
        name.isNotBlank()

    abstract fun hashCodeNoIds(): Int

    fun copyForEvent(eventId: Identifier, id: Identifier = this.id): Condition = when (this) {
        is TriggerCondition.OnBroadcastReceived -> copy(id = id, eventId = eventId)
        is TriggerCondition.OnCounterCountReached -> copy(id = id, eventId = eventId)
        is TriggerCondition.OnTimerReached -> copy(id = id, eventId = eventId)
        is ScreenCondition.Color -> copy(id = id, eventId = eventId)
        is ScreenCondition.Image -> copy(id = id, eventId = eventId)
        is ScreenCondition.Number -> copy(id = id, eventId = eventId)
        is ScreenCondition.Text -> copy(id = id, eventId = eventId)
    }
}
