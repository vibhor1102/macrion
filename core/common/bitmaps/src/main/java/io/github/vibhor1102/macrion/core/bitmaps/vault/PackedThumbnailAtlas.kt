package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.graphics.Bitmap
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.roundToInt

/** Metadata for one packed thumbnail slot inside a `MAT2` atlas file. */
data class AtlasEntry(
    val slot: Int,
    val digest: String,
    val srcWidth: Int,
    val srcHeight: Int,
    val thumbWidth: Int,
    val thumbHeight: Int,
    val slotCrc32: Long,
)

/** Thumbnail pixel format stored in a packed atlas. */
enum class AtlasPixelFormat(val bytesPerPixel: Int, val bitmapConfig: Bitmap.Config) {
    ARGB_8888(4, Bitmap.Config.ARGB_8888),
    RGB_565(2, Bitmap.Config.RGB_565),
}

/**
 * Contiguous, read-only memory-mapped (`mmap`) packed thumbnail atlas (`MAT2` format).
 *
 * Binary layout (little-endian):
 * - Header (40 bytes):
 *   - 0..3:   magic (`MAT2` = `0x4D415432`)
 *   - 4..7:   version (`2`)
 *   - 8..11:  slotSizePx
 *   - 12..15: bytesPerPixel
 *   - 16..19: entryCount
 *   - 20..23: dirCapacity (`>= entryCount`; enables single-pass bounded-memory streaming build)
 *   - 24..31: generation (Long)
 *   - 32..35: dirCrc32 (CRC32 of directory bytes `40 until 40 + entryCount * DIR_ENTRY_BYTES`)
 *   - 36..39: headerCrc32 (CRC32 of header bytes `0..35`)
 * - Directory (`dirCapacity * 52` bytes; only first `entryCount` entries are active):
 *   - 0..31:  raw SHA-256 bytes (32)
 *   - 32..35: srcWidth (Int)
 *   - 36..39: srcHeight (Int)
 *   - 40..43: thumbWidth (Int)
 *   - 44..47: thumbHeight (Int)
 *   - 48..51: slotCrc32 (CRC32 over tight valid pixel bytes `thumbWidth * thumbHeight * bpp`)
 * - Pixel payload (starts at `HEADER_BYTES + dirCapacity * DIR_ENTRY_BYTES`):
 *   - `entryCount * slotSizePx * slotSizePx * bytesPerPixel` bytes, zero-padded per slot.
 *
 * Key guarantees:
 * - **O(1) bounded memory rebuild:** streams slot-by-slot through a single reusable buffer
 *   (`slotSizePx * slotSizePx * bpp`, e.g., 36 KiB for 96px ARGB_8888 instead of ~352 MiB for 10k slots).
 * - **End-to-end corruption detection:** header CRC32 + directory CRC32 verified on open in <1 ms;
 *   per-slot CRC32 verified on every read and every reuse during compaction.
 * - **Atomic replacement:** replaces the target file using `ATOMIC_MOVE` + `REPLACE_EXISTING`
 *   (never deletes the previous atlas before renaming the new one).
 */
