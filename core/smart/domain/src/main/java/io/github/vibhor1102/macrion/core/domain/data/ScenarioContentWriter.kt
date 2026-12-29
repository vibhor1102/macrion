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
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.toEntity
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toEntity
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toSplitItemEntity
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.toEntity
import io.github.vibhor1102.macrion.core.domain.model.condition.toEntity
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.counter.toEntity
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.toEntity

/**
 * Writes scenario graph changes inside the caller's Room transaction. Use one writer per save.
 *
 * [writeDelta] applies a minimal baseline-diffed [ScenarioSaveDelta] with zero reads on untouched
 * rows. [write] handles full-graph callers (copy/import and legacy updates) using chunked bulk
 * reads and entity diffing to avoid N+1 queries and unnecessary updates.
 */
internal class ScenarioContentWriter(private val database: ClickDatabase) {

    private val scenarioUpdateState = ScenarioUpdateState()
    private val removedConditionPaths = mutableListOf<String>()

    /** Apply only the rows changed in [delta]. Caller must already hold the scenario revision fence. */
    suspend fun writeDelta(delta: ScenarioSaveDelta): List<String> {
        val scenarioDbId = delta.scenarioId
        val eventDao = database.eventDao()
        val conditionDao = database.conditionDao()
        val actionDao = database.actionDao()
        val countersDao = database.countersDao()

        // 1. Insert new events and register temp event IDs -> DB IDs.
        if (delta.addedEvents.isNotEmpty()) {
            val entities = delta.addedEvents.map { it.toEntity().apply { scenarioId = scenarioDbId } }
            val insertedIds = eventDao.addEvents(entities)
            check(insertedIds.size == entities.size && insertedIds.all { it > 0 }) {
                "Room did not insert every new event"
            }
            insertedIds.forEachIndexed { index, dbId ->
                delta.addedEvents[index].getDomainId()?.let { domainId ->
                    scenarioUpdateState.addEventIdMapping(domainId, dbId)
                }
            }
        }

        // 2. Update modified event headers (name, priority, flags, etc.).
        if (delta.updatedEventHeaders.isNotEmpty()) {
            val entities = delta.updatedEventHeaders.map { it.toEntity().apply { scenarioId = scenarioDbId } }
            val updated = eventDao.updateEventsChecked(entities)
            check(updated == entities.size) {
                "Expected to update ${entities.size} events, updated $updated"
            }
        }

        // 3. Conditions FIRST (actions and split items can reference newly inserted conditions).
        val newConditionItems = mutableListOf<Pair<Long, io.github.vibhor1102.macrion.core.domain.model.condition.Condition>>()
        val updatedConditionEntities = mutableListOf<ConditionEntity>()

        for (event in delta.addedEvents) {
            val eventDbId = scenarioUpdateState.getEventDbId(event.id)
            for (condition in event.conditions) newConditionItems.add(eventDbId to condition)
        }
        for (childDelta in delta.eventChildDeltas) {
            for (condition in childDelta.addedConditions) newConditionItems.add(childDelta.eventDbId to condition)
            for (updatedCond in childDelta.updatedConditions) {
                updatedCond.previousImagePath?.let(removedConditionPaths::add)
                updatedConditionEntities.add(
                    updatedCond.condition
                        .copyForEvent(eventId = Identifier(databaseId = childDelta.eventDbId))
                        .toEntity(),
                )
            }
        }

        if (newConditionItems.isNotEmpty()) {
            val entities = newConditionItems.map { (eventDbId, condition) ->
                condition.copyForEvent(eventId = Identifier(databaseId = eventDbId)).toEntity()
            }
            val insertedIds = conditionDao.addConditions(entities)
            check(insertedIds.size == entities.size && insertedIds.all { it > 0 }) {
                "Room did not insert every new condition"
            }
            insertedIds.forEachIndexed { index, dbId ->
                newConditionItems[index].second.getDomainId()?.let { domainId ->
                    scenarioUpdateState.addConditionIdMapping(domainId, dbId)
                }
            }
        }
        if (updatedConditionEntities.isNotEmpty()) {
            val updated = conditionDao.updateConditionsChecked(updatedConditionEntities)
            check(updated == updatedConditionEntities.size) {
                "Expected to update ${updatedConditionEntities.size} conditions, updated $updated"
            }
        }

        // 4. Actions (resolve clickOnConditionId & counterOperationConditionId).
        val newActionItems = mutableListOf<Pair<Long, Action>>()
        val updatedActionEntities = mutableListOf<ActionEntity>()

        for (event in delta.addedEvents) {
            val eventDbId = scenarioUpdateState.getEventDbId(event.id)
            for (action in event.actions) newActionItems.add(eventDbId to action)
        }
        for (childDelta in delta.eventChildDeltas) {
            for (action in childDelta.addedActions) newActionItems.add(childDelta.eventDbId to action)
            for (action in childDelta.updatedActions) {
                updatedActionEntities.add(mapActionEntity(childDelta.eventDbId, action))
            }
        }

        if (newActionItems.isNotEmpty()) {
            val entities = newActionItems.map { (eventDbId, action) -> mapActionEntity(eventDbId, action) }
            val insertedIds = actionDao.addActions(entities)
            check(insertedIds.size == entities.size && insertedIds.all { it > 0 }) {
                "Room did not insert every new action"
            }
            insertedIds.forEachIndexed { index, dbId ->
                newActionItems[index].second.getDomainId()?.let { domainId ->
                    scenarioUpdateState.addActionIdMapping(domainId, dbId)
                }
            }
        }
        if (updatedActionEntities.isNotEmpty()) {
            val updated = actionDao.updateActionsChecked(updatedActionEntities)
            check(updated == updatedActionEntities.size) {
                "Expected to update ${updatedActionEntities.size} actions, updated $updated"
            }
        }

        // 5. Action children: intent extras, event toggles (repoint before deleting events!), split items.
        val addedExtras = mutableListOf<IntentExtraEntity>()
        val updatedExtras = mutableListOf<IntentExtraEntity>()
        val removedExtraIds = mutableListOf<Long>()

        val addedToggles = mutableListOf<EventToggleEntity>()
        val updatedToggles = mutableListOf<EventToggleEntity>()
        val removedToggleIds = mutableListOf<Long>()

        val addedSplitItems = mutableListOf<SplitActionItemEntity>()
        val updatedSplitItems = mutableListOf<SplitActionItemEntity>()
        val removedSplitItemIds = mutableListOf<Long>()

        for ((_, action) in newActionItems) {
            val actionDbId = scenarioUpdateState.getActionDbId(action.id)
            collectNewActionChildren(actionDbId, action, addedExtras, addedToggles, addedSplitItems)
        }
        for (childDelta in delta.eventChildDeltas) {
            for (actionDelta in childDelta.actionChildDeltas) {
                val actionDbId = actionDelta.actionDbId
                actionDelta.addedExtras.forEach { addedExtras.add(it.toEntity().apply { actionId = actionDbId }) }
                actionDelta.updatedExtras.forEach { updatedExtras.add(it.toEntity().apply { actionId = actionDbId }) }
                removedExtraIds.addAll(actionDelta.removedExtraIds)

                actionDelta.addedToggles.forEach { toggle ->
                    addedToggles.add(
                        toggle.toEntity().apply {
                            actionId = actionDbId
                            toggleEventId = scenarioUpdateState.getEventDbId(toggle.targetEventId)
                        },
                    )
                }
                actionDelta.updatedToggles.forEach { toggle ->
                    updatedToggles.add(
                        toggle.toEntity().apply {
                            actionId = actionDbId
                            toggleEventId = scenarioUpdateState.getEventDbId(toggle.targetEventId)
                        },
                    )
                }
                removedToggleIds.addAll(actionDelta.removedToggleIds)

                actionDelta.addedSplitItems.forEach { item ->
                    addedSplitItems.add(
                        item.action.toSplitItemEntity(actionDbId, item.priority).apply {
                            clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(item.action)
                        },
                    )
                }
                actionDelta.updatedSplitItems.forEach { item ->
                    updatedSplitItems.add(
                        item.action.toSplitItemEntity(actionDbId, item.priority).apply {
                            clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(item.action)
                        },
                    )
                }
                removedSplitItemIds.addAll(actionDelta.removedSplitItemIds)
            }
        }

        if (addedExtras.isNotEmpty()) {
            val ids = actionDao.addIntentExtras(addedExtras)
            check(ids.size == addedExtras.size && ids.all { it > 0 }) { "Room did not insert every intent extra" }
        }
        if (updatedExtras.isNotEmpty()) {
            val updated = actionDao.updateIntentExtrasChecked(updatedExtras)
            check(updated == updatedExtras.size) { "Expected to update ${updatedExtras.size} extras, updated $updated" }
        }
        if (removedExtraIds.isNotEmpty()) {
            actionDao.deleteIntentExtrasByIds(removedExtraIds)
        }

        if (addedToggles.isNotEmpty()) {
            val ids = actionDao.addEventToggles(addedToggles)
            check(ids.size == addedToggles.size && ids.all { it > 0 }) { "Room did not insert every event toggle" }
        }
        if (updatedToggles.isNotEmpty()) {
            val updated = actionDao.updateEventTogglesChecked(updatedToggles)
            check(updated == updatedToggles.size) { "Expected to update ${updatedToggles.size} toggles, updated $updated" }
        }
        if (removedToggleIds.isNotEmpty()) {
            actionDao.deleteEventTogglesByIds(removedToggleIds)
        }

        if (addedSplitItems.isNotEmpty()) {
            val ids = actionDao.addSplitActionItems(addedSplitItems)
            check(ids.size == addedSplitItems.size && ids.all { it > 0 }) { "Room did not insert every split item" }
        }
        if (updatedSplitItems.isNotEmpty()) {
            val updated = actionDao.updateSplitActionItemsChecked(updatedSplitItems)
            check(updated == updatedSplitItems.size) { "Expected to update ${updatedSplitItems.size} split items, updated $updated" }
        }
        if (removedSplitItemIds.isNotEmpty()) {
            actionDao.deleteSplitActionItemsByIds(removedSplitItemIds)
        }

        // 6. Delete removed actions and removed conditions.
        val removedActionIds = mutableListOf<Long>()
        val removedConditionIds = mutableListOf<Long>()
        for (childDelta in delta.eventChildDeltas) {
            removedActionIds.addAll(childDelta.removedActionIds)
            for (removed in childDelta.removedConditions) {
                removedConditionIds.add(removed.id)
                removed.imagePath?.let(removedConditionPaths::add)
            }
        }
        if (removedActionIds.isNotEmpty()) {
            actionDao.deleteActionsByIds(removedActionIds)
        }
        if (removedConditionIds.isNotEmpty()) {
            conditionDao.deleteConditionsByIds(removedConditionIds)
        }

        // 7. Delete removed events LAST (after surviving toggles have been repointed).
        if (delta.removedEventIds.isNotEmpty()) {
            removedConditionPaths += conditionDao.getEventImagePaths(delta.removedEventIds)
            val deleted = eventDao.deleteEventsByIds(scenarioDbId, delta.removedEventIds)
            check(deleted == delta.removedEventIds.size) {
                "Expected to delete ${delta.removedEventIds.size} events, deleted $deleted"
            }
        }

        // 8. Counters (reserve 1 bind parameter for scenarioId).
        if (delta.removedCounterNames.isNotEmpty()) {
            delta.removedCounterNames.chunked(SQLITE_MAX_BIND_PARAMETERS - 1).forEach { batch ->
                countersDao.deleteCounters(scenarioDbId, batch)
            }
        }
        val upsertedCounters = (delta.addedCounters + delta.updatedCounters).map {
            it.toEntity().copy(scenarioId = scenarioDbId)
        }
        if (upsertedCounters.isNotEmpty()) {
            countersDao.upsertCounters(upsertedCounters)
        }

        return removedConditionPaths.toList()
    }

