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
package io.github.vibhor1102.macrion.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import io.github.vibhor1102.macrion.core.database.CONDITION_TABLE
import io.github.vibhor1102.macrion.core.database.EVENT_TABLE
import io.github.vibhor1102.macrion.core.database.SCENARIO_USAGE_TABLE

import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioOverviewEventProjection
import io.github.vibhor1102.macrion.core.database.entity.ScenarioOverviewRow
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioSummaryRow

import kotlinx.coroutines.flow.Flow

/** Allows to access and edit the scenario in the database. */
@Dao
interface ScenarioDao {

    @Transaction
    @Query("$SELECT_SCENARIO_SUMMARY ORDER BY scenario.name ASC")
    fun getScenarioSummaries(): Flow<List<ScenarioSummaryRow>>

    @Transaction
    @Query("SELECT * FROM scenario_table ORDER BY name ASC")
    fun getScenarioOverviews(): Flow<List<ScenarioOverviewRow>>

    @Query(
        """
        SELECT
            e.scenario_id AS scenario_id,
            e.id AS event_id,
            e.name AS event_name,
            e.type AS event_type,
            e.priority AS event_priority,
            (SELECT COUNT(*) FROM action_table a WHERE a.eventId = e.id) AS action_count,
            CASE
                WHEN e.type = 'IMAGE_EVENT' THEN (
                    SELECT COUNT(*) FROM condition_table c
                    WHERE c.eventId = e.id
                      AND c.type IN ('ON_IMAGE_DETECTED', 'ON_COLOR_DETECTED', 'ON_TEXT_DETECTED', 'ON_NUMBER_DETECTED')
                )
                ELSE 0
            END AS screen_condition_count,
            CASE
                WHEN e.type = 'IMAGE_EVENT' THEN (
                    SELECT c.id FROM condition_table c
                    WHERE c.eventId = e.id
                      AND c.type IN ('ON_IMAGE_DETECTED', 'ON_COLOR_DETECTED', 'ON_TEXT_DETECTED', 'ON_NUMBER_DETECTED')
                    ORDER BY c.priority ASC, c.id ASC
                    LIMIT 1
                )
                ELSE NULL
            END AS first_screen_condition_id
        FROM $EVENT_TABLE e
        ORDER BY e.scenario_id ASC, e.priority ASC, e.id ASC
        """
    )
    suspend fun getScenarioOverviewEventProjections(): List<ScenarioOverviewEventProjection>

    @Query("SELECT * FROM $CONDITION_TABLE WHERE id IN (:conditionIds)")
    suspend fun getConditionsByIds(conditionIds: List<Long>): List<ConditionEntity>

    @Query("SELECT COUNT(*) FROM scenario_table")
    fun observeScenarioCount(): Flow<Int>

    @Query(
        """
        SELECT
            e.scenario_id AS scenario_id,
            e.id AS event_id,
            e.name AS event_name,
            e.type AS event_type,
            e.priority AS event_priority,
            (SELECT COUNT(*) FROM action_table a WHERE a.eventId = e.id) AS action_count,
            CASE
                WHEN e.type = 'IMAGE_EVENT' THEN (
                    SELECT COUNT(*) FROM condition_table c
                    WHERE c.eventId = e.id
                      AND c.type IN ('ON_IMAGE_DETECTED', 'ON_COLOR_DETECTED', 'ON_TEXT_DETECTED', 'ON_NUMBER_DETECTED')
                )
                ELSE 0
            END AS screen_condition_count,
            CASE
                WHEN e.type = 'IMAGE_EVENT' THEN (
                    SELECT c.id FROM condition_table c
                    WHERE c.eventId = e.id
                      AND c.type IN ('ON_IMAGE_DETECTED', 'ON_COLOR_DETECTED', 'ON_TEXT_DETECTED', 'ON_NUMBER_DETECTED')
                    ORDER BY c.priority ASC, c.id ASC
                    LIMIT 1
                )
                ELSE NULL
            END AS first_screen_condition_id
        FROM $EVENT_TABLE e
        ORDER BY e.scenario_id ASC, e.priority ASC, e.id ASC
        """
    )
    fun observeScenarioOverviewEventProjections(): Flow<List<ScenarioOverviewEventProjection>>

