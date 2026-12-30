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
package io.github.vibhor1102.macrion.feature.smart.config.data.events

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.requiredPositionConditions
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.data.base.EditorReactiveOptimizations

import kotlinx.coroutines.flow.StateFlow

internal class ScreenEventsEditor(
    onDeleteEvent: (ScreenEvent) -> Unit,
    parentItem: StateFlow<Scenario?>,
) : EventsEditor<ScreenEvent, ScreenCondition>(
    onDeleteEvent,
    canBeEmpty = true,
    parentItem,
    withEventPriority = { event, index -> if (event.priority == index) event else event.copy(priority = index) },
    withConditionPriority = { condition, index ->
        if (condition.priority == index) condition else condition.copyCondition(priority = index)
    },
) {

    override fun onEditedEventConditionsUpdated(conditions: List<ScreenCondition>) {
        val editedEvent = editedItem.value ?: return

        val oldConditions = editedEvent.conditions
        val idsUnchangedInPlace = EditorReactiveOptimizations.incrementalEditorStateEnabled &&
            conditions.size >= oldConditions.size &&
            oldConditions.indices.all { i -> conditions[i].id == oldConditions[i].id }

        if (!idsUnchangedInPlace) {
            val remainingIds = conditions.mapTo(mutableSetOf()) { it.id }
            val removedIds = oldConditions.mapNotNullTo(mutableSetOf()) { condition ->
                condition.id.takeUnless(remainingIds::contains)
            }
            if (removedIds.isNotEmpty()) {
                val actions = actionsEditor.editedList.value.orEmpty()
                val remainingActions = actions.mapNotNull { action ->
                    when {
                        action.requiredPositionConditions(editedEvent.conditionOperator).any(removedIds::contains) -> null
                        editedEvent.conditionOperator == OR -> action.clearDeletedClickTargets(removedIds)
                        else -> action
                    }
                }
                if (remainingActions != actions) actionsEditor.updateList(remainingActions)
            }
        }

        editedItem.value?.let { event ->
            updateEditedItem(copyEventWithNewChildren(event, conditions = conditions))
        }
    }

    override fun copyEventWithNewChildren(
        event: ScreenEvent,
        conditions: List<ScreenCondition>,
        actions: List<Action>,
    ): ScreenEvent = event.copy(conditions = conditions, actions = actions)
}

private fun Action.clearDeletedClickTargets(removedIds: Set<Identifier>): Action = when (this) {
    is Click -> if (clickOnConditionId in removedIds) copy(clickOnConditionId = null) else this
    is SplitAction -> copy(subActions = subActions.map { it.clearDeletedClickTargets(removedIds) })
    else -> this
}
