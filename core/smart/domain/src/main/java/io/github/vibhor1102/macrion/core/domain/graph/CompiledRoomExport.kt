/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.vibhor1102.macrion.core.base.interfaces.EntityWithId
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.event.toDomain
import java.security.MessageDigest

internal data class RoomScenarioState(val complete: CompleteScenario, val stats: ScenarioStatsEntity?) {
    fun fingerprint(): String {
        val canonical = complete.canonicalRoomOrder()
        val snapshot = ClickDatabaseBridge.compileFromCompleteScenario(canonical, stats)
        check(ClickDatabaseBridge.materializeCompleteScenario(snapshot) == canonical) {
            "Room scenario ${complete.scenario.id} contains unsupported CSG fields"
        }
        return MessageDigest.getInstance("SHA-256").digest(snapshot.encode()).joinToString("") { "%02x".format(it) }
    }
}

internal fun CompiledScenarioSnapshot.roomUsage(): ScenarioStatsEntity? =
    if (startCount == 0L && lastStartTimestampMs == 0L) null
    else ScenarioStatsEntity(0, scenarioId, lastStartTimestampMs, startCount)

/** The caller supplies the Room transaction so the graph and usage are read at the same revision. */
internal suspend fun ClickDatabase.readRoomScenario(id: Long): RoomScenarioState? {
    val dao = scenarioDao()
    val complete = dao.getCompleteScenario(id) ?: return null
    val stats = dao.getScenarioStats(id)
    check(stats.size <= 1) { "Multiple Room usage rows for scenario $id" }
    return RoomScenarioState(complete, stats.singleOrNull())
}

internal suspend fun ClickDatabase.updateFromCompiledScenario(
    snapshot: CompiledScenarioSnapshot,
    expectedAnchor: String,
    images: CompiledImageFiles,
): String = withTransaction {
    val id = snapshot.scenarioId
    val old = readRoomScenario(id) ?: throw CsgEditConflictException("Room scenario $id was removed")
    val oldFingerprint = old.fingerprint()
    if (images.anchor(oldFingerprint, old.complete, isolated = false) != expectedAnchor) {
        throw CsgEditConflictException("Room scenario $id changed since import or its last export")
    }
    val desired = images.forExistingRoomScenario(ClickDatabaseBridge.materializeCompleteScenario(snapshot), old.complete)
    desired.requireValidAutomation()
    val stats = (old.stats ?: ScenarioStatsEntity(0L, id, 0L, 0L)).copy(
        lastStartTimestampMs = snapshot.lastStartTimestampMs,
        startCount = snapshot.startCount,
    )
    val nextFingerprint = RoomScenarioState(desired, stats).fingerprint()
    if (oldFingerprint == nextFingerprint) return@withTransaction expectedAnchor

    val events = changedRows(old.complete.events.map { it.event }, desired.events.map { it.event }) { it.scenarioId }
    val conditions = changedRows(old.complete.conditions(), desired.conditions()) { it.eventId }
    val oldActions = old.complete.actions()
    val desiredActions = desired.actions()
    val actions = changedRows(oldActions.map { it.action }, desiredActions.map { it.action }) { it.eventId }
    val extras = changedRows(oldActions.flatMap { it.intentExtras }, desiredActions.flatMap { it.intentExtras }) { it.actionId }
    val toggles = changedRows(oldActions.flatMap { it.eventsToggle }, desiredActions.flatMap { it.eventsToggle }) { it.actionId }
    val splits = changedRows(oldActions.flatMap { it.splitItems }, desiredActions.flatMap { it.splitItems }) { it.actionId }
    checkExternalTargets(id, events.removed.map { it.id }, conditions.removed.map { it.id })

    val scenarios = scenarioDao()
    val eventDao = eventDao()
    val conditionDao = conditionDao()
    val actionDao = actionDao()
    if (old.complete.scenario != desired.scenario) check(scenarios.update(desired.scenario) == 1)
    if (events.updated.isNotEmpty()) eventDao.updateEvent(events.updated)
    if (conditions.updated.isNotEmpty()) conditionDao.updateConditions(conditions.updated)
    if (actions.updated.isNotEmpty()) actionDao.updateActions(actions.updated)
    if (extras.updated.isNotEmpty()) actionDao.updateIntentExtras(extras.updated)
    if (toggles.updated.isNotEmpty()) actionDao.updateEventToggles(toggles.updated)
    if (splits.updated.isNotEmpty()) actionDao.updateSplitActionItems(splits.updated)
    if (extras.removed.isNotEmpty()) actionDao.deleteIntentExtras(extras.removed)
    if (toggles.removed.isNotEmpty()) actionDao.deleteEventToggles(toggles.removed)
    if (splits.removed.isNotEmpty()) actionDao.deleteSplitActionItems(splits.removed)
    if (actions.removed.isNotEmpty()) actionDao.deleteActions(actions.removed)
    if (conditions.removed.isNotEmpty()) conditionDao.deleteConditions(conditions.removed)
    if (events.removed.isNotEmpty()) eventDao.deleteEvents(events.removed)

    val counters = countersDao()
    val desiredCounters = desired.counters.associateBy { it.name }
    val oldCounters = old.complete.counters.associateBy { it.name }
    for (counter in desired.counters) {
        if (oldCounters[counter.name] != counter) counters.upsertCounter(counter)
    }
    for (name in oldCounters.keys) {
        if (name !in desiredCounters) counters.deleteCounter(name, id)
    }
    if (old.stats != null && old.stats != stats) scenarios.updateScenarioStats(stats)
    else if (old.stats == null && (stats.startCount != 0L || stats.lastStartTimestampMs != 0L)) scenarios.addScenarioStats(stats)

    check(readRoomScenario(id)?.fingerprint() == nextFingerprint) { "Room export did not persist the requested graph and usage" }
    images.anchor(nextFingerprint, desired, isolated = false)
}

