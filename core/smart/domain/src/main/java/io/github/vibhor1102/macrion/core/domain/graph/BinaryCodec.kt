/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import java.util.Arrays
import java.util.zip.CRC32

/** Thrown when a CSG-v1 snapshot, summary, or delta frame fails magic, version, bounds, or CRC validation. */
class CsgCorruptException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Zero-reflection, growable little-endian binary writer tailored for CSG-v1 snapshots and deltas. */
internal class CsgWriter(initialCapacity: Int = 256) {
    private var buf = ByteArray(initialCapacity.coerceAtLeast(64))
    var size: Int = 0
        private set

    fun ensure(additional: Int) {
        val needed = size + additional
        if (needed <= buf.size) return
        var newCap = buf.size shl 1
        while (newCap < needed) newCap = newCap shl 1
        buf = buf.copyOf(newCap)
    }

    fun writeByte(value: Int) {
        ensure(1)
        buf[size++] = value.toByte()
    }

    fun writeBoolean(value: Boolean) = writeByte(if (value) 1 else 0)

    fun writeNullableBoolean(value: Boolean?) {
        when (value) {
            null -> writeByte(0)
            false -> writeByte(1)
            true -> writeByte(2)
        }
    }

    fun writeIntLE(value: Int) {
        ensure(4)
        val p = size
        buf[p] = value.toByte()
        buf[p + 1] = (value ushr 8).toByte()
        buf[p + 2] = (value ushr 16).toByte()
        buf[p + 3] = (value ushr 24).toByte()
        size = p + 4
    }

    fun setIntLE(offset: Int, value: Int) {
        buf[offset] = value.toByte()
        buf[offset + 1] = (value ushr 8).toByte()
        buf[offset + 2] = (value ushr 16).toByte()
        buf[offset + 3] = (value ushr 24).toByte()
    }

    fun writeLongLE(value: Long) {
        ensure(8)
        val p = size
        buf[p] = value.toByte()
        buf[p + 1] = (value ushr 8).toByte()
        buf[p + 2] = (value ushr 16).toByte()
        buf[p + 3] = (value ushr 24).toByte()
        buf[p + 4] = (value ushr 32).toByte()
        buf[p + 5] = (value ushr 40).toByte()
        buf[p + 6] = (value ushr 48).toByte()
        buf[p + 7] = (value ushr 56).toByte()
        size = p + 8
    }

    fun writeFloatLE(value: Float) = writeIntLE(java.lang.Float.floatToRawIntBits(value))

    fun writeDoubleLE(value: Double) = writeLongLE(java.lang.Double.doubleToRawLongBits(value))

    fun writeVarInt(value: Int) {
        var v = value
        ensure(5)
        while ((v and 0x7F.inv()) != 0) {
            buf[size++] = ((v and 0x7F) or 0x80).toByte()
            v = v ushr 7
        }
        buf[size++] = v.toByte()
    }

    fun writeSignedVarInt(value: Int) = writeVarInt((value shl 1) xor (value shr 31))

    fun writeVarLong(value: Long) {
        var v = value
        ensure(10)
        while ((v and 0x7FL.inv()) != 0L) {
            buf[size++] = (((v and 0x7FL) or 0x80L)).toByte()
            v = v ushr 7
        }
        buf[size++] = v.toByte()
    }

    fun writeSignedVarLong(value: Long) = writeVarLong((value shl 1) xor (value shr 63))

    fun writeBytes(src: ByteArray, offset: Int = 0, length: Int = src.size - offset) {
        if (length == 0) return
        ensure(length)
        System.arraycopy(src, offset, buf, size, length)
        size += length
    }

    fun writeUtf8(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeVarInt(bytes.size)
        writeBytes(bytes)
    }

    fun writeNullableUtf8(value: String?) {
        if (value == null) {
            writeVarInt(0)
        } else {
            val bytes = value.toByteArray(Charsets.UTF_8)
            writeVarInt(bytes.size + 1)
            writeBytes(bytes)
        }
    }

    fun writeNullableInt(value: Int?) {
        if (value == null) {
            writeBoolean(false)
        } else {
            writeBoolean(true)
            writeSignedVarInt(value)
        }
    }

    fun writeNullableLong(value: Long?) {
        if (value == null) {
            writeBoolean(false)
        } else {
            writeBoolean(true)
            writeSignedVarLong(value)
        }
    }

    fun writeNullableDouble(value: Double?) {
        if (value == null) {
            writeBoolean(false)
        } else {
            writeBoolean(true)
            writeDoubleLE(value)
        }
    }

    fun writeIntArray(array: IntArray) {
        writeVarInt(array.size)
        for (v in array) writeSignedVarInt(v)
    }

    fun writeLongArray(array: LongArray) {
        writeVarInt(array.size)
        for (v in array) writeSignedVarLong(v)
    }

    fun writeRawByteArray(array: ByteArray) {
        writeVarInt(array.size)
        writeBytes(array)
    }

    fun crc32(fromOffset: Int, toOffset: Int = size): Int {
        val crc = CRC32()
        crc.update(buf, fromOffset, toOffset - fromOffset)
        return crc.value.toInt()
    }

    fun toByteArray(): ByteArray = Arrays.copyOf(buf, size)
}

