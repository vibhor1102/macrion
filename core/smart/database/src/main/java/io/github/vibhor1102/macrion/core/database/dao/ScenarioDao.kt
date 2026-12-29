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
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFoldersConverter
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
     * Update editable fields of the selected scenario while advancing `graph_revision` so stale
     * entities can never rewind the revision fence.
     *
     * @param scenarioEntity the scenario to be updated.
     * @return the number of updated rows.
     */
    suspend fun update(scenarioEntity: ScenarioEntity): Int = updateEditableColumns(
        id = scenarioEntity.id,
        name = scenarioEntity.name,
        detectionQuality = scenarioEntity.detectionQuality,
        computeRate = scenarioEntity.computeRate,
        randomize = scenarioEntity.randomize,
        keepScreenOn = scenarioEntity.keepScreenOn,
        foldersJson = ScenarioFoldersConverter().encode(scenarioEntity.folders),
    )

    @Query(
        "UPDATE scenario_table SET " +
            "name = :name, " +
            "detection_quality = :detectionQuality, " +
            "compute_rate = :computeRate, " +
            "randomize = :randomize, " +
            "keep_screen_on = :keepScreenOn, " +
            "folders = :foldersJson, " +
            "graph_revision = graph_revision + 1 " +
            "WHERE id = :id AND graph_revision >= 0"
    )
    suspend fun updateEditableColumns(
        id: Long,
        name: String,
        detectionQuality: Int,
        computeRate: Double,
        randomize: Boolean,
        keepScreenOn: Boolean,
        foldersJson: String,
    ): Int

    @Query("SELECT graph_revision FROM scenario_table WHERE id = :scenarioId")
    suspend fun getGraphRevision(scenarioId: Long): Long?

    @Query(
        "UPDATE scenario_table SET graph_revision = graph_revision + 1 " +
            "WHERE id = :scenarioId AND graph_revision = :expectedRevision AND graph_revision >= 0"
    )
    suspend fun advanceGraphRevision(scenarioId: Long, expectedRevision: Long): Int

    @Query(
        "UPDATE scenario_table SET graph_revision = 1 " +
            "WHERE id = :scenarioId AND graph_revision = -1"
    )
    suspend fun finalizeNewScenarioGraphRevision(scenarioId: Long): Int

    @Query(
        "UPDATE scenario_table SET " +
            "name = :name, " +
            "detection_quality = :detectionQuality, " +
            "compute_rate = :computeRate, " +
            "randomize = :randomize, " +
            "keep_screen_on = :keepScreenOn, " +
            "folders = :foldersJson, " +
            "graph_revision = graph_revision + 1 " +
            "WHERE id = :id AND graph_revision = :expectedRevision AND graph_revision >= 0"
    )
    suspend fun updateScenarioIfRevisionMatches(
        id: Long,
        name: String,
        detectionQuality: Int,
        computeRate: Double,
        randomize: Boolean,
        keepScreenOn: Boolean,
        foldersJson: String,
        expectedRevision: Long,
    ): Int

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
