/*
 * Copyright (C) 2024 Kevin Buzeau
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
import io.github.vibhor1102.macrion.core.base.interfaces.EntityWithId
import io.github.vibhor1102.macrion.core.base.prepareDatabaseListUpdate
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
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

/**
 * Bulk graph writer replacing nested per-event / per-action N+1 queries and unconditional
 * updates with one batched SELECT, entity-equality diffing, and one add/update/delete batch
 * per table inside the caller's Room transaction.
 */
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
        val currentEvents = database.eventDao().getEvents(scenarioDbId)
        val currentById = currentEvents.associateBy { it.id }
        val update = prepareDatabaseListUpdate(
            currentEntities = currentEvents,
            newItems = events,
            mappingClosure = { event ->
                event.toEntity().apply {
                    scenarioId = scenarioDbId
                }
            }
        )

        database.eventDao().let { eventDao ->
            update.execute(
                addList = { added -> if (added.isEmpty()) emptyList() else eventDao.addEvents(added) },
                updateList = { changed ->
                    val dirty = diffChanged(changed, currentById)
                    if (dirty.isNotEmpty()) eventDao.updateEvent(dirty)
                },
                removeList = {},
                onSuccess = { addedMapping, added, updated, removed ->
                    addedMapping.forEach { (domainId, dbId) ->
                        scenarioUpdateState.addEventIdMapping(domainId, dbId)
                    }

                    val existingEventIds = updated.map { it.id.databaseId }
                    updateEventsChildren(added + updated, existingEventIds)

                    // Repoint surviving toggles before deleting their old targets. Room cascades
                    // target deletion to all toggle rows that still reference the removed event.
                    if (removed.isNotEmpty()) {
                        removedConditionPaths += database.conditionDao().getEventImagePaths(removed.map { it.id })
                        eventDao.deleteEvents(removed)
                    }
                }
            )
        }
    }

    private suspend fun updateEventsChildren(
        events: List<Event>,
        existingEventIds: List<Long>,
    ) {
        if (events.isEmpty()) return

        // 1. Bulk-load and write ALL conditions across all events first (actions can reference them).
        val conditionDao = database.conditionDao()
        val currentConditions = if (existingEventIds.isEmpty()) {
            emptyList()
        } else {
            conditionDao.getConditionsForEvents(existingEventIds)
        }
        val currentCondById = currentConditions.associateBy { it.id }
        val previousImagePaths = currentConditions.asSequence()
            .filter { it.type == ConditionType.ON_IMAGE_DETECTED }
            .mapNotNull { condition -> condition.path?.let { path -> condition.id to path } }
            .toMap()

        val conditionOwner = HashMap<Identifier, Long>()
        val flatConditions = ArrayList<Condition>()
        events.forEach { event ->
            val eventDbId = scenarioUpdateState.getEventDbId(event.id)
            event.conditions.forEach { condition ->
                conditionOwner[condition.id] = eventDbId
                flatConditions.add(condition)
            }
        }
        prepareDatabaseListUpdate(
            currentEntities = currentConditions,
            newItems = flatConditions,
            mappingClosure = { condition ->
                val eventDbId = conditionOwner.getValue(condition.id)
                condition.copyForEvent(eventId = Identifier(databaseId = eventDbId)).toEntity()
            }
        ).execute(
            addList = { added -> if (added.isEmpty()) emptyList() else conditionDao.addConditions(added) },
            updateList = { changed ->
                val dirty = diffChanged(changed, currentCondById)
                for (condition in dirty) {
                    val previousPath = previousImagePaths[condition.id] ?: continue
                    if (condition.path != previousPath || condition.type != ConditionType.ON_IMAGE_DETECTED) {
                        removedConditionPaths += previousPath
                    }
                }
                if (dirty.isNotEmpty()) conditionDao.updateConditions(dirty)
            },
            removeList = { removed ->
                if (removed.isNotEmpty()) conditionDao.deleteConditions(removed)
            },
            onSuccess = { addedMapping, _, _, removed ->
                addedMapping.forEach { (domainId, dbId) ->
                    scenarioUpdateState.addConditionIdMapping(domainId, dbId)
                }
                removedConditionPaths += removed.mapNotNull { previousImagePaths[it.id] }
            }
        )

        // 2. Bulk-load and write ALL actions across all events.
        val actionDao = database.actionDao()
        val currentActions = if (existingEventIds.isEmpty()) {
            emptyList()
        } else {
            actionDao.getActionsForEvents(existingEventIds)
        }
        val currentActionById = currentActions.associateBy { it.id }

        val actionOwner = HashMap<Identifier, Long>()
        val flatActions = ArrayList<Action>()
        events.forEach { event ->
            val eventDbId = scenarioUpdateState.getEventDbId(event.id)
            event.actions.forEach { action ->
                actionOwner[action.id] = eventDbId
                flatActions.add(action)
            }
        }
        prepareDatabaseListUpdate(
            currentEntities = currentActions,
            newItems = flatActions,
            mappingClosure = { actionInEvent ->
                val eventDbId = actionOwner.getValue(actionInEvent.id)
                actionInEvent.toEntity().apply {
                    eventId = eventDbId
                    clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(actionInEvent)
                    counterOperationConditionId = ((actionInEvent as? ChangeCounter)
                        ?.operationValue as? CounterOperationValue.ConditionPosition)
                        ?.conditionId?.let { scenarioUpdateState.getConditionDbId(it) }
                }
            }
        ).execute(
            addList = { added -> if (added.isEmpty()) emptyList() else actionDao.addActions(added) },
            updateList = { changed ->
                val dirty = diffChanged(changed, currentActionById)
                if (dirty.isNotEmpty()) actionDao.updateActions(dirty)
            },
            removeList = { removed ->
                if (removed.isNotEmpty()) actionDao.deleteActions(removed)
            },
            onSuccess = { addedMapping, added, updated, _ ->
                addedMapping.forEach { (domainId, dbId) ->
                    scenarioUpdateState.addActionIdMapping(domainId, dbId)
                }

                val existingActionIds = updated.map { it.id.databaseId }.toHashSet()
                updateActionsChildren(added + updated, existingActionIds)
            }
        )
    }

    private suspend fun updateActionsChildren(actions: List<Action>, existingActionIds: Set<Long>) {
        if (actions.isEmpty()) return
        val actionDao = database.actionDao()

        val intentActions = actions.filterIsInstance<Intent>()
        if (intentActions.isNotEmpty()) {
            val existingIds = intentActions.mapNotNull {
                val dbId = scenarioUpdateState.getActionDbId(it.id)
                dbId.takeIf { id -> id in existingActionIds }
            }
            val current = if (existingIds.isEmpty()) emptyList() else actionDao.getIntentExtrasForActions(existingIds)
            val currentById = current.associateBy { it.id }
            val extraOwner = HashMap<Identifier, Long>()
            val flatExtras = ArrayList<IntentExtra<out Any>>()
            intentActions.forEach { action ->
                val actionDbId = scenarioUpdateState.getActionDbId(action.id)
                action.extras.orEmpty().forEach { extra ->
                    extraOwner[extra.id] = actionDbId
                    flatExtras.add(extra)
                }
            }
            prepareDatabaseListUpdate(
                currentEntities = current,
                newItems = flatExtras,
                mappingClosure = { item ->
                    item.toEntity().apply { actionId = extraOwner.getValue(item.id) }
                }
            ).execute(
                addList = { added -> if (added.isEmpty()) emptyList() else actionDao.addIntentExtras(added) },
                updateList = { changed ->
                    val dirty = diffChanged(changed, currentById)
                    if (dirty.isNotEmpty()) actionDao.updateIntentExtras(dirty)
                },
                removeList = { removed ->
                    if (removed.isNotEmpty()) actionDao.deleteIntentExtras(removed)
                },
            )
        }

        val toggleActions = actions.filterIsInstance<ToggleEvent>()
        if (toggleActions.isNotEmpty()) {
            val existingIds = toggleActions.mapNotNull {
                val dbId = scenarioUpdateState.getActionDbId(it.id)
                dbId.takeIf { id -> id in existingActionIds }
            }
            val current = if (existingIds.isEmpty()) emptyList() else actionDao.getEventTogglesForActions(existingIds)
            val currentById = current.associateBy { it.id }
            val toggleOwner = HashMap<Identifier, Long>()
            val flatToggles = ArrayList<EventToggle>()
            toggleActions.forEach { action ->
                val actionDbId = scenarioUpdateState.getActionDbId(action.id)
                action.eventToggles.forEach { toggle ->
                    toggleOwner[toggle.id] = actionDbId
                    flatToggles.add(toggle)
                }
            }
            prepareDatabaseListUpdate(
                currentEntities = current,
                newItems = flatToggles,
                mappingClosure = { item ->
                    item.toEntity().apply {
                        actionId = toggleOwner.getValue(item.id)
                        toggleEventId = scenarioUpdateState.getEventDbId(item.targetEventId)
                    }
                }
            ).execute(
                addList = { added -> if (added.isEmpty()) emptyList() else actionDao.addEventToggles(added) },
                updateList = { changed ->
                    val dirty = diffChanged(changed, currentById)
                    if (dirty.isNotEmpty()) actionDao.updateEventToggles(dirty)
                },
                removeList = { removed ->
                    if (removed.isNotEmpty()) actionDao.deleteEventToggles(removed)
                },
            )
        }

        val splitActions = actions.filterIsInstance<SplitAction>()
        if (splitActions.isNotEmpty()) {
            val existingIds = splitActions.mapNotNull {
                val dbId = scenarioUpdateState.getActionDbId(it.id)
                dbId.takeIf { id -> id in existingActionIds }
            }
            val current = if (existingIds.isEmpty()) emptyList() else actionDao.getSplitActionItemsForActions(existingIds)
            val currentById = current.associateBy { it.id }
            val splitMeta = HashMap<Identifier, Pair<Long, Int>>()
            val flatSplits = ArrayList<Action>()
            splitActions.forEach { action ->
                val actionDbId = scenarioUpdateState.getActionDbId(action.id)
                action.subActions.forEachIndexed { priority, subAction ->
                    splitMeta[subAction.id] = actionDbId to priority
                    flatSplits.add(subAction)
                }
            }
            prepareDatabaseListUpdate(
                currentEntities = current,
                newItems = flatSplits,
                mappingClosure = { item ->
                    val (actionDbId, priority) = splitMeta.getValue(item.id)
                    item.toSplitItemEntity(actionDbId, priority).apply {
                        clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(item)
                    }
                }
            ).execute(
                addList = { added -> if (added.isEmpty()) emptyList() else actionDao.addSplitActionItems(added) },
                updateList = { changed ->
                    val dirty = diffChanged(changed, currentById)
                    if (dirty.isNotEmpty()) actionDao.updateSplitActionItems(dirty)
                },
                removeList = { removed ->
                    if (removed.isNotEmpty()) actionDao.deleteSplitActionItems(removed)
                },
            )
        }
    }

    private suspend fun updateCounters(scenarioDbId: Long, newCounters: List<Counter>) {
        val countersDao = database.countersDao()
        val currentByName = countersDao.getScenarioCounters(scenarioDbId)
            .associateBy { it.name }
            .toMutableMap()

        val toUpsert = ArrayList<CountersEntity>(newCounters.size)
        newCounters.forEach { counter ->
            val entity = counter.toEntity().copy(scenarioId = scenarioDbId)
            val existing = currentByName.remove(counter.counterName)
            if (existing == null || existing != entity) {
                toUpsert.add(entity)
            }
        }

        if (toUpsert.isNotEmpty()) countersDao.upsertCounters(toUpsert)
        if (currentByName.isNotEmpty()) countersDao.deleteCounters(currentByName.values.toList())
    }

    private fun <E : EntityWithId> diffChanged(
        updatedEntities: List<E>,
        existingById: Map<Long, E>,
    ): List<E> {
        if (updatedEntities.isEmpty()) return emptyList()
        return updatedEntities.filter { entity -> existingById[entity.id] != entity }
    }
}

private const val TAG = "ScenarioContentWriter"
