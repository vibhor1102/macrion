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
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioStatsEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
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

    val getAllDumbScenarios: Flow<List<DumbScenario>> =
        dumbScenarioDao.getDumbScenariosWithActionsFlow()
            .mapList { it.toDomain() }

    suspend fun getDumbScenario(dbId: Long): DumbScenario? =
        dumbScenarioDao.getDumbScenariosWithAction(dbId)
            ?.toDomain()

    fun getDumbScenarioFlow(dbId: Long): Flow<DumbScenario?> =
        dumbScenarioDao.getDumbScenariosWithActionFlow(dbId)
            .map { it?.toDomain() }

    fun getAllDumbActionsExcept(scenarioDbId: Long): Flow<List<DumbAction>> =
        dumbScenarioDao.getAllDumbActionsExcept(scenarioDbId)
            .mapList { it.toDomain() }

    suspend fun addDumbScenario(scenario: DumbScenario) {
        Log.d(TAG, "Add dumb scenario $scenario")

        database.withTransaction {
            updateDumbScenarioActions(
                scenarioDbId = dumbScenarioDao.addDumbScenario(scenario.toEntity()),
                actions = scenario.dumbActions,
            )
        }
    }

    suspend fun addDumbScenarioCopy(scenarioDbId: Long, copyName: String): Long? =
        dumbScenarioDao.getDumbScenariosWithAction(scenarioDbId)?.let { scenarioWithActions ->
            addDumbScenarioCopy(scenarioWithActions, copyName)
        }

    suspend fun addDumbScenarioCopy(scenarioWithActions: DumbScenarioWithActions, copyName: String? = null): Long? {
        Log.d(TAG, "Add dumb scenario to copy ${scenarioWithActions.scenario}")

        return try {
            database.withTransaction {
                val scenarioId = dumbScenarioDao.addDumbScenario(
                    scenarioWithActions.scenario.copy(
                        id = DATABASE_ID_INSERTION,
                        name = copyName ?: scenarioWithActions.scenario.name,
                    )
                )

                val actionIds = dumbScenarioDao.addDumbActions(
                    scenarioWithActions.dumbActions.map { dumbAction ->
                        dumbAction.copy(
                            id = DATABASE_ID_INSERTION,
                            dumbScenarioId = scenarioId,
                        )
                    }
                )

                val newActionIdsByOriginalId = scenarioWithActions.dumbActions.map { it.id }.zip(actionIds).toMap()
                scenarioWithActions.dumbActionsWithSubActions.forEach { actionWithSub ->
                    if (actionWithSub.splitItems.isNotEmpty()) {
                        val newActionId = newActionIdsByOriginalId[actionWithSub.action.id] ?: return@forEach
                        dumbScenarioDao.addSplitActionItems(
                            actionWithSub.splitItems.map { item ->
                                item.copy(id = DATABASE_ID_INSERTION, actionId = newActionId)
                            }
                        )
                    }
                }

                scenarioId
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            Log.e(TAG, "Error while inserting scenario copy", ex)
            null
        }
    }

    suspend fun markAsUsed(scenarioDbId: Long) {
        database.withTransaction {
            val previousStats = dumbScenarioDao.getScenarioStats(scenarioDbId)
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

    suspend fun deleteDumbScenario(scenario: DumbScenario) {
        Log.d(TAG, "Delete dumb scenario $scenario")

        dumbScenarioDao.deleteDumbScenario(scenario.id.databaseId)
    }
}

private const val TAG = "DumbScenarioDataSource"
