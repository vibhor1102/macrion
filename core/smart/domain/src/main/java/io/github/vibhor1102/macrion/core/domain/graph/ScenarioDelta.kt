/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFolderEntity

const val CSG_DELTA_MAGIC: Int = 0x31445343 // "CSD1" little-endian
const val CSG_DELTA_VERSION: Int = 1

/**
 * Compact incremental mutations persisted as append-only binary frames instead of rewriting
 * the entire 9-table scenario graph on every edit.
 */
sealed class ScenarioDelta {
    data class UpdateScenarioMeta(
        val name: String,
        val detectionQuality: Int,
        val computeRate: Double,
        val randomize: Boolean,
        val keepScreenOn: Boolean,
        val folders: List<ScenarioFolderEntity>,
    ) : ScenarioDelta()

    data class UpdateEventMeta(
        val eventDbId: Long,
        val name: String,
        val conditionOperator: Int,
        val priority: Int,
        val enabledOnStart: Boolean,
        val keepDetecting: Boolean?,
        val detectionCooldownMs: Long?,
        val folderName: String?,
    ) : ScenarioDelta()

    data class ReorderEvents(
        val orderedEventDbIds: LongArray,
    ) : ScenarioDelta() {
        override fun equals(other: Any?): Boolean =
            other is ReorderEvents && orderedEventDbIds.contentEquals(other.orderedEventDbIds)
        override fun hashCode(): Int = orderedEventDbIds.contentHashCode()
    }

    data class UpdateActionName(
        val actionDbId: Long,
        val newName: String,
    ) : ScenarioDelta()

    data class UpdateConditionName(
        val conditionDbId: Long,
        val newName: String,
    ) : ScenarioDelta()

    data class UpdateConditionThreshold(
        val conditionDbId: Long,
        val newThreshold: Int,
    ) : ScenarioDelta()

    data class UpsertCounter(
        val name: String,
        val startingValue: Double,
    ) : ScenarioDelta()

    data class RemoveCounter(
        val name: String,
    ) : ScenarioDelta()

    data class RemoveEvent(
        val eventDbId: Long,
    ) : ScenarioDelta()

    data class RemoveCondition(
        val conditionDbId: Long,
    ) : ScenarioDelta()

    data class RemoveAction(
        val actionDbId: Long,
    ) : ScenarioDelta()

    data class RecordUsage(
        val lastStartTimestampMs: Long,
        val startCountDelta: Long = 1L,
    ) : ScenarioDelta()

    fun encode(): ByteArray {
        val w = CsgWriter(64)
        w.writeIntLE(CSG_DELTA_MAGIC)
        w.writeByte(CSG_DELTA_VERSION)
        val crcPos = w.size
        w.writeIntLE(0)
        val payloadStart = w.size
        when (this) {
            is UpdateScenarioMeta -> {
                w.writeByte(TAG_UPDATE_SCENARIO_META)
                w.writeUtf8(name)
                w.writeSignedVarInt(detectionQuality)
                w.writeDoubleLE(computeRate)
                w.writeBoolean(randomize)
                w.writeBoolean(keepScreenOn)
                w.writeVarInt(folders.size)
                for (f in folders) {
                    w.writeUtf8(f.name)
                    w.writeSignedVarInt(f.eventIndex)
                }
            }
            is UpdateEventMeta -> {
                w.writeByte(TAG_UPDATE_EVENT_META)
                w.writeSignedVarLong(eventDbId)
                w.writeUtf8(name)
                w.writeSignedVarInt(conditionOperator)
                w.writeSignedVarInt(priority)
                w.writeBoolean(enabledOnStart)
                w.writeNullableBoolean(keepDetecting)
                w.writeNullableLong(detectionCooldownMs)
                w.writeNullableUtf8(folderName)
            }
            is ReorderEvents -> {
                w.writeByte(TAG_REORDER_EVENTS)
                w.writeLongArray(orderedEventDbIds)
            }
            is UpdateActionName -> {
                w.writeByte(TAG_UPDATE_ACTION_NAME)
                w.writeSignedVarLong(actionDbId)
                w.writeUtf8(newName)
            }
            is UpdateConditionName -> {
                w.writeByte(TAG_UPDATE_CONDITION_NAME)
                w.writeSignedVarLong(conditionDbId)
                w.writeUtf8(newName)
            }
            is UpdateConditionThreshold -> {
                w.writeByte(TAG_UPDATE_CONDITION_THRESHOLD)
                w.writeSignedVarLong(conditionDbId)
                w.writeSignedVarInt(newThreshold)
            }
            is UpsertCounter -> {
                w.writeByte(TAG_UPSERT_COUNTER)
                w.writeUtf8(name)
                w.writeDoubleLE(startingValue)
            }
            is RemoveCounter -> {
                w.writeByte(TAG_REMOVE_COUNTER)
                w.writeUtf8(name)
            }
            is RemoveEvent -> {
                w.writeByte(TAG_REMOVE_EVENT)
                w.writeSignedVarLong(eventDbId)
            }
            is RemoveCondition -> {
                w.writeByte(TAG_REMOVE_CONDITION)
                w.writeSignedVarLong(conditionDbId)
            }
            is RemoveAction -> {
                w.writeByte(TAG_REMOVE_ACTION)
                w.writeSignedVarLong(actionDbId)
            }
            is RecordUsage -> {
                w.writeByte(TAG_RECORD_USAGE)
                w.writeSignedVarLong(lastStartTimestampMs)
                w.writeSignedVarLong(startCountDelta)
            }
        }
        val crc = w.crc32(payloadStart, w.size)
        w.setIntLE(crcPos, crc)
        return w.toByteArray()
    }

