/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import io.github.vibhor1102.macrion.core.base.extensions.safeDelete
import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportMessage as ProtoDebugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toDomain
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Streams a legacy delimited-protobuf report directly into a validated MIDR v2 container
 * without materializing all occurrences in memory.
 *
 * The source file is never modified or deleted until the staged target file passes
 * footer/overview validation and atomic rename completes.
 */
internal object IndexedDebugReportMigrator {

    fun migrate(
        legacyFile: File,
        targetFile: File,
        overview: DebugReportOverview,
        context: CoroutineContext = EmptyCoroutineContext,
    ): Boolean {
        if (!legacyFile.isFile) return false
        val stagedFile = File(targetFile.parentFile, "${targetFile.name}.migrate.tmp")
        stagedFile.safeDelete()
        var writerCompleted = false
        try {
            IndexedDebugReportWriter(stagedFile).use { writer ->
                legacyFile.inputStream().buffered(IndexedDebugReportFormat.IO_BUFFER_SIZE).use { input ->
                    var count = 0
                    while (true) {
                        if (count % 64 == 0) context.ensureActive()
                        val message = ProtoDebugReportMessage.parseDelimitedFrom(input) ?: break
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
                        count++
                    }
                }
                context.ensureActive()
                writer.finish(overview)
                writerCompleted = true
            }

            if (!writerCompleted) return false
            // Verify staged container header/footer/sections before publishing.
            IndexedDebugReportReader.open(stagedFile, maxCachedChunks = 0).use { reader ->
                val migratedOverview = reader.readOverview()
                if (migratedOverview.scenarioId != overview.scenarioId) {
                    throw CorruptIndexedReportException("Migrated overview scenarioId mismatch")
                }
            }
            context.ensureActive()
            // On POSIX/Android, renameTo replaces an existing destination atomically without pre-deleting it.
            if (!stagedFile.renameTo(targetFile)) {
                if (targetFile.exists() && !targetFile.delete()) {
                    throw IOException("Could not replace existing indexed report ${targetFile.name}")
                }
                if (!stagedFile.renameTo(targetFile)) {
                    throw IOException("Could not publish migrated report ${targetFile.name}")
                }
            }
            return true
        } catch (error: IOException) {
            stagedFile.safeDelete()
            throw error
        } catch (error: Throwable) {
            stagedFile.safeDelete()
            throw error
        }
    }
}
