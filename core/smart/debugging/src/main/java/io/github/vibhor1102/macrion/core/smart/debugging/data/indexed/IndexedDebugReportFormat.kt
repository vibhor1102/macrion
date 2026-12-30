/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.data.indexed

import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32

/** Storage backend for debug reports. Legacy delimited protobuf remains the default. */
enum class DebugReportStorageMode {
    LEGACY_PROTO,
    INDEXED_V2,
}

/** Detected report format currently present on disk in the cache directory. */
enum class DebugReportDiskFormat {
    NONE,
    LEGACY_PROTO,
    INDEXED_V2,
    MIXED,
}

/** Lightweight timeline row summary decoded without allocating condition/action sublists. */
data class DebugReportOccurrenceSummary(
    val occurrenceIndex: Int,
    val eventId: Long,
    val isScreenEvent: Boolean,
    val relativeTimestampMs: Long,
    val frameNumber: Long,
    val detectedAtNs: Long?,
    val actionsCompletedAtNs: Long?,
    val completedActionCountBeforeInterruption: Int?,
    val failedActionCount: Int,
    val conditionCount: Int,
    val counterChangeCount: Int,
    val eventStateChangeCount: Int,
)

/** Pre-aggregated per-event counters stored in the v2 footer for O(1) summary queries. */
data class DebugReportEventSummary(
    val eventId: Long,
    val isScreenEvent: Boolean,
    val occurrenceCount: Long,
    val firstTimestampMs: Long,
    val lastTimestampMs: Long,
    val interruptedCount: Long,
    val failedActionOccurrenceCount: Long,
)

/** Filter criteria for chunk-skipping occurrence queries. */
data class DebugReportOccurrenceFilter(
    val minTimestampMs: Long? = null,
    val maxTimestampMs: Long? = null,
    val includedEventIds: Set<Long>? = null,
    val excludedEventIds: Set<Long> = emptySet(),
    val includeScreenEvents: Boolean = true,
    val includeTriggerEvents: Boolean = true,
) {
    fun matches(occurrence: DebugReportEventOccurrence): Boolean {
        val isScreen = occurrence is DebugReportEventOccurrence.ScreenEvent
        if (isScreen && !includeScreenEvents) return false
        if (!isScreen && !includeTriggerEvents) return false
        val ts = occurrence.relativeTimestampMs
        if (minTimestampMs != null && ts < minTimestampMs) return false
        if (maxTimestampMs != null && ts > maxTimestampMs) return false
        if (includedEventIds != null && occurrence.eventId !in includedEventIds) return false
        if (occurrence.eventId in excludedEventIds) return false
        return true
    }
}

/** Thrown when an indexed debug report fails structural, bounds, version, or checksum validation. */
internal class CorruptIndexedReportException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal object IndexedDebugReportFormat {
    val HEADER_MAGIC = byteArrayOf(
        'M'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 'R'.code.toByte(),
        'D'.code.toByte(), 'R'.code.toByte(), '2'.code.toByte(), 0.toByte(),
    )
    val TRAILER_MAGIC = byteArrayOf(
        'M'.code.toByte(), 'I'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
        'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), '2'.code.toByte(),
    )

    const val VERSION: Int = 2
    const val HEADER_SIZE: Int = 16
    const val DEFAULT_CHUNK_SIZE: Int = 64
    const val DEFAULT_CHECKPOINT_INTERVAL: Int = 64
    const val MAX_CHUNK_EVENT_IDS: Int = 16
    const val IO_BUFFER_SIZE: Int = 64 * 1024

