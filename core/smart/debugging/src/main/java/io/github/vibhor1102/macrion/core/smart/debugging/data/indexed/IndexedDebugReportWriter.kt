/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.CHUNK_FLAG_EVENT_IDS_OVERFLOW
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.CHUNK_FLAG_HAS_SCREEN
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.CHUNK_FLAG_HAS_TRIGGER
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.DEFAULT_CHECKPOINT_INTERVAL
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.DEFAULT_CHUNK_SIZE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_ACTIONS_COMPLETED_AT_NS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_CONDITIONS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_COUNTER_CHANGES
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_DETECTED_AT_NS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_EVENT_STATE_CHANGES
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_FAILED_ACTIONS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_INTERRUPTED_COUNT
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_SCREEN_EVENT
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.HEADER_MAGIC
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.IO_BUFFER_SIZE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.MAX_CHUNK_EVENT_IDS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.TRAILER_MAGIC
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.VERSION
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.computeCrc32
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.writeDoubleBE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.writeInt32BE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.writeInt64BE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.writeUtf8String
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.writeVarInt32
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.writeZigZagVarInt64
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.ConditionProfile
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportCounterInitialValue
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Streaming writer for the Macrion Indexed Debug Report (MIDR v2) container.
 *
 * Writes compact, dictionary-encoded occurrence chunks sequentially with a 64 KiB buffer,
 * records sparse counter/event state checkpoints and inline per-event summaries in memory,
 * and appends metadata sections plus a CRC32-protected footer directory on [finish].
 */
