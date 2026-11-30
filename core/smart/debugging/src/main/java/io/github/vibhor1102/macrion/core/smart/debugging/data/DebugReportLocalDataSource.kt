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
import io.github.vibhor1102.macrion.core.base.extensions.safeInputStream
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toDomain
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toProtobuf
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportCounterInitialValue
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.ConditionProfile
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

    /** Start writing messages. The completed overview will be published only after they close. */
    suspend fun startReportWrite() {
        filesMutex.withLock {
            Log.i(LOG_TAG, "Start debug report writing")
            _isReportAvailable.value = false
            closeUnfinishedMessages()

            try {
                overviewMarker.delete()
                // If a stale marker could not be removed, keep its messages intact.
                if (overviewFile.exists()) throw IOException("Could not remove the previous report overview")
                messagesOutputStream = messagesFile.outputStream().buffered()
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot start debug report", error)
            } catch (error: SecurityException) {
                Log.e(LOG_TAG, "Cannot access debug report files", error)
            }
        }
    }

    suspend fun writeMessageToReport(message: ProtoDebugReportMessage) =
        appendMessage { message }

    suspend fun writeEventOccurrenceToReport(occurrence: DebugReportEventOccurrence) =
        appendMessage { occurrence.toProtobuf() }

    private suspend fun appendMessage(message: () -> MessageLite) {
        filesMutex.withLock {
            val output = messagesOutputStream ?: return
            try {
                message().writeDelimitedTo(output)
                output.flush()
            } catch (error: IOException) {
                Log.e(LOG_TAG, "Cannot write debug report message", error)
                closeUnfinishedMessages()
                messagesFile.safeDelete()
            }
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
                _isReportAvailable.value = hasCompletedReport()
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

    /**
     * Get the last detection session debug report overview.
     *
     * @return the debug report overview, if available. Writing needs to be stopped or this value will always be null.
     */
    suspend fun readOverview(): DebugReportOverview? =
        filesMutex.withLock {
            if (!_isReportAvailable.value) return@withLock null

            val overview = overviewFile.safeInputStream()?.use { inputStream ->
                inputStream.safeParseDebugReportOverview()?.toDomain()
            }
            if (overview == null) _isReportAvailable.value = false
            overview
        }

    /**
     * Get the counters initial values from the last detection session report.
     *
     * @return the counters initial values, if available. Writing needs to be stopped or this will always be null.
     */
    suspend fun readCountersInitialValues(): List<DebugReportCounterInitialValue>? =
        filesMutex.withLock {
            if (!_isReportAvailable.value) return null

            messagesFile.safeInputStream()?.use { inputStream ->
                var protoMessage: ProtoDebugReportMessage?
                while (true) {
                    protoMessage = inputStream.safeParseDebugReportMessage() ?: break
                    val countersInit = protoMessage.toCountersInitialValues()
                    if (countersInit != null) return countersInit
                }
            }

            return null
        }

    /**
     * Get the last detection session debug report event occurrences.
     *
     * @return the debug report event occurrences, if available. Writing needs to be stopped or this list will always
     * be empty.
     */
    suspend fun readMessages(): List<DebugReportEventOccurrence> =
        buildList {
            filesMutex.withLock {
                if (!_isReportAvailable.value) return@buildList

                messagesFile.safeInputStream()?.use { inputStream ->
                    var protoMessage: ProtoDebugReportMessage?
                    while (true) {
                        protoMessage = inputStream.safeParseDebugReportMessage() ?: break
                        protoMessage.toDomain()?.let { add(it) }
                        yield() // Allow loop stop upon coroutine cancellation
                    }
                }
            }
        }

    /** Read aggregate condition timings from the last completed report. */
    suspend fun readConditionProfile(): List<ConditionProfile> =
        filesMutex.withLock {
            if (!_isReportAvailable.value) return@withLock emptyList()

            messagesFile.safeInputStream()?.use { inputStream ->
                while (true) {
                    val protoMessage = inputStream.safeParseDebugReportMessage() ?: break
                    if (protoMessage.hasConditionProfileMessage()) {
                        return@withLock protoMessage.conditionProfileMessage.toDomain()
                    }
                }
            }
            emptyList()
        }

    /** Discard both the files and any recording still writing to them. */
    suspend fun deleteReport() {
        filesMutex.withLock {
            _isReportAvailable.value = false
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

    private fun InputStream.safeParseDebugReportOverview(): ProtoDebugReportOverview? {
        try {
            return ProtoDebugReportOverview.parseDelimitedFrom(this)
        } catch (ioEx: IOException) {
            Log.e(LOG_TAG, "Cannot read DebugReportOverview from file, IOException", ioEx)
            return null
        }
    }

    private fun InputStream.safeParseDebugReportMessage(): ProtoDebugReportMessage? {
        try {
            return ProtoDebugReportMessage.parseDelimitedFrom(this)
        } catch (ioEx: IOException) {
            Log.e(LOG_TAG, "Cannot read DebugReportMessage from file, IOException", ioEx)
            return null
        }
    }
}

private const val DEBUG_REPORT_MESSAGES_FILE_NAME = "DebugReportMessages.pb"
private const val DEBUG_REPORT_OVERVIEW_FILE_NAME = "DebugReportOverview.pb"
private const val LOG_TAG = "DebugReportFileAccess"
