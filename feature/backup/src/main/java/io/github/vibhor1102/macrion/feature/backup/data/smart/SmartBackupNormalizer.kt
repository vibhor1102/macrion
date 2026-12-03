/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.backup.data.smart

import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.database.entity.*
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.isUsableInBackup
import io.github.vibhor1102.macrion.core.domain.model.condition.isUsableInBackup
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportAnalyzer
import io.github.vibhor1102.macrion.feature.backup.data.BackupScenarioAudit
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssueKind
import io.github.vibhor1102.macrion.feature.backup.data.KlickrGestureAdapter
import io.github.vibhor1102.macrion.feature.backup.data.NormalizedBackupContent
import io.github.vibhor1102.macrion.feature.backup.data.hasValidClickTarget
import io.github.vibhor1102.macrion.feature.backup.data.normalizeIgnoredClickTargets
import io.github.vibhor1102.macrion.feature.backup.data.positionCounterNames
import io.github.vibhor1102.macrion.feature.backup.data.requireUniqueIds
import io.github.vibhor1102.macrion.feature.backup.data.array
import io.github.vibhor1102.macrion.feature.backup.data.long
import io.github.vibhor1102.macrion.feature.backup.data.obj
import io.github.vibhor1102.macrion.feature.backup.data.text
import io.github.vibhor1102.macrion.feature.backup.data.base.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