private data class ChangedRows<T>(val updated: List<T>, val removed: List<T>)

private fun <T : EntityWithId> changedRows(old: List<T>, desired: List<T>, parentId: (T) -> Long): ChangedRows<T> {
    val originals = old.associateBy { it.id }
    val incoming = desired.associateBy { it.id }
    val updated = desired.filter { value ->
        val original = originals[value.id]
        if (original == null || parentId(original) != parentId(value)) {
            throw CsgEditConflictException("ID ${value.id} did not belong to this Room parent. Export as a new scenario.")
        }
        original != value
    }
    return ChangedRows(updated, old.filter { it.id !in incoming })
}

private fun ClickDatabase.checkExternalTargets(scenarioId: Long, events: List<Long>, conditions: List<Long>) {
    assertNoExternalTargets(
        scenarioId, events,
        "event_toggle_table t JOIN action_table a ON t.action_id = a.id JOIN event_table e ON a.eventId = e.id",
        "t.toggle_event_id",
    )
    for (column in listOf("a.clickOnConditionId", "a.counter_operation_condition_id")) {
        assertNoExternalTargets(
            scenarioId, conditions,
            "action_table a JOIN event_table e ON a.eventId = e.id",
            column,
        )
    }
    assertNoExternalTargets(
        scenarioId, conditions,
        "split_action_item_table s JOIN action_table a ON s.action_id = a.id JOIN event_table e ON a.eventId = e.id",
        "s.click_on_condition_id",
    )
}

private fun ClickDatabase.assertNoExternalTargets(
    scenarioId: Long,
    ids: List<Long>,
    join: String,
    target: String,
) {
    for (group in ids.chunked(900)) {
        val placeholders = group.joinToString(",") { "?" }
        val sql = SimpleSQLiteQuery(
            "SELECT 1 FROM $join WHERE e.scenario_id <> ? AND $target IN ($placeholders) LIMIT 1",
            (listOf(scenarioId) + group).toTypedArray(),
        )
        if (query(sql).use { it.moveToFirst() }) {
            throw CsgEditConflictException("A different Room scenario references an item this export would remove")
        }
    }
}

