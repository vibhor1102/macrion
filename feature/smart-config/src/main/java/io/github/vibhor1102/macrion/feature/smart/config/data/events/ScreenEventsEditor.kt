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

import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario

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

        actionsEditor.editedList.value?.let { actions ->
            val newActions = actions.toMutableList()
            actions.forEach { action ->
                when {
                    // Skip all actions but clicks
                    action !is Click -> return@forEach

                    // Nothing to do on user selected position
                    action.positionType == Click.PositionType.USER_SELECTED -> return@forEach

                    // Condition was referenced and used by an action, delete it
                    editedEvent.conditionOperator == AND && conditions.find { action.clickOnConditionId == it.id } == null ->
                        newActions.remove(action)

                    // Condition was referenced but not used by an action, delete the reference
                    editedEvent.conditionOperator == OR && action.clickOnConditionId != null ->
                        newActions[newActions.indexOf(action)] = action.copy(clickOnConditionId = null)
                }
            }

            actionsEditor.updateList(newActions)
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