@OptIn(ExperimentalSerializationApi::class)
internal fun BackupScenarioAudit.normalizeSmartBackup(
    source: JsonObject,
    format: BackupArchiveFormat,
    version: Int,
): NormalizedBackupContent? {
    val body = source.obj("scenario")
    if (!fields(body, setOf("scenario", "events", "counters") + if (version < 13) setOf("endConditions") else emptySet(), "", ImportIssueKind.SCENARIO) ||
        !audit(JsonObject(body.obj("scenario") - if (version < 13) setOf("endConditionOperator") else emptySet()), ScenarioEntity.serializer().descriptor, "", ImportIssueKind.SCENARIO) ||
        !audit(body["counters"] ?: JsonArray(emptyList()), ListSerializer(CountersEntity.serializer()).descriptor, "", ImportIssueKind.SCENARIO)) return null
    if (version < 20) require((body["counters"] as? JsonArray).orEmpty().isEmpty()) { "counter definitions before schema 20" }
    if (version < 13) {
        body.obj("scenario")["endConditionOperator"]?.let { require(it.jsonPrimitive.int in 1..2) { "endConditionOperator" } }
        (body["endConditions"] as? JsonArray).orEmpty().forEach { element ->
            val condition = element.jsonObject
            require(condition.keys.all { it in setOf("id", "scenarioId", "eventId", "executions") }) { "endConditions" }
            condition.long("id"); condition.long("eventId")
            condition["executions"]?.jsonPrimitive?.int
            require(condition.long("scenarioId") == body.obj("scenario").long("id")) { "endConditions.scenarioId" }
        }
    }
    val modern = format == BackupArchiveFormat.KLICKR_COMPATIBLE && version >= 24
    val originalEvents = body.array("events")
    val cleanEvents = originalEvents.mapNotNull { element ->
        val event = element as? JsonObject ?: return@mapNotNull omittedEvent("?", "event layout")
        val name = runCatching { event.obj("event").text("name") }.getOrDefault("?")
        try {
            if (!fields(event, setOf("event", "actions", "conditions"), name, ImportIssueKind.EVENT) ||
                !audit(event.obj("event"), EventEntity.serializer().descriptor, name, ImportIssueKind.EVENT)) return@mapNotNull null
            // Dropping an unknown condition would broaden the trigger. Drop the entire event instead.
            if (!audit(event.array("conditions"), ListSerializer(ConditionEntity.serializer()).descriptor, name, ImportIssueKind.EVENT)) return@mapNotNull null
            val actions = event.array("actions").mapNotNull { raw ->
                val actionName = runCatching { raw.jsonObject.obj("action").text("name") }.getOrDefault("?")
                try {
                    val converted = if (modern || raw.jsonObject.containsKey("gestureFingers")) KlickrGestureAdapter.convert(raw.jsonObject, dumb = false) else raw.jsonObject
                    if (!audit(historicalActionForAudit(converted, version), CompleteActionEntity.serializer().descriptor, actionName, ImportIssueKind.ACTION)) null
                    else {
                        if (modern || (format == BackupArchiveFormat.MACRION_NATIVE && version >= 31)) {
                            require(Json.decodeFromJsonElement<CompleteActionEntity>(converted).isUsableInBackup()) { "incomplete action" }
                        }
                        converted
                    }
                } catch (error: IllegalArgumentException) {
                    issue(actionName, ImportIssueKind.ACTION, error.message.orEmpty().take(160)); null
                } catch (error: NoSuchElementException) {
                    issue(actionName, ImportIssueKind.ACTION, error.message.orEmpty().take(160)); null
                }
            }
            if (actions.isEmpty()) return@mapNotNull omittedEvent(name, "")
            JsonObject(event + ("actions" to JsonArray(actions)))
        } catch (error: IllegalArgumentException) { omittedEvent(name, error.message.orEmpty().take(160)) }
        catch (error: NoSuchElementException) { omittedEvent(name, error.message.orEmpty().take(160)) }
    }
    val cleanBody = JsonObject(body + ("events" to JsonArray(cleanEvents)))
    val parsed = if ((format == BackupArchiveFormat.MACRION_NATIVE && version < 31) ||
        (format == BackupArchiveFormat.KLICKR_COMPATIBLE && version < 24)) {
        ScenarioSerializer().deserialize(JsonObject(source.filterKeys { it in setOf("format", "version", "screenWidth", "screenHeight", "scenario") } +
            ("scenario" to cleanBody)).toString().byteInputStream(), format)?.scenario ?: return null
    } else Json.decodeFromJsonElement<CompleteScenario>(cleanBody)
    val canonical = parsed.copy(events = parsed.events.map(CompleteEventEntity::normalizeIgnoredClickTargets))
    val originalEventsById = cleanEvents.indexFirstById { it.obj("event").long("id") }
    val parsedEventIds = canonical.events.mapTo(mutableSetOf()) { it.event.id }
    if (version < 20) {
        // Historical adapters deliberately create counters, aggregate toggles, and add a stop event.
        // Inspect the migrated native shape, rather than mistaking those migrations for data loss.
        val kept = canonical.events.filter { event ->
            val original = originalEventsById[event.event.id]
            if (original == null) true else {
                val requiredConditions = original.array("conditions").map { it.jsonObject.long("id") }.toSet()
                val valid = event.conditions.map { it.id }.toSet().containsAll(requiredConditions)
                if (!valid) omittedEvent(event.event.name, "conditions")
                val actualIds = event.actions.map { it.action.id }.toSet()
                original.array("actions").forEach { action ->
                    val value = action.jsonObject.obj("action")
                    if (value.long("id") !in actualIds && !(version < 13 && value.text("type") == "TOGGLE_EVENT")) issue(value.text("name"), ImportIssueKind.ACTION, "legacy conversion")
                }
                valid
            }
        }
        cleanEvents.filter { it.obj("event").long("id") !in parsedEventIds }
            .forEach { omittedEvent(it.obj("event").text("name"), "legacy conversion") }
        if (version < 13) {
            val retainedIds = kept.map { it.event.id }.toSet()
            require((body["endConditions"] as? JsonArray).orEmpty().all { it.jsonObject.long("eventId") in retainedIds && it.jsonObject.long("eventId") in originalEventsById }) { "endConditions.eventId" }
        }
        val native = Json.encodeToJsonElement(ScenarioBackup(MACRION_FORMAT_NAME, DATABASE_VERSION,
            source["screenWidth"]?.jsonPrimitive?.int ?: 0, source["screenHeight"]?.jsonPrimitive?.int ?: 0,
            canonical.copy(events = kept))).jsonObject
        val checked = BackupImportAnalyzer().analyze(native, BackupArchiveFormat.MACRION_NATIVE, false)
        recordIssues(checked.issues)
        return checked.json?.let { NormalizedBackupContent(it, checked.conditionImageNames) }
    }
    require(canonical.counters.size == ((body["counters"] as? JsonArray)?.size ?: 0)) { "counter definitions" }
    cleanEvents.filter { it.obj("event").long("id") !in parsedEventIds }.forEach { omittedEvent(it.obj("event").text("name"), "legacy conversion") }
    val verifiedEvents = canonical.events.mapNotNull { event ->
        val name = event.event.name
        val raw = originalEventsById.getValue(event.event.id)
        if (raw.array("conditions").size != event.conditions.size ||
            raw.array("conditions").map { it.jsonObject.long("id") }.toSet() != event.conditions.map { it.id }.toSet()) {
            return@mapNotNull omittedEvent(name, "conditions")
        }
        if (event.event.conditionOperator !in 1..2 || event.conditions.isEmpty() || event.conditions.any {
            !it.isUsableInBackup() || it.eventId != event.event.id ||
                ((it.type in screenConditionTypes) != (event.event.type == EventType.IMAGE_EVENT))
        }) return@mapNotNull omittedEvent(name, "conditions")
        val parsedIds = event.actions.map { it.action.id }.toSet()
        val rawActions = raw.array("actions")
        rawActions.filter { it.jsonObject.obj("action").long("id") !in parsedIds }.forEach {
            issue(it.jsonObject.obj("action").text("name"), ImportIssueKind.ACTION, "legacy conversion")
        }
        val rawActionsById = rawActions.indexFirstById { it.jsonObject.obj("action").long("id") }
        val actions = event.actions.filter { action ->
            val rawAction = rawActionsById.getValue(action.action.id).jsonObject
            val relationsPreserved = listOf("intentExtras" to action.intentExtras.size, "eventsToggle" to action.eventsToggle.size,
                "splitItems" to action.splitItems.size).all { (key, count) -> ((rawAction[key] as? JsonArray)?.size ?: 0) == count }
            val valid = relationsPreserved && action.action.eventId == event.event.id && action.isUsableInBackup() &&
                action.splitItems.all { it.actionId == action.action.id && it.type in setOf(ActionType.CLICK, ActionType.SWIPE) } &&
                action.intentExtras.all { it.actionId == action.action.id } && action.eventsToggle.all { it.actionId == action.action.id }
            if (!valid) issue(action.action.name, ImportIssueKind.ACTION, action.action.type.name)
            valid
        }.map { complete ->
            if (complete.action.type == ActionType.TOGGLE_EVENT && complete.action.toggleAll == true)
                complete.copy(eventsToggle = emptyList()) else complete
        }
        if (actions.isEmpty()) omittedEvent(name, "") else event.copy(actions = actions)
    }
    val counterNames = canonical.counters.mapTo(mutableSetOf()) { it.name }
    val events = removeBrokenReferences(verifiedEvents, counterNames)
    if (events.isEmpty()) return null
    requireUniqueIds(events.map { it.event.id })
    requireUniqueIds(events.flatMap { it.conditions }.map { it.id })
    requireUniqueIds(events.flatMap { it.actions }.map { it.action.id })
    requireUniqueIds(events.flatMap { it.actions }.flatMap { it.splitItems }.map { it.id })
    val normalized = canonical.copy(events = events.sortedBy { it.event.priority }.mapIndexed { index, event ->
        event.copy(event = event.event.copy(priority = index), actions = event.actions.sortedBy { it.action.priority }.mapIndexed { priority, action -> action.copy(action = action.action.copy(priority = priority)) })
    })
    val json = Json.encodeToJsonElement(ScenarioBackup(MACRION_FORMAT_NAME, DATABASE_VERSION,
        source["screenWidth"]?.jsonPrimitive?.int ?: 0, source["screenHeight"]?.jsonPrimitive?.int ?: 0, normalized)).jsonObject
    // Restore always deserializes normalized JSON as the native format.
    val imageNames = normalized.exportedConditionImagePaths().map(String::withoutMacrionSubExtension).toSet()
    return NormalizedBackupContent(json, imageNames)
}

