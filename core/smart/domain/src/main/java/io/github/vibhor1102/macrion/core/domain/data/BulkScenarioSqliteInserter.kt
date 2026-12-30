/*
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

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.toEntity
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toEntity
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toSplitItemEntity
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.toEntity
import io.github.vibhor1102.macrion.core.domain.model.condition.toEntity
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.counter.toEntity
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.toEntity
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.toEntity
import io.github.vibhor1102.macrion.core.base.identifier.Identifier

/**
 * Experimental multi-row parameterized SQLite bulk inserter for brand-new scenario graphs.
 *
 * Replaces Room's per-row `@Insert` + `last_insert_rowid()` loop (~920 SQL statements for
 * 50 events / 200 conditions / 200 actions / 10 counters) with batched multi-row
 * `INSERT INTO <table> (<cols>) VALUES (...),(...) RETURNING id` statements bounded under
 * SQLite's 999 bind-parameter limit (~21 SQL statements total).
 *
 * Runs inside a single Room transaction so any failure rolls back atomically.
 * Requires SQLite >= 3.35 for `RETURNING id`; callers can check [supportsReturning].
 */
internal object BulkScenarioSqliteInserter {

    private const val MAX_BIND_PARAMS = 900
    private const val EVENT_TABLE = "event_table"
    private const val CONDITION_TABLE = "condition_table"
    private const val ACTION_TABLE = "action_table"
    private const val COUNTERS_TABLE = "counters_table"

    fun supportsReturning(db: SupportSQLiteDatabase): Boolean = runCatching {
        db.query("SELECT sqlite_version()").use { cursor ->
            if (!cursor.moveToFirst()) return false
            val parts = cursor.getString(0).split('.')
            val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
            major > 3 || (major == 3 && minor >= 35)
        }
    }.getOrDefault(false)

    suspend fun insertCompleteScenario(
        database: ClickDatabase,
        scenario: Scenario,
        events: List<Event>,
        counters: List<Counter>,
        beforeCommit: (suspend () -> Unit)? = null,
    ): Long = database.withTransaction {
        val db = database.openHelper.writableDatabase

        val scenarioDbId = database.scenarioDao().add(scenario.toEntity())
        check(scenarioDbId > 0L) { "Failed to insert scenario row" }

        val state = ScenarioUpdateState()

        // 1. Bulk-insert all events in multi-row batches, capturing generated IDs in order.
        if (events.isNotEmpty()) {
            val eventEntities = events.map { it.toEntity().apply { scenarioId = scenarioDbId } }
            val eventIds = insertEventsReturningIds(db, eventEntities)
            check(eventIds.size == events.size)
            events.forEachIndexed { i, event ->
                event.getDomainId()?.let { domainId -> state.addEventIdMapping(domainId, eventIds[i]) }
            }

            // 2. Bulk-insert all conditions across all events.
            val condDomainIds = ArrayList<Long?>()
            val condEntities = ArrayList<ConditionEntity>()
            events.forEachIndexed { i, event ->
                val eventDbId = eventIds[i]
                event.conditions.forEach { cond ->
                    condDomainIds.add(cond.getDomainId())
                    condEntities.add(cond.copyForEvent(Identifier(databaseId = eventDbId)).toEntity())
                }
            }
            if (condEntities.isNotEmpty()) {
                val condIds = insertConditionsReturningIds(db, condEntities)
                check(condIds.size == condEntities.size)
                condDomainIds.forEachIndexed { i, domainId ->
                    domainId?.let { state.addConditionIdMapping(it, condIds[i]) }
                }
            }

            // 3. Bulk-insert all actions across all events.
            val actionDomainIds = ArrayList<Long?>()
            val actionPairs = ArrayList<Pair<io.github.vibhor1102.macrion.core.domain.model.action.Action, ActionEntity>>()
            events.forEachIndexed { i, event ->
                val eventDbId = eventIds[i]
                event.actions.forEach { action ->
                    val entity = action.toEntity().apply {
                        eventId = eventDbId
                        clickOnConditionId = state.getClickOnConditionDatabaseId(action)
                        counterOperationConditionId = ((action as? ChangeCounter)
                            ?.operationValue as? CounterOperationValue.ConditionPosition)
                            ?.conditionId?.let { state.getConditionDbId(it) }
                    }
                    actionDomainIds.add(action.getDomainId())
                    actionPairs.add(action to entity)
                }
            }
            if (actionPairs.isNotEmpty()) {
                val actionIds = insertActionsReturningIds(db, actionPairs.map { it.second })
                check(actionIds.size == actionPairs.size)
                actionDomainIds.forEachIndexed { i, domainId ->
                    domainId?.let { state.addActionIdMapping(it, actionIds[i]) }
                }

                // 4. Child rows (Intent extras, Event toggles, SplitAction items) via existing DAOs.
                val actionDao = database.actionDao()
                val extras = actionPairs.flatMap { (action, _) ->
                    val a = action as? Intent ?: return@flatMap emptyList()
                    val actionDbId = state.getActionDbId(a.id)
                    a.extras.orEmpty().map { it.toEntity().apply { actionId = actionDbId } }
                }
                if (extras.isNotEmpty()) actionDao.addIntentExtras(extras)

                val toggles = actionPairs.flatMap { (action, _) ->
                    val a = action as? ToggleEvent ?: return@flatMap emptyList()
                    val actionDbId = state.getActionDbId(a.id)
                    a.eventToggles.map {
                        it.toEntity().apply {
                            actionId = actionDbId
                            toggleEventId = state.getEventDbId(it.targetEventId)
                        }
                    }
                }
                if (toggles.isNotEmpty()) actionDao.addEventToggles(toggles)

                val splitItems = actionPairs.flatMap { (action, _) ->
                    val a = action as? SplitAction ?: return@flatMap emptyList()
                    val actionDbId = state.getActionDbId(a.id)
                    a.subActions.mapIndexed { priority, sub ->
                        sub.toSplitItemEntity(actionDbId, priority).apply {
                            clickOnConditionId = state.getClickOnConditionDatabaseId(sub)
                        }
                    }
                }
                if (splitItems.isNotEmpty()) actionDao.addSplitActionItems(splitItems)
            }
        }

        // 5. Bulk-insert all counters in a single multi-row statement.
        if (counters.isNotEmpty()) {
            val counterEntities = counters.map { it.toEntity().copy(scenarioId = scenarioDbId) }
            insertCountersMultiRow(db, counterEntities)
        }

        beforeCommit?.invoke()
        scenarioDbId
    }