class PackedThumbnailAtlas private constructor(
    val file: File,
    val slotSizePx: Int,
    val pixelFormat: AtlasPixelFormat,
    val generation: Long,
    private val mapped: MappedByteBuffer,
    private val index: Map<String, AtlasEntry>,
    private val payloadOffset: Int,
    private val slotByteLength: Int,
) : Closeable {

    val entryCount: Int get() = index.size

    fun contains(digest: String): Boolean = index.containsKey(digest)

    fun getEntry(digest: String): AtlasEntry? = index[digest]

    fun slotAssignments(): Map<String, Int> =
        HashMap<String, Int>(index.size).apply {
            for ((digest, entry) in index) put(digest, entry.slot)
        }

    /**
     * Reads the packed thumbnail for [digest] directly from the read-only `mmap` buffer.
     * Verifies the slot's CRC32 before returning; returns `null` on a miss or detected corruption
     * so callers fall back cleanly to the immutable original PNG blob.
     */
    fun readThumbnail(digest: String, rotationDegrees: Int = 0): Bitmap? {
        val entry = index[digest] ?: return null
        val rowBytes = entry.thumbWidth * pixelFormat.bytesPerPixel
        val tightByteLength = rowBytes * entry.thumbHeight
        if (tightByteLength <= 0 || tightByteLength > slotByteLength) return null

        val offset = payloadOffset.toLong() + entry.slot.toLong() * slotByteLength.toLong()
        if (offset < 0L || offset + tightByteLength > mapped.capacity().toLong()) return null

        val bytes = ByteArray(tightByteLength)
        val slice = mapped.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        slice.position(offset.toInt())
        slice.limit((offset + tightByteLength).toInt())
        slice.get(bytes)

        val actualCrc = CRC32().apply { update(bytes) }.value
        if (actualCrc != entry.slotCrc32) return null

        val bitmap = Bitmap.createBitmap(entry.thumbWidth, entry.thumbHeight, pixelFormat.bitmapConfig)
        if (pixelFormat == AtlasPixelFormat.RGB_565) {
            unpackRgb565IntoBitmap(bytes, entry.thumbWidth, entry.thumbHeight, bitmap)
        } else {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
        }

        val normalizedRot = AssetManifestStore.normalizeRotation(rotationDegrees)
        if (normalizedRot == 0) return bitmap

        val rotated = rotateBitmapExact(bitmap, normalizedRot)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /**
     * Copies raw packed thumbnail pixels into [destination] after verifying the slot's CRC32.
     * Returns `null` on a miss or corruption.
     */
    fun copyRawPixels(digest: String, destination: ByteBuffer): AtlasEntry? {
        val entry = index[digest] ?: return null
        val tightByteLength = entry.thumbWidth * entry.thumbHeight * pixelFormat.bytesPerPixel
        if (tightByteLength <= 0 || tightByteLength > slotByteLength) return null
        if (destination.remaining() < tightByteLength) return null

        val offset = payloadOffset.toLong() + entry.slot.toLong() * slotByteLength.toLong()
        if (offset < 0L || offset + tightByteLength > mapped.capacity().toLong()) return null

        val bytes = ByteArray(tightByteLength)
        val slice = mapped.duplicate()
        slice.position(offset.toInt())
        slice.limit((offset + tightByteLength).toInt())
        slice.get(bytes)

        val actualCrc = CRC32().apply { update(bytes) }.value
        if (actualCrc != entry.slotCrc32) return null

        destination.put(bytes)
        return entry
    }

    /** Verifies CRC32 checksums of every slot in the atlas; returns the list of corrupt digests. */
    fun verifyAllSlots(): List<String> {
        val corrupt = ArrayList<String>()
        val buf = ByteArray(slotByteLength)
        for ((digest, entry) in index) {
            val tightByteLength = entry.thumbWidth * entry.thumbHeight * pixelFormat.bytesPerPixel
            val offset = payloadOffset.toLong() + entry.slot.toLong() * slotByteLength.toLong()
            if (tightByteLength <= 0 || tightByteLength > slotByteLength ||
                offset < 0L || offset + tightByteLength > mapped.capacity().toLong()
            ) {
                corrupt.add(digest)
                continue
            }
            val slice = mapped.duplicate()
            slice.position(offset.toInt())
            slice.limit((offset + tightByteLength).toInt())
            slice.get(buf, 0, tightByteLength)
            val crc = CRC32().apply { update(buf, 0, tightByteLength) }.value
            if (crc != entry.slotCrc32) corrupt.add(digest)
        }
        return corrupt
    }

    override fun close() {
        // MappedByteBuffer is unmapped by GC on Android JVM; no explicit close needed on API < 35.
    }

    companion object {
        const val MAGIC = 0x4D415432 // "MAT2"
        const val FORMAT_VERSION = 2
        const val HEADER_BYTES = 40
        const val DIR_ENTRY_BYTES = 52
        const val STAGING_PREFIX = "atlas-stage-"
        const val STAGING_SUFFIX = ".mat2.tmp"

        /** Opens and validates an existing `MAT2` atlas via read-only `mmap`. Returns `null` if invalid/missing. */
        fun openOrNull(file: File): PackedThumbnailAtlas? {
            if (!file.isFile || file.length() < HEADER_BYTES) return null
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    raf.channel.use { channel ->
                        val size = channel.size()
                        if (size > Int.MAX_VALUE) return null
                        val mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
                        mapped.order(ByteOrder.LITTLE_ENDIAN)

                        val magic = mapped.getInt(0)
                        val version = mapped.getInt(4)
                        val slotSizePx = mapped.getInt(8)
                        val bytesPerPixel = mapped.getInt(12)
                        val entryCount = mapped.getInt(16)
                        val dirCapacity = mapped.getInt(20)
                        val generation = mapped.getLong(24)
                        val storedDirCrc = mapped.getInt(32).toLong() and 0xFFFFFFFFL
                        val storedHeaderCrc = mapped.getInt(36).toLong() and 0xFFFFFFFFL

                        if (magic != MAGIC || version != FORMAT_VERSION || slotSizePx <= 0 ||
                            entryCount < 0 || dirCapacity < entryCount
                        ) {
                            return null
                        }
                        val format = when (bytesPerPixel) {
                            4 -> AtlasPixelFormat.ARGB_8888
                            2 -> AtlasPixelFormat.RGB_565
                            else -> return null
                        }

                        val headerBytes = ByteArray(36)
                        mapped.position(0)
                        mapped.get(headerBytes)
                        if (CRC32().apply { update(headerBytes) }.value != storedHeaderCrc) {
                            return null
                        }

                        val slotByteLengthLong = slotSizePx.toLong() * slotSizePx.toLong() * bytesPerPixel.toLong()
                        if (slotByteLengthLong <= 0L || slotByteLengthLong > Int.MAX_VALUE) return null
                        val slotByteLength = slotByteLengthLong.toInt()

                        val payloadOffsetLong = HEADER_BYTES.toLong() + dirCapacity.toLong() * DIR_ENTRY_BYTES.toLong()
                        val expectedSize = payloadOffsetLong + entryCount.toLong() * slotByteLengthLong
                        if (payloadOffsetLong > Int.MAX_VALUE || size != expectedSize) return null

                        val activeDirLen = entryCount * DIR_ENTRY_BYTES
                        val dirCrc = CRC32()
                        val dirBytes = ByteArray(activeDirLen)
                        mapped.position(HEADER_BYTES)
                        mapped.get(dirBytes)
                        dirCrc.update(dirBytes)
                        if (dirCrc.value != storedDirCrc) return null

                        val dirBuf = ByteBuffer.wrap(dirBytes).order(ByteOrder.LITTLE_ENDIAN)
                        val index = HashMap<String, AtlasEntry>(entryCount * 2 + 1)
                        val hashBuf = ByteArray(32)
                        for (slot in 0 until entryCount) {
                            dirBuf.get(hashBuf)
                            val srcW = dirBuf.getInt()
                            val srcH = dirBuf.getInt()
                            val thumbW = dirBuf.getInt()
                            val thumbH = dirBuf.getInt()
                            val slotCrc = dirBuf.getInt().toLong() and 0xFFFFFFFFL
                            if (srcW <= 0 || srcH <= 0 || thumbW !in 1..slotSizePx || thumbH !in 1..slotSizePx) {
                                return null
                            }
                            val digestHex = hashBuf.toHexString()
                            index[digestHex] = AtlasEntry(
                                slot = slot,
                                digest = digestHex,
                                srcWidth = srcW,
                                srcHeight = srcH,
                                thumbWidth = thumbW,
                                thumbHeight = thumbH,
                                slotCrc32 = slotCrc,
                            )
                        }

                        PackedThumbnailAtlas(
                            file = file,
                            slotSizePx = slotSizePx,
                            pixelFormat = format,
                            generation = generation,
                            mapped = mapped,
                            index = index,
                            payloadOffset = payloadOffsetLong.toInt(),
                            slotByteLength = slotByteLength,
                        )
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Writes a new compacted `MAT2` atlas file in **O(1) pixel heap memory** using a single
         * reusable slot buffer, verifying reused slot CRCs, and swapping atomically without
         * deleting [targetFile] first.
         */
        fun buildAtomic(
            targetFile: File,
            slotSizePx: Int,
            pixelFormat: AtlasPixelFormat,
            generation: Long,
            liveDigests: List<String>,
            existingAtlas: PackedThumbnailAtlas?,
            newBitmapProvider: (digest: String) -> Pair<Bitmap, Pair<Int, Int>>?,
        ): PackedThumbnailAtlas {
            targetFile.parentFile?.mkdirs()
            val staging = File.createTempFile(STAGING_PREFIX, STAGING_SUFFIX, targetFile.parentFile)
            val dirCapacity = liveDigests.size
            val slotByteLength = slotSizePx * slotSizePx * pixelFormat.bytesPerPixel
            val payloadStartOffset = HEADER_BYTES.toLong() + dirCapacity.toLong() * DIR_ENTRY_BYTES.toLong()

            val entries = ArrayList<AtlasEntry>(dirCapacity)
            // Single reusable slot buffer: 36 KiB for 96x96 ARGB_8888 regardless of atlas size.
            val reusableSlotBytes = ByteArray(slotByteLength)

            try {
                RandomAccessFile(staging, "rw").use { raf ->
                    raf.channel.use { channel ->
                        channel.position(payloadStartOffset)

                        for (digest in liveDigests) {
                            val reusedEntry = existingAtlas?.takeIf {
                                it.slotSizePx == slotSizePx && it.pixelFormat == pixelFormat
                            }?.getEntry(digest)

                            var wroteSlot = false
                            if (reusedEntry != null && existingAtlas != null) {
                                reusableSlotBytes.fill(0)
                                val dest = ByteBuffer.wrap(reusedEntry.let { reusableSlotBytes })
                                val copied = existingAtlas.copyRawPixels(digest, dest)
                                if (copied != null) {
                                    writeFully(channel, ByteBuffer.wrap(reusableSlotBytes))
                                    entries.add(copied.copy(slot = entries.size))
                                    wroteSlot = true
                                }
                            }

                            if (!wroteSlot) {
                                val provided = newBitmapProvider(digest) ?: continue
                                val (source, srcDims) = provided
                                val (srcW, srcH) = srcDims
                                val (thumb, thumbW, thumbH) = createAspectPreservingThumbnail(
                                    source = source,
                                    maxSidePx = slotSizePx,
                                    pixelFormat = pixelFormat,
                                )
                                try {
                                    val tightLen = thumbW * thumbH * pixelFormat.bytesPerPixel
                                    reusableSlotBytes.fill(0)
                                    if (pixelFormat == AtlasPixelFormat.RGB_565) {
                                        packBitmapIntoRgb565(thumb, thumbW, thumbH, reusableSlotBytes)
                                    } else {
                                        val buf = ByteBuffer.wrap(reusableSlotBytes).order(ByteOrder.LITTLE_ENDIAN)
                                        thumb.copyPixelsToBuffer(buf)
                                    }
                                    val slotCrc = CRC32().apply { update(reusableSlotBytes, 0, tightLen) }.value

                                    writeFully(channel, ByteBuffer.wrap(reusableSlotBytes))
                                    entries.add(
                                        AtlasEntry(
                                            slot = entries.size,
                                            digest = digest,
                                            srcWidth = srcW,
                                            srcHeight = srcH,
                                            thumbWidth = thumbW,
                                            thumbHeight = thumbH,
                                            slotCrc32 = slotCrc,
                                        )
                                    )
                                } finally {
                                    if (thumb !== source) thumb.recycle()
                                    source.recycle()
                                }
                            }
                        }

                        // Build and write directory + CRC32 at HEADER_BYTES.
                        val activeDirLen = entries.size * DIR_ENTRY_BYTES
                        val dirBuf = ByteBuffer.allocate(activeDirLen).order(ByteOrder.LITTLE_ENDIAN)
                        for (entry in entries) {
                            dirBuf.put(entry.digest.hexToByteArray())
                            dirBuf.putInt(entry.srcWidth)
                            dirBuf.putInt(entry.srcHeight)
                            dirBuf.putInt(entry.thumbWidth)
                            dirBuf.putInt(entry.thumbHeight)
                            dirBuf.putInt(entry.slotCrc32.toInt())
                        }
                        val dirCrc = CRC32().apply { update(dirBuf.array()) }.value
                        dirBuf.flip()
                        channel.position(HEADER_BYTES.toLong())
                        writeFully(channel, dirBuf)

                        // Zero-fill any unused reserved directory slots (when a provider returned null).
                        val unusedDirBytes = (dirCapacity - entries.size) * DIR_ENTRY_BYTES
                        if (unusedDirBytes > 0) {
                            writeFully(channel, ByteBuffer.allocate(unusedDirBytes))
                        }

                        // Write header + header CRC32 at offset 0.
                        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                        header.putInt(MAGIC)
                        header.putInt(FORMAT_VERSION)
                        header.putInt(slotSizePx)
                        header.putInt(pixelFormat.bytesPerPixel)
                        header.putInt(entries.size)
                        header.putInt(dirCapacity)
                        header.putLong(generation)
                        header.putInt(dirCrc.toInt())
                        val headerCrc = CRC32().apply { update(header.array(), 0, 36) }.value
                        header.putInt(headerCrc.toInt())
                        header.flip()
                        channel.position(0L)
                        writeFully(channel, header)

                        val finalSize = payloadStartOffset + entries.size.toLong() * slotByteLength.toLong()
                        channel.truncate(finalSize)
                        channel.force(true)
                    }
                }

                atomicReplaceFile(staging, targetFile)
            } finally {
                if (staging.exists()) staging.delete()
            }

            return checkNotNull(openOrNull(targetFile)) {
                "Newly built atlas failed integrity check: ${targetFile.name}"
            }
        }

        /**
         * Atomically replaces [target] with [source] without deleting [target] first.
         * Falls back to non-atomic `REPLACE_EXISTING` only if the filesystem rejects `ATOMIC_MOVE`.
         */
        internal fun atomicReplaceFile(source: File, target: File) {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: LinkageError) {
                // Defensive fallback for pre-API-26 runtimes where POSIX rename() still atomically replaces.
                if (!source.renameTo(target)) {
                    throw IOException("Failed to atomically replace ${target.name}", e)
                }
            }
        }

        private fun createAspectPreservingThumbnail(
            source: Bitmap,
            maxSidePx: Int,
            pixelFormat: AtlasPixelFormat,
        ): Triple<Bitmap, Int, Int> {
            val maxDim = max(source.width, source.height)
            val scale = if (maxDim > maxSidePx) maxSidePx.toFloat() / maxDim.toFloat() else 1f
            val targetW = (source.width * scale).roundToInt().coerceIn(1, maxSidePx)
            val targetH = (source.height * scale).roundToInt().coerceIn(1, maxSidePx)

            val scaled = if (targetW == source.width && targetH == source.height) {
                source
            } else {
                Bitmap.createScaledBitmap(source, targetW, targetH, true)
            }
            val converted = if (scaled.config == pixelFormat.bitmapConfig) {
                scaled
            } else {
                val copy = scaled.copy(pixelFormat.bitmapConfig, false)
                    ?: throw IllegalStateException("Could not convert thumbnail to ${pixelFormat.bitmapConfig}")
                if (scaled !== source) scaled.recycle()
                copy
            }
            return Triple(converted, targetW, targetH)
        }

        private fun writeFully(channel: FileChannel, buffer: ByteBuffer) {
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
        }

        private fun ByteArray.toHexString(): String {
            val chars = CharArray(size * 2)
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                chars[i * 2] = HEX_CHARS[v ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(chars)
        }

        private fun String.hexToByteArray(): ByteArray {
            require(length == 64) { "Expected 64-char SHA-256 hex digest, got length=$length" }
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val hi = Character.digit(this[i * 2], 16)
                val lo = Character.digit(this[i * 2 + 1], 16)
                require(hi >= 0 && lo >= 0) { "Invalid hex character in digest" }
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        internal fun rotateBitmapExact(source: Bitmap, normalizedDegrees: Int): Bitmap {
            if (normalizedDegrees == 0) return source
            val w = source.width
            val h = source.height
            val src = IntArray(w * h)
            source.getPixels(src, 0, w, 0, 0, w, h)
            val dstW = if (normalizedDegrees == 180) w else h
            val dstH = if (normalizedDegrees == 180) h else w
            val dst = IntArray(w * h)
            when (normalizedDegrees) {
                90 -> for (y in 0 until h) {
                    val rowOff = y * w
                    val dstX = h - 1 - y
                    for (x in 0 until w) {
                        dst[x * dstW + dstX] = src[rowOff + x]
                    }
                }
                180 -> for (y in 0 until h) {
                    val rowOff = y * w
                    val dstRowOff = (h - 1 - y) * w
                    for (x in 0 until w) {
                        dst[dstRowOff + (w - 1 - x)] = src[rowOff + x]
                    }
                }
                270 -> for (y in 0 until h) {
                    val rowOff = y * w
                    for (x in 0 until w) {
                        dst[(w - 1 - x) * dstW + y] = src[rowOff + x]
                    }
                }
                else -> return source
            }
            val config = source.config ?: Bitmap.Config.ARGB_8888
            val out = Bitmap.createBitmap(dstW, dstH, config)
            out.setPixels(dst, 0, dstW, 0, 0, dstW, dstH)
            return out
        }

        private fun packBitmapIntoRgb565(bitmap: Bitmap, width: Int, height: Int, out: ByteArray) {
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            var offset = 0
            for (argb in pixels) {
                val r = (argb ushr 19) and 0x1F
                val g = (argb ushr 10) and 0x3F
                val b = (argb ushr 3) and 0x1F
                val packed = (r shl 11) or (g shl 5) or b
                out[offset++] = (packed and 0xFF).toByte()
                out[offset++] = ((packed ushr 8) and 0xFF).toByte()
            }
        }

        private fun unpackRgb565IntoBitmap(bytes: ByteArray, width: Int, height: Int, out: Bitmap) {
            val pixels = IntArray(width * height)
            var offset = 0
            for (i in pixels.indices) {
                val lo = bytes[offset++].toInt() and 0xFF
                val hi = bytes[offset++].toInt() and 0xFF
                val packed = (hi shl 8) or lo
                val r5 = (packed ushr 11) and 0x1F
                val g6 = (packed ushr 5) and 0x3F
                val b5 = packed and 0x1F
                val r = (r5 shl 3) or (r5 ushr 2)
                val g = (g6 shl 2) or (g6 ushr 4)
                val b = (b5 shl 3) or (b5 ushr 2)
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            out.setPixels(pixels, 0, width, 0, 0, width, height)
        }

        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
