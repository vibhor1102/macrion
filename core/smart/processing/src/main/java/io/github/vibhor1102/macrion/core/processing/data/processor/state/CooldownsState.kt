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
package io.github.vibhor1102.macrion.core.processing.data.processor.state

import android.os.SystemClock
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent

interface ICooldownsState {

    fun startCooldownIfNeeded(screenEvent: ScreenEvent)
    fun removeCooldown(screenEvent: ScreenEvent)
    fun isCooldownRunning(screenEvent: ScreenEvent): Boolean
    fun getNextCooldownEndMs(): Long?
}

internal class CooldownsState(
    private val elapsedTimeMs: () -> Long = SystemClock::elapsedRealtime,
) : ICooldownsState {

    /** Map of screen event IDs to cooldown end times on the elapsed-realtime clock. */
    private val activeCooldowns: MutableMap<Identifier, Long> = mutableMapOf()

    override fun startCooldownIfNeeded(screenEvent: ScreenEvent) {
        if (screenEvent.cooldownMs <= 0) return
        val startTimeMs = elapsedTimeMs()
        activeCooldowns[screenEvent.id] = startTimeMs + screenEvent.cooldownMs.coerceAtMost(Long.MAX_VALUE - startTimeMs)
    }

    override fun removeCooldown(screenEvent: ScreenEvent) {
        activeCooldowns.remove(screenEvent.id)
    }

    override fun isCooldownRunning(screenEvent: ScreenEvent): Boolean {
        val activeCooldownEnd = activeCooldowns[screenEvent.id] ?: return false // No cooldown found

        if (elapsedTimeMs() < activeCooldownEnd) return true // Cooldown is running

        activeCooldowns.remove(screenEvent.id)
        return false // Cooldown has ended
    }

    override fun getNextCooldownEndMs(): Long? {
        val now = elapsedTimeMs()
        val iterator = activeCooldowns.entries.iterator()
        var earliest: Long? = null
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now >= entry.value) {
                iterator.remove()
            } else if (earliest == null || entry.value < earliest) {
                earliest = entry.value
            }
        }
        return earliest
    }

}