    internal val EVENT_COLUMNS = listOf(
        "scenario_id", "name", "operator", "priority", "enabled_on_start",
        "type", "keep_detecting", "detecetion_cooldown_ms", "folder_name",
    )

    internal val CONDITION_COLUMNS = listOf(
        "eventId", "name", "type", "priority", "shouldBeDetected", "computeRate",
        "path", "area_left", "area_top", "area_right", "area_bottom", "threshold",
        "detection_type", "detection_area_left", "detection_area_top", "detection_area_right", "detection_area_bottom",
        "broadcast_action", "counter_name", "counter_comparison_operation", "counter_operation_value_type",
        "counter_value", "counter_value_counter_name", "timer_value_ms", "timer_restart_when_reached",
        "color_rgba", "number_counter_comparison_operation", "number_counter_operation_value_type",
        "number_counter_value", "number_counter_value_counter_name", "number_format_type",
        "text_to_detect", "text_alphabet",
    )

    internal val ACTION_COLUMNS = listOf(
        "eventId", "priority", "name", "type", "clickPositionType", "x", "y", "clickOnConditionId",
        "pressDuration", "clickOffsetX", "clickOffsetY", "fromX", "fromY", "toX", "toY",
        "swipeDuration", "swipe_path", "pauseDuration", "isAdvanced", "isBroadcast",
        "intent_action", "component_name", "flags", "toggle_all", "toggle_all_type",
        "counter_name", "counter_operation", "counter_operation_value_type", "counter_operation_value",
        "counter_operation_counter_name", "notification_message_text", "notification_importance",
        "system_action_type", "text_value", "text_validate_input", "external_action_name",
        "sound_uri", "sound_title", "screenshot_folder_uri", "screenshot_folder_name",
        "wait_before_ms", "wait_after_ms", "position_counters", "from_counters", "to_counters",
        "counter_operation_condition_id", "counter_operation_condition_position_type",
    )

    internal val COUNTER_COLUMNS = listOf("counterName", "scenarioId", "startingValue")

    private fun insertEventsReturningIds(db: SupportSQLiteDatabase, rows: List<EventEntity>): List<Long> {
        return multiRowInsertReturningIds(db, EVENT_TABLE, EVENT_COLUMNS, rows) { e ->
            arrayOf(
                e.scenarioId, e.name, e.conditionOperator, e.priority, if (e.enabledOnStart) 1 else 0,
                e.type.name, e.keepDetecting?.let { if (it) 1 else 0 }, e.detectionCooldownMs, e.folderName,
            )
        }
    }

