/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.domain.data

import android.util.Log
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.prepareDatabaseListUpdate
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.intent.toEntity
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toEntity
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toSplitItemEntity
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.toEntity
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.toEntity
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.counter.toEntity
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.toEntity

/** Writes an event graph inside the caller's Room transaction. Use one writer per save. */
internal class ScenarioContentWriter(private val database: ClickDatabase) {

    private val scenarioUpdateState = ScenarioUpdateState()
    private val removedConditionPaths = mutableListOf<String>()

    suspend fun write(scenarioId: Long, events: List<Event>, counters: List<Counter>): List<String> {
        updateEvents(scenarioId, events)
        updateCounters(scenarioId, counters)
        return removedConditionPaths.toList()
    }

    private suspend fun updateEvents(
        scenarioDbId: Long,
        events: List<Event>,
    ) {
        Log.d(TAG, "Updating events in the database for scenario $scenarioDbId")
        val update = prepareDatabaseListUpdate(
            currentEntities = database.eventDao().getEvents(scenarioDbId),
            newItems = events,
            mappingClosure = { event ->
                event.toEntity().apply {
                    scenarioId = scenarioDbId
                }
            }
        )
        Log.d(TAG, "Events updater: $update")

        database.eventDao().let { eventDao ->
            update.execute(
                addList = eventDao::addEvents,
                updateList = eventDao::updateEvent,
                removeList = { removed ->
                    // Read the paths before Room cascades the event deletion to its conditions.
                    if (removed.isNotEmpty()) {
                        removedConditionPaths += database.conditionDao().getEventImagePaths(removed.map { it.id })
                    }
                    eventDao.deleteEvents(removed)
                },
                onSuccess = { addedMapping, added, updated, _ ->
                    addedMapping.forEach { (domainId, dbId) ->
                        scenarioUpdateState.addEventIdMapping(domainId, dbId)
                    }

                    updateEventsChildren(added + updated)
                }
            )
        }
    }

    private suspend fun updateEventsChildren(
        events: List<Event>,
    ) {
        // Actions can reference a condition, do them all first
        events.forEach { event ->
            updateConditions(
                eventDbId = scenarioUpdateState.getEventDbId(event.id),
                newConditions = event.conditions,
            )
        }

        // Second iteration for actions
        events.forEach { event ->
            updateActions(
                eventDbId = scenarioUpdateState.getEventDbId(event.id),
                newActions = event.actions,
            )
        }
    }

    private suspend fun updateConditions(
        eventDbId: Long,
        newConditions: List<Condition>,
    ) {
        Log.d(TAG, "Updating conditions in the database for event $eventDbId")
        val currentConditions = database.conditionDao().getConditions(eventDbId)
        val previousImagePaths = currentConditions.asSequence()
            .filter { it.type == ConditionType.ON_IMAGE_DETECTED }
            .mapNotNull { condition -> condition.path?.let { path -> condition.id to path } }
            .toMap()
        val update = prepareDatabaseListUpdate(
            currentEntities = currentConditions,
            newItems = newConditions,
            mappingClosure = { condition ->
                condition.copyForEvent(eventId = Identifier(databaseId = eventDbId)).toEntity()
            }
        )
        Log.d(TAG, "Conditions updater: $update")

        database.conditionDao().let { conditionDao ->
            update.execute(
                addList = conditionDao::addConditions,
                updateList = { changed ->
                    for (condition in changed) {
                        val previousPath = previousImagePaths[condition.id] ?: continue
                        if (condition.path != previousPath || condition.type != ConditionType.ON_IMAGE_DETECTED) {
                            removedConditionPaths += previousPath
                        }
                    }
                    conditionDao.updateConditions(changed)
                },
                removeList = conditionDao::deleteConditions,
                onSuccess = { addedMapping, _, _, removed ->
                    addedMapping.forEach { (domainId, dbId) ->
                        scenarioUpdateState.addConditionIdMapping(domainId, dbId)
                    }

                    removedConditionPaths += removed.mapNotNull { previousImagePaths[it.id] }
                }
            )
        }
    }

