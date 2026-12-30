/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_ACTIONS_COMPLETED_AT_NS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_CONDITIONS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_COUNTER_CHANGES
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_DETECTED_AT_NS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_EVENT_STATE_CHANGES
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_FAILED_ACTIONS
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_HAS_INTERRUPTED_COUNT
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FLAG_SCREEN_EVENT
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FOOTER_BODY_SIZE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.FOOTER_TOTAL_SIZE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.HEADER_MAGIC
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.HEADER_SIZE
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.MAX_CHUNK_BYTES
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.MAX_COUNT
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.MAX_LIST_PER_RECORD
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.MAX_SECTION_BYTES
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.TRAILER_MAGIC
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.VERSION
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.computeCrc32
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.newReadBuffer
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readByte
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readDouble
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readInt32
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readInt64
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readUtf8String
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readVarInt32
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.readZigZagVarInt64
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.requireCount
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportFormat.requireCountInBuffer
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.ConditionProfile
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceCounterState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionTimings
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportCounterInitialValue
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Random-access reader for the Macrion Indexed Debug Report (MIDR v2) container.
 *
 * Provides O(1) footer-seek reads for overview, condition timings, and per-event summaries;
 * chunk-skipping paginated/filtered occurrence reads; and O(checkpointInterval) state replay
 * for any occurrence index.
 */
