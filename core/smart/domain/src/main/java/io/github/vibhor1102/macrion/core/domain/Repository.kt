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
package io.github.vibhor1102.macrion.core.domain

import android.database.sqlite.SQLiteException
import android.util.Log
import io.github.vibhor1102.macrion.core.base.FILE_EXTENSION_PNG

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.extensions.mapList
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.domain.data.ScenarioDataSource
import io.github.vibhor1102.macrion.core.domain.data.ScenarioSaveDelta
import io.github.vibhor1102.macrion.core.domain.data.ScenarioSaveResult
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toDomain
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.toDomain
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.toDomain
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.EventLabel
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.event.toDomain
import io.github.vibhor1102.macrion.core.domain.model.event.toDomainScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.toDomainTriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ActionKind
import io.github.vibhor1102.macrion.core.domain.model.scenario.ExternalActionNameRef
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioConditionsSnapshot
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEventLabels
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEvents
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioOverview
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioTimelineMetadata
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import io.github.vibhor1102.macrion.core.domain.model.scenario.toScenarioEvents

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject

/**
 * Repository for the database and bitmap manager.
 * Provide the access to the scenario, events, actions and conditions from the database and the conditions bitmap from
 * the application data folder.
 */
internal class Repository @Inject internal constructor(
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val dataSource: ScenarioDataSource,
    private val bitmapRepository: BitmapRepository,
    private val conditionImageWrites: ConditionImageWrites,
): IRepository {

    override val scenarios: Flow<List<Scenario>>
        get() = dataSource.scenarios().mapList { it.toDomain() }

    override val scenarioOverviews: Flow<List<ScenarioOverview>>
        get() = dataSource.scenarioOverviews().mapList { it.toDomain() }

    override val allScreenEvents: Flow<List<ScreenEvent>>
        get() = dataSource.allImageEvents().mapList { it.toDomainScreenEvent() }

    override val allTriggerEvents: Flow<List<TriggerEvent>>
        get() = dataSource.allTriggerEvents().mapList { it.toDomainTriggerEvent() }

    override val allConditions: Flow<List<Condition>>
        get() = dataSource.getAllConditions().mapList { it.toDomain() }

    override val allScreenConditions: Flow<List<ScreenCondition>>
        get() = dataSource.observeScreenConditions().map { rows ->
            rows.mapNotNull { it.toDomain() as? ScreenCondition }
        }

    override val allTriggerConditions: Flow<List<TriggerCondition>>
        get() = dataSource.observeTriggerConditions().map { rows ->
            rows.mapNotNull { it.toDomain() as? TriggerCondition }
        }

    override val allActions: Flow<List<Action>>
        get() = dataSource.getAllActions().mapList { it.toDomain() }

    override val externalActionNameRefs: Flow<List<ExternalActionNameRef>>
        get() = dataSource.observeExternalActionNameRefs().mapList {
            ExternalActionNameRef(it.eventId, it.externalActionName)
        }

    override val hasSavedScreenEvents: Flow<Boolean>
        get() = dataSource.observeHasScreenEvents()

    override val hasSavedTriggerEvents: Flow<Boolean>
        get() = dataSource.observeHasTriggerEvents()

    override val hasSavedTriggerConditions: Flow<Boolean>
        get() = dataSource.observeHasTriggerConditions()

    override val hasSavedActions: Flow<Boolean>
        get() = dataSource.observeHasActions()

    override val legacyConditionsCount: Flow<Int>
        get() = dataSource.observeLegacyImageConditionCount()
            .distinctUntilChanged()


    override suspend fun getScenario(scenarioId: Long): Scenario? =
        dataSource.getScenario(scenarioId)?.toDomain()

    override suspend fun getScenarioContent(scenarioId: Long): ScenarioContent? =
        dataSource.getScenarioContent(scenarioId)

    override fun observeScenarioName(scenarioId: Long): Flow<String?> =
        dataSource.observeScenarioName(scenarioId)

    override suspend fun getKeepScreenOn(scenarioId: Long): Boolean =
        dataSource.getKeepScreenOn(scenarioId)

    override fun observeHasEnabledStartEvent(scenarioId: Long): Flow<Boolean> =
        dataSource.observeHasEnabledStartEvent(scenarioId)

    override suspend fun getEvent(scenarioId: Long, eventId: Long): Event? =
        dataSource.getEvent(scenarioId, eventId)?.toDomain()

    override fun observeScenarioEvents(scenarioId: Long): Flow<ScenarioEvents> =
        dataSource.observeScenarioEvents(scenarioId).map { it.toScenarioEvents() }

    override fun getScreenEventsFlow(scenarioId: Long): Flow<List<ScreenEvent>> =
        dataSource.getScreenEventsFlow(scenarioId).mapList { it.toDomainScreenEvent() }

    override fun observeScreenEventLabels(scenarioId: Long): Flow<List<EventLabel>> =
        dataSource.observeScreenEventLabels(scenarioId).mapList { EventLabel(it.id, it.name) }

    override fun observeTriggerEventLabels(scenarioId: Long): Flow<List<EventLabel>> =
        dataSource.observeTriggerEventLabels(scenarioId).mapList { EventLabel(it.id, it.name) }

    override fun observeScenarioOCRAlphabets(scenarioId: Long): Flow<Set<OCRAlphabet>> =
        dataSource.observeScenarioOCRAlphabets(scenarioId).map { rawAlphabets ->
            buildSet {
                rawAlphabets.forEach { raw ->
                    val alphabet = raw?.let {
                        try {
                            OCRAlphabet.valueOf(it)
                        } catch (_: IllegalArgumentException) {
                            OCRAlphabet.LATIN
                        }
                    } ?: OCRAlphabet.LATIN
                    add(alphabet)
                }
            }
        }

    override fun observeScenarioEventLabelsByPriority(scenarioId: Long): Flow<ScenarioEventLabels> =
        dataSource.observeScenarioEventProjections(scenarioId).map { rows ->
            val screenEvents = mutableListOf<EventLabel>()
            val triggerEvents = mutableListOf<EventLabel>()
            for (row in rows) {
                val label = EventLabel(row.id, row.name)
                when (row.type) {
                    EventType.IMAGE_EVENT -> screenEvents.add(label)
                    EventType.TRIGGER_EVENT -> triggerEvents.add(label)
                }
            }
            ScenarioEventLabels(screenEvents, triggerEvents)
        }

    override fun observeScenarioTimelineMetadata(scenarioId: Long): Flow<ScenarioTimelineMetadata> =
        combine(
            observeScenarioEventLabelsByPriority(scenarioId),
            dataSource.observeScenarioConditionLabels(scenarioId),
            dataSource.observeScenarioActionTypes(scenarioId),
        ) { eventLabels, conditionLabels, actionTypes ->
            val conditionNamesById = HashMap<Long, String>(conditionLabels.size * 2)
            for (row in conditionLabels) {
                conditionNamesById[row.id] = row.name
            }
            val actionKindsByEventId = HashMap<Long, MutableList<ActionKind>>()
            for (row in actionTypes) {
                actionKindsByEventId.getOrPut(row.eventId) { mutableListOf() }.add(row.type.toActionKind())
            }
            ScenarioTimelineMetadata(
                screenEvents = eventLabels.screenEvents,
                triggerEvents = eventLabels.triggerEvents,
                conditionNamesById = conditionNamesById,
                actionKindsByEventId = actionKindsByEventId,
            )
        }

    override fun observeScenarioConditionsSnapshot(scenarioId: Long): Flow<ScenarioConditionsSnapshot> =
        combine(
            observeScenarioEventLabelsByPriority(scenarioId),
            dataSource.observeScenarioConditions(scenarioId),
        ) { eventLabels, conditionEntities ->
            val conditionsByEventId = HashMap<Long, MutableList<Condition>>()
            for (entity in conditionEntities) {
                conditionsByEventId.getOrPut(entity.eventId) { mutableListOf() }.add(entity.toDomain())
            }
            ScenarioConditionsSnapshot(
                screenEvents = eventLabels.screenEvents,
                triggerEvents = eventLabels.triggerEvents,
                conditionsByEventId = conditionsByEventId,
            )
        }

    override fun getCountersFlow(scenarioId: Long): Flow<List<Counter>> =
        dataSource.getCountersFlow(scenarioId).mapList { it.toDomain() }

    override suspend fun getCounters(scenarioId: Long): List<Counter> =
        dataSource.getCounters(scenarioId).map { it.toDomain() }

    override suspend fun getConditionName(conditionId: Identifier): String? =
        dataSource.getConditionName(conditionId.databaseId)

    override suspend fun getEventName(eventId: Identifier): String? =
        dataSource.getEventName(eventId.databaseId)

    override suspend fun addScenario(scenario: Scenario): Long =
        dataSource.addScenario(scenario)

    override suspend fun deleteScenario(scenarioId: Identifier): Unit =
        conditionImageWrites.withLock { dataSource.deleteScenario(scenarioId, ::clearRemovedConditionsBitmaps) }

    override suspend fun markAsUsed(scenarioId: Identifier) {
        dataSource.markAsUsed(scenarioId.databaseId)
    }

    override suspend fun addScenarioCopy(completeScenario: CompleteScenario): Long? {
        val (scenario, events, counters) = completeScenario.toDomain(cleanIds = true)
        return dataSource.addCompleteScenario(scenario, events, counters)
    }

    override suspend fun addScenarioCopy(scenarioId: Long, copyName: String): Long? =
        withContext(ioDispatcher) { dataSource.copyScenario(scenarioId, copyName) }

    override suspend fun updateScenario(scenario: Scenario, events: List<Event>, counters: List<Counter>): Boolean =
        conditionImageWrites.withLock {
            dataSource.updateScenario(scenario, events, counters, ::clearRemovedConditionsBitmaps)
        }

    override suspend fun updateScenarioDelta(delta: ScenarioSaveDelta): ScenarioSaveResult =
        conditionImageWrites.withLock {
            dataSource.updateScenarioDelta(delta, ::clearRemovedConditionsBitmaps)
        }

    override suspend fun discardUnreferencedConditionImages(paths: List<String>) {
        if (paths.isEmpty()) return
        try {
            conditionImageWrites.withLock { clearRemovedConditionsBitmaps(paths) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not clean up discarded condition images", error)
        }
    }

    override suspend fun migrateLegacyImageConditions(): Boolean = conditionImageWrites.withLock {
        val legacyConditions = dataSource.getLegacyImageConditions()
        Log.i(TAG, "Migrating ${legacyConditions.size} image conditions...")

        var success = true
        val conditionsByPath = legacyConditions.groupBy { it.path }

        for ((oldPath, conditions) in conditionsByPath) {
            if (oldPath == null || oldPath.endsWith(FILE_EXTENSION_PNG)) continue
            try {
                val converted = conditions.firstNotNullOfOrNull { condition ->
                    val width = (condition.areaRight ?: 0) - (condition.areaLeft ?: 0)
                    val height = (condition.areaBottom ?: 0) - (condition.areaTop ?: 0)
                    if (width <= 0 || height <= 0) null
                    else bitmapRepository.migrateImageConditionBitmap(oldPath, width, height)
                }
                if (converted == null) {
                    success = false
                    Log.w(TAG, "Can't migrate legacy image $oldPath")
                    continue
                }

                var committed = false
                try {
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        dataSource.updateLegacyImageConditionPath(oldPath, converted.path)
                        committed = true
                        cleanUpLegacyConditionImage(oldPath)
                    }
                } finally {
                    if (!committed && converted.wasCreated) {
                        withContext(NonCancellable) { cleanUpLegacyConditionImage(converted.path) }
                    }
                }
            } catch (error: IOException) {
                success = false
                Log.w(TAG, "Can't convert legacy image $oldPath", error)
            } catch (error: SQLiteException) {
                success = false
                Log.w(TAG, "Can't update references for legacy image $oldPath", error)
            }
        }

        success
    }

    private suspend fun cleanUpLegacyConditionImage(path: String) {
        try {
            clearRemovedConditionsBitmaps(listOf(path))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not clean up legacy image conversion file $path", error)
        }
    }

    /**
     * Remove bitmaps from the application data folder.
     * @param removedPath the list of path for the bitmaps to be removed.
     */
    private suspend fun clearRemovedConditionsBitmaps(removedPath: List<String>) {
        Log.d(TAG, "Clearing removed conditions bitmaps: $removedPath")
        val candidates = removedPath.filter(String::isNotEmpty).distinct()
        if (candidates.isEmpty()) return
        val referencedPaths = dataSource.getReferencedImagePaths(candidates)
        val deletedPaths = conditionImageWrites.deferDeletionOfRetainedPaths(candidates.filterNot { it in referencedPaths })

        Log.d(TAG, "Removed conditions count: ${removedPath.size}; Unused bitmaps after removal: ${deletedPaths.size}")
        if (deletedPaths.isNotEmpty()) bitmapRepository.deleteImageConditionBitmaps(deletedPaths)
    }
}

/** Tag for logs. */
private const val TAG = "RepositoryImpl"

private fun ActionType.toActionKind(): ActionKind = when (this) {
    ActionType.CLICK -> ActionKind.CLICK
    ActionType.SWIPE -> ActionKind.SWIPE
    ActionType.PAUSE -> ActionKind.PAUSE
    ActionType.INTENT -> ActionKind.INTENT
    ActionType.TOGGLE_EVENT -> ActionKind.TOGGLE_EVENT
    ActionType.CHANGE_COUNTER -> ActionKind.CHANGE_COUNTER
    ActionType.NOTIFICATION -> ActionKind.NOTIFICATION
    ActionType.SYSTEM -> ActionKind.SYSTEM
    ActionType.TEXT -> ActionKind.TEXT
    ActionType.EXTERNAL_ACTION -> ActionKind.EXTERNAL_ACTION
    ActionType.PLAY_SOUND -> ActionKind.PLAY_SOUND
    ActionType.CAPTURE_SCREENSHOT -> ActionKind.CAPTURE_SCREENSHOT
    ActionType.SPLIT_ACTION -> ActionKind.SPLIT_ACTION
}