internal class IndexedDebugReportWriter(
    file: File,
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    private val checkpointInterval: Int = DEFAULT_CHECKPOINT_INTERVAL,
) : Closeable {

    init {
        require(chunkSize > 0) { "chunkSize must be positive" }
        require(checkpointInterval > 0) { "checkpointInterval must be positive" }
    }

    private val output = BufferedOutputStream(FileOutputStream(file), IO_BUFFER_SIZE)
    private var bytesWritten: Long = 0L
    private var finished = false
    private var closed = false

    // String dictionary for interning counter names
    private val stringToId = LinkedHashMap<String, Int>()
    private val idToString = ArrayList<String>()

    // Initial counter values and condition profiles (first-wins, matching legacy protobuf)
    private var hasInitialCounters = false
    private val initialCounters = ArrayList<DebugReportCounterInitialValue>()
    private var hasConditionProfile = false
    private var conditionProfiles: List<ConditionProfile> = emptyList()

    // Chunk state
    private val chunkBuffer = ByteArrayOutputStream(4096)
    private var chunkFirstOccurrenceIndex = 0
    private var chunkRecordCount = 0
    private var chunkMinTimestampMs = Long.MAX_VALUE
    private var chunkMaxTimestampMs = Long.MIN_VALUE
    private var chunkFlags = 0
    private val chunkEventIds = LinkedHashSet<Long>()
    private var chunkEventIdsOverflow = false

    // Footer indices
    private val chunkIndex = ArrayList<ChunkIndexEntry>()
    private val checkpoints = ArrayList<CheckpointEntry>()

    // Running state for sparse checkpoints
    private var totalOccurrences = 0
    private val currentCounters = LinkedHashMap<Int, Double>()
    private val currentEventStates = LinkedHashMap<Long, Boolean>()

    // Pre-aggregated per-event summary
    private class MutableEventSummary(
        val eventId: Long,
        val isScreenEvent: Boolean,
        var count: Long = 0L,
        var firstTimestampMs: Long = Long.MAX_VALUE,
        var lastTimestampMs: Long = Long.MIN_VALUE,
        var interruptedCount: Long = 0L,
        var failedActionOccurrenceCount: Long = 0L,
    )

    private val eventSummaries = LinkedHashMap<Pair<Long, Boolean>, MutableEventSummary>()

    init {
        val header = ByteBuffer.allocate(IndexedDebugReportFormat.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        header.put(HEADER_MAGIC)
        header.putShort(VERSION.toShort())
        header.putShort(0) // reserved flags
        header.putInt(checkpointInterval)
        writeRaw(header.array())
    }

    fun writeInitialCounters(counters: List<DebugReportCounterInitialValue>) {
        checkNotFinished()
        if (hasInitialCounters) return
        hasInitialCounters = true
        require(counters.size <= IndexedDebugReportFormat.MAX_COUNT) { "Too many initial counters: ${counters.size}" }
        initialCounters.addAll(counters)
        for (entry in counters) {
            internString(entry.counterName)
        }
    }

    fun writeConditionProfile(profiles: List<ConditionProfile>) {
        checkNotFinished()
        if (hasConditionProfile) return
        hasConditionProfile = true
        require(profiles.size <= IndexedDebugReportFormat.MAX_COUNT) { "Too many condition profiles: ${profiles.size}" }
        conditionProfiles = profiles
    }

    fun writeOccurrence(occurrence: DebugReportEventOccurrence) {
        checkNotFinished()

        require(totalOccurrences < IndexedDebugReportFormat.MAX_COUNT) {
            "Total occurrences exceeds max count: ${IndexedDebugReportFormat.MAX_COUNT}"
        }
        // Capture checkpoint *before* applying this occurrence so replay starts at this exact index.
        if (totalOccurrences % checkpointInterval == 0) {
            checkpoints.add(captureCheckpoint(totalOccurrences, chunkIndex.size, chunkBuffer.size()))
        }

        val isScreen = occurrence is DebugReportEventOccurrence.ScreenEvent
        val ts = occurrence.relativeTimestampMs
        if (chunkRecordCount == 0) {
            chunkFirstOccurrenceIndex = totalOccurrences
        }
        if (ts < chunkMinTimestampMs) chunkMinTimestampMs = ts
        if (ts > chunkMaxTimestampMs) chunkMaxTimestampMs = ts
        chunkFlags = chunkFlags or if (isScreen) CHUNK_FLAG_HAS_SCREEN else CHUNK_FLAG_HAS_TRIGGER
        if (!chunkEventIdsOverflow && occurrence.eventId !in chunkEventIds) {
            if (chunkEventIds.size < MAX_CHUNK_EVENT_IDS) {
                chunkEventIds.add(occurrence.eventId)
            } else {
                chunkEventIdsOverflow = true
                chunkFlags = chunkFlags or CHUNK_FLAG_EVENT_IDS_OVERFLOW
            }
        }

        encodeOccurrence(occurrence)
        chunkRecordCount++
        totalOccurrences++

        // Update running state and pre-aggregated event summary
        for (change in occurrence.counterChanges) {
            val id = internString(change.counterName)
            currentCounters[id] = change.newValue
        }
        for (change in occurrence.eventStateChanges) {
            currentEventStates[change.eventId] = change.newValue
        }
        updateEventSummary(occurrence, isScreen, ts)

        if (chunkRecordCount >= chunkSize) {
            flushChunk()
        }
    }

    /** Flush the final chunk, append all metadata sections + CRC32 footer, and close the stream. */
    fun finish(overview: DebugReportOverview) {
        checkNotFinished()
        finished = true

        if (chunkRecordCount > 0) {
            flushChunk()
        }

        // Intern any counter names present only in overview metadata.
        for (name in overview.counterNames) {
            internString(name)
        }

        val countersInitRef = writeSection(encodeCountersInit())
        val conditionProfileRef = writeSection(encodeConditionProfile())
        val stringDictRef = writeSection(encodeStringDict())
        val eventSummaryRef = writeSection(encodeEventSummary())
        val chunkIndexRef = writeSection(encodeChunkIndex())
        val checkpointIndexRef = writeSection(encodeCheckpointIndex())
        val overviewRef = writeSection(encodeOverview(overview))

        val footerStartOffset = bytesWritten
        val footerBuf = ByteBuffer.allocate(IndexedDebugReportFormat.FOOTER_TOTAL_SIZE).order(ByteOrder.BIG_ENDIAN)
        footerBuf.putLong(footerStartOffset)
        putSectionRef(footerBuf, countersInitRef)
        putSectionRef(footerBuf, conditionProfileRef)
        putSectionRef(footerBuf, stringDictRef)
        putSectionRef(footerBuf, eventSummaryRef)
        putSectionRef(footerBuf, chunkIndexRef)
        putSectionRef(footerBuf, checkpointIndexRef)
        putSectionRef(footerBuf, overviewRef)
        footerBuf.putInt(totalOccurrences)
        footerBuf.putInt(chunkIndex.size)
        footerBuf.putInt(checkpoints.size)

        val footerBytes = footerBuf.array()
        val footerCrc = computeCrc32(footerBytes, 0, IndexedDebugReportFormat.FOOTER_BODY_SIZE)
        footerBuf.putInt(footerCrc)
        footerBuf.putInt(IndexedDebugReportFormat.FOOTER_BODY_SIZE)
        footerBuf.put(TRAILER_MAGIC)

        writeRaw(footerBytes)
        output.flush()
        close()
    }

    override fun close() {
        if (closed) return
        closed = true
        output.close()
    }

    private fun checkNotFinished() {
        check(!finished && !closed) { "IndexedDebugReportWriter is already finished or closed" }
    }

    private fun internString(value: String): Int {
        val existing = stringToId[value]
        if (existing != null) return existing
        val id = idToString.size
        stringToId[value] = id
        idToString.add(value)
        return id
    }

    private fun captureCheckpoint(occurrenceIndex: Int, chunkIdx: Int, offsetInChunk: Int): CheckpointEntry {
        val counterCount = currentCounters.size
        val cIds = IntArray(counterCount)
        val cVals = DoubleArray(counterCount)
        var ci = 0
        for ((id, value) in currentCounters) {
            cIds[ci] = id
            cVals[ci] = value
            ci++
        }
        val eventCount = currentEventStates.size
        val eIds = LongArray(eventCount)
        val eStates = BooleanArray(eventCount)
        var ei = 0
        for ((id, state) in currentEventStates) {
            eIds[ei] = id
            eStates[ei] = state
            ei++
        }
        return CheckpointEntry(occurrenceIndex, chunkIdx, offsetInChunk, cIds, cVals, eIds, eStates)
    }

    private fun updateEventSummary(occurrence: DebugReportEventOccurrence, isScreen: Boolean, ts: Long) {
        val key = occurrence.eventId to isScreen
        val summary = eventSummaries.getOrPut(key) { MutableEventSummary(occurrence.eventId, isScreen) }
        summary.count++
        if (ts < summary.firstTimestampMs) summary.firstTimestampMs = ts
        if (ts > summary.lastTimestampMs) summary.lastTimestampMs = ts
        if (occurrence.completedActionCountBeforeInterruption?.takeIf { it >= 0 } != null) summary.interruptedCount++
        if (occurrence.failedActionIndices.isNotEmpty()) summary.failedActionOccurrenceCount++
    }

    private fun encodeOccurrence(occurrence: DebugReportEventOccurrence) {
        val interruptedCount = occurrence.completedActionCountBeforeInterruption?.takeIf { it >= 0 }
        var flags = 0
        if (occurrence is DebugReportEventOccurrence.ScreenEvent) flags = flags or FLAG_SCREEN_EVENT
        if (occurrence.detectedAtNs != null) flags = flags or FLAG_HAS_DETECTED_AT_NS
        if (occurrence.actionsCompletedAtNs != null) flags = flags or FLAG_HAS_ACTIONS_COMPLETED_AT_NS
        if (interruptedCount != null) flags = flags or FLAG_HAS_INTERRUPTED_COUNT
        if (occurrence.failedActionIndices.isNotEmpty()) flags = flags or FLAG_HAS_FAILED_ACTIONS
        if (occurrence.conditionsResults.isNotEmpty()) flags = flags or FLAG_HAS_CONDITIONS
        if (occurrence.counterChanges.isNotEmpty()) flags = flags or FLAG_HAS_COUNTER_CHANGES
        if (occurrence.eventStateChanges.isNotEmpty()) flags = flags or FLAG_HAS_EVENT_STATE_CHANGES

        chunkBuffer.write(flags)
        writeZigZagVarInt64(chunkBuffer, occurrence.eventId)
        writeZigZagVarInt64(chunkBuffer, occurrence.relativeTimestampMs)
        if (occurrence is DebugReportEventOccurrence.ScreenEvent) {
            writeZigZagVarInt64(chunkBuffer, occurrence.frameNumber)
        }
        occurrence.detectedAtNs?.let { writeZigZagVarInt64(chunkBuffer, it) }
        occurrence.actionsCompletedAtNs?.let { writeZigZagVarInt64(chunkBuffer, it) }
        interruptedCount?.let { writeVarInt32(chunkBuffer, it) }
        if (occurrence.failedActionIndices.isNotEmpty()) {
            require(occurrence.failedActionIndices.size <= IndexedDebugReportFormat.MAX_LIST_PER_RECORD) {
                "Too many failedActionIndices: ${occurrence.failedActionIndices.size}"
            }
            writeVarInt32(chunkBuffer, occurrence.failedActionIndices.size)
            for (idx in occurrence.failedActionIndices) {
                writeZigZagVarInt64(chunkBuffer, idx.toLong())
            }
        }
        if (occurrence.conditionsResults.isNotEmpty()) {
            writeVarInt32(chunkBuffer, occurrence.conditionsResults.size)
            for (result in occurrence.conditionsResults) {
                when (result) {
                    is DebugReportConditionResult.ScreenCondition -> {
                        writeZigZagVarInt64(chunkBuffer, result.conditionId)
                        chunkBuffer.write(if (result.isFulFilled) 1 else 0)
                        writeZigZagVarInt64(chunkBuffer, result.detectionDurationMs)
                        writeDoubleBE(chunkBuffer, result.confidenceRate)
                    }
                    is DebugReportConditionResult.TriggerCondition -> {
                        writeZigZagVarInt64(chunkBuffer, result.conditionId)
                        chunkBuffer.write(if (result.isFulFilled) 1 else 0)
                    }
                }
            }
        }
        if (occurrence.counterChanges.isNotEmpty()) {
            writeVarInt32(chunkBuffer, occurrence.counterChanges.size)
            for (change in occurrence.counterChanges) {
                writeVarInt32(chunkBuffer, internString(change.counterName))
                writeDoubleBE(chunkBuffer, change.previousValue)
                writeDoubleBE(chunkBuffer, change.newValue)
            }
        }
        if (occurrence.eventStateChanges.isNotEmpty()) {
            writeVarInt32(chunkBuffer, occurrence.eventStateChanges.size)
            for (change in occurrence.eventStateChanges) {
                writeZigZagVarInt64(chunkBuffer, change.eventId)
                chunkBuffer.write(if (change.newValue) 1 else 0)
            }
        }
    }

    private fun flushChunk() {
        val payload = chunkBuffer.toByteArray()
        require(payload.size <= IndexedDebugReportFormat.MAX_CHUNK_BYTES) {
            "Chunk payload exceeds max size: ${payload.size}"
        }
        val crc = computeCrc32(payload)
        val fileOffset = bytesWritten
        writeRaw(payload)
        writeCrc32(crc)

        chunkIndex.add(
            ChunkIndexEntry(
                fileOffset = fileOffset,
                payloadLength = payload.size,
                crc32 = crc,
                firstOccurrenceIndex = chunkFirstOccurrenceIndex,
                recordCount = chunkRecordCount,
                minTimestampMs = chunkMinTimestampMs,
                maxTimestampMs = chunkMaxTimestampMs,
                flags = chunkFlags,
                eventIds = if (chunkEventIdsOverflow) LongArray(0) else chunkEventIds.toLongArray(),
            ),
        )

        chunkBuffer.reset()
        chunkRecordCount = 0
        chunkMinTimestampMs = Long.MAX_VALUE
        chunkMaxTimestampMs = Long.MIN_VALUE
        chunkFlags = 0
        chunkEventIds.clear()
        chunkEventIdsOverflow = false
    }

    private fun encodeCountersInit(): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeVarInt32(out, initialCounters.size)
        for (entry in initialCounters) {
            writeVarInt32(out, internString(entry.counterName))
            writeDoubleBE(out, entry.initialValue)
        }
        return out.toByteArray()
    }

    private fun encodeConditionProfile(): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeVarInt32(out, conditionProfiles.size)
        for (entry in conditionProfiles) {
            writeZigZagVarInt64(out, entry.conditionId)
            writeZigZagVarInt64(out, entry.checkCount)
            writeZigZagVarInt64(out, entry.fulfilledCount)
            writeZigZagVarInt64(out, entry.totalDurationNs)
            writeZigZagVarInt64(out, entry.minDurationNs)
            writeZigZagVarInt64(out, entry.maxDurationNs)
        }
        return out.toByteArray()
    }

    private fun encodeStringDict(): ByteArray {
        val out = ByteArrayOutputStream(128)
        writeVarInt32(out, idToString.size)
        for (str in idToString) {
            writeUtf8String(out, str)
        }
        return out.toByteArray()
    }

    private fun encodeEventSummary(): ByteArray {
        val out = ByteArrayOutputStream(128)
        writeVarInt32(out, eventSummaries.size)
        for (summary in eventSummaries.values) {
            writeZigZagVarInt64(out, summary.eventId)
            out.write(if (summary.isScreenEvent) 1 else 0)
            writeZigZagVarInt64(out, summary.count)
            writeZigZagVarInt64(out, summary.firstTimestampMs)
            writeZigZagVarInt64(out, summary.lastTimestampMs)
            writeZigZagVarInt64(out, summary.interruptedCount)
            writeZigZagVarInt64(out, summary.failedActionOccurrenceCount)
        }
        return out.toByteArray()
    }

    private fun encodeChunkIndex(): ByteArray {
        val out = ByteArrayOutputStream(chunkIndex.size * 32 + 8)
        writeVarInt32(out, chunkIndex.size)
        for (entry in chunkIndex) {
            writeInt64BE(out, entry.fileOffset)
            writeInt32BE(out, entry.payloadLength)
            writeInt32BE(out, entry.crc32)
            writeVarInt32(out, entry.firstOccurrenceIndex)
            writeVarInt32(out, entry.recordCount)
            writeZigZagVarInt64(out, entry.minTimestampMs)
            writeZigZagVarInt64(out, entry.maxTimestampMs)
            out.write(entry.flags)
            writeVarInt32(out, entry.eventIds.size)
            for (eventId in entry.eventIds) {
                writeZigZagVarInt64(out, eventId)
            }
        }
        return out.toByteArray()
    }

    private fun encodeCheckpointIndex(): ByteArray {
        val out = ByteArrayOutputStream(checkpoints.size * 32 + 8)
        writeVarInt32(out, checkpoints.size)
        for (cp in checkpoints) {
            writeVarInt32(out, cp.occurrenceIndex)
            writeVarInt32(out, cp.chunkIndex)
            writeVarInt32(out, cp.offsetInChunk)
            writeVarInt32(out, cp.counterIds.size)
            for (i in cp.counterIds.indices) {
                writeVarInt32(out, cp.counterIds[i])
                writeDoubleBE(out, cp.counterValues[i])
            }
            writeVarInt32(out, cp.eventIds.size)
            for (i in cp.eventIds.indices) {
                writeZigZagVarInt64(out, cp.eventIds[i])
                out.write(if (cp.eventStates[i]) 1 else 0)
            }
        }
        return out.toByteArray()
    }

    private fun encodeOverview(overview: DebugReportOverview): ByteArray {
        val out = ByteArrayOutputStream(128)
        writeZigZagVarInt64(out, overview.scenarioId)
        writeZigZagVarInt64(out, overview.duration.inWholeMilliseconds)
        writeZigZagVarInt64(out, overview.frameCount)
        writeZigZagVarInt64(out, overview.averageFrameProcessingDuration.inWholeMilliseconds)
        writeVarInt32(out, overview.imageEventFulfilledCount)
        writeVarInt32(out, overview.triggerEventFulfilledCount)
        writeZigZagVarInt64(out, overview.activeDetectionDuration.inWholeNanoseconds)
        writeZigZagVarInt64(out, overview.executionLimiterWaitDuration.inWholeNanoseconds)
        writeVarInt32(out, overview.counterNames.size)
        for (name in overview.counterNames) {
            writeVarInt32(out, internString(name))
        }
        val initialEvents = overview.initialEvents
        if (initialEvents == null) {
            out.write(0)
        } else {
            out.write(1)
            writeVarInt32(out, initialEvents.size)
            for (event in initialEvents) {
                writeZigZagVarInt64(out, event.id)
                writeUtf8String(out, event.name)
                val priority = event.screenPriority
                if (priority == null) {
                    out.write(0)
                } else {
                    out.write(1)
                    writeInt32BE(out, priority)
                }
                out.write(if (event.enabledOnStart) 1 else 0)
            }
        }
        return out.toByteArray()
    }

    private fun writeSection(bytes: ByteArray): SectionRef {
        require(bytes.size <= IndexedDebugReportFormat.MAX_SECTION_BYTES) {
            "Section exceeds max size: ${bytes.size}"
        }
        val offset = bytesWritten
        writeRaw(bytes)
        writeCrc32(computeCrc32(bytes))
        return SectionRef(offset, bytes.size)
    }

    private fun writeCrc32(crc: Int) {
        val crcBytes = ByteArray(4)
        crcBytes[0] = ((crc ushr 24) and 0xFF).toByte()
        crcBytes[1] = ((crc ushr 16) and 0xFF).toByte()
        crcBytes[2] = ((crc ushr 8) and 0xFF).toByte()
        crcBytes[3] = (crc and 0xFF).toByte()
        writeRaw(crcBytes)
    }

    private fun putSectionRef(buf: ByteBuffer, ref: SectionRef) {
        buf.putLong(ref.offset)
        buf.putInt(ref.length)
    }

    private fun writeRaw(bytes: ByteArray) {
        output.write(bytes)
        bytesWritten += bytes.size.toLong()
    }
}
