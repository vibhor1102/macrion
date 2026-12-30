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
package io.github.vibhor1102.macrion.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update

import io.github.vibhor1102.macrion.core.database.ACTION_TABLE
import io.github.vibhor1102.macrion.core.database.EVENT_TABLE
import io.github.vibhor1102.macrion.core.database.EVENT_TOGGLE_TABLE
import io.github.vibhor1102.macrion.core.database.INTENT_EXTRA_TABLE
import io.github.vibhor1102.macrion.core.database.SPLIT_ACTION_ITEM_TABLE
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionTypeRow
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.ExternalActionNameRow
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity

import kotlinx.coroutines.flow.Flow

/** Allows to access the actions in the database. */
@Dao
abstract class ActionDao {

    /**
     * Get all actions from all events.
     *
     * @return the list containing all actions.
     */
    @Transaction
    @Query("SELECT * FROM $ACTION_TABLE ORDER BY name")
    abstract fun getAllActions(): Flow<List<CompleteActionEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM $ACTION_TABLE)")
    abstract fun observeHasActions(): Flow<Boolean>

    @Query("""
        SELECT DISTINCT eventId, external_action_name
        FROM $ACTION_TABLE
        WHERE type = 'EXTERNAL_ACTION'
            AND external_action_name IS NOT NULL
            AND TRIM(external_action_name) != ''
    """)
    abstract fun observeExternalActionNameRefs(): Flow<List<ExternalActionNameRow>>

    @Query("""
        SELECT actions.eventId, actions.type
        FROM $ACTION_TABLE AS actions
        INNER JOIN $EVENT_TABLE AS events ON actions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY actions.eventId, actions.priority, actions.id
    """)
    abstract fun observeScenarioActionTypes(scenarioId: Long): Flow<List<ActionTypeRow>>

    @Query("""
        SELECT actions.*
        FROM $ACTION_TABLE AS actions
        INNER JOIN $EVENT_TABLE AS events ON actions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY actions.eventId, actions.priority, actions.id
    """)
    abstract suspend fun getScenarioActions(scenarioId: Long): List<ActionEntity>

    @Query("""
        SELECT extras.*
        FROM $INTENT_EXTRA_TABLE AS extras
        INNER JOIN $ACTION_TABLE AS actions ON extras.action_id = actions.id
        INNER JOIN $EVENT_TABLE AS events ON actions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY extras.action_id, extras.id
    """)
    abstract suspend fun getScenarioIntentExtras(scenarioId: Long): List<IntentExtraEntity>

    @Query("""
        SELECT toggles.*
        FROM $EVENT_TOGGLE_TABLE AS toggles
        INNER JOIN $ACTION_TABLE AS actions ON toggles.action_id = actions.id
        INNER JOIN $EVENT_TABLE AS events ON actions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY toggles.action_id, toggles.id
    """)
    abstract suspend fun getScenarioEventToggles(scenarioId: Long): List<EventToggleEntity>

    @Query("""
        SELECT items.*
        FROM $SPLIT_ACTION_ITEM_TABLE AS items
        INNER JOIN $ACTION_TABLE AS actions ON items.action_id = actions.id
        INNER JOIN $EVENT_TABLE AS events ON actions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY items.action_id, items.priority, items.id
    """)
    abstract suspend fun getScenarioSplitActionItems(scenarioId: Long): List<SplitActionItemEntity>

    /**
     * Get the action rows for an event, ordered by priority.
     *
     * @param eventId the identifier of the event to get the actions from.
     */
    @Query("SELECT * FROM $ACTION_TABLE WHERE eventId=:eventId ORDER BY priority")
    abstract suspend fun getActions(eventId: Long): List<ActionEntity>

    /**
     * Get the list of intent extras for a given action.
     *
     * @param actionId the identifier of the action to get the intent extras from.
     * @return the list of intent extras for the action.
     */
    @Query("SELECT * FROM $INTENT_EXTRA_TABLE WHERE action_id=:actionId ORDER BY id")
    abstract suspend fun getIntentExtras(actionId: Long): List<IntentExtraEntity>

    /**
     * Get the list of events toggles for a given action.
     *
     * @param actionId the identifier of the action to get the event toggles from.
     * @return the list of event toggles for the action.
     */
    @Query("SELECT * FROM $EVENT_TOGGLE_TABLE WHERE action_id=:actionId ORDER BY id")
    abstract suspend fun getEventsToggles(actionId: Long): List<EventToggleEntity>

    /**
     * Add a list of action to the database.
     * @param actions the actions to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addActions(actions: List<ActionEntity>): List<Long>

    /**
     * Add a list of intent extras to the database.
     * @param intentExtras the intent extras to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addIntentExtras(intentExtras: List<IntentExtraEntity>): List<Long>

    /**
     * Add a list of event toggle to the database.
     * @param eventToggles the event toggles to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addEventToggles(eventToggles: List<EventToggleEntity>): List<Long>

    /**
     * Update a list of action to the database.
     * @param actions the actions to be updated.
     */
    @Update
    abstract suspend fun updateActions(actions: List<ActionEntity>)

    @Update
    abstract suspend fun updateActionsChecked(actions: List<ActionEntity>): Int

    @Update
    abstract suspend fun updateIntentExtras(extras: List<IntentExtraEntity>)

    @Update
    abstract suspend fun updateIntentExtrasChecked(extras: List<IntentExtraEntity>): Int

    @Update
    abstract suspend fun updateEventToggles(eventToggles: List<EventToggleEntity>)

    @Update
    abstract suspend fun updateEventTogglesChecked(eventToggles: List<EventToggleEntity>): Int

    @Delete
    abstract suspend fun deleteActions(actions: List<ActionEntity>)

    @Query("DELETE FROM $ACTION_TABLE WHERE id IN (:actionIds)")
    protected abstract suspend fun deleteActionsByIdsBatch(actionIds: List<Long>): Int

    @Transaction
    open suspend fun deleteActionsByIds(actionIds: List<Long>): Int =
        actionIds.chunked(SQLITE_MAX_BIND_PARAMETERS).sumOf { batch ->
            deleteActionsByIdsBatch(batch)
        }

    @Delete
    abstract suspend fun deleteIntentExtras(extras: List<IntentExtraEntity>)

    @Query("DELETE FROM $INTENT_EXTRA_TABLE WHERE id IN (:extraIds)")
    protected abstract suspend fun deleteIntentExtrasByIdsBatch(extraIds: List<Long>): Int

    @Transaction
    open suspend fun deleteIntentExtrasByIds(extraIds: List<Long>): Int =
        extraIds.chunked(SQLITE_MAX_BIND_PARAMETERS).sumOf { batch ->
            deleteIntentExtrasByIdsBatch(batch)
        }

    @Delete
    abstract suspend fun deleteEventToggles(eventToggles: List<EventToggleEntity>)

    @Query("DELETE FROM $EVENT_TOGGLE_TABLE WHERE id IN (:toggleIds)")
    protected abstract suspend fun deleteEventTogglesByIdsBatch(toggleIds: List<Long>): Int

    @Transaction
    open suspend fun deleteEventTogglesByIds(toggleIds: List<Long>): Int =
        toggleIds.chunked(SQLITE_MAX_BIND_PARAMETERS).sumOf { batch ->
            deleteEventTogglesByIdsBatch(batch)
        }

    @Query("SELECT * FROM $ACTION_TABLE WHERE eventId IN (:eventIds) ORDER BY eventId, priority")
    protected abstract suspend fun getActionsForEventsBatch(eventIds: List<Long>): List<ActionEntity>

    @Transaction
    open suspend fun getActionsForEvents(eventIds: List<Long>): List<ActionEntity> = buildList {
        eventIds.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getActionsForEventsBatch(batch))
        }
    }

    @Query("SELECT * FROM $INTENT_EXTRA_TABLE WHERE action_id IN (:actionIds) ORDER BY action_id, id")
    protected abstract suspend fun getIntentExtrasForActionsBatch(actionIds: List<Long>): List<IntentExtraEntity>

    @Transaction
    open suspend fun getIntentExtrasForActions(actionIds: List<Long>): List<IntentExtraEntity> = buildList {
        actionIds.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getIntentExtrasForActionsBatch(batch))
        }
    }

    @Query("SELECT * FROM $EVENT_TOGGLE_TABLE WHERE action_id IN (:actionIds) ORDER BY action_id, id")
    protected abstract suspend fun getEventTogglesForActionsBatch(actionIds: List<Long>): List<EventToggleEntity>

    @Transaction
    open suspend fun getEventTogglesForActions(actionIds: List<Long>): List<EventToggleEntity> = buildList {
        actionIds.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getEventTogglesForActionsBatch(batch))
        }
    }

    @Query("SELECT * FROM $SPLIT_ACTION_ITEM_TABLE WHERE action_id IN (:actionIds) ORDER BY action_id, priority, id")
    protected abstract suspend fun getSplitActionItemsForActionsBatch(actionIds: List<Long>): List<SplitActionItemEntity>

    @Transaction
    open suspend fun getSplitActionItemsForActions(actionIds: List<Long>): List<SplitActionItemEntity> = buildList {
        actionIds.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getSplitActionItemsForActionsBatch(batch))
        }
    }

    @Query("SELECT * FROM $SPLIT_ACTION_ITEM_TABLE WHERE action_id=:actionId ORDER BY priority, id")
    abstract suspend fun getSplitActionItems(actionId: Long): List<SplitActionItemEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addSplitActionItems(splitItems: List<SplitActionItemEntity>): List<Long>

    @Update
    abstract suspend fun updateSplitActionItems(splitItems: List<SplitActionItemEntity>)

    @Update
    abstract suspend fun updateSplitActionItemsChecked(splitItems: List<SplitActionItemEntity>): Int

    @Delete
    abstract suspend fun deleteSplitActionItems(splitItems: List<SplitActionItemEntity>)

    @Query("DELETE FROM $SPLIT_ACTION_ITEM_TABLE WHERE id IN (:itemIds)")
    protected abstract suspend fun deleteSplitActionItemsByIdsBatch(itemIds: List<Long>): Int

    @Transaction
    open suspend fun deleteSplitActionItemsByIds(itemIds: List<Long>): Int =
        itemIds.chunked(SQLITE_MAX_BIND_PARAMETERS).sumOf { batch ->
            deleteSplitActionItemsByIdsBatch(batch)
        }
}

private const val SQLITE_MAX_BIND_PARAMETERS = 999