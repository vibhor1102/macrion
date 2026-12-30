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

import io.github.vibhor1102.macrion.core.database.EVENT_TABLE
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventLabelRow
import io.github.vibhor1102.macrion.core.database.entity.EventProjectionRow

import kotlinx.coroutines.flow.Flow

/** Allows to access and edit the events in the database. */
@Dao
abstract class EventDao {

    /**
     * Get the list of events for a scenario ordered by priority.
     *
     * @param scenarioId the identifier of the scenario to get the events from.
     * @return the flow on the list of events.
     */
    @Query("SELECT * FROM $EVENT_TABLE WHERE scenario_id=:scenarioId ORDER BY priority")
    abstract suspend fun getEvents(scenarioId: Long): List<EventEntity>

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM $EVENT_TABLE
            WHERE scenario_id = :scenarioId AND enabled_on_start = 1 AND type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        )
    """)
    abstract fun observeHasEnabledStartEvent(scenarioId: Long): Flow<Boolean>

    @Transaction
    @Query("SELECT * FROM $EVENT_TABLE WHERE id=:eventId AND scenario_id=:scenarioId")
    abstract suspend fun getCompleteEvent(scenarioId: Long, eventId: Long): CompleteEventEntity?

    @Transaction
    @Query("$SELECT_SCENARIO_EVENTS")
    abstract suspend fun getCompleteEvents(scenarioId: Long): List<CompleteEventEntity>

    @Transaction
    @Query("$SELECT_SCENARIO_EVENTS")
    abstract fun observeCompleteEvents(scenarioId: Long): Flow<List<CompleteEventEntity>>

    /**
     * Get the list of image events from all scenarios.
     * @return the flow on the list of events.
     */
    @Transaction
    @Query("SELECT * FROM $EVENT_TABLE WHERE type='IMAGE_EVENT' ORDER BY name")
    abstract fun getAllScreenEventsFlow(): Flow<List<CompleteEventEntity>>

    /**
     * Get the list of complete events for a scenario ordered by priority.
     *
     * @param scenarioId the identifier of the scenario to get the events from.
     * @return the flow on the list of complete events.
     */
    @Transaction
    @Query("SELECT * FROM $EVENT_TABLE WHERE scenario_id=:scenarioId AND type='IMAGE_EVENT' ORDER BY priority")
    abstract fun getCompleteScreenEventsFlow(scenarioId: Long): Flow<List<CompleteEventEntity>>

    /**
     * Get the list of trigger events from all scenarios.
     * @return the flow on the list of events.
     */
    @Transaction
    @Query("SELECT * FROM $EVENT_TABLE WHERE type='TRIGGER_EVENT' ORDER BY name")
    abstract fun getAllTriggerEventsFlow(): Flow<List<CompleteEventEntity>>

    @Query("SELECT id, name FROM $EVENT_TABLE WHERE scenario_id=:scenarioId AND type='IMAGE_EVENT' ORDER BY priority")
    abstract fun observeScreenEventLabels(scenarioId: Long): Flow<List<EventLabelRow>>

    @Query("SELECT id, name FROM $EVENT_TABLE WHERE scenario_id=:scenarioId AND type='TRIGGER_EVENT' ORDER BY name")
    abstract fun observeTriggerEventLabels(scenarioId: Long): Flow<List<EventLabelRow>>

    @Query("SELECT id, type, name, priority FROM $EVENT_TABLE WHERE scenario_id=:scenarioId AND type IN ('IMAGE_EVENT', 'TRIGGER_EVENT') ORDER BY priority")
    abstract fun observeScenarioEventProjections(scenarioId: Long): Flow<List<EventProjectionRow>>

    @Query("SELECT * FROM $EVENT_TABLE WHERE scenario_id=:scenarioId AND type IN ('IMAGE_EVENT', 'TRIGGER_EVENT') ORDER BY priority")
    abstract suspend fun getScenarioEvents(scenarioId: Long): List<EventEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM $EVENT_TABLE WHERE type='IMAGE_EVENT')")
    abstract fun observeHasScreenEvents(): Flow<Boolean>

    @Query("SELECT EXISTS(SELECT 1 FROM $EVENT_TABLE WHERE type='TRIGGER_EVENT')")
    abstract fun observeHasTriggerEvents(): Flow<Boolean>

    /**
     * Get the name of an event by its identifier.
     *
     * @param eventId the identifier of the event.
     * @return the name of the event, or null if not found.
     */
    @Query("SELECT name FROM $EVENT_TABLE WHERE id=:eventId")
    abstract suspend fun getEventName(eventId: Long): String?

    /**
     * Add a list of events to the database.
     * @param events the events to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addEvents(events: List<EventEntity>): List<Long>

    /**
     * Update a list of events in the database.
     * @param events the events to be updated.
     */
    @Update
    abstract suspend fun updateEvent(events: List<EventEntity>)

    @Update
    abstract suspend fun updateEventsChecked(events: List<EventEntity>): Int

    @Query("UPDATE $EVENT_TABLE SET priority = :priority WHERE id = :eventId AND scenario_id = :scenarioId")
    abstract suspend fun updateEventPriority(scenarioId: Long, eventId: Long, priority: Int): Int

    @Query("DELETE FROM $EVENT_TABLE WHERE scenario_id = :scenarioId AND id IN (:eventIds)")
    protected abstract suspend fun deleteEventsByIdsBatch(scenarioId: Long, eventIds: List<Long>): Int

    @Transaction
    open suspend fun deleteEventsByIds(scenarioId: Long, eventIds: List<Long>): Int =
        eventIds.chunked(SQLITE_MAX_BIND_PARAMETERS - 1).sumOf { batch ->
            deleteEventsByIdsBatch(scenarioId, batch)
        }

    /**
     * Delete an event list from the database.
     * Actions and conditions of this event will be deleted as well due to the CASCADE action on event deletion.
     *
     * @param events the events to be deleted
     */
    @Delete
    abstract suspend fun deleteEvents(events: List<EventEntity>)
}

private const val SQLITE_MAX_BIND_PARAMETERS = 999

private const val SELECT_SCENARIO_EVENTS =
    "SELECT * FROM $EVENT_TABLE WHERE scenario_id=:scenarioId AND type IN ('IMAGE_EVENT', 'TRIGGER_EVENT') ORDER BY priority"