internal class IndexedDebugReportReader private constructor(
    private val raf: RandomAccessFile,
    private val fileLength: Long,
    val footer: IndexedReportFooter,
    private val maxCachedChunks: Int,
) : Closeable {

    private val stringDict: Array<String> by lazy { parseStringDict() }
    private val chunkIndex: List<ChunkIndexEntry> by lazy { parseChunkIndex() }
    private val checkpoints: List<CheckpointEntry> by lazy { parseCheckpointIndex() }
    private val cachedOverview: DebugReportOverview by lazy { parseOverview() }
    private val cachedInitialCounters: List<DebugReportCounterInitialValue> by lazy { parseInitialCounters() }
    private val cachedEventSummaries: List<DebugReportEventSummary> by lazy { parseEventSummaries() }
    private val cachedConditionProfiles: List<ConditionProfile> by lazy { parseConditionProfiles() }

    private val decodedChunkCache: LinkedHashMap<Int, List<DebugReportEventOccurrence>>? =
        if (maxCachedChunks > 0) {
            object : LinkedHashMap<Int, List<DebugReportEventOccurrence>>(maxCachedChunks * 2, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<Int, List<DebugReportEventOccurrence>>?,
                ): Boolean = size > maxCachedChunks
            }
        } else null

    val totalOccurrences: Int get() = footer.totalOccurrences
    val cachedChunkCount: Int get() = decodedChunkCache?.size ?: 0

    fun readOverview(): DebugReportOverview = cachedOverview

    private fun parseOverview(): DebugReportOverview {
        val dict = stringDict
        val buf = readSectionBuffer(footer.overview)
        val scenarioId = readZigZagVarInt64(buf)
        val durationMs = readZigZagVarInt64(buf)
        val frameCount = readZigZagVarInt64(buf)
        val avgFrameMs = readZigZagVarInt64(buf)
        val imageFulfilled = readVarInt32(buf)
        val triggerFulfilled = readVarInt32(buf)
        val activeDetectionNs = readZigZagVarInt64(buf)
        val limiterWaitNs = readZigZagVarInt64(buf)
        val counterCount = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "overview counters")
        val counterNames = LinkedHashSet<String>(counterCount)
        repeat(counterCount) {
            counterNames.add(resolveString(dict, readVarInt32(buf)))
        }
        val hasInitialEvents = readByte(buf)
        val initialEvents = when (hasInitialEvents) {
            0 -> null
            1 -> {
                val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "initial events")
                List(count) {
                    val id = readZigZagVarInt64(buf)
                    val name = readUtf8String(buf)
                    val priority = when (readByte(buf)) {
                        0 -> null
                        1 -> readInt32(buf)
                        else -> throw CorruptIndexedReportException("Invalid screenPriority tag")
                    }
                    val enabled = readBool(buf, "enabledOnStart")
                    DebugInitialEvent(id, name, priority, enabled)
                }
            }
            else -> throw CorruptIndexedReportException("Invalid initialEvents tag: $hasInitialEvents")
        }
        ensureConsumed(buf, "overview")
        return DebugReportOverview(
            scenarioId = scenarioId,
            duration = durationMs.milliseconds,
            frameCount = frameCount,
            averageFrameProcessingDuration = avgFrameMs.milliseconds,
            imageEventFulfilledCount = imageFulfilled,
            triggerEventFulfilledCount = triggerFulfilled,
            counterNames = counterNames,
            activeDetectionDuration = activeDetectionNs.nanoseconds,
            executionLimiterWaitDuration = limiterWaitNs.nanoseconds,
            initialEvents = initialEvents,
        )
    }

    /** O(1) direct-seek read of aggregate condition timings without scanning any occurrence chunk. */
    fun readConditionTimings(overview: DebugReportOverview = readOverview()): DebugReportConditionTimings =
        DebugReportConditionTimings(overview, cachedConditionProfiles)

    private fun parseConditionProfiles(): List<ConditionProfile> {
        val buf = readSectionBuffer(footer.conditionProfile)
        val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "condition profile")
        val profiles = ArrayList<ConditionProfile>(count)
        repeat(count) {
            profiles.add(
                ConditionProfile(
                    conditionId = readZigZagVarInt64(buf),
                    checkCount = readZigZagVarInt64(buf),
                    fulfilledCount = readZigZagVarInt64(buf),
                    totalDurationNs = readZigZagVarInt64(buf),
                    minDurationNs = readZigZagVarInt64(buf),
                    maxDurationNs = readZigZagVarInt64(buf),
                ),
            )
        }
        ensureConsumed(buf, "condition profile")
        return profiles
    }

    /** O(1) direct-seek read of pre-aggregated per-event occurrence counts. */
    fun readEventSummaries(): List<DebugReportEventSummary> = cachedEventSummaries

    private fun parseEventSummaries(): List<DebugReportEventSummary> {
        val buf = readSectionBuffer(footer.eventSummary)
        val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "event summary")
        val summaries = ArrayList<DebugReportEventSummary>(count)
        repeat(count) {
            summaries.add(
                DebugReportEventSummary(
                    eventId = readZigZagVarInt64(buf),
                    isScreenEvent = readBool(buf, "isScreenEvent"),
                    occurrenceCount = readZigZagVarInt64(buf),
                    firstTimestampMs = readZigZagVarInt64(buf),
                    lastTimestampMs = readZigZagVarInt64(buf),
                    interruptedCount = readZigZagVarInt64(buf),
                    failedActionOccurrenceCount = readZigZagVarInt64(buf),
                ),
            )
        }
        ensureConsumed(buf, "event summary")
        return summaries
    }

    fun readInitialCounters(): List<DebugReportCounterInitialValue> = cachedInitialCounters

    private fun parseInitialCounters(): List<DebugReportCounterInitialValue> {
        val dict = stringDict
        val buf = readSectionBuffer(footer.countersInit)
        val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "initial counters")
        val counters = ArrayList<DebugReportCounterInitialValue>(count)
        repeat(count) {
            val name = resolveString(dict, readVarInt32(buf))
            val value = readDouble(buf)
            counters.add(DebugReportCounterInitialValue(name, value))
        }
        ensureConsumed(buf, "initial counters")
        return counters
    }

    /** Read all occurrences (exact parity with legacy [DebugReportActivity]). */
    fun readActivity(
        revision: Long = 0L,
        overview: DebugReportOverview = readOverview(),
        context: CoroutineContext = EmptyCoroutineContext,
    ): DebugReportActivity {
        val dict = stringDict
        val initialCounters = readInitialCounters()
        val occurrences = ArrayList<DebugReportEventOccurrence>(footer.totalOccurrences)
        for (chunk in chunkIndex) {
            context.ensureActive()
            val buf = readAndVerifyChunk(chunk)
            repeat(chunk.recordCount) {
                occurrences.add(decodeOccurrence(buf, dict))
            }
            ensureConsumed(buf, "chunk payload")
        }
        if (occurrences.size != footer.totalOccurrences) {
            throw CorruptIndexedReportException(
                "Occurrence count mismatch: decoded=${occurrences.size}, footer=${footer.totalOccurrences}",
            )
        }
        return DebugReportActivity(overview, occurrences, initialCounters, revision = revision)
    }

    /** Read a contiguous page of occurrences `[offset, offset + limit)` using bounded chunk LRU caching. */
    fun readOccurrenceWindow(
        offset: Int,
        limit: Int,
        context: CoroutineContext = EmptyCoroutineContext,
    ): List<DebugReportEventOccurrence> {
        if (offset < 0 || limit <= 0 || offset >= footer.totalOccurrences) return emptyList()
        val endExclusive = (offset.toLong() + limit.toLong()).coerceAtMost(footer.totalOccurrences.toLong()).toInt()
        val result = ArrayList<DebugReportEventOccurrence>(endExclusive - offset)
        val startChunkIdx = findChunkForOccurrence(offset)
        var currentIndex = chunkIndex[startChunkIdx].firstOccurrenceIndex

        for (ci in startChunkIdx until chunkIndex.size) {
            if (currentIndex >= endExclusive) break
            context.ensureActive()
            val records = loadDecodedChunk(ci)
            val from = (offset - currentIndex).coerceAtLeast(0)
            val to = (endExclusive - currentIndex).coerceAtMost(records.size)
            for (i in from until to) {
                result.add(records[i])
            }
            currentIndex += records.size
        }
        return result
    }

    /**
     * Read a page of lightweight timeline summaries `[offset, offset + limit)` without allocating
     * condition, counter, or event-state sublists.
     */
    fun readOccurrenceSummaryWindow(
        offset: Int,
        limit: Int,
        context: CoroutineContext = EmptyCoroutineContext,
    ): List<DebugReportOccurrenceSummary> {
        if (offset < 0 || limit <= 0 || offset >= footer.totalOccurrences) return emptyList()
        val endExclusive = (offset.toLong() + limit.toLong()).coerceAtMost(footer.totalOccurrences.toLong()).toInt()
        val result = ArrayList<DebugReportOccurrenceSummary>(endExclusive - offset)
        val startChunkIdx = findChunkForOccurrence(offset)
        var currentIndex = chunkIndex[startChunkIdx].firstOccurrenceIndex

        for (ci in startChunkIdx until chunkIndex.size) {
            if (currentIndex >= endExclusive) break
            context.ensureActive()
            val chunk = chunkIndex[ci]
            val buf = readAndVerifyChunk(chunk)
            repeat(chunk.recordCount) {
                val summary = decodeOccurrenceSummary(buf, currentIndex)
                if (currentIndex in offset until endExclusive) {
                    result.add(summary)
                }
                currentIndex++
            }
            ensureConsumed(buf, "chunk payload")
        }
        return result
    }

    /** Read filtered occurrences using chunk-level timestamp and event-ID skipping. */
    fun readFilteredOccurrences(
        filter: DebugReportOccurrenceFilter,
        limit: Int = Int.MAX_VALUE,
        context: CoroutineContext = EmptyCoroutineContext,
    ): List<DebugReportEventOccurrence> =
        readFilteredWindow(filter, offset = 0, limit = limit, context = context)

    /**
     * Read a paginated window of filtered occurrences `[offset, offset + limit)` in matching order,
     * holding at most [limit] matching rows in memory and skipping non-matching chunks.
     */
    fun readFilteredWindow(
        filter: DebugReportOccurrenceFilter,
        offset: Int,
        limit: Int,
        context: CoroutineContext = EmptyCoroutineContext,
    ): List<DebugReportEventOccurrence> {
        if (offset < 0 || limit <= 0 || footer.totalOccurrences == 0) return emptyList()
        val result = ArrayList<DebugReportEventOccurrence>(limit.coerceAtMost(256))
        var skipped = 0

        for (ci in chunkIndex.indices) {
            if (result.size >= limit) break
            context.ensureActive()
            val chunk = chunkIndex[ci]
            if (!chunkMayMatchFilter(chunk, filter)) continue
            val records = loadDecodedChunk(ci)
            for (occ in records) {
                if (!filter.matches(occ)) continue
                if (skipped < offset) {
                    skipped++
                } else {
                    result.add(occ)
                    if (result.size >= limit) break
                }
            }
        }
        return result
    }

    /**
     * Reconstruct exact counter state at [occurrenceIndex] in O(checkpointInterval) work
     * by jumping to the nearest preceding checkpoint.
     */
    fun queryCounterStateAt(
        occurrenceIndex: Int,
        overview: DebugReportOverview = readOverview(),
        context: CoroutineContext = EmptyCoroutineContext,
    ): List<DebugEventOccurrenceCounterState> {
        if (occurrenceIndex < 0 || occurrenceIndex >= footer.totalOccurrences) return emptyList()
        val dict = stringDict
        val cp = findCheckpointAtOrBefore(occurrenceIndex)
        val initialValues = readInitialCounters().associate { it.counterName to it.initialValue }
        val currentValues = HashMap<String, Double>(overview.counterNames.size * 2)
        for (name in overview.counterNames) {
            currentValues[name] = initialValues[name] ?: 0.0
        }
        val previousValues = HashMap<String, Double>()

        val startOccurrenceIndex: Int
        val startChunkIdx: Int
        val startOffsetInChunk: Int
        if (cp != null) {
            // Checkpoints store only counters mutated by occurrences [0..cp.occurrenceIndex-1],
            // matching legacy seeding strictly from overview.counterNames.
            for (i in cp.counterIds.indices) {
                currentValues[resolveString(dict, cp.counterIds[i])] = cp.counterValues[i]
            }
            startOccurrenceIndex = cp.occurrenceIndex
            startChunkIdx = cp.chunkIndex
            startOffsetInChunk = cp.offsetInChunk
        } else {
            startOccurrenceIndex = 0
            startChunkIdx = 0
            startOffsetInChunk = 0
        }

        var idx = startOccurrenceIndex
        var firstChunk = true
        for (ci in startChunkIdx until chunkIndex.size) {
            if (idx > occurrenceIndex) break
            context.ensureActive()
            val chunk = chunkIndex[ci]
            val buf = readAndVerifyChunk(chunk)
            if (firstChunk) {
                if (startOffsetInChunk < 0 || startOffsetInChunk > buf.limit()) {
                    throw CorruptIndexedReportException("Invalid checkpoint chunk offset: $startOffsetInChunk")
                }
                buf.position(startOffsetInChunk)
                firstChunk = false
            }
            while (buf.hasRemaining() && idx <= occurrenceIndex) {
                val occ = decodeOccurrence(buf, dict)
                for (change in occ.counterChanges) {
                    if (idx == occurrenceIndex) {
                        previousValues.putIfAbsent(change.counterName, change.previousValue)
                    }
                    currentValues[change.counterName] = change.newValue
                }
                idx++
            }
        }
        if (idx != occurrenceIndex + 1) {
            throw CorruptIndexedReportException(
                "Counter state replay incomplete: reached=$idx expected=${occurrenceIndex + 1}",
            )
        }

        return currentValues.keys.sorted().map { name ->
            DebugEventOccurrenceCounterState(
                counterName = name,
                currentValue = currentValues.getValue(name),
                previousValue = previousValues[name],
            )
        }
    }

    /**
     * Reconstruct exact event state at [occurrenceIndex] in O(checkpointInterval) work
     * by jumping to the nearest preceding checkpoint.
     */
    fun queryEventStateAt(
        occurrenceIndex: Int,
        initialEvents: List<DebugInitialEvent>,
        context: CoroutineContext = EmptyCoroutineContext,
    ): List<DebugEventOccurrenceEventState> {
        if (occurrenceIndex < 0 || occurrenceIndex >= footer.totalOccurrences) return emptyList()
        val dict = stringDict
        val cp = findCheckpointAtOrBefore(occurrenceIndex)
        val currentValues = initialEvents.associateTo(HashMap(initialEvents.size * 2)) { it.id to it.enabledOnStart }
        val previousValues = HashMap<Long, Boolean>()

        val startOccurrenceIndex: Int
        val startChunkIdx: Int
        val startOffsetInChunk: Int
        if (cp != null) {
            for (i in cp.eventIds.indices) {
                val eventId = cp.eventIds[i]
                if (currentValues.containsKey(eventId)) {
                    currentValues[eventId] = cp.eventStates[i]
                }
            }
            startOccurrenceIndex = cp.occurrenceIndex
            startChunkIdx = cp.chunkIndex
            startOffsetInChunk = cp.offsetInChunk
        } else {
            startOccurrenceIndex = 0
            startChunkIdx = 0
            startOffsetInChunk = 0
        }

        var idx = startOccurrenceIndex
        var firstChunk = true
        for (ci in startChunkIdx until chunkIndex.size) {
            if (idx > occurrenceIndex) break
            context.ensureActive()
            val chunk = chunkIndex[ci]
            val buf = readAndVerifyChunk(chunk)
            if (firstChunk) {
                if (startOffsetInChunk < 0 || startOffsetInChunk > buf.limit()) {
                    throw CorruptIndexedReportException("Invalid checkpoint chunk offset: $startOffsetInChunk")
                }
                buf.position(startOffsetInChunk)
                firstChunk = false
            }
            while (buf.hasRemaining() && idx <= occurrenceIndex) {
                val occ = decodeOccurrence(buf, dict)
                for (change in occ.eventStateChanges) {
                    val prev = currentValues[change.eventId] ?: continue
                    if (idx == occurrenceIndex) previousValues.putIfAbsent(change.eventId, prev)
                    currentValues[change.eventId] = change.newValue
                }
                idx++
            }
        }
        if (idx != occurrenceIndex + 1) {
            throw CorruptIndexedReportException(
                "Event state replay incomplete: reached=$idx expected=${occurrenceIndex + 1}",
            )
        }

        val (screenEvents, triggerEvents) = initialEvents.partition { it.screenPriority != null }
        return (screenEvents.sortedBy { it.screenPriority } + triggerEvents).map { event ->
            val current = currentValues.getValue(event.id)
            val previous = previousValues[event.id]
            val priority = event.screenPriority
            if (priority != null) {
                DebugEventOccurrenceEventState.Screen(event.id, event.name, current, previous, priority)
            } else {
                DebugEventOccurrenceEventState.Trigger(event.id, event.name, current, previous)
            }
        }
    }

    override fun close() {
        raf.close()
    }

    private fun findChunkForOccurrence(occurrenceIndex: Int): Int {
        var lo = 0
        var hi = chunkIndex.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val chunk = chunkIndex[mid]
            val end = chunk.firstOccurrenceIndex + chunk.recordCount
            when {
                occurrenceIndex < chunk.firstOccurrenceIndex -> hi = mid - 1
                occurrenceIndex >= end -> lo = mid + 1
                else -> return mid
            }
        }
        throw CorruptIndexedReportException("No chunk covers occurrence index $occurrenceIndex")
    }

    private fun findCheckpointAtOrBefore(occurrenceIndex: Int): CheckpointEntry? {
        if (checkpoints.isEmpty()) return null
        var lo = 0
        var hi = checkpoints.size - 1
        var best: CheckpointEntry? = null
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cp = checkpoints[mid]
            if (cp.occurrenceIndex <= occurrenceIndex) {
                best = cp
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private fun chunkMayMatchFilter(chunk: ChunkIndexEntry, filter: DebugReportOccurrenceFilter): Boolean {
        if (!filter.includeScreenEvents && !chunk.hasTriggerEvents) return false
        if (!filter.includeTriggerEvents && !chunk.hasScreenEvents) return false
        if (filter.minTimestampMs != null && chunk.maxTimestampMs < filter.minTimestampMs) return false
        if (filter.maxTimestampMs != null && chunk.minTimestampMs > filter.maxTimestampMs) return false
        val included = filter.includedEventIds
        if (included != null && !chunk.eventIdsOverflow) {
            var anyMatch = false
            for (eventId in chunk.eventIds) {
                if (eventId in included && eventId !in filter.excludedEventIds) {
                    anyMatch = true
                    break
                }
            }
            if (!anyMatch) return false
        }
        if (filter.excludedEventIds.isNotEmpty() && !chunk.eventIdsOverflow) {
            var anyAllowed = false
            for (eventId in chunk.eventIds) {
                if (eventId !in filter.excludedEventIds) {
                    anyAllowed = true
                    break
                }
            }
            if (!anyAllowed) return false
        }
        return true
    }

    private fun parseStringDict(): Array<String> {
        val buf = readSectionBuffer(footer.stringDict)
        val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "string dictionary")
        val dict = Array(count) { readUtf8String(buf) }
        ensureConsumed(buf, "string dictionary")
        return dict
    }

    private fun parseChunkIndex(): List<ChunkIndexEntry> {
        val buf = readSectionBuffer(footer.chunkIndex)
        val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "chunk index")
        if (count != footer.totalChunks) {
            throw CorruptIndexedReportException("Chunk count mismatch: index=$count, footer=${footer.totalChunks}")
        }
        val entries = ArrayList<ChunkIndexEntry>(count)
        var prevEndOffset = HEADER_SIZE.toLong()
        var expectedFirstOcc = 0
        repeat(count) {
            val fileOffset = readInt64(buf)
            val payloadLength = readInt32(buf)
            val crc32 = readInt32(buf)
            if (payloadLength < 0 || payloadLength > MAX_CHUNK_BYTES) {
                throw CorruptIndexedReportException("Invalid chunk payload length: $payloadLength")
            }
            val totalChunkBytes = payloadLength.toLong() + 4L
            if (fileOffset < prevEndOffset || fileOffset > footer.footerStartOffset || totalChunkBytes > footer.footerStartOffset - fileOffset) {
                throw CorruptIndexedReportException("Chunk outside valid or ordered range: offset=$fileOffset len=$payloadLength")
            }
            val firstOccIdx = requireCount(readVarInt32(buf), MAX_COUNT, "chunk firstOccurrenceIndex")
            val recordCount = requireCount(readVarInt32(buf), MAX_COUNT, "chunk recordCount")
            if (firstOccIdx != expectedFirstOcc) {
                throw CorruptIndexedReportException(
                    "Non-contiguous chunk index: expected=$expectedFirstOcc actual=$firstOccIdx",
                )
            }
            val nextExpected = firstOccIdx.toLong() + recordCount.toLong()
            if (nextExpected > footer.totalOccurrences.toLong()) {
                throw CorruptIndexedReportException("Chunk records exceed footer totalOccurrences")
            }
            expectedFirstOcc = nextExpected.toInt()
            prevEndOffset = fileOffset + totalChunkBytes
            val minTs = readZigZagVarInt64(buf)
            val maxTs = readZigZagVarInt64(buf)
            if (recordCount > 0 && minTs > maxTs) {
                throw CorruptIndexedReportException("Invalid chunk timestamp bounds: min=$minTs max=$maxTs")
            }
            val flags = readByte(buf)
            val eventIdCount = requireCountInBuffer(
                readVarInt32(buf),
                IndexedDebugReportFormat.MAX_CHUNK_EVENT_IDS,
                buf,
                "chunk eventIds",
            )
            val eventIds = LongArray(eventIdCount) { readZigZagVarInt64(buf) }
            entries.add(
                ChunkIndexEntry(
                    fileOffset = fileOffset,
                    payloadLength = payloadLength,
                    crc32 = crc32,
                    firstOccurrenceIndex = firstOccIdx,
                    recordCount = recordCount,
                    minTimestampMs = minTs,
                    maxTimestampMs = maxTs,
                    flags = flags,
                    eventIds = eventIds,
                ),
            )
        }
        if (expectedFirstOcc != footer.totalOccurrences) {
            throw CorruptIndexedReportException(
                "Chunk record sum mismatch: sum=$expectedFirstOcc footer=${footer.totalOccurrences}",
            )
        }
        ensureConsumed(buf, "chunk index")
        return entries
    }

    private fun parseCheckpointIndex(): List<CheckpointEntry> {
        val buf = readSectionBuffer(footer.checkpointIndex)
        val count = requireCountInBuffer(readVarInt32(buf), MAX_COUNT, buf, "checkpoint index")
        if (count != footer.totalCheckpoints) {
            throw CorruptIndexedReportException("Checkpoint count mismatch: index=$count, footer=${footer.totalCheckpoints}")
        }
        val entries = ArrayList<CheckpointEntry>(count)
        var prevOccIndex = -1
        repeat(count) {
            val occIndex = requireCount(readVarInt32(buf), MAX_COUNT, "checkpoint occurrenceIndex")
            if (occIndex <= prevOccIndex || occIndex >= footer.totalOccurrences) {
                throw CorruptIndexedReportException("Invalid or unsorted checkpoint occurrenceIndex: $occIndex")
            }
            prevOccIndex = occIndex
            val chunkIdx = readVarInt32(buf)
            if (chunkIdx < 0 || chunkIdx >= footer.totalChunks) {
                throw CorruptIndexedReportException("Checkpoint chunkIndex out of bounds: $chunkIdx (chunks=${footer.totalChunks})")
            }
            val chunk = chunkIndex[chunkIdx]
            if (occIndex < chunk.firstOccurrenceIndex || occIndex >= chunk.firstOccurrenceIndex + chunk.recordCount) {
                throw CorruptIndexedReportException(
                    "Checkpoint occurrenceIndex $occIndex outside chunk $chunkIdx " +
                        "[${chunk.firstOccurrenceIndex}, ${chunk.firstOccurrenceIndex + chunk.recordCount})",
                )
            }
            val offsetInChunk = readVarInt32(buf)
            if (offsetInChunk < 0) {
                throw CorruptIndexedReportException("Invalid checkpoint offsetInChunk: $offsetInChunk")
            }
            val counterCount = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "checkpoint counters")
            val cIds = IntArray(counterCount)
            val cVals = DoubleArray(counterCount)
            for (i in 0 until counterCount) {
                cIds[i] = readVarInt32(buf)
                cVals[i] = readDouble(buf)
            }
            val eventCount = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "checkpoint events")
            val eIds = LongArray(eventCount)
            val eStates = BooleanArray(eventCount)
            for (i in 0 until eventCount) {
                eIds[i] = readZigZagVarInt64(buf)
                eStates[i] = readBool(buf, "checkpoint eventState")
            }
            entries.add(CheckpointEntry(occIndex, chunkIdx, offsetInChunk, cIds, cVals, eIds, eStates))
        }
        ensureConsumed(buf, "checkpoint index")
        return entries
    }

    private fun readAndVerifyChunk(chunk: ChunkIndexEntry): ByteBuffer {
        val totalChunkBytes = chunk.payloadLength.toLong() + 4L
        if (chunk.fileOffset < HEADER_SIZE || chunk.fileOffset > fileLength || totalChunkBytes > fileLength - chunk.fileOffset) {
            throw CorruptIndexedReportException("Chunk exceeds file bounds")
        }
        val bytes = ByteArray(chunk.payloadLength + 4)
        raf.seek(chunk.fileOffset)
        raf.readFully(bytes)
        val actualCrc = computeCrc32(bytes, 0, chunk.payloadLength)
        val storedCrc = ByteBuffer.wrap(bytes, chunk.payloadLength, 4).int
        if (actualCrc != storedCrc || storedCrc != chunk.crc32) {
            throw CorruptIndexedReportException("Chunk CRC32 mismatch at offset ${chunk.fileOffset}")
        }
        return newReadBuffer(bytes, 0, chunk.payloadLength)
    }

    private fun loadDecodedChunk(chunkIdx: Int): List<DebugReportEventOccurrence> {
        decodedChunkCache?.get(chunkIdx)?.let { return it }
        val dict = stringDict
        val chunk = chunkIndex[chunkIdx]
        val buf = readAndVerifyChunk(chunk)
        val records = ArrayList<DebugReportEventOccurrence>(chunk.recordCount)
        repeat(chunk.recordCount) {
            records.add(decodeOccurrence(buf, dict))
        }
        ensureConsumed(buf, "chunk payload")
        decodedChunkCache?.put(chunkIdx, records)
        return records
    }

    private fun decodeOccurrenceSummary(buf: ByteBuffer, occurrenceIndex: Int): DebugReportOccurrenceSummary {
        val flags = readByte(buf)
        val isScreen = (flags and FLAG_SCREEN_EVENT) != 0
        val eventId = readZigZagVarInt64(buf)
        val relativeTimestampMs = readZigZagVarInt64(buf)
        val frameNumber = if (isScreen) readZigZagVarInt64(buf) else 0L
        val detectedAtNs = if ((flags and FLAG_HAS_DETECTED_AT_NS) != 0) readZigZagVarInt64(buf) else null
        val actionsCompletedAtNs = if ((flags and FLAG_HAS_ACTIONS_COMPLETED_AT_NS) != 0) readZigZagVarInt64(buf) else null
        val interruptedCount = if ((flags and FLAG_HAS_INTERRUPTED_COUNT) != 0) readVarInt32(buf) else null
        val failedActionCount = if ((flags and FLAG_HAS_FAILED_ACTIONS) != 0) {
            val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "failedActionIndices")
            repeat(count) { readZigZagVarInt64(buf) }
            count
        } else 0
        val conditionCount = if ((flags and FLAG_HAS_CONDITIONS) != 0) {
            val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "conditions")
            repeat(count) {
                readZigZagVarInt64(buf) // conditionId
                readByte(buf) // isFulFilled
                if (isScreen) {
                    readZigZagVarInt64(buf) // detectionDurationMs
                    skipBytes(buf, 8) // confidenceRate
                }
            }
            count
        } else 0
        val counterChangeCount = if ((flags and FLAG_HAS_COUNTER_CHANGES) != 0) {
            val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "counterChanges")
            repeat(count) {
                readVarInt32(buf) // counterId
                skipBytes(buf, 16) // previousValue + newValue
            }
            count
        } else 0
        val eventStateChangeCount = if ((flags and FLAG_HAS_EVENT_STATE_CHANGES) != 0) {
            val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "eventStateChanges")
            repeat(count) {
                readZigZagVarInt64(buf) // eventId
                readByte(buf) // newValue
            }
            count
        } else 0
        return DebugReportOccurrenceSummary(
            occurrenceIndex = occurrenceIndex,
            eventId = eventId,
            isScreenEvent = isScreen,
            relativeTimestampMs = relativeTimestampMs,
            frameNumber = frameNumber,
            detectedAtNs = detectedAtNs,
            actionsCompletedAtNs = actionsCompletedAtNs,
            completedActionCountBeforeInterruption = interruptedCount,
            failedActionCount = failedActionCount,
            conditionCount = conditionCount,
            counterChangeCount = counterChangeCount,
            eventStateChangeCount = eventStateChangeCount,
        )
    }

    private fun skipBytes(buf: ByteBuffer, count: Int) {
        if (count < 0 || count > buf.remaining()) {
            throw CorruptIndexedReportException("Truncated skip of $count bytes (remaining=${buf.remaining()})")
        }
        buf.position(buf.position() + count)
    }

    private fun decodeOccurrence(buf: ByteBuffer, dict: Array<String>): DebugReportEventOccurrence {
        val flags = readByte(buf)
        val isScreen = (flags and FLAG_SCREEN_EVENT) != 0
        val eventId = readZigZagVarInt64(buf)
        val relativeTimestampMs = readZigZagVarInt64(buf)
        val frameNumber = if (isScreen) readZigZagVarInt64(buf) else 0L
        val detectedAtNs = if ((flags and FLAG_HAS_DETECTED_AT_NS) != 0) readZigZagVarInt64(buf) else null
        val actionsCompletedAtNs = if ((flags and FLAG_HAS_ACTIONS_COMPLETED_AT_NS) != 0) readZigZagVarInt64(buf) else null
        val interruptedCount = if ((flags and FLAG_HAS_INTERRUPTED_COUNT) != 0) readVarInt32(buf) else null
        val failedActionIndices = if ((flags and FLAG_HAS_FAILED_ACTIONS) != 0) {
            val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "failedActionIndices")
            List(count) {
                val raw = readZigZagVarInt64(buf)
                if (raw < Int.MIN_VALUE || raw > Int.MAX_VALUE) {
                    throw CorruptIndexedReportException("failedActionIndex out of Int range: $raw")
                }
                raw.toInt()
            }
        } else emptyList()

        val conditionCount = if ((flags and FLAG_HAS_CONDITIONS) != 0) {
            requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "conditions")
        } else 0

        if (isScreen) {
            val conditions = if (conditionCount == 0) emptyList() else List(conditionCount) {
                DebugReportConditionResult.ScreenCondition(
                    conditionId = readZigZagVarInt64(buf),
                    isFulFilled = readBool(buf, "screen condition isFulFilled"),
                    detectionDurationMs = readZigZagVarInt64(buf),
                    confidenceRate = readDouble(buf),
                )
            }
            val counterChanges = decodeCounterChanges(buf, dict, flags)
            val eventStateChanges = decodeEventStateChanges(buf, flags)
            return DebugReportEventOccurrence.ScreenEvent(
                eventId = eventId,
                relativeTimestampMs = relativeTimestampMs,
                detectedAtNs = detectedAtNs,
                actionsCompletedAtNs = actionsCompletedAtNs,
                conditionsResults = conditions,
                counterChanges = counterChanges,
                eventStateChanges = eventStateChanges,
                frameNumber = frameNumber,
                completedActionCountBeforeInterruption = interruptedCount,
                failedActionIndices = failedActionIndices,
            )
        } else {
            val conditions = if (conditionCount == 0) emptyList() else List(conditionCount) {
                DebugReportConditionResult.TriggerCondition(
                    conditionId = readZigZagVarInt64(buf),
                    isFulFilled = readBool(buf, "trigger condition isFulFilled"),
                )
            }
            val counterChanges = decodeCounterChanges(buf, dict, flags)
            val eventStateChanges = decodeEventStateChanges(buf, flags)
            return DebugReportEventOccurrence.TriggerEvent(
                eventId = eventId,
                relativeTimestampMs = relativeTimestampMs,
                detectedAtNs = detectedAtNs,
                actionsCompletedAtNs = actionsCompletedAtNs,
                conditionsResults = conditions,
                counterChanges = counterChanges,
                eventStateChanges = eventStateChanges,
                completedActionCountBeforeInterruption = interruptedCount,
                failedActionIndices = failedActionIndices,
            )
        }
    }

    private fun decodeCounterChanges(
        buf: ByteBuffer,
        dict: Array<String>,
        flags: Int,
    ): List<DebugReportActionResult.CounterChange> {
        if ((flags and FLAG_HAS_COUNTER_CHANGES) == 0) return emptyList()
        val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "counterChanges")
        return List(count) {
            DebugReportActionResult.CounterChange(
                counterName = resolveString(dict, readVarInt32(buf)),
                previousValue = readDouble(buf),
                newValue = readDouble(buf),
            )
        }
    }

    private fun decodeEventStateChanges(
        buf: ByteBuffer,
        flags: Int,
    ): List<DebugReportActionResult.EventStateChange> {
        if ((flags and FLAG_HAS_EVENT_STATE_CHANGES) == 0) return emptyList()
        val count = requireCountInBuffer(readVarInt32(buf), MAX_LIST_PER_RECORD, buf, "eventStateChanges")
        return List(count) {
            DebugReportActionResult.EventStateChange(
                eventId = readZigZagVarInt64(buf),
                newValue = readBool(buf, "eventStateChange newValue"),
            )
        }
    }

    private fun readSectionBuffer(ref: SectionRef): ByteBuffer {
        if (ref.length < 0 || ref.length > MAX_SECTION_BYTES) {
            throw CorruptIndexedReportException("Invalid section length: ${ref.length}")
        }
        val totalSectionBytes = ref.length.toLong() + 4L
        if (ref.offset < HEADER_SIZE || ref.offset > footer.footerStartOffset || totalSectionBytes > footer.footerStartOffset - ref.offset) {
            throw CorruptIndexedReportException("Section out of bounds: offset=${ref.offset} len=${ref.length}")
        }
        val bytes = ByteArray(ref.length + 4)
        raf.seek(ref.offset)
        raf.readFully(bytes)
        val actualCrc = computeCrc32(bytes, 0, ref.length)
        val storedCrc = ByteBuffer.wrap(bytes, ref.length, 4).int
        if (actualCrc != storedCrc) {
            throw CorruptIndexedReportException("Section CRC32 mismatch at offset ${ref.offset}")
        }
        return newReadBuffer(bytes, 0, ref.length)
    }

    private fun resolveString(dict: Array<String>, id: Int): String {
        if (id < 0 || id >= dict.size) {
            throw CorruptIndexedReportException("String dictionary ID out of bounds: $id (size=${dict.size})")
        }
        return dict[id]
    }

    private fun readBool(buf: ByteBuffer, label: String): Boolean = when (val v = readByte(buf)) {
        0 -> false
        1 -> true
        else -> throw CorruptIndexedReportException("Invalid boolean byte for $label: $v")
    }

    private fun ensureConsumed(buf: ByteBuffer, label: String) {
        if (buf.hasRemaining()) {
            throw CorruptIndexedReportException("Trailing ${buf.remaining()} bytes in $label")
        }
    }

    companion object {
        fun open(file: File, maxCachedChunks: Int = DEFAULT_MAX_CACHED_CHUNKS): IndexedDebugReportReader {
            require(maxCachedChunks >= 0) { "maxCachedChunks must be non-negative" }
            val raf = RandomAccessFile(file, "r")
            try {
                val fileLength = raf.length()
                if (fileLength < HEADER_SIZE + FOOTER_TOTAL_SIZE) {
                    throw CorruptIndexedReportException("File too small for MIDR v2 container: $fileLength bytes")
                }

                // Validate header magic and version
                val headerBytes = ByteArray(HEADER_SIZE)
                raf.seek(0)
                raf.readFully(headerBytes)
                for (i in HEADER_MAGIC.indices) {
                    if (headerBytes[i] != HEADER_MAGIC[i]) {
                        throw CorruptIndexedReportException("Invalid MIDR header magic")
                    }
                }
                val headerBuf = newReadBuffer(headerBytes)
                headerBuf.position(HEADER_MAGIC.size)
                val version = headerBuf.short.toInt() and 0xFFFF
                if (version != VERSION) {
                    throw CorruptIndexedReportException("Unsupported MIDR version: $version")
                }

                // Validate footer magic, size, self-offset, and CRC32
                val footerOffset = fileLength - FOOTER_TOTAL_SIZE
                val footerBytes = ByteArray(FOOTER_TOTAL_SIZE)
                raf.seek(footerOffset)
                raf.readFully(footerBytes)
                val trailerStart = FOOTER_TOTAL_SIZE - TRAILER_MAGIC.size
                for (i in TRAILER_MAGIC.indices) {
                    if (footerBytes[trailerStart + i] != TRAILER_MAGIC[i]) {
                        throw CorruptIndexedReportException("Invalid MIDR trailer magic")
                    }
                }
                val footerBuf = newReadBuffer(footerBytes)
                val footerStartOffset = footerBuf.long
                val countersInit = readRef(footerBuf, footerOffset)
                val conditionProfile = readRef(footerBuf, footerOffset)
                val stringDict = readRef(footerBuf, footerOffset)
                val eventSummary = readRef(footerBuf, footerOffset)
                val chunkIndex = readRef(footerBuf, footerOffset)
                val checkpointIndex = readRef(footerBuf, footerOffset)
                val overview = readRef(footerBuf, footerOffset)
                val totalOccurrences = requireCount(footerBuf.int, MAX_COUNT, "totalOccurrences")
                val totalChunks = requireCount(footerBuf.int, MAX_COUNT, "totalChunks")
                val totalCheckpoints = requireCount(footerBuf.int, MAX_COUNT, "totalCheckpoints")
                val storedCrc = footerBuf.int
                val storedFooterSize = footerBuf.int

                if (storedFooterSize != FOOTER_BODY_SIZE) {
                    throw CorruptIndexedReportException("Invalid footer size: $storedFooterSize")
                }
                if (footerStartOffset != footerOffset) {
                    throw CorruptIndexedReportException(
                        "Footer offset mismatch: stored=$footerStartOffset, actual=$footerOffset",
                    )
                }
                val actualCrc = computeCrc32(footerBytes, 0, FOOTER_BODY_SIZE)
                if (actualCrc != storedCrc) {
                    throw CorruptIndexedReportException("Footer CRC32 mismatch")
                }

                val sections = listOf(
                    countersInit, conditionProfile, stringDict, eventSummary,
                    chunkIndex, checkpointIndex, overview,
                ).sortedBy { it.offset }
                for (i in 0 until sections.size - 1) {
                    val end = sections[i].offset + sections[i].length.toLong() + 4L
                    if (end > sections[i + 1].offset) {
                        throw CorruptIndexedReportException("Overlapping metadata sections in footer")
                    }
                }

                val footer = IndexedReportFooter(
                    footerStartOffset = footerStartOffset,
                    countersInit = countersInit,
                    conditionProfile = conditionProfile,
                    stringDict = stringDict,
                    eventSummary = eventSummary,
                    chunkIndex = chunkIndex,
                    checkpointIndex = checkpointIndex,
                    overview = overview,
                    totalOccurrences = totalOccurrences,
                    totalChunks = totalChunks,
                    totalCheckpoints = totalCheckpoints,
                )
                return IndexedDebugReportReader(raf, fileLength, footer, maxCachedChunks)
            } catch (error: Throwable) {
                raf.close()
                throw error
            }
        }

        const val DEFAULT_MAX_CACHED_CHUNKS: Int = 4

        private fun readRef(buf: ByteBuffer, footerStartOffset: Long): SectionRef {
            val offset = buf.long
            val length = buf.int
            if (length < 0 || length > MAX_SECTION_BYTES) {
                throw CorruptIndexedReportException("Invalid section length: $length")
            }
            val totalBytes = length.toLong() + 4L
            if (offset < HEADER_SIZE || offset > footerStartOffset || totalBytes > footerStartOffset - offset) {
                throw CorruptIndexedReportException("Section out of bounds: offset=$offset len=$length")
            }
            return SectionRef(offset, length)
        }
    }
}
