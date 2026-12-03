/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.backup.data.dumb

import io.github.vibhor1102.macrion.core.dumb.data.database.*
import io.github.vibhor1102.macrion.core.dumb.domain.model.isUsableInBackup
import io.github.vibhor1102.macrion.feature.backup.data.BackupScenarioAudit
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssueKind
import io.github.vibhor1102.macrion.feature.backup.data.KlickrGestureAdapter
import io.github.vibhor1102.macrion.feature.backup.data.requireUniqueIds
import io.github.vibhor1102.macrion.feature.backup.data.array
import io.github.vibhor1102.macrion.feature.backup.data.long
import io.github.vibhor1102.macrion.feature.backup.data.obj
import io.github.vibhor1102.macrion.feature.backup.data.text
import io.github.vibhor1102.macrion.feature.backup.data.base.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

@OptIn(ExperimentalSerializationApi::class)
internal fun BackupScenarioAudit.normalizeSimpleBackup(
    source: JsonObject,
    format: BackupArchiveFormat,
    version: Int,
): JsonObject? {
    val body = source.obj("dumbScenario")
    if (!fields(body, setOf("scenario", "dumbActions", "stats", "dumbActionsWithSubActions"), "", ImportIssueKind.SCENARIO) ||
        !audit(body.obj("scenario"), DumbScenarioEntity.serializer().descriptor, "", ImportIssueKind.SCENARIO)) return null
    val usesLegacyReader = version in 1..2 && format == BackupArchiveFormat.KLICKR_COMPATIBLE
    val rawActions = body.array("dumbActions")
    val extrasById = buildMap {
        (body["dumbActionsWithSubActions"] as? JsonArray).orEmpty().forEach { entry ->
            // Preserve the first entry for each readable ID, including conflicting metadata.
            val record = entry as? JsonObject ?: return@forEach
            val id = runCatching { record.obj("action").long("id") }.getOrNull() ?: return@forEach
            putIfAbsent(id, record)
        }
    }
    val converted = rawActions.mapNotNull { raw ->
        val obj = raw as? JsonObject ?: run {
            issue("?", ImportIssueKind.ACTION, "action layout")
            return@mapNotNull null
        }
        val wrapped = obj["action"] is JsonObject
        val base = if (wrapped) obj.obj("action") else obj
        val name = base["name"]?.jsonPrimitive?.content ?: "?"
        try {
            val complete = when {
                wrapped && base.text("type") == "GESTURE" -> KlickrGestureAdapter.convert(obj, dumb = true)
                wrapped -> {
                    require(obj.keys.all { it in setOf("action", "gestureFingers") } && (obj["gestureFingers"] as? JsonArray).orEmpty().isEmpty()) { "action relation" }
                    buildJsonObject { put("action", base) }
                }
                else -> runCatching { base.long("id") }.getOrNull()
                    ?.let(extrasById::get)
                    ?.also { require(it.obj("action") == base) { "conflicting action metadata" } }
                    ?: buildJsonObject { put("action", base) }
            }
            // Old simple exports have either spelling for their owner ID.
            val action = complete.obj("action").toMutableMap()
            action.remove("dumb_scenario_id")?.let {
                require(action["dumbScenarioId"] == null || action["dumbScenarioId"] == it) { "conflicting scenario reference" }
                action.putIfAbsent("dumbScenarioId", it)
            }
            val normalized = JsonObject(complete + ("action" to JsonObject(action)))
            if (!audit(normalized, DumbActionWithSubActions.serializer().descriptor, name, ImportIssueKind.ACTION)) null
            else {
                if (!usesLegacyReader) {
                    require(Json.decodeFromJsonElement<DumbActionWithSubActions>(normalized).isUsableInBackup()) { "incomplete action" }
                }
                normalized
            }
        } catch (error: IllegalArgumentException) {
            issue(name, ImportIssueKind.ACTION, error.message.orEmpty().take(160))
            null
        } catch (error: NoSuchElementException) {
            issue(name, ImportIssueKind.ACTION, error.message.orEmpty().take(160))
            null
        }
    }
    val actions: List<DumbActionWithSubActions> = if (usesLegacyReader) {
        val flat = JsonArray(converted.map { it.obj("action") })
        val legacy = DumbScenarioSerializer().deserialize(JsonObject(source.filterKeys { it in setOf("format", "version", "screenWidth", "screenHeight", "dumbScenario") } +
            ("dumbScenario" to JsonObject(body + ("dumbActions" to flat)))).toString().byteInputStream(), format) ?: return null
        legacy.dumbScenario.dumbActions.map { DumbActionWithSubActions(it) }
    } else converted.map { Json.decodeFromJsonElement<DumbActionWithSubActions>(it) }
    val parsedIds = actions.map { it.action.id }.toSet()
    converted.filter { it.obj("action").long("id") !in parsedIds }.forEach { issue(it.obj("action").text("name"), ImportIssueKind.ACTION, "legacy conversion") }
    val info = if (usesLegacyReader) {
        // Legacy readers fill the historical scenario defaults too.
        DumbScenarioSerializer().deserialize(source.toString().byteInputStream(), format)?.dumbScenario?.scenario ?: return null
    } else Json.decodeFromJsonElement<DumbScenarioEntity>(body.obj("scenario"))
    val valid = actions.filter {
        val good = it.action.dumbScenarioId == info.id && it.isUsableInBackup() &&
            it.splitItems.all { child -> child.actionId == it.action.id && child.type in setOf(DumbActionType.CLICK, DumbActionType.SWIPE) }
        if (!good) issue(it.action.name, ImportIssueKind.ACTION, it.action.type.name)
        good
    }.sortedBy { it.action.priority }.mapIndexed { index, item -> item.copy(action = item.action.copy(priority = index)) }
    if (valid.isEmpty()) return null
    requireUniqueIds(valid.map { it.action.id })
    requireUniqueIds(valid.flatMap { it.splitItems }.map { it.id })
    val result = DumbScenarioWithActions(info, valid.map { it.action }, stats = null, dumbActionsWithSubActions = valid.filter { it.splitItems.isNotEmpty() })
    return Json.encodeToJsonElement(DumbScenarioBackup(MACRION_FORMAT_NAME, DUMB_DATABASE_VERSION,
        source["screenWidth"]?.jsonPrimitive?.int ?: 0, source["screenHeight"]?.jsonPrimitive?.int ?: 0, result)).jsonObject
}