    // Footer layout:
    //   8  footerStartOffset (long)
    //  12  countersInit      (long offset, int length)
    //  12  conditionProfile  (long offset, int length)
    //  12  stringDict        (long offset, int length)
    //  12  eventSummary      (long offset, int length)
    //  12  chunkIndex        (long offset, int length)
    //  12  checkpointIndex   (long offset, int length)
    //  12  overview          (long offset, int length)
    //   4  totalOccurrences  (int)
    //   4  totalChunks       (int)
    //   4  totalCheckpoints  (int)
    //   4  footerCRC32       (int)
    //   4  footerSize        (int)
    //   8  trailerMagic
    // Total = 8 + 7*12 + 12 + 4 + 4 + 8 = 120 bytes
    const val FOOTER_BODY_SIZE: Int = 8 + (7 * 12) + 12
    const val FOOTER_TOTAL_SIZE: Int = FOOTER_BODY_SIZE + 4 + 4 + 8

    // Record flag bits
    const val FLAG_SCREEN_EVENT: Int = 1 shl 0
    const val FLAG_HAS_DETECTED_AT_NS: Int = 1 shl 1
    const val FLAG_HAS_ACTIONS_COMPLETED_AT_NS: Int = 1 shl 2
    const val FLAG_HAS_INTERRUPTED_COUNT: Int = 1 shl 3
    const val FLAG_HAS_FAILED_ACTIONS: Int = 1 shl 4
    const val FLAG_HAS_CONDITIONS: Int = 1 shl 5
    const val FLAG_HAS_COUNTER_CHANGES: Int = 1 shl 6
    const val FLAG_HAS_EVENT_STATE_CHANGES: Int = 1 shl 7

    // Chunk summary flag bits
    const val CHUNK_FLAG_HAS_SCREEN: Int = 1 shl 0
    const val CHUNK_FLAG_HAS_TRIGGER: Int = 1 shl 1
    const val CHUNK_FLAG_EVENT_IDS_OVERFLOW: Int = 1 shl 2

    // Defensive limits against adversarial or corrupted files
    const val MAX_SECTION_BYTES: Int = 64 * 1024 * 1024
    const val MAX_CHUNK_BYTES: Int = 16 * 1024 * 1024
    const val MAX_COUNT: Int = 1_000_000
    const val MAX_LIST_PER_RECORD: Int = 100_000
    const val MAX_STRING_BYTES: Int = 1024 * 1024

