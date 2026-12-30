/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import io.github.vibhor1102.macrion.core.database.entity.ConditionType

/** Identifies one scenario incarnation and one logical revision within it. */
@ConsistentCopyVisibility
data class ScenarioRevision internal constructor(internal val incarnation: String, val number: Long)

class CsgEditConflictException(message: String) : IllegalStateException(message)

/** One row is one commit. Its checksum covers its identity, order, and every operation. */
internal data class JournalBatch(
    val seq: Long,
    val baseVersion: Long,
    val crc32: Int,
    val payload: ByteArray,
) {
    fun replay(
        scenarioId: Long,
        incarnation: String,
        expectedBaseVersion: Long,
        expectedSeq: Long,
        current: CompiledScenarioSnapshot,
    ): CompiledScenarioSnapshot {
        val edits = decode(scenarioId, incarnation, expectedBaseVersion, expectedSeq)
        return try {
            edits.fold(current, ::applyJournalDelta)
        } catch (e: IllegalArgumentException) {
            throw CsgCorruptException("Invalid edit in CSG journal batch $seq", e)
        }
    }

    fun decode(scenarioId: Long, incarnation: String, expectedBaseVersion: Long, expectedSeq: Long): List<ScenarioDelta> {
        if (seq != expectedSeq || baseVersion != expectedBaseVersion || crc32 != computeCrc32(payload)) {
            throw CsgCorruptException("Invalid CSG journal batch at sequence $expectedSeq")
        }
        val reader = CsgReader(payload)
        if (
            reader.readIntLE() != MAGIC ||
            reader.readSignedVarLong() != scenarioId ||
            reader.readUtf8() != incarnation ||
            reader.readVarLong() != baseVersion ||
            reader.readVarLong() != seq
        ) {
            throw CsgCorruptException("CSG journal batch $seq belongs to a different base or scenario")
        }
        val count = reader.readVarInt()
        if (count !in 1..reader.remaining) throw CsgCorruptException("Invalid CSG batch size at $seq")
        val edits = List(count) { ScenarioDelta.decode(reader.readRawByteArray()) }
        if (reader.remaining != 0) throw CsgCorruptException("Trailing data in CSG journal batch $seq")
        return edits
    }

    companion object {
        private const val MAGIC = 0x31425343 // CSB1

        fun encode(
            scenarioId: Long,
            incarnation: String,
            baseVersion: Long,
            seq: Long,
            frames: List<ByteArray>,
        ): JournalBatch {
            val writer = CsgWriter(64)
            writer.writeIntLE(MAGIC)
            writer.writeSignedVarLong(scenarioId)
            writer.writeUtf8(incarnation)
            writer.writeVarLong(baseVersion)
            writer.writeVarLong(seq)
            writer.writeVarInt(frames.size)
            for (frame in frames) writer.writeRawByteArray(frame)
            require(writer.size <= 512 * 1024) { "CSG journal batches are limited to 512 KiB" }
            val payload = writer.toByteArray()
            return JournalBatch(seq, baseVersion, computeCrc32(payload), payload)
        }
    }
}

internal fun applyJournalDelta(snapshot: CompiledScenarioSnapshot, delta: ScenarioDelta): CompiledScenarioSnapshot {
    if (delta is ScenarioDelta.ReorderEvents) {
        val ids = delta.orderedEventDbIds.toSet()
        require(ids.size == delta.orderedEventDbIds.size && ids.all { snapshot.events.findByDbId(it) != NO_INDEX }) {
            "Reorder contains a missing or duplicate event"
        }
    }
    if (delta is ScenarioDelta.UpdateConditionThreshold) {
        val index = snapshot.conditions.findByDbId(delta.conditionDbId)
        require(delta.newThreshold in 0..100 && index != NO_INDEX && snapshot.conditions.type(index) in SCREEN_CONDITION_TYPES) {
            "Threshold edit targets a missing or non-screen condition"
        }
    }
    if (delta is ScenarioDelta.RecordUsage) {
        require(delta.lastStartTimestampMs >= 0 && delta.startCountDelta > 0 &&
            snapshot.startCount <= Long.MAX_VALUE - delta.startCountDelta) { "Invalid scenario usage" }
    }
    val next = applyDelta(snapshot, delta)
    require(next !== snapshot) { "Edit targets a missing item" }
    return next
}

private val SCREEN_CONDITION_TYPES = setOf(
    ConditionType.ON_IMAGE_DETECTED,
    ConditionType.ON_COLOR_DETECTED,
    ConditionType.ON_NUMBER_DETECTED,
    ConditionType.ON_TEXT_DETECTED,
)