    /** Full-graph writer for copy/import and legacy callers, using chunked bulk reads and entity diffing. */
    suspend fun write(scenarioId: Long, events: List<Event>, counters: List<Counter>): List<String> {
        updateEventsBulk(scenarioId, events)
        updateCountersBulk(scenarioId, counters)
        return removedConditionPaths.toList()
    }

    private data class ListDiff<Item : Identifiable, Entity : EntityWithId>(
        val toBeAdded: List<Pair<Item, Entity>>,
        val toBeUpdated: List<Pair<Item, Entity>>,
        val toBeRemoved: List<Entity>,
    )

    private inline fun <Item : Identifiable, Entity : EntityWithId> prepareDiff(
        currentEntities: Collection<Entity>,
        newItems: Collection<Item>,
        mappingClosure: (Item) -> Entity,
    ): ListDiff<Item, Entity> {
        val remainingById = currentEntities.associateByTo(linkedMapOf()) { it.id }
        val added = mutableListOf<Pair<Item, Entity>>()
        val updated = mutableListOf<Pair<Item, Entity>>()
        val seenIds = mutableSetOf<Identifier>()
        for (item in newItems) {
            val id = item.id
            check(seenIds.add(id)) { "A draft item appears more than once: $id" }
            if (id.isInDatabase()) {
                check(remainingById.remove(id.databaseId) != null) {
                    "Saved item ${id.databaseId} no longer belongs to this collection"
                }
            }
            val entity = mappingClosure(item)
            check(entity.id == id.databaseId) { "Mapping changed the database ID of draft item $id" }
            if (id.isInDatabase()) updated.add(item to entity)
            else added.add(item to entity)
        }
        return ListDiff(added, updated, remainingById.values.toList())
    }