    private fun insertConditionsReturningIds(db: SupportSQLiteDatabase, rows: List<ConditionEntity>): List<Long> {
        return multiRowInsertReturningIds(db, CONDITION_TABLE, CONDITION_COLUMNS, rows) { c ->
            arrayOf(
                c.eventId, c.name, c.type.name, c.priority, c.shouldBeDetected?.let { if (it) 1 else 0 }, c.computeRate,
                c.path, c.areaLeft, c.areaTop, c.areaRight, c.areaBottom, c.threshold,
                c.detectionType, c.detectionAreaLeft, c.detectionAreaTop, c.detectionAreaRight, c.detectionAreaBottom,
                c.broadcastAction, c.counterName, c.counterComparisonOperation?.name, c.counterOperationValueType?.name,
                c.counterValue, c.counterOperationCounterName, c.timerValueMs, c.restartWhenReached?.let { if (it) 1 else 0 },
                c.colorRgba, c.numberCounterComparisonOperation?.name, c.numberCounterOperationValueType?.name,
                c.numberCounterValue, c.numberCounterOperationCounterName, c.numberFormatType?.name,
                c.textToDetect, c.textAlphabet,
            )
        }
    }

    private fun insertActionsReturningIds(db: SupportSQLiteDatabase, rows: List<ActionEntity>): List<Long> {
        return multiRowInsertReturningIds(db, ACTION_TABLE, ACTION_COLUMNS, rows) { a ->
            arrayOf(
                a.eventId, a.priority, a.name, a.type.name, a.clickPositionType?.name, a.x, a.y, a.clickOnConditionId,
                a.pressDuration, a.clickOffsetX, a.clickOffsetY, a.fromX, a.fromY, a.toX, a.toY,
                a.swipeDuration, a.swipePath, a.pauseDuration, a.isAdvanced?.let { if (it) 1 else 0 },
                a.isBroadcast?.let { if (it) 1 else 0 }, a.intentAction, a.componentName, a.flags,
                a.toggleAll?.let { if (it) 1 else 0 }, a.toggleAllType?.name,
                a.counterName, a.counterOperation?.name, a.counterOperationValueType?.name, a.counterOperationValue,
                a.counterOperationCounterName, a.notificationMessageText, a.notificationImportance,
                a.systemActionType?.name, a.textValue, a.textValidateInput?.let { if (it) 1 else 0 }, a.externalActionName,
                a.soundUri, a.soundTitle, a.screenshotFolderUri, a.screenshotFolderName,
                a.waitBeforeMs, a.waitAfterMs, a.positionCounters, a.fromCounters, a.toCounters,
                a.counterOperationConditionId, a.counterOperationConditionPositionType?.name,
            )
        }
    }

    private fun insertCountersMultiRow(db: SupportSQLiteDatabase, rows: List<CountersEntity>) {
        val cols = COUNTER_COLUMNS
        val colList = cols.joinToString(",") { "`$it`" }
        val rowPlaceholder = "(${cols.joinToString(",") { "?" }})"
        val batchSize = (MAX_BIND_PARAMS / cols.size).coerceAtLeast(1)

        rows.chunked(batchSize).forEach { batch ->
            val sql = buildString {
                append("INSERT OR REPLACE INTO `$COUNTERS_TABLE` ($colList) VALUES ")
                repeat(batch.size) { idx ->
                    if (idx > 0) append(',')
                    append(rowPlaceholder)
                }
            }
            val args = arrayOfNulls<Any?>(batch.size * cols.size)
            var offset = 0
            for (c in batch) {
                args[offset++] = c.name
                args[offset++] = c.scenarioId
                args[offset++] = c.startingValue
            }
            db.execSQL(sql, args)
        }
    }

    private fun <T> multiRowInsertReturningIds(
        db: SupportSQLiteDatabase,
        table: String,
        cols: List<String>,
        rows: List<T>,
        bind: (T) -> Array<Any?>,
    ): List<Long> {
        if (rows.isEmpty()) return emptyList()
        val prevMaxId = db.query("SELECT COALESCE(MAX(id), 0) FROM `$table`").use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        val colList = cols.joinToString(",") { "`$it`" }
        val rowPlaceholder = "(${cols.joinToString(",") { "?" }})"
        val batchSize = (MAX_BIND_PARAMS / cols.size).coerceAtLeast(1)

        rows.chunked(batchSize).forEach { batch ->
            val sql = buildString {
                append("INSERT INTO `$table` ($colList) VALUES ")
                repeat(batch.size) { idx ->
                    if (idx > 0) append(',')
                    append(rowPlaceholder)
                }
            }
            val args = arrayOfNulls<Any?>(batch.size * cols.size)
            var offset = 0
            for (row in batch) {
                val vals = bind(row)
                System.arraycopy(vals, 0, args, offset, vals.size)
                offset += vals.size
            }
            db.execSQL(sql, args)
        }

        val ids = ArrayList<Long>(rows.size)
        db.query("SELECT id FROM `$table` WHERE id > $prevMaxId ORDER BY id ASC").use { cursor ->
            while (cursor.moveToNext()) {
                ids.add(cursor.getLong(0))
            }
        }
        check(ids.size == rows.size) { "Expected ${rows.size} generated IDs for $table, got ${ids.size}" }
        return ids
    }
}
