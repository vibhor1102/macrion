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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.counter

import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import javax.inject.Inject

class ReplaceCounterUseCase @Inject constructor(
    private val editionRepository: EditionRepository,
) {
    operator fun invoke(from: Counter, to: Counter) {
        val oldName = from.counterName
        val newName = to.counterName
        if (oldName == newName) return

        val updatedEvents = editionRepository.editionState.getAllEditedEvents().mapNotNull { event ->
            val actions = event.actions.map { it.replaceCounterReference(oldName, newName) }
            val conditions = event.conditions.map { it.replaceCounterReference(oldName, newName) }

            if (actions == event.actions && conditions == event.conditions) null
            else event.copyBase(actions = actions, conditions = conditions)
        }
        if (updatedEvents.isNotEmpty()) editionRepository.replaceEventReferences(updatedEvents)
    }
}