/** Bounds-checked little-endian binary reader over a byte slice. Zero reflection. */
internal class CsgReader(
    private val buf: ByteArray,
    private val startOffset: Int = 0,
    private val endOffset: Int = buf.size,
) {
    init {
        if (startOffset < 0 || endOffset < startOffset || endOffset > buf.size) {
            throw CsgCorruptException("Invalid CSG byte range [$startOffset, $endOffset)")
        }
    }

    var position: Int = startOffset
        private set

    val remaining: Int get() = endOffset - position

    fun seek(offset: Int) {
        if (offset < startOffset || offset > endOffset) {
            throw CsgCorruptException("Seek out of bounds: $offset not in [$startOffset, $endOffset]")
        }
        position = offset
    }

    private fun requireBytes(count: Int) {
        if (count < 0 || count > remaining) {
            throw CsgCorruptException("Unexpected EOF: need $count bytes at $position (end=$endOffset)")
        }
    }

    fun readByte(): Int {
        requireBytes(1)
        return buf[position++].toInt() and 0xFF
    }

    fun readBoolean(): Boolean = when (val b = readByte()) {
        0 -> false
        1 -> true
        else -> throw CsgCorruptException("Invalid boolean byte: $b")
    }

    fun readNullableBoolean(): Boolean? = when (val b = readByte()) {
        0 -> null
        1 -> false
        2 -> true
        else -> throw CsgCorruptException("Invalid nullable boolean byte: $b")
    }

    fun readIntLE(): Int {
        requireBytes(4)
        val p = position
        position = p + 4
        return (buf[p].toInt() and 0xFF) or
            ((buf[p + 1].toInt() and 0xFF) shl 8) or
            ((buf[p + 2].toInt() and 0xFF) shl 16) or
            ((buf[p + 3].toInt() and 0xFF) shl 24)
    }

    fun readLongLE(): Long {
        requireBytes(8)
        val p = position
        position = p + 8
        return (buf[p].toLong() and 0xFFL) or
            ((buf[p + 1].toLong() and 0xFFL) shl 8) or
            ((buf[p + 2].toLong() and 0xFFL) shl 16) or
            ((buf[p + 3].toLong() and 0xFFL) shl 24) or
            ((buf[p + 4].toLong() and 0xFFL) shl 32) or
            ((buf[p + 5].toLong() and 0xFFL) shl 40) or
            ((buf[p + 6].toLong() and 0xFFL) shl 48) or
            ((buf[p + 7].toLong() and 0xFFL) shl 56)
    }

    fun readFloatLE(): Float = java.lang.Float.intBitsToFloat(readIntLE())

    fun readDoubleLE(): Double = java.lang.Double.longBitsToDouble(readLongLE())

    fun readVarInt(): Int {
        var result = 0
        var shift = 0
        while (shift < 35) {
            val b = readByte()
            if (shift == 28 && b > 0x0F) throw CsgCorruptException("VarInt overflow")
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw CsgCorruptException("VarInt overflow")
    }

    fun readSignedVarInt(): Int {
        val raw = readVarInt()
        return (raw ushr 1) xor -(raw and 1)
    }

    fun readVarLong(): Long {
        var result = 0L
        var shift = 0
        while (shift < 70) {
            val b = readByte()
            if (shift == 63 && b > 1) throw CsgCorruptException("VarLong overflow")
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw CsgCorruptException("VarLong overflow")
    }

    fun readSignedVarLong(): Long {
        val raw = readVarLong()
        return (raw ushr 1) xor -(raw and 1L)
    }

    fun readBytes(length: Int): ByteArray {
        requireBytes(length)
        val out = Arrays.copyOfRange(buf, position, position + length)
        position += length
        return out
    }

    fun readUtf8(): String {
        val len = readVarInt()
        requireBytes(len)
        val str = String(buf, position, len, Charsets.UTF_8)
        position += len
        return str
    }

    fun readNullableUtf8(): String? {
        val len = readVarInt()
        if (len == 0) return null
        val actual = len - 1
        requireBytes(actual)
        val str = String(buf, position, actual, Charsets.UTF_8)
        position += actual
        return str
    }

    fun readNullableInt(): Int? = if (readBoolean()) readSignedVarInt() else null

    fun readNullableLong(): Long? = if (readBoolean()) readSignedVarLong() else null

    fun readNullableDouble(): Double? = if (readBoolean()) readDoubleLE() else null

    fun readIntArray(): IntArray {
        val len = readVarInt()
        if (len !in 0..remaining) throw CsgCorruptException("Invalid IntArray length: $len")
        val out = IntArray(len)
        for (i in 0 until len) out[i] = readSignedVarInt()
        return out
    }

    fun readLongArray(): LongArray {
        val len = readVarInt()
        if (len !in 0..remaining) throw CsgCorruptException("Invalid LongArray length: $len")
        val out = LongArray(len)
        for (i in 0 until len) out[i] = readSignedVarLong()
        return out
    }

    fun readRawByteArray(): ByteArray {
        val len = readVarInt()
        return readBytes(len)
    }

    fun crc32(fromOffset: Int, toOffset: Int = endOffset): Int {
        val crc = CRC32()
        crc.update(buf, fromOffset, toOffset - fromOffset)
        return crc.value.toInt()
    }
}

internal fun computeCrc32(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
    val crc = CRC32()
    crc.update(bytes, offset, length)
    return crc.value.toInt()
}
