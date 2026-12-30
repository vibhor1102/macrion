/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import android.os.Build
import io.github.vibhor1102.macrion.core.base.extensions.safeDelete
import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportMessage as ProtoDebugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitialValues
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toDomain
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Streams a legacy delimited-protobuf report directly into a validated MIDR v2 container
 * without materializing all occurrences in memory.
 *
 * The source file and any pre-existing target file are never deleted before an atomic
 * replacement succeeds. On any error or cancellation, the staged file is removed and both
 * original files remain untouched.
 */
internal object IndexedDebugReportMigrator {

    fun migrate(
        legacyFile: File,
        targetFile: File,
        overview: DebugReportOverview,
        context: CoroutineContext = EmptyCoroutineContext,
        atomicReplace: (staged: File, target: File) -> Boolean = ::defaultAtomicReplace,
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
                writer.finish(overview) // flushes, fsyncs, and closes stagedFile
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
            // Never delete targetFile before replacement succeeds.
            if (!atomicReplace(stagedFile, targetFile)) {
                throw IOException("Atomic replacement failed for ${targetFile.name}; existing files preserved")
            }
            return true
        } catch (error: Throwable) {
            stagedFile.safeDelete()
            throw error
        }
    }

    private fun defaultAtomicReplace(staged: File, target: File): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Files.move(
                    staged.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                staged.renameTo(target)
            }
        } else {
            staged.renameTo(target)
        }
}