    @Query("SELECT * FROM scenario_table ORDER BY name ASC")
    suspend fun getAllScenarioEntities(): List<ScenarioEntity>

    @Query("SELECT * FROM $SCENARIO_USAGE_TABLE")
    suspend fun getAllScenarioStats(): List<ScenarioStatsEntity>

    @Transaction
    @Query("$SELECT_SCENARIO_SUMMARY WHERE scenario.id = :scenarioId")
    suspend fun getScenario(scenarioId: Long): ScenarioSummaryRow?

    @Query("SELECT name FROM scenario_table WHERE id=:scenarioId")
    fun observeScenarioName(scenarioId: Long): Flow<String?>

    @Query("SELECT keep_screen_on FROM scenario_table WHERE id=:scenarioId")
    suspend fun getKeepScreenOn(scenarioId: Long): Boolean?

    /**
     * Get a complete scenario
     *
     * @return the scenario.
     */
    @Transaction
    @Query("SELECT * FROM scenario_table WHERE id=:scenarioId")
    suspend fun getCompleteScenario(scenarioId: Long): CompleteScenario?

    /**
     * Add a new scenario to the database.
     *
     * @param scenarioEntity the scenario to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(scenarioEntity: ScenarioEntity): Long

    /**
     * Update the selected scenario.
     *
     * @param scenarioEntity the scenario to be updated.
     * @return the number of updated rows.
     */
    @Update
    suspend fun update(scenarioEntity: ScenarioEntity): Int

    /**
     * Delete the provided click scenario from the database.
     *
     * Any associated entity will be removed from the database due to the [androidx.room.ForeignKey.CASCADE]
     * deletion of this parent scenario.
     *
     * @param scenarioId the identifier of the scenario to be deleted.
     */
    @Query("DELETE FROM scenario_table WHERE id = :scenarioId")
    suspend fun delete(scenarioId: Long)

    @Query("""
        SELECT DISTINCT conditions.path
        FROM $CONDITION_TABLE AS conditions
        INNER JOIN $EVENT_TABLE AS events ON conditions.eventId = events.id
        WHERE events.scenario_id = :scenarioId
            AND conditions.type = 'ON_IMAGE_DETECTED'
            AND conditions.path IS NOT NULL
    """)
    suspend fun getImagePaths(scenarioId: Long): List<String>

    /** Capture cleanup candidates before the delete cascades to conditions. */
    @Transaction
    suspend fun deleteAndGetImagePaths(scenarioId: Long): List<String> {
        val paths = getImagePaths(scenarioId)
        delete(scenarioId)
        return paths
    }

    /**
     * Get a scenario stats
     *
     * @return the scenario stats.
     */
    @Query("SELECT * FROM $SCENARIO_USAGE_TABLE WHERE scenario_id=:scenarioId ORDER BY id ASC")
    suspend fun getScenarioStats(scenarioId: Long): List<ScenarioStatsEntity>

    /**
     * Increment the usage statistics for a scenario without a read-modify-write race.
     *
     * @return the number of statistics rows updated.
     */
    @Query(
        "UPDATE $SCENARIO_USAGE_TABLE " +
            "SET last_start_timestamp_ms = :timestampMs, start_count = start_count + 1 " +
            "WHERE scenario_id = :scenarioId"
    )
    suspend fun incrementScenarioStats(scenarioId: Long, timestampMs: Long): Int

    /** Remove duplicate statistics rows after their totals have been merged into the first row. */
    @Query("DELETE FROM $SCENARIO_USAGE_TABLE WHERE id IN (:ids)")
    suspend fun deleteScenarioStats(ids: List<Long>)

    /**
     * Add the stats for a scenario.
     *
     * @param stats the stats to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addScenarioStats(stats: ScenarioStatsEntity)

    /**
     * Update the stats for a scenario.
     *
     * @param stats the stats to be updated.
     */
    @Update
    suspend fun updateScenarioStats(stats: ScenarioStatsEntity)
}

private const val SELECT_SCENARIO_SUMMARY = """
    SELECT scenario.*,
        (SELECT COUNT(*) FROM event_table WHERE scenario_id = scenario.id) AS event_count
    FROM scenario_table AS scenario
"""
