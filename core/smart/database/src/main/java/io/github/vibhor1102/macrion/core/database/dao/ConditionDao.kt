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
import io.github.vibhor1102.macrion.core.database.CONDITION_TABLE

import io.github.vibhor1102.macrion.core.database.EVENT_TABLE
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionLabelRow
import io.github.vibhor1102.macrion.core.database.entity.ConditionType

import kotlinx.coroutines.flow.Flow

private const val SQLITE_MAX_BIND_PARAMETERS = 999

/** Allows to access the conditions in the database. */
@Dao
abstract class ConditionDao {

    /**
     * Get all conditions from all events.
     *
     * @return the list containing all conditions.
     */
    @Query("SELECT * FROM $CONDITION_TABLE")
    abstract fun getAllConditions(): Flow<List<ConditionEntity>>

    @Query("SELECT * FROM $CONDITION_TABLE WHERE type IN ('ON_IMAGE_DETECTED', 'ON_COLOR_DETECTED', 'ON_TEXT_DETECTED', 'ON_NUMBER_DETECTED')")
    abstract fun observeScreenConditions(): Flow<List<ConditionEntity>>

    @Query("SELECT * FROM $CONDITION_TABLE WHERE type IN ('ON_BROADCAST_RECEIVED', 'ON_COUNTER_REACHED', 'ON_TIMER_REACHED')")
    abstract fun observeTriggerConditions(): Flow<List<ConditionEntity>>

    @Query("""
        SELECT DISTINCT conditions.text_alphabet
        FROM $CONDITION_TABLE AS conditions
        INNER JOIN $EVENT_TABLE AS events ON conditions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type = 'IMAGE_EVENT'
            AND conditions.type = 'ON_TEXT_DETECTED'
    """)
    abstract fun observeScenarioOCRAlphabets(scenarioId: Long): Flow<List<String?>>

    /** Canonical (eventId, priority, id) order avoids per-event sorting in flat scenario load. */
    @Query("""
        SELECT conditions.*
        FROM $CONDITION_TABLE AS conditions
        INNER JOIN $EVENT_TABLE AS events ON conditions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY conditions.eventId, conditions.priority, conditions.id
    """)
    abstract suspend fun getScenarioConditions(scenarioId: Long): List<ConditionEntity>

    @Query("""
        SELECT conditions.*
        FROM $CONDITION_TABLE AS conditions
        INNER JOIN $EVENT_TABLE AS events ON conditions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY conditions.eventId, conditions.id
    """)
    abstract fun observeScenarioConditions(scenarioId: Long): Flow<List<ConditionEntity>>

    @Query("""
        SELECT conditions.id, conditions.eventId, conditions.name
        FROM $CONDITION_TABLE AS conditions
        INNER JOIN $EVENT_TABLE AS events ON conditions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND events.type IN ('IMAGE_EVENT', 'TRIGGER_EVENT')
        ORDER BY conditions.eventId, conditions.id
    """)
    abstract fun observeScenarioConditionLabels(scenarioId: Long): Flow<List<ConditionLabelRow>>

    /**
     * Get the list of conditions for a given event.
     *
     * @param eventId the identifier of the event to get the conditions from.
     * @return the list of conditions for the event.
     */
    @Query("SELECT * FROM $CONDITION_TABLE WHERE eventId=:eventId ORDER BY priority")
    abstract suspend fun getConditions(eventId: Long): List<ConditionEntity>

    @Query("SELECT COUNT(*) $LEGACY_IMAGE_CONDITIONS")
    abstract fun observeLegacyImageConditionCount(): Flow<Int>

    /**
     * Get the list of image conditions that uses the legacy image format
     * @return the list of legacy conditions.
     */
    @Query("SELECT * $LEGACY_IMAGE_CONDITIONS")
    abstract suspend fun getLegacyImageConditions(): List<ConditionEntity>

