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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.references

import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.ItemWithMissingReferences
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.MissingCopyReference
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.counter.replaceCounterReference
import javax.inject.Inject

class ReplaceMissingCounterReferenceUseCase @Inject constructor() {

    operator fun invoke(
        event: Event,
        itemToEdit: ItemWithMissingReferences,
        missingReference: MissingCopyReference.CounterReference,
        replacement: String,
    ): Event = when (itemToEdit) {
        is ItemWithMissingReferences.ActionItem -> {
            val actions = event.actions.map { current ->
                if (current.id == itemToEdit.item.id) current.replaceCounterReference(missingReference.name, replacement)
                else current
            }
            if (actions == event.actions) event else event.copyBase(actions = actions)
        }
        is ItemWithMissingReferences.ConditionItem -> {
            val conditions = event.conditions.map { current ->
                if (current.id == itemToEdit.item.id) current.replaceCounterReference(missingReference.name, replacement)
                else current
            }
            if (conditions == event.conditions) event else event.copyBase(conditions = conditions)
        }
    }
}