    companion object {
        private const val TAG_UPDATE_SCENARIO_META = 1
        private const val TAG_UPDATE_EVENT_META = 2
        private const val TAG_REORDER_EVENTS = 3
        private const val TAG_UPDATE_ACTION_NAME = 4
        private const val TAG_UPDATE_CONDITION_NAME = 5
        private const val TAG_UPDATE_CONDITION_THRESHOLD = 6
        private const val TAG_UPSERT_COUNTER = 7
        private const val TAG_REMOVE_COUNTER = 8
        private const val TAG_REMOVE_EVENT = 9
        private const val TAG_REMOVE_CONDITION = 10
        private const val TAG_REMOVE_ACTION = 11
        private const val TAG_RECORD_USAGE = 12

        fun decode(bytes: ByteArray): ScenarioDelta {
            val r = CsgReader(bytes)
            val magic = r.readIntLE()
            if (magic != CSG_DELTA_MAGIC) throw CsgCorruptException("Bad delta magic: 0x${magic.toString(16)}")
            val ver = r.readByte()
            if (ver != CSG_DELTA_VERSION) throw CsgCorruptException("Unsupported delta version: $ver")
            val expectedCrc = r.readIntLE()
            val payloadStart = r.position
            val actualCrc = r.crc32(payloadStart, bytes.size)
            if (actualCrc != expectedCrc) {
                throw CsgCorruptException("Delta CRC mismatch: expected=0x${expectedCrc.toString(16)} actual=0x${actualCrc.toString(16)}")
            }
            val tag = r.readByte()
            val delta = when (tag) {
                TAG_UPDATE_SCENARIO_META -> {
                    val name = r.readUtf8()
                    val q = r.readSignedVarInt()
                    val rate = r.readDoubleLE()
                    val rand = r.readBoolean()
                    val keep = r.readBoolean()
                    val fc = r.readVarInt()
                    if (fc !in 0..(r.remaining / 2)) throw CsgCorruptException("Invalid delta folder count: $fc")
                    val folders = ArrayList<ScenarioFolderEntity>(fc)
                    for (i in 0 until fc) folders.add(ScenarioFolderEntity(r.readUtf8(), r.readSignedVarInt()))
                    UpdateScenarioMeta(name, q, rate, rand, keep, folders)
                }
                TAG_UPDATE_EVENT_META -> UpdateEventMeta(
                    eventDbId = r.readSignedVarLong(),
                    name = r.readUtf8(),
                    conditionOperator = r.readSignedVarInt(),
                    priority = r.readSignedVarInt(),
                    enabledOnStart = r.readBoolean(),
                    keepDetecting = r.readNullableBoolean(),
                    detectionCooldownMs = r.readNullableLong(),
                    folderName = r.readNullableUtf8(),
                )
                TAG_REORDER_EVENTS -> ReorderEvents(r.readLongArray())
                TAG_UPDATE_ACTION_NAME -> UpdateActionName(r.readSignedVarLong(), r.readUtf8())
                TAG_UPDATE_CONDITION_NAME -> UpdateConditionName(r.readSignedVarLong(), r.readUtf8())
                TAG_UPDATE_CONDITION_THRESHOLD -> UpdateConditionThreshold(r.readSignedVarLong(), r.readSignedVarInt())
                TAG_UPSERT_COUNTER -> UpsertCounter(r.readUtf8(), r.readDoubleLE())
                TAG_REMOVE_COUNTER -> RemoveCounter(r.readUtf8())
                TAG_REMOVE_EVENT -> RemoveEvent(r.readSignedVarLong())
                TAG_REMOVE_CONDITION -> RemoveCondition(r.readSignedVarLong())
                TAG_REMOVE_ACTION -> RemoveAction(r.readSignedVarLong())
                TAG_RECORD_USAGE -> RecordUsage(r.readSignedVarLong(), r.readSignedVarLong())
                else -> throw CsgCorruptException("Unknown delta tag: $tag")
            }
            if (r.remaining != 0) throw CsgCorruptException("Trailing bytes in delta frame: ${r.remaining}")
            return delta
        }
    }
}