    private suspend fun updateEventsBulk(scenarioDbId: Long, events: List<Event>) {
        Log.d(TAG, "Updating events in the database for scenario $scenarioDbId")
        val eventDao = database.eventDao()
        val currentEvents = eventDao.getEvents(scenarioDbId)
        val currentById = currentEvents.associateBy { it.id }

        val update = prepareDiff(
            currentEntities = currentEvents,
            newItems = events,
            mappingClosure = { event -> event.toEntity().apply { scenarioId = scenarioDbId } },
        )

        val changedEntities = update.toBeUpdated
            .map { it.second }
            .filter { entity -> currentById[entity.id] != entity }

        val insertedIds = if (update.toBeAdded.isNotEmpty()) {
            eventDao.addEvents(update.toBeAdded.map { it.second })
        } else emptyList()
        check(insertedIds.size == update.toBeAdded.size && insertedIds.all { it > 0 }) {
            "Room did not insert every new event"
        }
        insertedIds.forEachIndexed { index, dbId ->
            update.toBeAdded[index].first.getDomainId()?.let { domainId ->
                scenarioUpdateState.addEventIdMapping(domainId, dbId)
            }
        }

        if (changedEntities.isNotEmpty()) eventDao.updateEvent(changedEntities)

        val survivingEvents = update.toBeAdded.map { it.first } + update.toBeUpdated.map { it.first }
        val existingEventDbIds = update.toBeUpdated.map { it.second.id }

        updateEventsChildrenBulk(survivingEvents, existingEventDbIds)

        if (update.toBeRemoved.isNotEmpty()) {
            removedConditionPaths += database.conditionDao().getEventImagePaths(update.toBeRemoved.map { it.id })
            eventDao.deleteEvents(update.toBeRemoved)
        }
    }

