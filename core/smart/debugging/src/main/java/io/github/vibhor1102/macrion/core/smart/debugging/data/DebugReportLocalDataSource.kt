/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log

import io.github.vibhor1102.macrion.core.base.extensions.safeDelete
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.CorruptIndexedReportException
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.DebugReportDiskFormat
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.DebugReportEventSummary
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.DebugReportOccurrenceFilter
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.DebugReportOccurrenceSummary
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.DebugReportStorageMode
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportMigrator
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportReader
import io.github.vibhor1102.macrion.core.smart.debugging.data.indexed.IndexedDebugReportWriter
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toDomain
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toProtobuf
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceCounterState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportCounterInitialValue
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionTimings
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import com.google.protobuf.MessageLite

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportOverview as ProtoDebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportMessage as ProtoDebugReportMessage


/** Handle access to debug report files. */
@Singleton
internal class DebugReportLocalDataSource internal constructor(
    cacheDir: File,
    private val storageMode: DebugReportStorageMode = DebugReportStorageMode.LEGACY_PROTO,
    private val maxCachedChunks: Int = IndexedDebugReportReader.DEFAULT_MAX_CACHED_CHUNKS,
) {

    @Inject constructor(
        @ApplicationContext context: Context,
    ) : this(context.cacheDir, DebugReportStorageMode.LEGACY_PROTO, IndexedDebugReportReader.DEFAULT_MAX_CACHED_CHUNKS)

    private val overviewFile: File = File(cacheDir, DEBUG_REPORT_OVERVIEW_FILE_NAME)
    private val overviewMarker = AtomicFile(overviewFile)
    private val messagesFile: File = File(cacheDir, DEBUG_REPORT_MESSAGES_FILE_NAME)
    private val indexedFile: File = File(cacheDir, DEBUG_REPORT_INDEXED_FILE_NAME)
    private val filesMutex: Mutex = Mutex()

    private var messagesOutputStream: OutputStream? = null
    private var indexedWriter: IndexedDebugReportWriter? = null
    private var cachedReader: IndexedDebugReportReader? = null
    private var cachedReaderRevision: Long = -1L
    private val _isReportAvailable = MutableStateFlow(hasCompletedReport())
    val isReportAvailable: StateFlow<Boolean> = _isReportAvailable

    private val _reportRevision = MutableStateFlow(0L)
    val reportRevision: StateFlow<Long> = _reportRevision

    private fun updateReportAvailability(available: Boolean) {
        if (!available) closeCachedReader()
        if (_isReportAvailable.value == available) return
        _isReportAvailable.value = available
        _reportRevision.value++
    }

    private fun closeCachedReader() {
        val reader = cachedReader
        cachedReader = null
        cachedReaderRevision = -1L
        try {
            reader?.close()
        } catch (error: IOException) {
            Log.w(LOG_TAG, "Cannot close cached indexed debug report reader", error)
        }
    }

    internal val isIndexedStorageEnabled: Boolean
        get() = storageMode == DebugReportStorageMode.INDEXED_V2

    private fun shouldUseIndexedForRead(): Boolean =
        storageMode == DebugReportStorageMode.INDEXED_V2 && indexedFile.isFile

    /** Detect which debug report storage format(s) currently exist on disk. */
    fun detectOnDiskFormat(): DebugReportDiskFormat {
        val hasLegacy = messagesFile.isFile
        val hasIndexed = indexedFile.isFile
        return when {
            hasLegacy && hasIndexed -> DebugReportDiskFormat.MIXED
            hasIndexed -> DebugReportDiskFormat.INDEXED_V2
            hasLegacy -> DebugReportDiskFormat.LEGACY_PROTO
            else -> DebugReportDiskFormat.NONE
        }
    }

    /**
     * Stream-migrate an existing legacy protobuf report into a validated MIDR v2 container.
     * Leaves the legacy file intact on failure or cancellation.
     */
    suspend fun migrateLegacyToIndexedV2(): Boolean = filesMutex.withLock {
        if (storageMode != DebugReportStorageMode.INDEXED_V2) return@withLock false
        if (!overviewFile.isFile || !messagesFile.isFile) return@withLock false
        val overview = readReportFile(overviewFile) { input ->
            ProtoDebugReportOverview.parseDelimitedFrom(input)?.toDomain()
        } ?: return@withLock false
        val context = currentCoroutineContext()
        closeCachedReader()
        try {
            val migrated = IndexedDebugReportMigrator.migrate(messagesFile, indexedFile, overview, context)
            if (migrated) {
                messagesFile.safeDelete()
                _reportRevision.value++
                updateReportAvailability(hasCompletedReport())
            }
            migrated
        } catch (error: IOException) {
            Log.e(LOG_TAG, "Failed to migrate legacy debug report to MIDR v2", error)
            false
        } catch (error: SecurityException) {
            Log.e(LOG_TAG, "Access denied while migrating debug report", error)
            false
        }
    }

    /** Start writing messages. The completed overview will be published only after they close. */
    suspend fun startReportWrite(): Boolean =
        filesMutex.withLock {
            Log.i(LOG_TAG, "Start debug report writing (mode=$storageMode)")
            updateReportAvailability(available = false)
            closeUnfinishedMessages()

            try {
                overviewMarker.delete()
                // If a stale marker could not be removed, keep its messages intact.
                if (overviewFile.exists()) throw IOException("Could not remove the previous report overview")
                when (storageMode) {
                    DebugReportStorageMode.LEGACY_PROTO -> {
                        indexedFile.safeDelete()
                        messagesOutputStream = messagesFile.outputStream().buffered()
                    }
                    DebugReportStorageMode.INDEXED_V2 -> {
                        messagesFile.safeDelete()
                        indexedWriter = IndexedDebugReportWriter(indexedFile)
                    }
                }
                true
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot start debug report", error)
                false
            } catch (error: SecurityException) {
                Log.e(LOG_TAG, "Cannot access debug report files", error)
                false
            }
        }

    suspend fun writeMessageToReport(message: ProtoDebugReportMessage): Boolean =
        if (storageMode == DebugReportStorageMode.INDEXED_V2) {
            filesMutex.withLock {
                val writer = indexedWriter ?: return@withLock false
                try {
                    when (message.messageTypeCase) {
                        ProtoDebugReportMessage.MessageTypeCase.COUNTERSINITMESSAGE ->
                            message.toCountersInitialValues()?.let(writer::writeInitialCounters)
                        ProtoDebugReportMessage.MessageTypeCase.CONDITIONPROFILEMESSAGE ->
                            writer.writeConditionProfile(message.conditionProfileMessage.toDomain())
                        ProtoDebugReportMessage.MessageTypeCase.IMAGEEVENTMESSAGE,
                        ProtoDebugReportMessage.MessageTypeCase.TRIGGEREVENTMESSAGE ->
                            message.toDomain()?.let(writer::writeOccurrence)
                        ProtoDebugReportMessage.MessageTypeCase.MESSAGETYPE_NOT_SET -> Unit
                    }
                    true
                } catch (error: IOException) {
                    Log.e(LOG_TAG, "Cannot write indexed debug report message", error)
                    closeUnfinishedMessages()
                    indexedFile.safeDelete()
                    false
                }
            }
        } else {
            appendMessage { message }
        }

    suspend fun writeEventOccurrenceToReport(occurrence: DebugReportEventOccurrence): Boolean =
        if (storageMode == DebugReportStorageMode.INDEXED_V2) {
            filesMutex.withLock {
                val writer = indexedWriter ?: return@withLock false
                try {
                    writer.writeOccurrence(occurrence)
                    true
                } catch (error: IOException) {
                    Log.e(LOG_TAG, "Cannot write indexed debug report occurrence", error)
                    closeUnfinishedMessages()
                    indexedFile.safeDelete()
                    false
                }
            }
        } else {
            appendMessage { occurrence.toProtobuf() }
        }

    private suspend fun appendMessage(message: () -> MessageLite): Boolean =
        filesMutex.withLock {
            val output = messagesOutputStream ?: return@withLock false
            try {
                // Readers can only open a completed report. Close flushes the remaining messages before publication.
                message().writeDelimitedTo(output)
                true
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot write debug report message", error)
                closeUnfinishedMessages()
                messagesFile.safeDelete()
                false
            }
        }

    /** Close the messages before publishing the overview that makes the report visible. */
    suspend fun stopReportWrite(overview: DebugReportOverview) {
        filesMutex.withLock {
            val legacyOutput = messagesOutputStream
            val v2Writer = indexedWriter
            messagesOutputStream = null
            indexedWriter = null

            if (legacyOutput == null && v2Writer == null) return

            try {
                legacyOutput?.close()
                v2Writer?.finish(overview)
                writeOverview(overview)
                updateReportAvailability(hasCompletedReport())
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot finish debug report", error)
                if (v2Writer != null) indexedFile.safeDelete()
            } catch (error: SecurityException) {
                Log.e(LOG_TAG, "Cannot publish debug report overview", error)
                if (v2Writer != null) indexedFile.safeDelete()
            } catch (error: RuntimeException) {
                Log.e(LOG_TAG, "Cannot finish debug report", error)
                if (v2Writer != null) indexedFile.safeDelete()
            } finally {
                try {
                    legacyOutput?.close()
                } catch (_: IOException) {
                }
                try {
                    v2Writer?.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun writeOverview(overview: DebugReportOverview) {
        val output = overviewMarker.startWrite()
        try {
            overview.toProtobuf().writeDelimitedTo(output)
            overviewMarker.finishWrite(output)
        } catch (error: Exception) {
            overviewMarker.failWrite(output)
            throw error
        }
    }

    private fun hasCompletedReport(): Boolean =
        overviewFile.isFile && overviewFile.length() > 0 && when (storageMode) {
            DebugReportStorageMode.LEGACY_PROTO -> messagesFile.isFile
            DebugReportStorageMode.INDEXED_V2 -> indexedFile.isFile || messagesFile.isFile
        }

    suspend fun readOverview(): DebugReportOverview? =
        filesMutex.withLock { readCompletedOverview() }

    suspend fun readActivity(): DebugReportActivity? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { overview, reader ->
                reader.readActivity(revision = reportRevision.value, overview = overview, context = context)
            },
            legacy = { overview, input ->
                val occurrences = mutableListOf<DebugReportEventOccurrence>()
                var counters: List<DebugReportCounterInitialValue>? = null
                while (true) {
                    val message = ProtoDebugReportMessage.parseDelimitedFrom(input) ?: break
                    if (counters == null) counters = message.toCountersInitialValues()
                    message.toDomain()?.let(occurrences::add)
                    yield()
                }
                DebugReportActivity(overview, occurrences, counters.orEmpty(), revision = reportRevision.value)
            },
        )
    }

    suspend fun readConditionTimings(): DebugReportConditionTimings? =
        readWithActiveFormat(
            indexed = { overview, reader ->
                reader.readConditionTimings(overview = overview)
            },
            legacy = { overview, input ->
                while (true) {
                    val message = ProtoDebugReportMessage.parseDelimitedFrom(input) ?: break
                    if (message.hasConditionProfileMessage()) {
                        return@readWithActiveFormat DebugReportConditionTimings(overview, message.conditionProfileMessage.toDomain())
                    }
                    yield()
                }
                DebugReportConditionTimings(overview, emptyList())
            },
        )

    suspend fun readEventSummaries(): List<DebugReportEventSummary>? =
        readWithActiveFormat(
            indexed = { _, reader -> reader.readEventSummaries() },
            legacy = { overview, input ->
                val occurrences = readLegacyOccurrences(input)
                val summaries = LinkedHashMap<Pair<Long, Boolean>, DebugReportEventSummary>()
                for (occ in occurrences) {
                    val isScreen = occ is DebugReportEventOccurrence.ScreenEvent
                    val key = occ.eventId to isScreen
                    val prev = summaries[key]
                    val interrupted = if (occ.completedActionCountBeforeInterruption != null) 1L else 0L
                    val failed = if (occ.failedActionIndices.isNotEmpty()) 1L else 0L
                    summaries[key] = if (prev == null) {
                        DebugReportEventSummary(
                            eventId = occ.eventId,
                            isScreenEvent = isScreen,
                            occurrenceCount = 1L,
                            firstTimestampMs = occ.relativeTimestampMs,
                            lastTimestampMs = occ.relativeTimestampMs,
                            interruptedCount = interrupted,
                            failedActionOccurrenceCount = failed,
                        )
                    } else {
                        prev.copy(
                            occurrenceCount = prev.occurrenceCount + 1L,
                            firstTimestampMs = minOf(prev.firstTimestampMs, occ.relativeTimestampMs),
                            lastTimestampMs = maxOf(prev.lastTimestampMs, occ.relativeTimestampMs),
                            interruptedCount = prev.interruptedCount + interrupted,
                            failedActionOccurrenceCount = prev.failedActionOccurrenceCount + failed,
                        )
                    }
                }
                summaries.values.toList()
            },
        )

    suspend fun readOccurrenceWindow(offset: Int, limit: Int): List<DebugReportEventOccurrence>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { _, reader -> reader.readOccurrenceWindow(offset, limit, context) },
            legacy = { _, input ->
                val occurrences = readLegacyOccurrences(input)
                if (offset < 0 || limit <= 0 || offset >= occurrences.size) return@readWithActiveFormat emptyList()
                val end = (offset.toLong() + limit.toLong()).coerceAtMost(occurrences.size.toLong()).toInt()
                occurrences.subList(offset, end)
            },
        )
    }

    suspend fun readOccurrenceSummaryWindow(offset: Int, limit: Int): List<DebugReportOccurrenceSummary>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { _, reader -> reader.readOccurrenceSummaryWindow(offset, limit, context) },
            legacy = { _, input ->
                val occurrences = readLegacyOccurrences(input)
                if (offset < 0 || limit <= 0 || offset >= occurrences.size) return@readWithActiveFormat emptyList()
                val end = (offset.toLong() + limit.toLong()).coerceAtMost(occurrences.size.toLong()).toInt()
                (offset until end).map { index ->
                    val occ = occurrences[index]
                    DebugReportOccurrenceSummary(
                        occurrenceIndex = index,
                        eventId = occ.eventId,
                        isScreenEvent = occ is DebugReportEventOccurrence.ScreenEvent,
                        relativeTimestampMs = occ.relativeTimestampMs,
                        frameNumber = (occ as? DebugReportEventOccurrence.ScreenEvent)?.frameNumber ?: 0L,
                        detectedAtNs = occ.detectedAtNs,
                        actionsCompletedAtNs = occ.actionsCompletedAtNs,
                        completedActionCountBeforeInterruption = occ.completedActionCountBeforeInterruption,
                        failedActionCount = occ.failedActionIndices.size,
                        conditionCount = occ.conditionsResults.size,
                        counterChangeCount = occ.counterChanges.size,
                        eventStateChangeCount = occ.eventStateChanges.size,
                    )
                }
            },
        )
    }

    suspend fun readFilteredOccurrences(
        filter: DebugReportOccurrenceFilter,
        limit: Int = Int.MAX_VALUE,
    ): List<DebugReportEventOccurrence>? =
        readFilteredWindow(filter, offset = 0, limit = limit)

    suspend fun readFilteredWindow(
        filter: DebugReportOccurrenceFilter,
        offset: Int,
        limit: Int,
    ): List<DebugReportEventOccurrence>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { _, reader -> reader.readFilteredWindow(filter, offset, limit, context) },
            legacy = { _, input ->
                val occurrences = readLegacyOccurrences(input)
                if (offset < 0 || limit <= 0) return@readWithActiveFormat emptyList()
                val out = ArrayList<DebugReportEventOccurrence>()
                var skipped = 0
                for (occ in occurrences) {
                    if (!filter.matches(occ)) continue
                    if (skipped < offset) {
                        skipped++
                    } else {
                        out.add(occ)
                        if (out.size >= limit) break
                    }
                }
                out
            },
        )
    }

    suspend fun queryCounterStateAt(occurrenceIndex: Int): List<DebugEventOccurrenceCounterState>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { overview, reader ->
                reader.queryCounterStateAt(occurrenceIndex, overview = overview, context = context)
            },
            legacy = { overview, input ->
                val (counters, occurrences) = readLegacyCountersAndOccurrences(input)
                if (occurrenceIndex < 0 || occurrenceIndex >= occurrences.size) return@readWithActiveFormat emptyList()
                val initialValues = counters.associate { it.counterName to it.initialValue }
                val currentValues = overview.counterNames.associateWithTo(mutableMapOf()) { name ->
                    initialValues[name] ?: 0.0
                }
                val previousValues = mutableMapOf<String, Double>()
                for (index in 0..occurrenceIndex) {
                    for (change in occurrences[index].counterChanges) {
                        if (index == occurrenceIndex) {
                            previousValues.putIfAbsent(change.counterName, change.previousValue)
                        }
                        currentValues[change.counterName] = change.newValue
                    }
                }
                currentValues.keys.sorted().map { name ->
                    DebugEventOccurrenceCounterState(
                        counterName = name,
                        currentValue = currentValues.getValue(name),
                        previousValue = previousValues[name],
                    )
                }
            },
        )
    }

    suspend fun queryEventStateAt(
        occurrenceIndex: Int,
        initialEvents: List<DebugInitialEvent>,
    ): List<DebugEventOccurrenceEventState>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { _, reader ->
                reader.queryEventStateAt(occurrenceIndex, initialEvents, context)
            },
            legacy = { _, input ->
                val occurrences = readLegacyOccurrences(input)
                if (occurrenceIndex < 0 || occurrenceIndex >= occurrences.size) return@readWithActiveFormat emptyList()
                val currentValues = initialEvents.associateTo(mutableMapOf()) { it.id to it.enabledOnStart }
                val previousValues = mutableMapOf<Long, Boolean>()
                for (index in 0..occurrenceIndex) {
                    for (change in occurrences[index].eventStateChanges) {
                        val previousValue = currentValues[change.eventId] ?: continue
                        if (index == occurrenceIndex) previousValues.putIfAbsent(change.eventId, previousValue)
                        currentValues[change.eventId] = change.newValue
                    }
                }
                val (screenEvents, triggerEvents) = initialEvents.partition { it.screenPriority != null }
                (screenEvents.sortedBy { it.screenPriority } + triggerEvents).map { event ->
                    val current = currentValues.getValue(event.id)
                    val previous = previousValues[event.id]
                    val priority = event.screenPriority
                    if (priority != null) {
                        DebugEventOccurrenceEventState.Screen(event.id, event.name, current, previous, priority)
                    } else {
                        DebugEventOccurrenceEventState.Trigger(event.id, event.name, current, previous)
                    }
                }
            },
        )
    }

    private suspend fun readLegacyOccurrences(input: InputStream): List<DebugReportEventOccurrence> =
        readLegacyCountersAndOccurrences(input).second

    private suspend fun readLegacyCountersAndOccurrences(
        input: InputStream,
    ): Pair<List<DebugReportCounterInitialValue>, List<DebugReportEventOccurrence>> {
        val occurrences = mutableListOf<DebugReportEventOccurrence>()
        var counters: List<DebugReportCounterInitialValue>? = null
        while (true) {
            val message = ProtoDebugReportMessage.parseDelimitedFrom(input) ?: break
            if (counters == null) counters = message.toCountersInitialValues()
            message.toDomain()?.let(occurrences::add)
            yield()
        }
        return counters.orEmpty() to occurrences
    }

    /** Atomically selects indexed vs legacy reader while holding [filesMutex] to avoid TOCTOU races. */
    private suspend fun <T> readWithActiveFormat(
        indexed: suspend (DebugReportOverview, IndexedDebugReportReader) -> T,
        legacy: suspend (DebugReportOverview, InputStream) -> T,
    ): T? = filesMutex.withLock {
        val overview = readCompletedOverview() ?: return@withLock null
        if (shouldUseIndexedForRead()) {
            try {
                val revision = _reportRevision.value
                val reader = if (maxCachedChunks > 0) {
                    if (cachedReader == null || cachedReaderRevision != revision) {
                        closeCachedReader()
                        IndexedDebugReportReader.open(indexedFile, maxCachedChunks = maxCachedChunks).also {
                            cachedReader = it
                            cachedReaderRevision = revision
                        }
                    } else {
                        checkNotNull(cachedReader)
                    }
                } else {
                    IndexedDebugReportReader.open(indexedFile, maxCachedChunks = 0)
                }
                if (maxCachedChunks > 0) {
                    indexed(overview, reader)
                } else {
                    reader.use { indexed(overview, it) }
                }
            } catch (error: CorruptIndexedReportException) {
                Log.e(LOG_TAG, "Corrupt indexed debug report ${indexedFile.name}", error)
                closeCachedReader()
                updateReportAvailability(available = false)
                null
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot read ${indexedFile.name}", error)
                closeCachedReader()
                updateReportAvailability(available = false)
                null
            } catch (error: SecurityException) {
                Log.e(LOG_TAG, "Cannot access ${indexedFile.name}", error)
                closeCachedReader()
                updateReportAvailability(available = false)
                null
            }
        } else {
            readReportFile(messagesFile) { legacy(overview, it) }
        }
    }

    private fun readCompletedOverview(): DebugReportOverview? {
        if (!_isReportAvailable.value) return null
        if (!hasCompletedReport()) {
            updateReportAvailability(available = false)
            return null
        }

        val overview = readReportFile(overviewFile) { input ->
            ProtoDebugReportOverview.parseDelimitedFrom(input)?.toDomain()
        }
        if (overview == null) updateReportAvailability(available = false)
        return overview
    }

    /** Discard both the files and any recording still writing to them. */
    suspend fun deleteReport() {
        filesMutex.withLock {
            closeCachedReader()
            updateReportAvailability(available = false)
            closeUnfinishedMessages()
            overviewFile.safeDelete()
            messagesFile.safeDelete()
            indexedFile.safeDelete()
        }
    }

    suspend fun queryCounterStateForSelection(
        selection: io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection,
    ): List<DebugEventOccurrenceCounterState>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { overview, reader ->
                if (overview.scenarioId != selection.scenarioId || _reportRevision.value != selection.reportRevision) {
                    return@readWithActiveFormat emptyList()
                }
                if (reader.readOccurrenceWindow(selection.index, 1, context).firstOrNull() != selection.occurrence) {
                    return@readWithActiveFormat emptyList()
                }
                reader.queryCounterStateAt(selection.index, overview = overview, context = context)
            },
            legacy = { _, _ -> null },
        )
    }

    /**
     * Atomically verifies revision, scenarioId, initialEvents presence, and exact occurrence match
     * before returning event state. Returns null when initialEvents is absent (requiring caller fallback).
     */
    suspend fun queryEventStateForSelection(
        selection: io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection,
    ): List<DebugEventOccurrenceEventState>? {
        val context = currentCoroutineContext()
        return readWithActiveFormat(
            indexed = { overview, reader ->
                if (overview.scenarioId != selection.scenarioId || _reportRevision.value != selection.reportRevision) {
                    return@readWithActiveFormat emptyList()
                }
                val initialEvents = overview.initialEvents ?: return@readWithActiveFormat null
                if (reader.readOccurrenceWindow(selection.index, 1, context).firstOrNull() != selection.occurrence) {
                    return@readWithActiveFormat emptyList()
                }
                reader.queryEventStateAt(selection.index, initialEvents, context)
            },
            legacy = { _, _ -> null },
        )
    }

    internal suspend fun closeSession() {
        filesMutex.withLock {
            closeCachedReader()
        }
    }

    private fun closeUnfinishedMessages() {
        val output = messagesOutputStream
        messagesOutputStream = null
        try {
            output?.close()
        } catch (error: IOException) {
            Log.w(LOG_TAG, "Cannot close unfinished debug report", error)
        }
        val writer = indexedWriter
        indexedWriter = null
        try {
            writer?.close()
        } catch (error: IOException) {
            Log.w(LOG_TAG, "Cannot close unfinished indexed debug report", error)
        }
    }

    private inline fun <T> readReportFile(file: File, read: (InputStream) -> T): T? = try {
        file.inputStream().buffered().use(read)
    } catch (error: IOException) {
        Log.e(LOG_TAG, "Cannot read ${file.name}", error)
        updateReportAvailability(available = false)
        null
    } catch (error: SecurityException) {
        Log.e(LOG_TAG, "Cannot access ${file.name}", error)
        updateReportAvailability(available = false)
        null
    }
}

private const val DEBUG_REPORT_MESSAGES_FILE_NAME = "DebugReportMessages.pb"
private const val DEBUG_REPORT_INDEXED_FILE_NAME = "DebugReportMessages.midr"
private const val DEBUG_REPORT_OVERVIEW_FILE_NAME = "DebugReportOverview.pb"
private const val LOG_TAG = "DebugReportFileAccess"