    @Query("SELECT DISTINCT path FROM $CONDITION_TABLE WHERE eventId IN (:eventIds) AND type='ON_IMAGE_DETECTED' AND path IS NOT NULL")
    protected abstract suspend fun getEventImagePathBatch(eventIds: List<Long>): List<String>

    @Transaction
    open suspend fun getEventImagePaths(eventIds: List<Long>): Set<String> = buildSet {
        eventIds.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getEventImagePathBatch(batch))
        }
    }

    @Query("SELECT DISTINCT path FROM $CONDITION_TABLE WHERE path IN (:paths) AND type='ON_IMAGE_DETECTED'")
    protected abstract suspend fun getReferencedImagePathBatch(paths: List<String>): List<String>

    @Transaction
    open suspend fun getReferencedImagePaths(paths: List<String>): Set<String> = buildSet {
        paths.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getReferencedImagePathBatch(batch))
        }
    }

    /**
     * Get the name of a condition by its identifier.
     *
     * @param conditionId the identifier of the condition.
     * @return the name of the condition, or null if not found.
     */
    @Query("SELECT name FROM $CONDITION_TABLE WHERE id=:conditionId")
    abstract suspend fun getConditionName(conditionId: Long): String?

    @Query("SELECT EXISTS(SELECT 1 FROM $CONDITION_TABLE WHERE type IN ('ON_BROADCAST_RECEIVED', 'ON_COUNTER_REACHED', 'ON_TIMER_REACHED'))")
    abstract fun observeHasTriggerConditions(): Flow<Boolean>

    /**
     * Add conditions to the database.
     * @param conditions the conditions to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addConditions(conditions: List<ConditionEntity>): List<Long>

    /** Update only the image path of conditions that still reference this legacy file. */
    @Query("UPDATE $CONDITION_TABLE SET path = :newPath WHERE type = 'ON_IMAGE_DETECTED' AND path = :oldPath")
    abstract suspend fun replaceImageConditionPath(oldPath: String, newPath: String)

    /**
     * Update a condition in the database.
     * @param condition the condition to be updated.
     */
    @Update
    abstract suspend fun updateCondition(condition: ConditionEntity)

    /**
     * Update a condition in the database.
     * @param conditions the condition to be updated.
     */
    @Query("SELECT * FROM $CONDITION_TABLE WHERE eventId IN (:eventIds) ORDER BY eventId, priority")
    protected abstract suspend fun getConditionsForEventsBatch(eventIds: List<Long>): List<ConditionEntity>

    @Transaction
    open suspend fun getConditionsForEvents(eventIds: List<Long>): List<ConditionEntity> = buildList {
        eventIds.chunked(SQLITE_MAX_BIND_PARAMETERS).forEach { batch ->
            addAll(getConditionsForEventsBatch(batch))
        }
    }

    @Update
    abstract suspend fun updateConditions(conditions: List<ConditionEntity>)

    @Update
    abstract suspend fun updateConditionsChecked(conditions: List<ConditionEntity>): Int

    /**
     * Delete a list of conditions in the database.
     * @param conditions the conditions to be removed.
     */
    @Delete
    abstract suspend fun deleteConditions(conditions: List<ConditionEntity>)

    @Query("DELETE FROM $CONDITION_TABLE WHERE id IN (:conditionIds)")
    protected abstract suspend fun deleteConditionsByIdsBatch(conditionIds: List<Long>): Int

    @Transaction
    open suspend fun deleteConditionsByIds(conditionIds: List<Long>): Int =
        conditionIds.chunked(SQLITE_MAX_BIND_PARAMETERS).sumOf { batch ->
            deleteConditionsByIdsBatch(batch)
        }
}

private const val LEGACY_IMAGE_CONDITIONS =
    "FROM $CONDITION_TABLE WHERE type='ON_IMAGE_DETECTED' AND path IS NOT NULL AND path NOT LIKE '%.png'"
