/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log

import io.github.vibhor1102.macrion.core.base.extensions.safeDelete
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toDomain
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toProtobuf
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportCounterInitialValue
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionTimings
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import com.google.protobuf.MessageLite

import dagger.hilt.android.qualifiers.ApplicationContext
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
internal class DebugReportLocalDataSource @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val overviewFile: File = File(context.cacheDir, DEBUG_REPORT_OVERVIEW_FILE_NAME)
    private val overviewMarker = AtomicFile(overviewFile)
    private val messagesFile: File = File(context.cacheDir, DEBUG_REPORT_MESSAGES_FILE_NAME)
    private val filesMutex: Mutex = Mutex()

    private var messagesOutputStream: OutputStream? = null
    private val _isReportAvailable = MutableStateFlow(hasCompletedReport())
    val isReportAvailable: StateFlow<Boolean> = _isReportAvailable

    private val _reportRevision = MutableStateFlow(0L)
    val reportRevision: StateFlow<Long> = _reportRevision

    private fun updateReportAvailability(available: Boolean) {
        if (_isReportAvailable.value == available) return
        _isReportAvailable.value = available
        _reportRevision.value++
    }

    /** Start writing messages. The completed overview will be published only after they close. */
    suspend fun startReportWrite(): Boolean =
        filesMutex.withLock {
            Log.i(LOG_TAG, "Start debug report writing")
            updateReportAvailability(available = false)
            closeUnfinishedMessages()

            try {
                overviewMarker.delete()
                // If a stale marker could not be removed, keep its messages intact.
                if (overviewFile.exists()) throw IOException("Could not remove the previous report overview")
                messagesOutputStream = messagesFile.outputStream().buffered()
                true
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot start debug report", error)
                false
            } catch (error: SecurityException) {
                Log.e(LOG_TAG, "Cannot access debug report files", error)
                false
            }
        }

    suspend fun writeMessageToReport(message: ProtoDebugReportMessage) =
        appendMessage { message }

    suspend fun writeEventOccurrenceToReport(occurrence: DebugReportEventOccurrence) =
        appendMessage { occurrence.toProtobuf() }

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
            val output = messagesOutputStream ?: return
            messagesOutputStream = null

            try {
                output.close()
                writeOverview(overview)
                updateReportAvailability(hasCompletedReport())
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot finish debug report", error)
            } catch (error: SecurityException) {
                Log.e(LOG_TAG, "Cannot publish debug report overview", error)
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
        overviewFile.isFile && overviewFile.length() > 0 && messagesFile.isFile

    suspend fun readOverview(): DebugReportOverview? =
        filesMutex.withLock { readCompletedOverview() }

    suspend fun readActivity(): DebugReportActivity? = readCompletedReport { overview, input ->
        val occurrences = mutableListOf<DebugReportEventOccurrence>()
        var counters: List<DebugReportCounterInitialValue>? = null
        while (true) {
            val message = ProtoDebugReportMessage.parseDelimitedFrom(input) ?: break
            if (counters == null) counters = message.toCountersInitialValues()
            message.toDomain()?.let(occurrences::add)
            yield()
        }
        DebugReportActivity(overview, occurrences, counters.orEmpty(), revision = reportRevision.value)
    }

    suspend fun readConditionTimings(): DebugReportConditionTimings? = readCompletedReport { overview, input ->
        while (true) {
            val message = ProtoDebugReportMessage.parseDelimitedFrom(input) ?: break
            if (message.hasConditionProfileMessage()) {
                return@readCompletedReport DebugReportConditionTimings(overview, message.conditionProfileMessage.toDomain())
            }
            yield()
        }
        DebugReportConditionTimings(overview, emptyList())
    }

    private suspend fun <T> readCompletedReport(
        read: suspend (DebugReportOverview, InputStream) -> T,
    ): T? = filesMutex.withLock {
        val overview = readCompletedOverview() ?: return@withLock null
        readReportFile(messagesFile) { read(overview, it) }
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
            updateReportAvailability(available = false)
            closeUnfinishedMessages()
            overviewFile.safeDelete()
            messagesFile.safeDelete()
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
private const val DEBUG_REPORT_OVERVIEW_FILE_NAME = "DebugReportOverview.pb"
private const val LOG_TAG = "DebugReportFileAccess"