    private suspend fun updateEventsChildrenBulk(events: List<Event>, existingEventDbIds: List<Long>) {
        val conditionDao = database.conditionDao()
        val actionDao = database.actionDao()

        // One batched SELECT for all existing events' conditions.
        val existingConditionsByEvent = if (existingEventDbIds.isNotEmpty()) {
            conditionDao.getConditionsForEvents(existingEventDbIds).groupBy { it.eventId }
        } else emptyMap()

        val allAddedConditions = mutableListOf<Pair<io.github.vibhor1102.macrion.core.domain.model.condition.Condition, ConditionEntity>>()
        val allChangedConditions = mutableListOf<ConditionEntity>()
        val allRemovedConditions = mutableListOf<ConditionEntity>()

        for (event in events) {
            val eventDbId = scenarioUpdateState.getEventDbId(event.id)
            val currentConditions = existingConditionsByEvent[eventDbId].orEmpty()
            val currentById = currentConditions.associateBy { it.id }
            val previousImagePaths = currentConditions.asSequence()
                .filter { it.type == ConditionType.ON_IMAGE_DETECTED }
                .mapNotNull { c -> c.path?.let { path -> c.id to path } }
                .toMap()

            val update = prepareDiff(
                currentEntities = currentConditions,
                newItems = event.conditions,
                mappingClosure = { condition ->
                    condition.copyForEvent(eventId = Identifier(databaseId = eventDbId)).toEntity()
                },
            )
            allAddedConditions.addAll(update.toBeAdded)
            for ((_, entity) in update.toBeUpdated) {
                if (currentById[entity.id] != entity) {
                    val prevPath = previousImagePaths[entity.id]
                    if (prevPath != null && (entity.path != prevPath || entity.type != ConditionType.ON_IMAGE_DETECTED)) {
                        removedConditionPaths += prevPath
                    }
                    allChangedConditions.add(entity)
                }
            }
            for (removed in update.toBeRemoved) {
                previousImagePaths[removed.id]?.let(removedConditionPaths::add)
                allRemovedConditions.add(removed)
            }
        }

        if (allAddedConditions.isNotEmpty()) {
            val insertedIds = conditionDao.addConditions(allAddedConditions.map { it.second })
            check(insertedIds.size == allAddedConditions.size && insertedIds.all { it > 0 }) {
                "Room did not insert every new condition"
            }
            insertedIds.forEachIndexed { index, dbId ->
                allAddedConditions[index].first.getDomainId()?.let { domainId ->
                    scenarioUpdateState.addConditionIdMapping(domainId, dbId)
                }
            }
        }
        if (allChangedConditions.isNotEmpty()) conditionDao.updateConditions(allChangedConditions)
        if (allRemovedConditions.isNotEmpty()) conditionDao.deleteConditions(allRemovedConditions)

        // One batched SELECT for all existing events' actions.
        val existingActionsByEvent = if (existingEventDbIds.isNotEmpty()) {
            actionDao.getActionsForEvents(existingEventDbIds).groupBy { it.eventId }
        } else emptyMap()

        val allAddedActions = mutableListOf<Pair<Action, ActionEntity>>()
        val allChangedActions = mutableListOf<ActionEntity>()
        val allRemovedActions = mutableListOf<ActionEntity>()
        val existingSurvivingActions = mutableListOf<Pair<Long, Action>>()
        val existingActionTypesById = HashMap<Long, ActionType>()

        for (event in events) {
            val eventDbId = scenarioUpdateState.getEventDbId(event.id)
            val currentActions = existingActionsByEvent[eventDbId].orEmpty()
            val currentById = currentActions.associateBy { it.id }

            val update = prepareDiff(
                currentEntities = currentActions,
                newItems = event.actions,
                mappingClosure = { action -> mapActionEntity(eventDbId, action) },
            )
            allAddedActions.addAll(update.toBeAdded)
            for ((item, entity) in update.toBeUpdated) {
                existingSurvivingActions.add(entity.id to item)
                currentById[entity.id]?.let { existing ->
                    existingActionTypesById[entity.id] = existing.type
                    if (existing != entity) allChangedActions.add(entity)
                }
            }
            allRemovedActions.addAll(update.toBeRemoved)
        }

        val addedSurvivingActions = mutableListOf<Pair<Long, Action>>()
        if (allAddedActions.isNotEmpty()) {
            val insertedIds = actionDao.addActions(allAddedActions.map { it.second })
            check(insertedIds.size == allAddedActions.size && insertedIds.all { it > 0 }) {
                "Room did not insert every new action"
            }
            insertedIds.forEachIndexed { index, dbId ->
                val action = allAddedActions[index].first
                action.getDomainId()?.let { domainId -> scenarioUpdateState.addActionIdMapping(domainId, dbId) }
                addedSurvivingActions.add(dbId to action)
            }
        }
        if (allChangedActions.isNotEmpty()) actionDao.updateActions(allChangedActions)
        if (allRemovedActions.isNotEmpty()) actionDao.deleteActions(allRemovedActions)

        updateActionsChildrenBulk(addedSurvivingActions, existingSurvivingActions, existingActionTypesById)
    }

