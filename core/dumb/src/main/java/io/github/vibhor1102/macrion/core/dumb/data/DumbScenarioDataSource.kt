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
package io.github.vibhor1102.macrion.core.dumb.data

import android.util.Log

import androidx.room.withTransaction

import io.github.vibhor1102.macrion.core.base.extensions.mapList
import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.base.prepareDatabaseListUpdate
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbDatabase
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioDao
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioRecord
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioStatsEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions
import io.github.vibhor1102.macrion.core.dumb.data.database.toScenarioRecord
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenarioOverview
import io.github.vibhor1102.macrion.core.dumb.domain.model.toDomain
import io.github.vibhor1102.macrion.core.dumb.domain.model.toEntity
import io.github.vibhor1102.macrion.core.dumb.domain.model.toSplitItemEntity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DumbScenarioDataSource @Inject constructor(
    private val database: DumbDatabase,
) {

    private val dumbScenarioDao: DumbScenarioDao = database.dumbScenarioDao()

    val scenarioOverviews: Flow<List<DumbScenarioOverview>> =
        dumbScenarioDao.observeScenarioOverviews()
            .mapList { it.toDomain() }

    suspend fun getDumbScenario(dbId: Long): DumbScenario? =
        dumbScenarioDao.getScenarioWithActions(dbId)
            ?.toDomain()

    fun getDumbScenarioFlow(dbId: Long): Flow<DumbScenario?> =
        dumbScenarioDao.getScenarioWithActionsFlow(dbId)
            .map { it?.toDomain() }

    suspend fun getScenarioName(dbId: Long): String? =
        dumbScenarioDao.getScenarioName(dbId)

    fun observeScenarioName(dbId: Long): Flow<String?> =
        dumbScenarioDao.observeScenarioName(dbId)

    fun getAllDumbActionsExcept(scenarioDbId: Long): Flow<List<DumbAction>> =
        dumbScenarioDao.getAllDumbActionsExcept(scenarioDbId)
            .mapList { it.toDomain() }

    fun observeHasActionsInOtherScenarios(scenarioId: Long): Flow<Boolean> =
        dumbScenarioDao.observeHasActionsInOtherScenarios(scenarioId)

    suspend fun addDumbScenario(scenario: DumbScenario) {
        Log.d(TAG, "Add dumb scenario $scenario")

        database.withTransaction {
            val scenarioId = dumbScenarioDao.addDumbScenario(scenario.toEntity())
            check(scenarioId > 0) { "Simple scenario was not inserted" }
            updateDumbScenarioActions(scenarioId, scenario.dumbActions)
        }
    }

    suspend fun addDumbScenarioCopy(scenarioDbId: Long, copyName: String): Long? =
        copyScenario(copyName) {
            dumbScenarioDao.getScenarioWithActions(scenarioDbId)
        }

    suspend fun addDumbScenarioCopy(scenarioWithActions: DumbScenarioWithActions): Long? =
        copyScenario { scenarioWithActions.toScenarioRecord() }

    private suspend fun copyScenario(
        copyName: String? = null,
        readSource: suspend () -> DumbScenarioRecord?,
    ): Long? =
        try {
            database.withTransaction {
                val source = readSource() ?: return@withTransaction null
                insertScenarioCopy(source, copyName ?: source.scenario.name)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            Log.e(TAG, "Error while inserting scenario copy", ex)
            null
        }

    private suspend fun insertScenarioCopy(source: DumbScenarioRecord, name: String): Long {
        val scenarioId = dumbScenarioDao.addDumbScenario(
            source.scenario.copy(id = DATABASE_ID_INSERTION, name = name),
        )
        check(scenarioId > 0) { "Simple scenario copy was not inserted" }

        val actionIds = dumbScenarioDao.addDumbActions(
            source.actions.map { it.action.copy(id = DATABASE_ID_INSERTION, dumbScenarioId = scenarioId) },
        )
        check(actionIds.size == source.actions.size && actionIds.all { it > 0 }) {
            "Simple scenario copy has an action that was not inserted"
        }

        val strokes = source.actions.zip(actionIds).flatMap { (group, actionId) ->
            group.splitItems.map { it.copy(id = DATABASE_ID_INSERTION, actionId = actionId) }
        }
        if (strokes.isNotEmpty()) {
            val strokeIds = dumbScenarioDao.addSplitActionItems(strokes)
            check(strokeIds.size == strokes.size && strokeIds.all { it > 0 }) {
                "Simple scenario copy has a stroke that was not inserted"
            }
        }
        return scenarioId
    }

    suspend fun markAsUsed(scenarioDbId: Long) {
        database.withTransaction {
            val previousStats = dumbScenarioDao.getPrimaryScenarioStats(scenarioDbId)
            if (previousStats != null) {
                dumbScenarioDao.updateScenarioStats(
                    previousStats.copy(
                        lastStartTimestampMs = System.currentTimeMillis(),
                        startCount = previousStats.startCount + 1,
                    )
                )
            } else {
                dumbScenarioDao.addScenarioStats(
                    DumbScenarioStatsEntity(
                        id = DATABASE_ID_INSERTION,
                        scenarioId = scenarioDbId,
                        lastStartTimestampMs = System.currentTimeMillis(),
                        startCount = 1,
                    )
                )
            }
        }
    }

    suspend fun updateDumbScenario(scenario: DumbScenario) {
        Log.d(TAG, "Update dumb scenario $scenario")
        val scenarioEntity = scenario.toEntity()

        database.withTransaction {
            val updatedRows = dumbScenarioDao.updateDumbScenario(scenarioEntity)
            check(updatedRows == 1) { "Simple scenario ${scenarioEntity.id} no longer exists" }
            updateDumbScenarioActions(scenarioEntity.id, scenario.dumbActions)
        }
    }

    private suspend fun updateDumbScenarioActions(scenarioDbId: Long, actions: List<DumbAction>) {
        val update = prepareDatabaseListUpdate(
            currentEntities = dumbScenarioDao.getDumbActions(scenarioDbId),
            newItems = actions,
            mappingClosure = { action -> action.toEntity(scenarioDbId = scenarioDbId) }
        )

        Log.d(TAG, "Dumb actions updater: $update")

        update.execute(
            addList = dumbScenarioDao::addDumbActions,
            updateList = dumbScenarioDao::updateDumbActions,
            removeList = dumbScenarioDao::deleteDumbActions,
        ) { newIds, added, updated, _ ->
            added.filterIsInstance<DumbAction.DumbSplitAction>().forEach { group ->
                val actionDbId = newIds.getValue(checkNotNull(group.id.tempId))
                updateDumbSplitActionItems(actionDbId, group.subActions)
            }
            updated.filterIsInstance<DumbAction.DumbSplitAction>().forEach { group ->
                updateDumbSplitActionItems(group.id.databaseId, group.subActions)
            }
        }
    }

    private suspend fun updateDumbSplitActionItems(actionDbId: Long, newSubActions: List<DumbAction>) {
        val update = prepareDatabaseListUpdate(
            currentEntities = dumbScenarioDao.getSplitActionItems(actionDbId),
            newItems = newSubActions,
            mappingClosure = { item ->
                val priority = newSubActions.indexOf(item)
                item.toSplitItemEntity(actionDbId, priority)
            }
        )
        update.execute(
            addList = dumbScenarioDao::addSplitActionItems,
            updateList = dumbScenarioDao::updateSplitActionItems,
            removeList = dumbScenarioDao::deleteSplitActionItems,
        )
    }

    suspend fun deleteDumbScenario(scenarioId: Long) {
        Log.d(TAG, "Delete Simple scenario $scenarioId")
        dumbScenarioDao.deleteDumbScenario(scenarioId)
    }
}

private const val TAG = "DumbScenarioDataSource"
