/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.dumb.data.database

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update

import kotlinx.coroutines.flow.Flow

/** Allows to access and edit the dumb scenario in the database. */
@Dao
interface DumbScenarioDao {

    /** Count parent actions only. Multi-touch strokes belong to the gesture, not the scenario list. */
    @Transaction
    @Query("""
        SELECT scenario.*,
               COALESCE(actions.actionCount, 0) AS actionCount,
               COALESCE(actions.clickCount, 0) AS clickCount,
               COALESCE(actions.swipeCount, 0) AS swipeCount,
               COALESCE(actions.pauseCount, 0) AS pauseCount
        FROM dumb_scenario_table AS scenario
        LEFT JOIN (
            SELECT dumb_scenario_id,
                   COUNT(*) AS actionCount,
                   SUM(type = 'CLICK') AS clickCount,
                   SUM(type = 'SWIPE') AS swipeCount,
                   SUM(type = 'PAUSE') AS pauseCount
            FROM dumb_action_table
            GROUP BY dumb_scenario_id
        ) AS actions ON actions.dumb_scenario_id = scenario.id
        ORDER BY scenario.name ASC
    """)
    fun observeScenarioOverviews(): Flow<List<DumbScenarioOverviewRow>>

    /**
     * Get the specified dumb scenario with its dumb actions.
     *
     * @return the dumb scenario if found, null if not.
     */
    @Transaction
    @Query("SELECT * FROM dumb_scenario_table WHERE id=:dbId")
    suspend fun getScenarioWithActions(dbId: Long): DumbScenarioRecord?

    /**
     * Get the specified dumb scenario with its dumb actions.
     *
     * @return the dumb scenario if found, null if not.
     */
    @Transaction
    @Query("SELECT * FROM dumb_scenario_table WHERE id=:dbId")
    fun getScenarioWithActionsFlow(dbId: Long): Flow<DumbScenarioRecord?>

    @Query("SELECT name FROM dumb_scenario_table WHERE id=:dbId")
    suspend fun getScenarioName(dbId: Long): String?

    @Query("SELECT name FROM dumb_scenario_table WHERE id=:dbId")
    fun observeScenarioName(dbId: Long): Flow<String?>

    /** Get copyable actions from other scenarios, including the strokes of multi-touch actions. */
    @Transaction
    @Query("SELECT * FROM dumb_action_table WHERE dumb_scenario_id!=:dumbScenarioId")
    fun getAllDumbActionsExcept(dumbScenarioId: Long): Flow<List<DumbActionWithSubActions>>

    @Query("SELECT EXISTS(SELECT 1 FROM dumb_action_table WHERE dumb_scenario_id != :scenarioId)")
    fun observeHasActionsInOtherScenarios(scenarioId: Long): Flow<Boolean>

    /** Get the dumb actions for a scenario, ordered by their priority. */
    @Query("SELECT * FROM dumb_action_table WHERE dumb_scenario_id=:dumbScenarioId ORDER BY priority ASC")
    suspend fun getDumbActions(dumbScenarioId: Long): List<DumbActionEntity>

    /**
     * Add a new scenario to the database.
     *
     * @param dumbScenario the dumb scenario to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addDumbScenario(dumbScenario: DumbScenarioEntity): Long

    /**
     * Update a dumb scenario to the database.
     *
     * @param dumbScenario the dumb scenario to be added.
     */
    @Update
    suspend fun updateDumbScenario(dumbScenario: DumbScenarioEntity): Int

    /**
     * Delete the provided click scenario from the database.
     *
     * @param dumbScenarioId the identifier of the scenario to be deleted.
     */
    @Query("DELETE FROM dumb_scenario_table WHERE id = :dumbScenarioId")
    suspend fun deleteDumbScenario(dumbScenarioId: Long)

    /**
     * Add new dub actions to the database.
     *
     * @param dumbActions the dumb actions to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addDumbActions(dumbActions: List<DumbActionEntity>): List<Long>

    /**
     * Update the selected dumb actions.
     *
     * @param dumbActions the dumb actions to be updated.
     */
    @Update
    suspend fun updateDumbActions(dumbActions: List<DumbActionEntity>)

    /**
     * Delete the selected dumb actions.
     *
     * @param dumbActions the dumb actions to be deleted.
     */
    @Delete
    suspend fun deleteDumbActions(dumbActions: List<DumbActionEntity>)

    /** Increment a single usage row even when older versions created several for the same scenario. */
    @Query("SELECT * FROM dumb_scenario_stats_table WHERE dumb_scenario_id=:scenarioId ORDER BY id LIMIT 1")
    suspend fun getPrimaryScenarioStats(scenarioId: Long): DumbScenarioStatsEntity?

    /**
     * Add the stats for a scenario.
     *
     * @param stats the stats to be added.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addScenarioStats(stats: DumbScenarioStatsEntity)

    /**
     * Update the stats for a scenario.
     *
     * @param stats the stats to be updated.
     */
    @Update
    suspend fun updateScenarioStats(stats: DumbScenarioStatsEntity)

    /** Get the split action items for an action. */
    @Query("SELECT * FROM dumb_split_action_item_table WHERE action_id = :actionId ORDER BY priority ASC")
    suspend fun getSplitActionItems(actionId: Long): List<DumbSplitActionItemEntity>

    /** Add new split action items. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addSplitActionItems(items: List<DumbSplitActionItemEntity>): List<Long>

    /** Update split action items. */
    @Update
    suspend fun updateSplitActionItems(items: List<DumbSplitActionItemEntity>)

    /** Delete split action items. */
    @Delete
    suspend fun deleteSplitActionItems(items: List<DumbSplitActionItemEntity>)
}