/** Removing an event can invalidate another event's toggles. Repeat until its graph is stable. */
private fun BackupScenarioAudit.removeBrokenReferences(
    verifiedEvents: List<CompleteEventEntity>,
    counterNames: Set<String>,
): List<CompleteEventEntity> {
    var events = verifiedEvents
    while (true) {
        val eventIds = events.mapTo(mutableSetOf()) { it.event.id }
        val next = events.mapNotNull { event ->
            val actions = event.actions.filter { complete ->
                val valid = complete.hasValidReferences(event, counterNames, eventIds)
                if (!valid) issue(complete.action.name, ImportIssueKind.REFERENCE, "")
                valid
            }
            if (actions.isEmpty()) omittedEvent(event.event.name, "") else event.copy(actions = actions)
        }
        if (next == events) return events
        events = next
    }
}

private fun CompleteActionEntity.hasValidReferences(
    event: CompleteEventEntity,
    counterNames: Set<String>,
    eventIds: Set<Long>,
): Boolean {
    val positionNames = action.positionCounterNames() + splitItems.flatMap { it.positionCounterNames() }
    if (!positionNames.all { it in counterNames } || splitItems.any {
        it.type == ActionType.CLICK && !event.hasValidClickTarget(it.clickPositionType, it.clickOnConditionId)
    }) return false

    return when (action.type) {
        ActionType.CHANGE_COUNTER -> action.counterOperationValueType != CounterOperationValueType.CONDITION ||
            (event.event.type == EventType.IMAGE_EVENT && event.conditions.any {
                it.id == action.counterOperationConditionId && it.shouldBeDetected != false
            })
        ActionType.CLICK -> event.hasValidClickTarget(action.clickPositionType, action.clickOnConditionId)
        ActionType.TOGGLE_EVENT -> action.toggleAll == true || eventsToggle.all { it.toggleEventId in eventIds }
        else -> true
    }
}

