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

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.CopyReferenceCheck
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.UnresolvedActionReference
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.ItemWithMissingReferences
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.MissingCopyReference
import javax.inject.Inject

/** Attach labels to the same missing references used to decide whether a copy needs review. */
class GetActionMissingReferencesUseCase @Inject constructor(
    private val editionRepository: EditionRepository,
    private val smartRepository: IRepository,
) {
    suspend operator fun invoke(
        actions: List<Action>,
        eventsToCopy: List<Event> = emptyList(),
    ): List<ItemWithMissingReferences.ActionItem> {
        if (actions.isEmpty()) return emptyList()

        val check = CopyReferenceCheck(editionRepository.editionState, eventsToCopy)
        return actions.map { action ->
            val missing = check.unresolved(action).distinct().toList().map { reference ->
                when (reference) {
                    is UnresolvedActionReference.Counter -> MissingCopyReference.CounterReference(reference.name)
                    is UnresolvedActionReference.Position -> MissingCopyReference.ScreenConditionReference(
                        smartRepository.getConditionName(reference.conditionId) ?: "Unknown",
                        reference.conditionId,
                    )
                    is UnresolvedActionReference.ToggleTarget -> MissingCopyReference.EventToggleReference(
                        reference.eventId?.let { smartRepository.getEventName(it) } ?: "Unknown",
                    )
                }
            }
            ItemWithMissingReferences.ActionItem(action, missing)
        }
    }
}