    fun computeCrc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        val crc = CRC32()
        crc.update(bytes, offset, length)
        return crc.value.toInt()
    }

    fun encodeZigZag64(value: Long): Long = (value shl 1) xor (value shr 63)

    fun decodeZigZag64(value: Long): Long = (value ushr 1) xor -(value and 1L)

    fun writeVarInt32(out: ByteArrayOutputStream, value: Int) {
        require(value >= 0) { "writeVarInt32 requires a non-negative value: $value" }
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }

    fun writeVarInt64(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    fun writeZigZagVarInt64(out: ByteArrayOutputStream, value: Long) {
        writeVarInt64(out, encodeZigZag64(value))
    }

    fun writeInt32BE(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    fun writeInt64BE(out: ByteArrayOutputStream, value: Long) {
        for (shift in 56 downTo 0 step 8) {
            out.write(((value ushr shift) and 0xFFL).toInt())
        }
    }

    fun writeDoubleBE(out: ByteArrayOutputStream, value: Double) {
        writeInt64BE(out, value.toRawBits())
    }

    fun writeUtf8String(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_STRING_BYTES) { "UTF-8 string exceeds max size: ${bytes.size}" }
        writeVarInt32(out, bytes.size)
        out.write(bytes)
    }

    fun readVarInt32(buf: ByteBuffer): Int {
        var result = 0
        var shift = 0
        while (shift < 35) {
            if (!buf.hasRemaining()) throw CorruptIndexedReportException("Truncated varint32")
            val b = buf.get().toInt()
            if (shift == 28 && (b and 0xF8) != 0) {
                throw CorruptIndexedReportException("Overflow in varint32")
            }
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw CorruptIndexedReportException("Malformed varint32")
    }

    fun readVarInt64(buf: ByteBuffer): Long {
        var result = 0L
        var shift = 0
        while (shift < 70) {
            if (!buf.hasRemaining()) throw CorruptIndexedReportException("Truncated varint64")
            val b = buf.get().toInt()
            if (shift == 63 && (b and 0xFE) != 0) {
                throw CorruptIndexedReportException("Overflow in varint64")
            }
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw CorruptIndexedReportException("Malformed varint64")
    }

    fun readZigZagVarInt64(buf: ByteBuffer): Long = decodeZigZag64(readVarInt64(buf))

    fun readByte(buf: ByteBuffer): Int {
        if (!buf.hasRemaining()) throw CorruptIndexedReportException("Truncated byte")
        return buf.get().toInt() and 0xFF
    }

    fun readInt32(buf: ByteBuffer): Int {
        if (buf.remaining() < 4) throw CorruptIndexedReportException("Truncated int32")
        return buf.int
    }

    fun readInt64(buf: ByteBuffer): Long {
        if (buf.remaining() < 8) throw CorruptIndexedReportException("Truncated int64")
        return buf.long
    }

    fun readDouble(buf: ByteBuffer): Double = Double.fromBits(readInt64(buf))

    fun readUtf8String(buf: ByteBuffer): String {
        val len = readVarInt32(buf)
        if (len < 0 || len > MAX_STRING_BYTES || len > buf.remaining()) {
            throw CorruptIndexedReportException("Invalid UTF-8 string length: $len")
        }
        val slice = buf.slice().apply { limit(len) }
        buf.position(buf.position() + len)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(slice)
                .toString()
        } catch (error: CharacterCodingException) {
            throw CorruptIndexedReportException("Malformed UTF-8 string", error)
        }
    }

    fun requireCount(count: Int, max: Int, label: String): Int {
        if (count < 0 || count > max) {
            throw CorruptIndexedReportException("Invalid $label count: $count")
        }
        return count
    }

    fun requireCountInBuffer(count: Int, max: Int, buf: ByteBuffer, label: String): Int {
        requireCount(count, max, label)
        if (count > buf.remaining()) {
            throw CorruptIndexedReportException("Truncated $label: count=$count remaining=${buf.remaining()}")
        }
        return count
    }

    fun newReadBuffer(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ByteBuffer =
        ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.BIG_ENDIAN)
}

internal data class SectionRef(val offset: Long, val length: Int)

internal data class ChunkIndexEntry(
    val fileOffset: Long,
    val payloadLength: Int,
    val crc32: Int,
    val firstOccurrenceIndex: Int,
    val recordCount: Int,
    val minTimestampMs: Long,
    val maxTimestampMs: Long,
    val flags: Int,
    val eventIds: LongArray,
) {
    val hasScreenEvents: Boolean get() = (flags and IndexedDebugReportFormat.CHUNK_FLAG_HAS_SCREEN) != 0
    val hasTriggerEvents: Boolean get() = (flags and IndexedDebugReportFormat.CHUNK_FLAG_HAS_TRIGGER) != 0
    val eventIdsOverflow: Boolean get() = (flags and IndexedDebugReportFormat.CHUNK_FLAG_EVENT_IDS_OVERFLOW) != 0

    fun containsEventId(id: Long): Boolean {
        for (i in eventIds.indices) {
            if (eventIds[i] == id) return true
        }
        return false
    }
}

internal data class CheckpointEntry(
    val occurrenceIndex: Int,
    val chunkIndex: Int,
    val offsetInChunk: Int,
    val counterIds: IntArray,
    val counterValues: DoubleArray,
    val eventIds: LongArray,
    val eventStates: BooleanArray,
)

internal data class IndexedReportFooter(
    val footerStartOffset: Long,
    val countersInit: SectionRef,
    val conditionProfile: SectionRef,
    val stringDict: SectionRef,
    val eventSummary: SectionRef,
    val chunkIndex: SectionRef,
    val checkpointIndex: SectionRef,
    val overview: SectionRef,
    val totalOccurrences: Int,
    val totalChunks: Int,
    val totalCheckpoints: Int,
)
