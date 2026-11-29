/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.domain.data

import android.util.Log
import androidx.room.withTransaction

import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.areComplete
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioOverviewRow
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioWithEvents
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.toDomain
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.toDomainScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.toDomainTriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import io.github.vibhor1102.macrion.core.domain.model.scenario.toEntity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

import java.lang.Exception
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScenarioDataSource @Inject constructor(
    private val database: ClickDatabase,
) {

    fun scenarios(): Flow<List<ScenarioWithEvents>> =
        database.scenarioDao().getScenariosWithEvents()

    fun scenarioOverviews(): Flow<List<ScenarioOverviewRow>> =
        database.scenarioDao().getScenarioOverviews()

    fun allTriggerEvents(): Flow<List<CompleteEventEntity>> =
        database.eventDao().getAllTriggerEventsFlow()

    fun allImageEvents(): Flow<List<CompleteEventEntity>> =
        database.eventDao().getAllScreenEventsFlow()

    fun screenEventsCount(): Flow<Int> =
        database.eventDao().getScreenEventsCount()

    fun triggerEventsCount(): Flow<Int> =
        database.eventDao().getTriggerEventsCount()

    fun screenConditionsCount(): Flow<Int> =
        database.conditionDao().getScreenConditionsCount()

    fun triggerConditionsCount(): Flow<Int> =
        database.conditionDao().getTriggerConditionsCount()

    fun actionsCount(): Flow<Int> =
        database.actionDao().getActionsCount()


    suspend fun getScenario(scenarioId: Long): ScenarioWithEvents? =
        database.scenarioDao().getScenario(scenarioId)

    suspend fun getScenarioContent(scenarioId: Long): ScenarioContent? = database.withTransaction {
        val scenario = getScenario(scenarioId) ?: return@withTransaction null
        ScenarioContent(
            scenario = scenario.toDomain(),
            screenEvents = getScreenEvents(scenarioId).map { it.toDomainScreenEvent() },
            triggerEvents = getTriggerEvents(scenarioId).map { it.toDomainTriggerEvent() },
            counters = getCounters(scenarioId).map { it.toDomain() },
        )
    }

    suspend fun getCompleteScenario(scenarioId: Long): CompleteScenario? =
        database.scenarioDao().getCompleteScenario(scenarioId)

    fun getScenarioFlow(scenarioId: Long): Flow<ScenarioWithEvents?> =
        database.scenarioDao().getScenarioFlow(scenarioId)

    suspend fun getScreenEvents(scenarioId: Long): List<CompleteEventEntity> =
        database.eventDao().getCompleteScreenEvents(scenarioId)

    fun getScreenEventsFlow(scenarioId: Long): Flow<List<CompleteEventEntity>> =
        database.eventDao().getCompleteScreenEventsFlow(scenarioId)

    suspend fun getTriggerEvents(scenarioId: Long): List<CompleteEventEntity> =
        database.eventDao().getCompleteTriggerEvents(scenarioId)

    fun getTriggerEventsFlow(scenarioId: Long): Flow<List<CompleteEventEntity>> =
        database.eventDao().getCompleteTriggerEventsFlow(scenarioId)

    fun getAllConditions(): Flow<List<ConditionEntity>> =
        database.conditionDao().getAllConditions()

    fun getAllActions(): Flow<List<CompleteActionEntity>> =
        database.actionDao().getAllActions()

    fun getCountersFlow(scenarioId: Long): Flow<List<CountersEntity>> =
        database.countersDao().getScenarioCountersFlow(scenarioId)

    suspend fun getCounters(scenarioId: Long): List<CountersEntity> =
        database.countersDao().getScenarioCounters(scenarioId)

    suspend fun getImageConditionPathUsageCount(path: String): Int =
        database.conditionDao().getValidPathCount(path)

    suspend fun getConditionName(conditionId: Long): String? =
        database.conditionDao().getConditionName(conditionId)

    suspend fun getEventName(eventId: Long): String? =
        database.eventDao().getEventName(eventId)

    suspend fun addScenario(scenario: Scenario): Long {
        Log.d(TAG, "Add scenario to the database: ${scenario.id}")
        return database.scenarioDao().add(scenario.toEntity())
    }

    suspend fun deleteScenario(scenarioId: Identifier, onImageConditionsRemoved: suspend (List<String>) -> Unit) {
        Log.d(TAG, "Delete scenario from the database: $scenarioId")

        val removedConditionsPath = mutableListOf<String>()
        database.eventDao().getEventsIds(scenarioId.databaseId).forEach { eventId ->
            database.conditionDao().getConditionsPaths(eventId).forEach { path ->
                if (!removedConditionsPath.contains(path)) removedConditionsPath.add(path)
            }
        }

        database.scenarioDao().delete(scenarioId.databaseId)
        onImageConditionsRemoved(removedConditionsPath)
    }

    suspend fun addCompleteScenario(
        scenario: Scenario,
        events: List<Event>,
        counters: List<Counter>,
        onImageConditionsRemoved: suspend (List<String>) -> Unit,
    ): Long? {
        Log.d(TAG, "Add scenario copy to the database: ${scenario.id}")

        // Check the events correctness
        if (!events.areComplete())
            throw IllegalArgumentException("Can't update scenario content, one of the event is not complete")

        val (scenarioId, conditionsRemoved) = try {
            database.withTransaction {
                val id = database.scenarioDao().add(scenario.toEntity())
                val removed = ScenarioContentWriter(database).write(id, events, counters)
                id to removed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            Log.e(TAG, "Error while inserting scenario copy", ex)
            return null
        }
        cleanUpRemovedImages(conditionsRemoved, onImageConditionsRemoved)
        return scenarioId
    }

    suspend fun updateScenario(
        scenario: Scenario,
        events: List<Event>,
        counters: List<Counter>,
        onImageConditionsRemoved: suspend (List<String>) -> Unit,
    ): Boolean {
        Log.d(TAG, "Update scenario in the database: ${scenario.id}")

        val conditionsRemoved = try {
            database.withTransaction {
                database.scenarioDao().update(scenario.toEntity())
                ScenarioContentWriter(database).write(scenario.id.databaseId, events, counters)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            Log.e(TAG, "Error while updating scenario ${scenario.id}", ex)
            return false
        }
        cleanUpRemovedImages(conditionsRemoved, onImageConditionsRemoved)
        return true
    }

    private suspend fun cleanUpRemovedImages(
        paths: List<String>,
        onImageConditionsRemoved: suspend (List<String>) -> Unit,
    ) {
        try {
            onImageConditionsRemoved(paths)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not clean up images after the scenario was saved", error)
        }
    }

    suspend fun markAsUsed(scenarioDbId: Long) {
        val timestampMs = System.currentTimeMillis()
        database.withTransaction {
            val scenarioDao = database.scenarioDao()
            val statistics = scenarioDao.getScenarioStats(scenarioDbId)
            if (statistics.isEmpty()) {
                scenarioDao.addScenarioStats(
                    ScenarioStatsEntity(
                        id = DATABASE_ID_INSERTION,
                        scenarioId = scenarioDbId,
                        lastStartTimestampMs = timestampMs,
                        startCount = 1,
                    )
                )
            } else if (statistics.size > 1) {
                val primary = statistics.first()
                scenarioDao.updateScenarioStats(
                    primary.copy(
                        lastStartTimestampMs = timestampMs,
                        startCount = statistics.sumOf { it.startCount } + 1,
                    )
                )
                scenarioDao.deleteScenarioStats(statistics.drop(1).map { it.id })
            } else {
                check(scenarioDao.incrementScenarioStats(scenarioDbId, timestampMs) == 1) {
                    "Scenario $scenarioDbId was deleted before its usage could be recorded"
                }
            }
        }
    }

    suspend fun getLegacyImageConditions(): List<ConditionEntity> =
        database.conditionDao().getLegacyImageConditions()

    fun getLegacyImageConditionsFlow(): Flow<List<ConditionEntity>> = flow {
        emitAll(database.conditionDao().getLegacyImageConditionsFlow())
    }

    suspend fun updateLegacyImageConditionPath(oldPath: String, newPath: String) {
        database.conditionDao().replaceImageConditionPath(oldPath, newPath)
    }
}

/** Tag for logs. */
private const val TAG = "ScenarioDataSource"