/** Envelope stored in the append-only delta table. */
data class DeltaFrame(
    val seq: Long,
    val baseVersion: Long,
    val crc32: Int,
    val payload: ByteArray,
) {
    fun decodeValidated(): ScenarioDelta {
        val actual = computeCrc32(payload)
        if (actual != crc32) {
            throw CsgCorruptException("DeltaFrame seq=$seq CRC mismatch: expected=$crc32 actual=$actual")
        }
        return ScenarioDelta.decode(payload)
    }

    override fun equals(other: Any?): Boolean =
        other is DeltaFrame && seq == other.seq && baseVersion == other.baseVersion &&
            crc32 == other.crc32 && payload.contentEquals(other.payload)

    override fun hashCode(): Int {
        var result = seq.hashCode()
        result = 31 * result + baseVersion.hashCode()
        result = 31 * result + crc32
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/** Apply a sequence of validated delta frames to a base snapshot. */
fun applyDeltas(base: CompiledScenarioSnapshot, frames: List<DeltaFrame>): CompiledScenarioSnapshot {
    var current = base
    for (frame in frames) {
        if (frame.baseVersion != base.version) {
            throw CsgCorruptException("Delta seq=${frame.seq} baseVersion=${frame.baseVersion} != snapshot version=${base.version}")
        }
        current = applyDelta(current, frame.decodeValidated())
    }
    return current
}

/**
 * Pure immutable delta application with structural sharing.
 * Single-field patches copy ONLY the single touched primitive array (e.g., `nameIds`),
 * reusing every other SoA column, payload stream, and index by reference!
 */
fun applyDelta(snapshot: CompiledScenarioSnapshot, delta: ScenarioDelta): CompiledScenarioSnapshot {
    return when (delta) {
        is ScenarioDelta.UpdateScenarioMeta -> {
            val sb = snapshot.strings.toBuilder()
            val newNameId = sb.intern(delta.name)
            val fNames = IntArray(delta.folders.size)
            val fIdx = IntArray(delta.folders.size)
            for (i in delta.folders.indices) {
                fNames[i] = sb.intern(delta.folders[i].name)
                fIdx[i] = delta.folders[i].eventIndex
            }
            CompiledScenarioSnapshot(
                scenarioId = snapshot.scenarioId,
                version = snapshot.version + 1,
                nameId = newNameId,
                detectionQuality = delta.detectionQuality,
                computeRate = delta.computeRate,
                randomize = delta.randomize,
                keepScreenOn = delta.keepScreenOn,
                lastStartTimestampMs = snapshot.lastStartTimestampMs,
                startCount = snapshot.startCount,
                strings = sb.build(),
                folders = CompiledFolders(fNames, fIdx),
                counters = snapshot.counters,
                events = snapshot.events,
                conditions = snapshot.conditions,
                actions = snapshot.actions,
                intentExtras = snapshot.intentExtras,
                eventToggles = snapshot.eventToggles,
                splitItems = snapshot.splitItems,
                cachedRuntimeIndex = null,
            )
        }

        is ScenarioDelta.UpdateEventMeta -> {
            val idx = snapshot.events.findByDbId(delta.eventDbId)
            if (idx == NO_INDEX) return snapshot
            val sb = snapshot.strings.toBuilder()
            val newNameIds = snapshot.events.nameIds.copyOf()
            val newOps = snapshot.events.operators.copyOf()
            val newPrios = snapshot.events.priorities.copyOf()
            val newFlags = snapshot.events.flags.copyOf()
            val newCooldowns = snapshot.events.cooldownMs.copyOf()
            val newFolders = snapshot.events.folderNameIds.copyOf()
            newNameIds[idx] = sb.intern(delta.name)
            newOps[idx] = delta.conditionOperator
            newPrios[idx] = delta.priority
            newFlags[idx] = CompiledEvents.packFlags(delta.enabledOnStart, delta.keepDetecting, delta.detectionCooldownMs)
            newCooldowns[idx] = delta.detectionCooldownMs ?: 0L
            newFolders[idx] = sb.internOrNull(delta.folderName)
            val newEvents = CompiledEvents(
                dbIds = snapshot.events.dbIds,
                nameIds = newNameIds,
                operators = newOps,
                priorities = newPrios,
                typeOrdinals = snapshot.events.typeOrdinals,
                flags = newFlags,
                cooldownMs = newCooldowns,
                folderNameIds = newFolders,
                conditionStart = snapshot.events.conditionStart,
                actionStart = snapshot.events.actionStart,
            )
            CompiledScenarioSnapshot(
                scenarioId = snapshot.scenarioId,
                version = snapshot.version + 1,
                nameId = snapshot.nameId,
                detectionQuality = snapshot.detectionQuality,
                computeRate = snapshot.computeRate,
                randomize = snapshot.randomize,
                keepScreenOn = snapshot.keepScreenOn,
                lastStartTimestampMs = snapshot.lastStartTimestampMs,
                startCount = snapshot.startCount,
                strings = sb.build(),
                folders = snapshot.folders,
                counters = snapshot.counters,
                events = newEvents,
                conditions = snapshot.conditions,
                actions = snapshot.actions,
                intentExtras = snapshot.intentExtras,
                eventToggles = snapshot.eventToggles,
                splitItems = snapshot.splitItems,
                cachedRuntimeIndex = null,
            )
        }

        is ScenarioDelta.UpdateActionName -> {
            val idx = snapshot.actions.findByDbId(delta.actionDbId)
            if (idx == NO_INDEX) return snapshot
            val newNameIds = snapshot.actions.nameIds.copyOf()
            val (strings, nameId) = snapshot.strings.withInterned(delta.newName)
            newNameIds[idx] = nameId
            val newActions = CompiledActions(
                dbIds = snapshot.actions.dbIds,
                eventIndices = snapshot.actions.eventIndices,
                priorities = snapshot.actions.priorities,
                nameIds = newNameIds,
                typeOrdinals = snapshot.actions.typeOrdinals,
                clickConditionIndices = snapshot.actions.clickConditionIndices,
                clickConditionDbIds = snapshot.actions.clickConditionDbIds,
                counterConditionIndices = snapshot.actions.counterConditionIndices,
                counterConditionDbIds = snapshot.actions.counterConditionDbIds,
                extraStart = snapshot.actions.extraStart,
                toggleStart = snapshot.actions.toggleStart,
                splitStart = snapshot.actions.splitStart,
                payloadBytes = snapshot.actions.payloadBytes,
                payloadOffsets = snapshot.actions.payloadOffsets,
            )
            CompiledScenarioSnapshot(
                scenarioId = snapshot.scenarioId,
                version = snapshot.version + 1,
                nameId = snapshot.nameId,
                detectionQuality = snapshot.detectionQuality,
                computeRate = snapshot.computeRate,
                randomize = snapshot.randomize,
                keepScreenOn = snapshot.keepScreenOn,
                lastStartTimestampMs = snapshot.lastStartTimestampMs,
                startCount = snapshot.startCount,
                strings = strings,
                folders = snapshot.folders,
                counters = snapshot.counters,
                events = snapshot.events,
                conditions = snapshot.conditions,
                actions = newActions,
                intentExtras = snapshot.intentExtras,
                eventToggles = snapshot.eventToggles,
                splitItems = snapshot.splitItems,
                cachedRuntimeIndex = snapshot.runtimeIndex,
            )
        }

        is ScenarioDelta.UpdateConditionName -> {
            val idx = snapshot.conditions.findByDbId(delta.conditionDbId)
            if (idx == NO_INDEX) return snapshot
            val newNameIds = snapshot.conditions.nameIds.copyOf()
            val (strings, nameId) = snapshot.strings.withInterned(delta.newName)
            newNameIds[idx] = nameId
            val newConds = CompiledConditions(
                dbIds = snapshot.conditions.dbIds,
                eventIndices = snapshot.conditions.eventIndices,
                nameIds = newNameIds,
                typeOrdinals = snapshot.conditions.typeOrdinals,
                priorities = snapshot.conditions.priorities,
                shouldBeDetectedFlags = snapshot.conditions.shouldBeDetectedFlags,
                computeRates = snapshot.conditions.computeRates,
                imagePathIds = snapshot.conditions.imagePathIds,
                payloadBytes = snapshot.conditions.payloadBytes,
                payloadOffsets = snapshot.conditions.payloadOffsets,
            )
            CompiledScenarioSnapshot(
                scenarioId = snapshot.scenarioId,
                version = snapshot.version + 1,
                nameId = snapshot.nameId,
                detectionQuality = snapshot.detectionQuality,
                computeRate = snapshot.computeRate,
                randomize = snapshot.randomize,
                keepScreenOn = snapshot.keepScreenOn,
                lastStartTimestampMs = snapshot.lastStartTimestampMs,
                startCount = snapshot.startCount,
                strings = strings,
                folders = snapshot.folders,
                counters = snapshot.counters,
                events = snapshot.events,
                conditions = newConds,
                actions = snapshot.actions,
                intentExtras = snapshot.intentExtras,
                eventToggles = snapshot.eventToggles,
                splitItems = snapshot.splitItems,
                cachedRuntimeIndex = snapshot.runtimeIndex,
            )
        }

        is ScenarioDelta.UpdateConditionThreshold -> {
            val idx = snapshot.conditions.findByDbId(delta.conditionDbId)
            if (idx == NO_INDEX) return snapshot
            val complete = ClickDatabaseBridge.materializeCompleteScenario(snapshot)
            val updatedEvents = complete.events.map { ce ->
                if (ce.conditions.none { it.id == delta.conditionDbId }) ce
                else ce.copy(
                    conditions = ce.conditions.map { c ->
                        if (c.id == delta.conditionDbId) c.copy(threshold = delta.newThreshold) else c
                    }
                )
            }
            ClickDatabaseBridge.compileFromCompleteScenario(
                complete.copy(events = updatedEvents),
                version = snapshot.version + 1,
            ).withMetadata(
                newLastStartMs = snapshot.lastStartTimestampMs,
                newStartCount = snapshot.startCount,
                nextVersion = snapshot.version + 1,
            )
        }

        is ScenarioDelta.UpsertCounter -> {
            val pool = snapshot.strings
            val existing = (0 until snapshot.counters.size).indexOfFirst { pool.get(snapshot.counters.nameIds[it]) == delta.name }
            val newCounters = if (existing >= 0) {
                val vals = snapshot.counters.startingValues.copyOf()
                vals[existing] = delta.startingValue
                CompiledCounters(snapshot.counters.nameIds, vals)
            } else {
                val sb = pool.toBuilder()
                val nIds = snapshot.counters.nameIds.copyOf(snapshot.counters.size + 1)
                val vals = snapshot.counters.startingValues.copyOf(snapshot.counters.size + 1)
                nIds[snapshot.counters.size] = sb.intern(delta.name)
                vals[snapshot.counters.size] = delta.startingValue
                return CompiledScenarioSnapshot(
                    scenarioId = snapshot.scenarioId,
                    version = snapshot.version + 1,
                    nameId = snapshot.nameId,
                    detectionQuality = snapshot.detectionQuality,
                    computeRate = snapshot.computeRate,
                    randomize = snapshot.randomize,
                    keepScreenOn = snapshot.keepScreenOn,
                    lastStartTimestampMs = snapshot.lastStartTimestampMs,
                    startCount = snapshot.startCount,
                    strings = sb.build(),
                    folders = snapshot.folders,
                    counters = CompiledCounters(nIds, vals),
                    events = snapshot.events,
                    conditions = snapshot.conditions,
                    actions = snapshot.actions,
                    intentExtras = snapshot.intentExtras,
                    eventToggles = snapshot.eventToggles,
                    splitItems = snapshot.splitItems,
                    cachedRuntimeIndex = null,
                )
            }
            CompiledScenarioSnapshot(
                scenarioId = snapshot.scenarioId,
                version = snapshot.version + 1,
                nameId = snapshot.nameId,
                detectionQuality = snapshot.detectionQuality,
                computeRate = snapshot.computeRate,
                randomize = snapshot.randomize,
                keepScreenOn = snapshot.keepScreenOn,
                lastStartTimestampMs = snapshot.lastStartTimestampMs,
                startCount = snapshot.startCount,
                strings = snapshot.strings,
                folders = snapshot.folders,
                counters = newCounters,
                events = snapshot.events,
                conditions = snapshot.conditions,
                actions = snapshot.actions,
                intentExtras = snapshot.intentExtras,
                eventToggles = snapshot.eventToggles,
                splitItems = snapshot.splitItems,
                cachedRuntimeIndex = null,
            )
        }

        is ScenarioDelta.RemoveCounter -> {
            val pool = snapshot.strings
            val removeIdx = (0 until snapshot.counters.size).indexOfFirst { pool.get(snapshot.counters.nameIds[it]) == delta.name }
            if (removeIdx < 0) return snapshot
            val newSize = snapshot.counters.size - 1
            val nIds = IntArray(newSize)
            val vals = DoubleArray(newSize)
            var j = 0
            for (i in 0 until snapshot.counters.size) {
                if (i == removeIdx) continue
                nIds[j] = snapshot.counters.nameIds[i]
                vals[j] = snapshot.counters.startingValues[i]
                j++
            }
            CompiledScenarioSnapshot(
                scenarioId = snapshot.scenarioId,
                version = snapshot.version + 1,
                nameId = snapshot.nameId,
                detectionQuality = snapshot.detectionQuality,
                computeRate = snapshot.computeRate,
                randomize = snapshot.randomize,
                keepScreenOn = snapshot.keepScreenOn,
                lastStartTimestampMs = snapshot.lastStartTimestampMs,
                startCount = snapshot.startCount,
                strings = snapshot.strings,
                folders = snapshot.folders,
                counters = CompiledCounters(nIds, vals),
                events = snapshot.events,
                conditions = snapshot.conditions,
                actions = snapshot.actions,
                intentExtras = snapshot.intentExtras,
                eventToggles = snapshot.eventToggles,
                splitItems = snapshot.splitItems,
                cachedRuntimeIndex = null,
            )
        }

        is ScenarioDelta.ReorderEvents -> {
            val complete = ClickDatabaseBridge.materializeCompleteScenario(snapshot)
            val byId = complete.events.associateBy { it.event.id }
            val reordered = ArrayList<CompleteEventEntity>(complete.events.size)
            val seen = HashSet<Long>()
            var screenPrio = 0
            for (id in delta.orderedEventDbIds) {
                val ce = byId[id] ?: continue
                if (!seen.add(id)) continue
                val updatedEvent = if (ce.event.type == EventType.IMAGE_EVENT) {
                    ce.event.copy(priority = screenPrio++)
                } else ce.event
                reordered.add(ce.copy(event = updatedEvent))
            }
            // Append any events not mentioned in orderedEventDbIds to guarantee no silent loss
            for (ce in complete.events) {
                if (seen.add(ce.event.id)) {
                    val updatedEvent = if (ce.event.type == EventType.IMAGE_EVENT) {
                        ce.event.copy(priority = screenPrio++)
                    } else ce.event
                    reordered.add(ce.copy(event = updatedEvent))
                }
            }
            ClickDatabaseBridge.compileFromCompleteScenario(
                complete.copy(events = reordered),
                version = snapshot.version + 1,
            ).withMetadata(
                newLastStartMs = snapshot.lastStartTimestampMs,
                newStartCount = snapshot.startCount,
                nextVersion = snapshot.version + 1,
            )
        }

        is ScenarioDelta.RemoveEvent -> {
            if (snapshot.events.findByDbId(delta.eventDbId) == NO_INDEX) return snapshot
            val complete = ClickDatabaseBridge.materializeCompleteScenario(snapshot)
            val removedEvent = complete.events.firstOrNull { it.event.id == delta.eventDbId } ?: return snapshot
            val removedCondIds = removedEvent.conditions.mapTo(HashSet()) { it.id }
            // Mirror Room's FK CASCADE on event_toggles + SET NULL on action condition refs
            val screenOrder = complete.events.filter { it.event.type == EventType.IMAGE_EVENT }.sortedBy { it.event.priority }
            val removedScreenIndex = screenOrder.indexOfFirst { it.event.id == delta.eventDbId }
            val newPriorities = if (removedScreenIndex < 0) emptyMap() else screenOrder.filter { it != removedEvent }
                .mapIndexed { index, event -> event.event.id to index }.toMap()
            val folders = if (removedScreenIndex < 0) complete.scenario.folders else complete.scenario.folders.map { folder ->
                folder.copy(eventIndex = folder.eventIndex - if (folder.eventIndex > removedScreenIndex) 1 else 0)
            }
            val remaining = complete.events
                .filter { it.event.id != delta.eventDbId }
                .map { ce ->
                    ce.copy(
                        event = newPriorities[ce.event.id]?.let { ce.event.copy(priority = it) } ?: ce.event,
                        actions = ce.actions.map { ca ->
                            ca.copy(
                                action = ca.action.copy(
                                    clickOnConditionId = ca.action.clickOnConditionId?.takeUnless { it in removedCondIds },
                                    counterOperationConditionId = ca.action.counterOperationConditionId?.takeUnless { it in removedCondIds },
                                ),
                                eventsToggle = ca.eventsToggle.filter { it.toggleEventId != delta.eventDbId },
                                splitItems = ca.splitItems.map { sp ->
                                    sp.copy(clickOnConditionId = sp.clickOnConditionId?.takeUnless { it in removedCondIds })
                                },
                            )
                        }
                    )
                }
            ClickDatabaseBridge.compileFromCompleteScenario(
                complete.copy(scenario = complete.scenario.copy(folders = folders), events = remaining),
                version = snapshot.version + 1,
            ).withMetadata(
                newLastStartMs = snapshot.lastStartTimestampMs,
                newStartCount = snapshot.startCount,
                nextVersion = snapshot.version + 1,
            )
        }

        is ScenarioDelta.RemoveCondition -> {
            if (snapshot.conditions.findByDbId(delta.conditionDbId) == NO_INDEX) return snapshot
            val complete = ClickDatabaseBridge.materializeCompleteScenario(snapshot)
            // Mirror Room's FK SET NULL on clickOnConditionId & counterOperationConditionId
            val updated = complete.events.map { ce ->
                ce.copy(
                    conditions = ce.conditions.filter { it.id != delta.conditionDbId },
                    actions = ce.actions.map { ca ->
                        ca.copy(
                            action = ca.action.copy(
                                clickOnConditionId = ca.action.clickOnConditionId?.takeUnless { it == delta.conditionDbId },
                                counterOperationConditionId = ca.action.counterOperationConditionId?.takeUnless { it == delta.conditionDbId },
                            ),
                            splitItems = ca.splitItems.map { sp ->
                                sp.copy(clickOnConditionId = sp.clickOnConditionId?.takeUnless { it == delta.conditionDbId })
                            },
                        )
                    },
                )
            }
            ClickDatabaseBridge.compileFromCompleteScenario(
                complete.copy(events = updated),
                version = snapshot.version + 1,
            ).withMetadata(
                newLastStartMs = snapshot.lastStartTimestampMs,
                newStartCount = snapshot.startCount,
                nextVersion = snapshot.version + 1,
            )
        }

        is ScenarioDelta.RemoveAction -> {
            if (snapshot.actions.findByDbId(delta.actionDbId) == NO_INDEX) return snapshot
            val complete = ClickDatabaseBridge.materializeCompleteScenario(snapshot)
            val updated = complete.events.map { ce ->
                if (ce.actions.none { it.action.id == delta.actionDbId }) ce
                else ce.copy(actions = ce.actions.filter { it.action.id != delta.actionDbId })
            }
            ClickDatabaseBridge.compileFromCompleteScenario(
                complete.copy(events = updated),
                version = snapshot.version + 1,
            ).withMetadata(
                newLastStartMs = snapshot.lastStartTimestampMs,
                newStartCount = snapshot.startCount,
                nextVersion = snapshot.version + 1,
            )
        }

        is ScenarioDelta.RecordUsage -> snapshot.withMetadata(
            newLastStartMs = maxOf(snapshot.lastStartTimestampMs, delta.lastStartTimestampMs),
            newStartCount = snapshot.startCount + delta.startCountDelta,
            nextVersion = snapshot.version + 1,
        )
    }
}