    private suspend fun updateActionsChildrenBulk(
        addedActions: List<Pair<Long, Action>>,
        existingActions: List<Pair<Long, Action>>,
        existingActionTypesById: Map<Long, ActionType>,
    ) {
        val actionDao = database.actionDao()

        val addedExtras = mutableListOf<IntentExtraEntity>()
        val changedExtras = mutableListOf<IntentExtraEntity>()
        val removedExtras = mutableListOf<IntentExtraEntity>()

        val addedToggles = mutableListOf<EventToggleEntity>()
        val changedToggles = mutableListOf<EventToggleEntity>()
        val removedToggles = mutableListOf<EventToggleEntity>()

        val addedSplitItems = mutableListOf<SplitActionItemEntity>()
        val changedSplitItems = mutableListOf<SplitActionItemEntity>()
        val removedSplitItems = mutableListOf<SplitActionItemEntity>()

        for ((actionDbId, action) in addedActions) {
            collectNewActionChildren(actionDbId, action, addedExtras, addedToggles, addedSplitItems)
        }

        // Include BOTH previous DB type and new action subclass so replaced actions drop old child rows.
        val existingIntentIds = existingActions.mapNotNull { (id, a) ->
            if (a is Intent || existingActionTypesById[id] == ActionType.INTENT) id else null
        }
        val existingToggleIds = existingActions.mapNotNull { (id, a) ->
            if (a is ToggleEvent || existingActionTypesById[id] == ActionType.TOGGLE_EVENT) id else null
        }
        val existingSplitIds = existingActions.mapNotNull { (id, a) ->
            if (a is SplitAction || existingActionTypesById[id] == ActionType.SPLIT_ACTION) id else null
        }

        val extrasByAction = if (existingIntentIds.isNotEmpty()) {
            actionDao.getIntentExtrasForActions(existingIntentIds).groupBy { it.actionId }
        } else emptyMap()
        val togglesByAction = if (existingToggleIds.isNotEmpty()) {
            actionDao.getEventTogglesForActions(existingToggleIds).groupBy { it.actionId }
        } else emptyMap()
        val splitsByAction = if (existingSplitIds.isNotEmpty()) {
            actionDao.getSplitActionItemsForActions(existingSplitIds).groupBy { it.actionId }
        } else emptyMap()

        for ((actionDbId, action) in existingActions) {
            // Intent extras
            val currentExtras = extrasByAction[actionDbId].orEmpty()
            if (action is Intent) {
                val currentById = currentExtras.associateBy { it.id }
                val update = prepareDiff(currentExtras, action.extras.orEmpty()) { item ->
                    item.toEntity().apply { actionId = actionDbId }
                }
                addedExtras.addAll(update.toBeAdded.map { it.second })
                changedExtras.addAll(update.toBeUpdated.map { it.second }.filter { currentById[it.id] != it })
                removedExtras.addAll(update.toBeRemoved)
            } else if (currentExtras.isNotEmpty()) {
                removedExtras.addAll(currentExtras)
            }

            // Event toggles (ignore hidden individual toggles when toggleAll is enabled)
            val currentToggles = togglesByAction[actionDbId].orEmpty()
            if (action is ToggleEvent && !action.toggleAll) {
                val currentById = currentToggles.associateBy { it.id }
                val update = prepareDiff(currentToggles, action.eventToggles) { item ->
                    item.toEntity().apply {
                        actionId = actionDbId
                        toggleEventId = scenarioUpdateState.getEventDbId(item.targetEventId)
                    }
                }
                addedToggles.addAll(update.toBeAdded.map { it.second })
                changedToggles.addAll(update.toBeUpdated.map { it.second }.filter { currentById[it.id] != it })
                removedToggles.addAll(update.toBeRemoved)
            } else if (currentToggles.isNotEmpty()) {
                removedToggles.addAll(currentToggles)
            }

            // Split action sub-items
            val currentSplits = splitsByAction[actionDbId].orEmpty()
            if (action is SplitAction) {
                val currentById = currentSplits.associateBy { it.id }
                val indexById = HashMap<Identifier, Int>(action.subActions.size)
                action.subActions.forEachIndexed { idx, sub -> indexById[sub.id] = idx }
                val update = prepareDiff(currentSplits, action.subActions) { item ->
                    item.toSplitItemEntity(actionDbId, indexById.getValue(item.id)).apply {
                        clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(item)
                    }
                }
                addedSplitItems.addAll(update.toBeAdded.map { it.second })
                changedSplitItems.addAll(update.toBeUpdated.map { it.second }.filter { currentById[it.id] != it })
                removedSplitItems.addAll(update.toBeRemoved)
            } else if (currentSplits.isNotEmpty()) {
                removedSplitItems.addAll(currentSplits)
            }
        }

        if (addedExtras.isNotEmpty()) actionDao.addIntentExtras(addedExtras)
        if (changedExtras.isNotEmpty()) actionDao.updateIntentExtras(changedExtras)
        if (removedExtras.isNotEmpty()) actionDao.deleteIntentExtras(removedExtras)

        if (addedToggles.isNotEmpty()) actionDao.addEventToggles(addedToggles)
        if (changedToggles.isNotEmpty()) actionDao.updateEventToggles(changedToggles)
        if (removedToggles.isNotEmpty()) actionDao.deleteEventToggles(removedToggles)

        if (addedSplitItems.isNotEmpty()) actionDao.addSplitActionItems(addedSplitItems)
        if (changedSplitItems.isNotEmpty()) actionDao.updateSplitActionItems(changedSplitItems)
        if (removedSplitItems.isNotEmpty()) actionDao.deleteSplitActionItems(removedSplitItems)
    }