internal fun CompleteScenario.requireLocalChildIds() {
    val eventIds = events.map { it.event.id }.uniqueIds("events")
    val conditions = conditions()
    val conditionIds = conditions.map { it.id }.uniqueIds("conditions")
    val actions = actions()
    actions.map { it.action.id }.uniqueIds("actions")
    actions.flatMap { it.intentExtras }.map { it.id }.uniqueIds("intent extras")
    actions.flatMap { it.eventsToggle }.map { it.id }.uniqueIds("event toggles")
    actions.flatMap { it.splitItems }.map { it.id }.uniqueIds("split items")
    for ((event, eventActions, eventConditions) in events) {
        require(event.scenarioId == scenario.id && eventConditions.all { it.eventId == event.id })
        for ((action, extras, toggles, splits) in eventActions) {
            require(action.eventId == event.id && extras.all { it.actionId == action.id })
            require(action.clickOnConditionId?.let { it in conditionIds } != false &&
                action.counterOperationConditionId?.let { it in conditionIds } != false)
            require(toggles.all { it.actionId == action.id && it.toggleEventId in eventIds })
            require(splits.all { it.actionId == action.id && it.clickOnConditionId?.let { id -> id in conditionIds } != false })
        }
    }
    require(counters.all { it.scenarioId == scenario.id } && counters.map { it.name }.toSet().size == counters.size)
}

private fun List<Long>.uniqueIds(kind: String): Set<Long> = toSet().also {
    require(it.size == size && it.all { id -> id > 0 }) { "Invalid IDs for $kind" }
}

private fun CompleteScenario.conditions() = events.flatMap(CompleteEventEntity::conditions)
private fun CompleteScenario.actions() = events.flatMap(CompleteEventEntity::actions)

internal fun CompleteScenario.canonicalRoomOrder() = copy(
    events = events.sortedBy { it.event.id }.map { event ->
        event.copy(
            actions = event.actions.sortedBy { it.action.id }.map { action ->
                action.copy(
                    intentExtras = action.intentExtras.sortedBy { it.id },
                    eventsToggle = action.eventsToggle.sortedBy { it.id },
                    splitItems = action.splitItems.sortedBy { it.id },
                )
            },
            conditions = event.conditions.sortedBy { it.id },
        )
    },
    counters = counters.sortedBy { it.name },
)

/** Validate the final state, allowing a batch to remove both a target and its dependents. */
internal fun CompleteScenario.requireValidAutomation() {
    requireLocalChildIds()
    require(scenario.name.isNotBlank() && scenario.computeRate.isFinite() && scenario.detectionQuality > 0)
    require(counters.all { it.name.isNotBlank() && it.startingValue.isFinite() })
    for (row in events) {
        require(row.event.conditionOperator == AND || row.event.conditionOperator == OR)
        require((row.event.detectionCooldownMs ?: 0) >= 0)
        val event = row.toDomain()
        require(event.conditions.size == row.conditions.size && event.isComplete()) {
            "Invalid automation at event ${row.event.id}. Fix dependent actions in the same save."
        }
    }
}

/** A rename cannot affect dependencies. Keep this common path independent of event count. */
internal fun CompiledScenarioSnapshot.validateChange(next: CompiledScenarioSnapshot, edits: List<ScenarioDelta>): Boolean {
    when (val edit = edits.singleOrNull()) {
        is ScenarioDelta.UpdateActionName -> {
            require(edit.newName.isNotBlank())
            return strings.get(actions.nameIds[actions.findByDbId(edit.actionDbId)]) != edit.newName
        }
        is ScenarioDelta.UpdateConditionName -> {
            require(edit.newName.isNotBlank())
            return strings.get(conditions.nameIds[conditions.findByDbId(edit.conditionDbId)]) != edit.newName
        }
        is ScenarioDelta.RecordUsage -> return true
        else -> Unit
    }
    val complete = ClickDatabaseBridge.materializeCompleteScenario(next)
    complete.requireValidAutomation()
    return startCount != next.startCount || lastStartTimestampMs != next.lastStartTimestampMs ||
        complete.canonicalRoomOrder() != ClickDatabaseBridge.materializeCompleteScenario(this).canonicalRoomOrder()
}