    private suspend fun updateActions(eventDbId: Long, newActions: List<Action>) {
        val currentCompleteActions = database.actionDao().getCompleteActions(eventDbId)
        val currentActionsEntities = currentCompleteActions.map { it.action }
        Log.d(TAG, "Updating actions in the database for event $eventDbId")
        val update = prepareDatabaseListUpdate(
            currentEntities = currentActionsEntities,
            newItems = newActions,
            mappingClosure = { actionInEvent ->
                actionInEvent.toEntity().apply {
                    eventId = eventDbId
                    clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(actionInEvent)
                    counterOperationConditionId = ((actionInEvent as? ChangeCounter)
                        ?.operationValue as? CounterOperationValue.ConditionPosition)
                        ?.conditionId?.let { scenarioUpdateState.getConditionDbId(it) }
                }
            }
        )
        Log.d(TAG, "Actions updater: $update")

        database.actionDao().let { actionDao ->
            update.execute(
                addList = actionDao::addActions,
                updateList = actionDao::updateActions,
                removeList = actionDao::deleteActions,
                onSuccess = { addedMapping, added, updated, _ ->
                    addedMapping.forEach { (domainId, dbId) ->
                        scenarioUpdateState.addActionIdMapping(domainId, dbId)
                    }

                    updateActionsChildren(added + updated)
                }
            )
        }
    }

    private suspend fun updateActionsChildren(actions: List<Action>) {
        actions.forEach { action ->
            when (action) {
                is Intent -> {
                    action.extras?.let { extras ->
                        updateIntentExtras(
                            actionDbId = scenarioUpdateState.getActionDbId(action.id),
                            newExtras = extras,
                        )
                    }
                }

                is ToggleEvent -> {
                    updateEventToggles(
                        actionDbId = scenarioUpdateState.getActionDbId(action.id),
                        newToggles = action.eventToggles,
                    )
                }

                is SplitAction -> {
                    updateSplitActionItems(
                        actionDbId = scenarioUpdateState.getActionDbId(action.id),
                        newSubActions = action.subActions,
                    )
                }

                else -> Unit
            }
        }
    }

    private suspend fun updateIntentExtras(actionDbId: Long, newExtras: List<IntentExtra<out Any>>) {
        val update = prepareDatabaseListUpdate(
            currentEntities = database.actionDao().getIntentExtras(actionDbId),
            newItems = newExtras,
            mappingClosure = { item ->
                item.toEntity().apply {
                    actionId = actionDbId
                }
            }
        )
        Log.d(TAG, "IntentExtra updater $update")

        database.actionDao().let { actionDao ->
            update.execute(
                addList = actionDao::addIntentExtras,
                updateList = actionDao::updateIntentExtras,
                removeList = actionDao::deleteIntentExtras,
            )
        }
    }

    private suspend fun updateEventToggles(actionDbId: Long, newToggles: List<EventToggle>) {
        val update = prepareDatabaseListUpdate(
            currentEntities = database.actionDao().getEventsToggles(actionDbId),
            newItems = newToggles,
            mappingClosure = { item ->
                item.toEntity().apply {
                    actionId = actionDbId
                    toggleEventId = scenarioUpdateState.getEventDbId(item.targetEventId)
                }
            }
        )
        Log.d(TAG, "EventToggle updater $update")

        database.actionDao().let { actionDao ->
            update.execute(
                addList = actionDao::addEventToggles,
                updateList = actionDao::updateEventToggles,
                removeList = actionDao::deleteEventToggles,
            )
        }
    }

    private suspend fun updateSplitActionItems(actionDbId: Long, newSubActions: List<Action>) {
        val update = prepareDatabaseListUpdate(
            currentEntities = database.actionDao().getSplitActionItems(actionDbId),
            newItems = newSubActions,
            mappingClosure = { item ->
                val priority = newSubActions.indexOf(item)
                item.toSplitItemEntity(actionDbId, priority).apply {
                    clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(item)
                }
            }
        )
        Log.d(TAG, "SplitActionItem updater $update")

        database.actionDao().let { actionDao ->
            update.execute(
                addList = actionDao::addSplitActionItems,
                updateList = actionDao::updateSplitActionItems,
                removeList = actionDao::deleteSplitActionItems,
            )
        }
    }

    private suspend fun updateCounters(scenarioDbId: Long, newCounters: List<Counter>) {
        val toBeRemoved = database.countersDao()
            .getScenarioCounters(scenarioDbId)
            .toMutableList()

        newCounters.forEach { counter ->
            // Discard all items added/updated from the to be removed list
            val oldIndex = toBeRemoved.indexOfFirst { oldCounter -> oldCounter.name == counter.counterName }
            if (oldIndex in toBeRemoved.indices) toBeRemoved.remove(toBeRemoved[oldIndex])

            database.countersDao().upsertCounter(
                counter.toEntity().copy(scenarioId = scenarioDbId)
            )
        }

        toBeRemoved.forEach { counter ->
            database.countersDao().deleteCounter(counter.name, scenarioDbId)
        }
    }
}

private const val TAG = "ScenarioContentWriter"