    private suspend fun updateCountersBulk(scenarioDbId: Long, newCounters: List<Counter>) {
        val countersDao = database.countersDao()
        val currentByName = HashMap<String, CountersEntity>()
        for (counter in countersDao.getScenarioCounters(scenarioDbId)) {
            currentByName[counter.name] = counter
        }

        val toUpsert = mutableListOf<CountersEntity>()
        for (counter in newCounters) {
            val entity = counter.toEntity().copy(scenarioId = scenarioDbId)
            val existing = currentByName.remove(counter.counterName)
            if (existing == null || existing != entity) toUpsert.add(entity)
        }

        if (currentByName.isNotEmpty()) {
            currentByName.keys.toList().chunked(SQLITE_MAX_BIND_PARAMETERS - 1).forEach { batch ->
                countersDao.deleteCounters(scenarioDbId, batch)
            }
        }
        if (toUpsert.isNotEmpty()) countersDao.upsertCounters(toUpsert)
    }

    private fun mapActionEntity(eventDbId: Long, action: Action): ActionEntity =
        action.toEntity().apply {
            eventId = eventDbId
            clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(action)
            counterOperationConditionId = ((action as? ChangeCounter)
                ?.operationValue as? CounterOperationValue.ConditionPosition)
                ?.conditionId?.let { scenarioUpdateState.getConditionDbId(it) }
        }

    private fun collectNewActionChildren(
        actionDbId: Long,
        action: Action,
        addedExtras: MutableList<IntentExtraEntity>,
        addedToggles: MutableList<EventToggleEntity>,
        addedSplitItems: MutableList<SplitActionItemEntity>,
    ) {
        when (action) {
            is Intent -> action.extras.orEmpty().forEach {
                addedExtras.add(it.toEntity().apply { actionId = actionDbId })
            }
            is ToggleEvent -> if (!action.toggleAll) {
                action.eventToggles.forEach {
                    addedToggles.add(
                        it.toEntity().apply {
                            actionId = actionDbId
                            toggleEventId = scenarioUpdateState.getEventDbId(it.targetEventId)
                        },
                    )
                }
            }
            is SplitAction -> action.subActions.forEachIndexed { idx, item ->
                addedSplitItems.add(
                    item.toSplitItemEntity(actionDbId, idx).apply {
                        clickOnConditionId = scenarioUpdateState.getClickOnConditionDatabaseId(item)
                    },
                )
            }
            else -> Unit
        }
    }
}

private const val SQLITE_MAX_BIND_PARAMETERS = 999
private const val TAG = "ScenarioContentWriter"