private fun BackupScenarioAudit.omittedEvent(name: String, detail: String): Nothing? {
    issue(name, ImportIssueKind.EVENT, detail)
    return null
}

private fun historicalActionForAudit(value: JsonObject, version: Int): JsonObject {
    val action = value.obj("action")
    val keys = mutableSetOf<String>()
    if (version < 20 && action.text("type") == "NOTIFICATION") {
        keys += setOf("notificationMessageType", "notificationMessageCounterName")
        require(action["notificationMessageType"]?.jsonPrimitive?.content in NotificationMessageType.entries.map { it.name }) { "notificationMessageType" }
    }
    if (version < 13 && action.text("type") == "TOGGLE_EVENT") {
        keys += setOf("toggleEventId", "toggleEventType")
        action.long("toggleEventId")
        require(action["toggleEventType"]?.jsonPrimitive?.content in EventToggleType.entries.map { it.name }) { "toggleEventType" }
    }
    if (version < 11 && action.text("type") == "CLICK") {
        keys += "clickOnCondition"
        require(action["clickOnCondition"]?.jsonPrimitive?.booleanOrNull != null) { "clickOnCondition" }
    }
    return JsonObject(value + ("action" to JsonObject(action - keys)))
}

private fun <T> Iterable<T>.indexFirstById(id: (T) -> Long): Map<Long, T> = buildMap {
    for (item in this@indexFirstById) putIfAbsent(id(item), item)
}

private val screenConditionTypes = setOf(ConditionType.ON_IMAGE_DETECTED, ConditionType.ON_COLOR_DETECTED,
    ConditionType.ON_TEXT_DETECTED, ConditionType.ON_NUMBER_DETECTED)
