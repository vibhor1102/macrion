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
import androidx.room.withTransaction

import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.areComplete
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ActionTypeRow
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionLabelRow
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventLabelRow
import io.github.vibhor1102.macrion.core.database.entity.EventProjectionRow
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ExternalActionNameRow
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFolderEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFoldersConverter
import io.github.vibhor1102.macrion.core.database.entity.ScenarioOverviewRow
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioSummaryRow
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toDomain
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.toDomain
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.toDomain
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import io.github.vibhor1102.macrion.core.domain.model.scenario.toEntity
import io.github.vibhor1102.macrion.core.domain.model.scenario.toScenarioEvents

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

import java.lang.Exception
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScenarioDataSource @Inject constructor(
    private val database: ClickDatabase,
) {

    fun scenarios(): Flow<List<ScenarioSummaryRow>> =
        database.scenarioDao().getScenarioSummaries()

    fun scenarioOverviews(): Flow<List<ScenarioOverviewRow>> =
        database.scenarioDao().getScenarioOverviews()

    fun allTriggerEvents(): Flow<List<CompleteEventEntity>> =
        database.eventDao().getAllTriggerEventsFlow()

    fun allImageEvents(): Flow<List<CompleteEventEntity>> =
        database.eventDao().getAllScreenEventsFlow()

    fun observeHasScreenEvents(): Flow<Boolean> =
        database.eventDao().observeHasScreenEvents()

    fun observeHasTriggerEvents(): Flow<Boolean> =
        database.eventDao().observeHasTriggerEvents()

    fun observeHasTriggerConditions(): Flow<Boolean> =
        database.conditionDao().observeHasTriggerConditions()

    fun observeHasActions(): Flow<Boolean> =
        database.actionDao().observeHasActions()


    suspend fun getScenario(scenarioId: Long): ScenarioSummaryRow? =
        database.scenarioDao().getScenario(scenarioId)

    suspend fun getScenarioContent(scenarioId: Long): ScenarioContent? = database.withTransaction {
        val scenario = getScenario(scenarioId) ?: return@withTransaction null
        val events = if (useFlatScenarioLoader) {
            getScenarioEventsFlat(scenarioId)
        } else {
            database.eventDao().getCompleteEvents(scenarioId).toScenarioEvents()
        }
        ScenarioContent(
            scenario = scenario.toDomain(),
            screenEvents = events.screenEvents,
            triggerEvents = events.triggerEvents,
            counters = getCounters(scenarioId).map { it.toDomain() },
            graphRevision = scenario.scenario.graphRevision,
        )
    }

    private suspend fun getScenarioEventsFlat(scenarioId: Long): io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEvents {
        val events = database.eventDao().getScenarioEvents(scenarioId)
        if (events.isEmpty()) {
            return io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEvents(emptyList(), emptyList())
        }

        val conditionEntities = database.conditionDao().getScenarioConditions(scenarioId)
        val actionEntities = database.actionDao().getScenarioActions(scenarioId)

        var hasIntent = false
        var hasToggle = false
        var hasSplit = false
        for (action in actionEntities) {
            when (action.type) {
                ActionType.INTENT -> hasIntent = true
                ActionType.TOGGLE_EVENT -> hasToggle = true
                ActionType.SPLIT_ACTION -> hasSplit = true
                else -> Unit
            }
        }

        val extrasByActionId: Map<Long, List<IntentExtraEntity>> =
            if (hasIntent) database.actionDao().getScenarioIntentExtras(scenarioId).groupBy(IntentExtraEntity::actionId)
            else emptyMap()
        val togglesByActionId: Map<Long, List<EventToggleEntity>> =
            if (hasToggle) database.actionDao().getScenarioEventToggles(scenarioId).groupBy(EventToggleEntity::actionId)
            else emptyMap()
        val splitItemsByActionId: Map<Long, List<SplitActionItemEntity>> =
            if (hasSplit) database.actionDao().getScenarioSplitActionItems(scenarioId).groupBy(SplitActionItemEntity::actionId)
            else emptyMap()

        val conditionsByEventId = HashMap<Long, MutableList<ConditionEntity>>(events.size * 2)
        for (condition in conditionEntities) {
            conditionsByEventId.getOrPut(condition.eventId) { mutableListOf() }.add(condition)
        }

        val actionsByEventId = HashMap<Long, MutableList<Action>>(events.size * 2)
        for (action in actionEntities) {
            val domainAction = action.toDomain(
                intentExtras = extrasByActionId[action.id].orEmpty(),
                eventsToggle = togglesByActionId[action.id].orEmpty(),
                splitItems = splitItemsByActionId[action.id].orEmpty(),
                cleanIds = false,
            )
            actionsByEventId.getOrPut(action.eventId) { mutableListOf() }.add(domainAction)
        }

        val screenEvents = mutableListOf<ScreenEvent>()
        val triggerEvents = mutableListOf<TriggerEvent>()
        for (event in events) {
            val rawConditions = conditionsByEventId[event.id].orEmpty()
            val eventActions = actionsByEventId[event.id]?.toMutableList() ?: mutableListOf()
            when (event.type) {
                EventType.IMAGE_EVENT -> {
                    val screenConditions = rawConditions
                        .mapNotNull { it.toDomain(cleanIds = false) as? ScreenCondition }
                        .sortedBy { it.priority }
                        .toMutableList()
                    screenEvents.add(
                        ScreenEvent(
                            id = Identifier(id = event.id, asTemporary = false),
                            scenarioId = Identifier(id = event.scenarioId, asTemporary = false),
                            name = event.name,
                            conditionOperator = event.conditionOperator,
                            priority = event.priority,
                            enabledOnStart = event.enabledOnStart,
                            keepDetecting = event.keepDetecting == true,
                            actions = eventActions,
                            conditions = screenConditions,
                            cooldownMs = event.detectionCooldownMs ?: 0L,
                            folder = event.folderName,
                        )
                    )
                }
                EventType.TRIGGER_EVENT -> {
                    val triggerConditions = rawConditions
                        .mapNotNull { it.toDomain(cleanIds = false) as? TriggerCondition }
                        .toMutableList()
                    triggerEvents.add(
                        TriggerEvent(
                            id = Identifier(id = event.id, asTemporary = false),
                            scenarioId = Identifier(id = event.scenarioId, asTemporary = false),
                            name = event.name,
                            conditionOperator = event.conditionOperator,
                            enabledOnStart = event.enabledOnStart,
                            actions = eventActions,
                            conditions = triggerConditions,
                        )
                    )
                }
            }
        }
        return io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEvents(screenEvents, triggerEvents)
    }

    suspend fun getCompleteScenario(scenarioId: Long): CompleteScenario? =
        database.scenarioDao().getCompleteScenario(scenarioId)

    fun observeScenarioName(scenarioId: Long): Flow<String?> =
        database.scenarioDao().observeScenarioName(scenarioId)

    suspend fun getKeepScreenOn(scenarioId: Long): Boolean =
        database.scenarioDao().getKeepScreenOn(scenarioId) == true

    fun observeHasEnabledStartEvent(scenarioId: Long): Flow<Boolean> =
        database.eventDao().observeHasEnabledStartEvent(scenarioId)

    suspend fun getEvent(scenarioId: Long, eventId: Long): CompleteEventEntity? =
        database.eventDao().getCompleteEvent(scenarioId, eventId)

    fun observeScenarioEvents(scenarioId: Long): Flow<List<CompleteEventEntity>> =
        database.eventDao().observeCompleteEvents(scenarioId)

    fun getScreenEventsFlow(scenarioId: Long): Flow<List<CompleteEventEntity>> =
        database.eventDao().getCompleteScreenEventsFlow(scenarioId)

    fun observeScreenEventLabels(scenarioId: Long): Flow<List<EventLabelRow>> =
        database.eventDao().observeScreenEventLabels(scenarioId)

    fun observeTriggerEventLabels(scenarioId: Long): Flow<List<EventLabelRow>> =
        database.eventDao().observeTriggerEventLabels(scenarioId)

    fun getAllConditions(): Flow<List<ConditionEntity>> =
        database.conditionDao().getAllConditions()

    fun observeScreenConditions(): Flow<List<ConditionEntity>> =
        database.conditionDao().observeScreenConditions()

    fun observeTriggerConditions(): Flow<List<ConditionEntity>> =
        database.conditionDao().observeTriggerConditions()

    fun observeScenarioOCRAlphabets(scenarioId: Long): Flow<List<String?>> =
        database.conditionDao().observeScenarioOCRAlphabets(scenarioId)

    fun observeScenarioEventProjections(scenarioId: Long): Flow<List<EventProjectionRow>> =
        database.eventDao().observeScenarioEventProjections(scenarioId)

    fun observeScenarioConditions(scenarioId: Long): Flow<List<ConditionEntity>> =
        database.conditionDao().observeScenarioConditions(scenarioId)

    fun observeScenarioConditionLabels(scenarioId: Long): Flow<List<ConditionLabelRow>> =
        database.conditionDao().observeScenarioConditionLabels(scenarioId)

    fun observeScenarioActionTypes(scenarioId: Long): Flow<List<ActionTypeRow>> =
        database.actionDao().observeScenarioActionTypes(scenarioId)

    fun getAllActions(): Flow<List<CompleteActionEntity>> =
        database.actionDao().getAllActions()

    fun observeExternalActionNameRefs(): Flow<List<ExternalActionNameRow>> =
        database.actionDao().observeExternalActionNameRefs()

    fun getCountersFlow(scenarioId: Long): Flow<List<CountersEntity>> =
        database.countersDao().getScenarioCountersFlow(scenarioId)

    suspend fun getCounters(scenarioId: Long): List<CountersEntity> =
        database.countersDao().getScenarioCounters(scenarioId)

    suspend fun getReferencedImagePaths(paths: List<String>): Set<String> =
        if (paths.isEmpty()) emptySet() else database.conditionDao().getReferencedImagePaths(paths)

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

        currentCoroutineContext().ensureActive()
        // Keep the detached paths available through cleanup even if the confirming screen closes.
        withContext(NonCancellable) {
            val paths = database.scenarioDao().deleteAndGetImagePaths(scenarioId.databaseId)
            cleanUpRemovedImages(paths, onImageConditionsRemoved)
        }
        currentCoroutineContext().ensureActive()
    }

    suspend fun addCompleteScenario(
        scenario: Scenario,
        events: List<Event>,
        counters: List<Counter>,
    ): Long? {
        require(events.areComplete()) { "Can't copy scenario content with an incomplete event" }
        return writeScenarioCopy { insertScenarioContent(scenario, events, counters) }
    }

    suspend fun copyScenario(scenarioId: Long, copyName: String): Long? = writeScenarioCopy {
        // Keep the original's image references present until the copy has acquired its own references.
        val original = getCompleteScenario(scenarioId) ?: return@writeScenarioCopy null
        val (scenario, events, counters) = original.toDomain(cleanIds = true)
        require(events.areComplete()) { "Can't copy scenario content with an incomplete event" }
        insertScenarioContent(scenario.copy(name = copyName), events, counters)
    }

    private suspend fun writeScenarioCopy(write: suspend () -> Long?): Long? = try {
        database.withTransaction { write() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.e(TAG, "Error while inserting scenario copy", error)
        null
    }

    private suspend fun insertScenarioContent(scenario: Scenario, events: List<Event>, counters: List<Counter>): Long {
        val id = database.scenarioDao().add(scenario.toEntity())
        check(id > 0) { "Smart scenario copy was not inserted" }
        ScenarioContentWriter(database).write(id, events, counters)
        return id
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
                val scenarioDao = database.scenarioDao()
                val currentRevision = scenarioDao.getGraphRevision(scenario.id.databaseId)
                    ?: error("Smart scenario ${scenario.id.databaseId} no longer exists")
                val updatedRows = scenarioDao.updateScenarioIfRevisionMatches(
                    id = scenario.id.databaseId,
                    name = scenario.name.trim(),
                    detectionQuality = scenario.detectionQuality,
                    computeRate = scenario.computeRate,
                    randomize = scenario.randomize,
                    keepScreenOn = scenario.keepScreenOn,
                    foldersJson = ScenarioFoldersConverter().encode(
                        scenario.folders.map { ScenarioFolderEntity(it.name, it.eventIndex) },
                    ),
                    expectedRevision = currentRevision,
                )
                check(updatedRows == 1) { "Smart scenario ${scenario.id.databaseId} changed concurrently" }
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

    suspend fun updateScenarioDelta(
        delta: ScenarioSaveDelta,
        onImageConditionsRemoved: suspend (List<String>) -> Unit,
    ): ScenarioSaveResult {
        Log.d(TAG, "Update scenario delta in the database: ${delta.scenarioId} (rev=${delta.expectedGraphRevision}, noOp=${delta.isNoOp})")

        val outcome: Pair<ScenarioSaveResult, List<String>> = try {
            database.withTransaction {
                val scenarioDao = database.scenarioDao()
                if (delta.isNoOp) {
                    val currentRevision = scenarioDao.getGraphRevision(delta.scenarioId)
                    return@withTransaction when (currentRevision) {
                        null -> ScenarioSaveResult.Deleted to emptyList()
                        delta.expectedGraphRevision -> ScenarioSaveResult.Saved to emptyList()
                        else -> ScenarioSaveResult.Conflict to emptyList()
                    }
                }

                val fenceRows = if (delta.scenarioChanged) {
                    scenarioDao.updateScenarioIfRevisionMatches(
                        id = delta.scenarioId,
                        name = delta.scenario.name.trim(),
                        detectionQuality = delta.scenario.detectionQuality,
                        computeRate = delta.scenario.computeRate,
                        randomize = delta.scenario.randomize,
                        keepScreenOn = delta.scenario.keepScreenOn,
                        foldersJson = ScenarioFoldersConverter().encode(
                            delta.scenario.folders.map { ScenarioFolderEntity(it.name, it.eventIndex) },
                        ),
                        expectedRevision = delta.expectedGraphRevision,
                    )
                } else {
                    scenarioDao.advanceGraphRevision(delta.scenarioId, delta.expectedGraphRevision)
                }
                if (fenceRows != 1) {
                    return@withTransaction if (scenarioDao.getGraphRevision(delta.scenarioId) == null) {
                        ScenarioSaveResult.Deleted to emptyList()
                    } else {
                        ScenarioSaveResult.Conflict to emptyList()
                    }
                }

                val removedPaths = ScenarioContentWriter(database).writeDelta(delta)
                ScenarioSaveResult.Saved to removedPaths
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ex: Exception) {
            Log.e(TAG, "Error while applying scenario delta ${delta.scenarioId}", ex)
            return ScenarioSaveResult.Error
        }

        if (outcome.second.isNotEmpty()) {
            cleanUpRemovedImages(outcome.second, onImageConditionsRemoved)
        }
        return outcome.first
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
            Log.w(TAG, "Could not clean up images after committing scenario changes", error)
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

    fun observeLegacyImageConditionCount(): Flow<Int> = flow {
        emitAll(database.conditionDao().observeLegacyImageConditionCount())
    }

    suspend fun updateLegacyImageConditionPath(oldPath: String, newPath: String) {
        database.conditionDao().replaceImageConditionPath(oldPath, newPath)
    }
}

/** Tag for logs. */
private const val TAG = "ScenarioDataSource"

/** Experimental opt-in switch for the flat SQL scenario loader (defaults off pending device sign-off). */
internal var useFlatScenarioLoader: Boolean = false
