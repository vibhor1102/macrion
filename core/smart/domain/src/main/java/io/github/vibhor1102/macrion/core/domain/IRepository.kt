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

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.domain.data.ScenarioSaveDelta
import io.github.vibhor1102.macrion.core.domain.data.ScenarioSaveResult
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.EventLabel
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ExternalActionNameRef
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioConditionsSnapshot
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEventLabels
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioEvents
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioOverview
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioTimelineMetadata

import kotlinx.coroutines.flow.Flow

/**
 * Repository storing the information about the scenarios and their events.
 * Provide the access to the scenario, events, actions and conditions from the database and the conditions bitmap from
 * the application data folder.
 */
interface IRepository {

    /** The list of scenarios. */
    val scenarios: Flow<List<Scenario>>
    val scenarioOverviews: Flow<List<ScenarioOverview>>
    /** All image events from all scenarios.  */
    val allScreenEvents: Flow<List<ScreenEvent>>
    /** All trigger events from all scenarios. */
    val allTriggerEvents: Flow<List<TriggerEvent>>
    /** All conditions from all events. */
    val allConditions: Flow<List<Condition>>
    /** All screen conditions across all events, filtered in SQL. */
    val allScreenConditions: Flow<List<ScreenCondition>>
    /** All trigger conditions across all events, filtered in SQL. */
    val allTriggerConditions: Flow<List<TriggerCondition>>
    /** All actions from all events. */
    val allActions: Flow<List<Action>>
    /** Distinct `(eventId, externalActionName)` pairs projected in SQL from `action_table`. */
    val externalActionNameRefs: Flow<List<ExternalActionNameRef>>

    val hasSavedScreenEvents: Flow<Boolean>
    val hasSavedTriggerEvents: Flow<Boolean>
    val hasSavedTriggerConditions: Flow<Boolean>
    val hasSavedActions: Flow<Boolean>

    /** Tells if there is image conditions that uses the legacy image format. */
    val legacyConditionsCount: Flow<Int>

    /**
     * Add a new scenario.
     *
     * @param scenario the scenario to add.
     * @return the identifier for the newly add scenario.
     */
    suspend fun addScenario(scenario: Scenario): Long

    /**
     * Insert an externally prepared scenario. If it publishes condition image files, the caller must
     * hold [ConditionImageWrites] from publication through the database commit.
     *
     * @param completeScenario the scenario to copy.
     *
     * @return the database id of the copy, or null if the copy has encountered an error.
     */
    suspend fun addScenarioCopy(completeScenario: CompleteScenario): Long?

    /**
     * Create a copy of a scenario and insert it in the database.
     *
     * @param scenarioId the identifier of scenario to copy.
     * @param copyName the name for the copy.
     * @return the database id of the copy, or null if it could not be created.
     */
    suspend fun addScenarioCopy(scenarioId: Long, copyName: String): Long?

    /**
     * Update a scenario.
     *
     * @param scenario the scenario to update.
     * @param events the list of event for the scenario.
     * @param counters the list of counters for the scenario.
     */
    suspend fun updateScenario(scenario: Scenario, events: List<Event>, counters: List<Counter>): Boolean

    /** Apply a baseline-diffed [ScenarioSaveDelta] atomically against Room's `graph_revision` fence. */
    suspend fun updateScenarioDelta(delta: ScenarioSaveDelta): ScenarioSaveResult

    /** Remove discarded captures that have no saved scenario reference. */
    suspend fun discardUnreferencedConditionImages(paths: List<String>)

    /**
     * Delete a scenario.
     * This will delete all of its actions and conditions as well. All associated bitmaps will be removed in unused.
     *
     * @param scenarioId the identifier of the scenario to delete.
     */
    suspend fun deleteScenario(scenarioId: Identifier)

    /**
     * Mark a scenario as used.
     * This will update the ScenarioStats for this scenario.
     *
     * @param scenarioId the identifier of the scenario to update the usage stats of.
     */
    suspend fun markAsUsed(scenarioId: Identifier)

    /**
     * Get the requested scenario.
     *
     * @param scenarioId the identifier of the scenario.
     * @return the scenario.
     */
    suspend fun getScenario(scenarioId: Long): Scenario?

    /** Read the related parts of a scenario from the same database transaction. */
    suspend fun getScenarioContent(scenarioId: Long): ScenarioContent?

    fun observeScenarioName(scenarioId: Long): Flow<String?>

    suspend fun getKeepScreenOn(scenarioId: Long): Boolean

    /** Whether at least one event is enabled when this scenario starts. */
    fun observeHasEnabledStartEvent(scenarioId: Long): Flow<Boolean>

    suspend fun getEvent(scenarioId: Long, eventId: Long): Event?

    fun observeScenarioEvents(scenarioId: Long): Flow<ScenarioEvents>

    /**
     * Get the list of complete image events for a given scenario.
     *
     * @param scenarioId the identifier of the scenario to ge the events from.
     * @return the list of image events, ordered by execution priority.
     */
    fun getScreenEventsFlow(scenarioId: Long): Flow<List<ScreenEvent>>

    /** Screen event labels in execution priority order. */
    fun observeScreenEventLabels(scenarioId: Long): Flow<List<EventLabel>>

    /** Trigger event labels in name order. */
    fun observeTriggerEventLabels(scenarioId: Long): Flow<List<EventLabel>>

    /** Distinct OCR alphabets required by text conditions in this scenario's screen events. */
    fun observeScenarioOCRAlphabets(scenarioId: Long): Flow<Set<OCRAlphabet>>

    /** Lightweight event labels partitioned into screen/trigger events in priority order. */
    fun observeScenarioEventLabelsByPriority(scenarioId: Long): Flow<ScenarioEventLabels>

    /** Lightweight timeline metadata without loading full action/condition entities. */
    fun observeScenarioTimelineMetadata(scenarioId: Long): Flow<ScenarioTimelineMetadata>

    /** Event labels and conditions for a scenario without loading actions or child tables. */
    fun observeScenarioConditionsSnapshot(scenarioId: Long): Flow<ScenarioConditionsSnapshot>

    /**
     * Get the list of counters for a given scenario.
     *
     * @param scenarioId the identifier of the scenario to ge the counters from.
     * @return the list of counters.
     */
    suspend fun getCounters(scenarioId: Long): List<Counter>

    /**
     * Get the list of counters for a given scenario.
     *
     * @param scenarioId the identifier of the scenario to ge the counters from.
     * @return the list of counters.
     */
    fun getCountersFlow(scenarioId: Long): Flow<List<Counter>>

    suspend fun migrateLegacyImageConditions(): Boolean

    /**
     * Get the name of a condition by its identifier.
     *
     * @param conditionId the identifier of the condition.
     * @return the name of the condition, or null if not found.
     */
    suspend fun getConditionName(conditionId: Identifier): String?

    /**
     * Get the name of an event by its identifier.
     *
     * @param eventId the identifier of the event.
     * @return the name of the event, or null if not found.
     */
    suspend fun getEventName(eventId: Identifier): String?
}
