package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.graphics.Bitmap
import android.graphics.Matrix
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.roundToInt

/** Metadata for one packed thumbnail slot inside a `MAT1` atlas file. */
data class AtlasEntry(
    val slot: Int,
    val digest: String,
    val srcWidth: Int,
    val srcHeight: Int,
    val thumbWidth: Int,
    val thumbHeight: Int,
)

/** Thumbnail pixel format stored in a packed atlas. */
enum class AtlasPixelFormat(val bytesPerPixel: Int, val bitmapConfig: Bitmap.Config) {
    ARGB_8888(4, Bitmap.Config.ARGB_8888),
    RGB_565(2, Bitmap.Config.RGB_565),
}

/**
 * Contiguous, read-only memory-mapped (`mmap`) packed thumbnail atlas (`MAT1` format).
 *
 * Binary layout (little-endian):
 * - Header (32 bytes): magic `0x4D415431`, version `1`, `slotSizePx`, `bytesPerPixel`,
 *   `entryCount`, `generation` (low/high 32-bit? stored as Int64 at offset 20), `headerCrc32`.
 *   Exact offsets:
 *   - 0..3:   magic (`MAT1`)
 *   - 4..7:   version (`1`)
 *   - 8..11:  slotSizePx
 *   - 12..15: bytesPerPixel
 *   - 16..19: entryCount
 *   - 20..27: generation (Long)
 *   - 28..31: headerCrc32 (CRC32 of bytes 0..27)
 * - Directory (`entryCount * 48` bytes):
 *   - 0..31:  raw SHA-256 bytes (32)
 *   - 32..35: srcWidth (Int)
 *   - 36..39: srcHeight (Int)
 *   - 40..43: thumbWidth (Int)
 *   - 44..47: thumbHeight (Int)
 * - Pixel payload (`entryCount * slotSizePx * slotSizePx * bytesPerPixel` bytes):
 *   - Packed rows for each slot (`thumbHeight` rows of `thumbWidth * bytesPerPixel` valid bytes,
 *     zero-padded to `slotSizePx * slotSizePx * bytesPerPixel`).
 *
 * Reads require **zero** `open()`/`read()`/`close()` syscalls, **zero** PNG decode, and
 * **zero** two-pass `BitmapFactory` bounds probe.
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
     * Applies [rotationDegrees] (0/90/180/270) on demand without mutating the atlas.
     * Returns `null` on a miss.
     */
    fun readThumbnail(digest: String, rotationDegrees: Int = 0): Bitmap? {
        val entry = index[digest] ?: return null
        val rowBytes = entry.thumbWidth * pixelFormat.bytesPerPixel
        val tightByteLength = rowBytes * entry.thumbHeight
        val offset = payloadOffset + entry.slot * slotByteLength

        val slice = mapped.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        slice.position(offset)
        slice.limit(offset + tightByteLength)

        val bitmap = Bitmap.createBitmap(entry.thumbWidth, entry.thumbHeight, pixelFormat.bitmapConfig)
        bitmap.copyPixelsFromBuffer(slice)

        val normalizedRot = AssetManifestStore.normalizeRotation(rotationDegrees)
        if (normalizedRot == 0) return bitmap

        val rotated = rotateBitmapExact(bitmap, normalizedRot)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /**
     * Copies raw packed thumbnail pixels into a caller-provided [ByteBuffer] with zero bitmap
     * allocation (useful for GPU texture uploads or native consumers).
     */
    fun copyRawPixels(digest: String, destination: ByteBuffer): AtlasEntry? {
        val entry = index[digest] ?: return null
        val tightByteLength = entry.thumbWidth * entry.thumbHeight * pixelFormat.bytesPerPixel
        val offset = payloadOffset + entry.slot * slotByteLength
        val slice = mapped.duplicate()
        slice.position(offset)
        slice.limit(offset + tightByteLength)
        destination.put(slice)
        return entry
    }

    override fun close() {
        // MappedByteBuffer is unmapped by GC on Android JVM; no explicit close needed on API < 35.
    }

    companion object {
        const val MAGIC = 0x4D415431 // "MAT1"
        const val FORMAT_VERSION = 1
        const val HEADER_BYTES = 32
        const val DIR_ENTRY_BYTES = 48

        /** Opens and validates an existing `MAT1` atlas via read-only `mmap`. Returns `null` if invalid/missing. */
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
                        val generation = mapped.getLong(20)
                        val storedCrc = mapped.getInt(28).toLong() and 0xFFFFFFFFL

                        if (magic != MAGIC || version != FORMAT_VERSION || slotSizePx <= 0 || entryCount < 0) {
                            return null
                        }
                        val format = when (bytesPerPixel) {
                            4 -> AtlasPixelFormat.ARGB_8888
                            2 -> AtlasPixelFormat.RGB_565
                            else -> return null
                        }
                        val headerBytes = ByteArray(28)
                        mapped.position(0)
                        mapped.get(headerBytes)
                        val crc = CRC32().apply { update(headerBytes) }.value
                        if (crc != storedCrc) return null

                        val slotByteLength = slotSizePx * slotSizePx * bytesPerPixel
                        val payloadOffset = HEADER_BYTES + entryCount * DIR_ENTRY_BYTES
                        val expectedSize = payloadOffset.toLong() + entryCount.toLong() * slotByteLength.toLong()
                        if (size != expectedSize) return null

                        val index = HashMap<String, AtlasEntry>(entryCount * 2 + 1)
                        val hashBuf = ByteArray(32)
                        mapped.position(HEADER_BYTES)
                        for (slot in 0 until entryCount) {
                            mapped.get(hashBuf)
                            val srcW = mapped.getInt()
                            val srcH = mapped.getInt()
                            val thumbW = mapped.getInt()
                            val thumbH = mapped.getInt()
                            val digestHex = hashBuf.toHexString()
                            index[digestHex] = AtlasEntry(
                                slot = slot,
                                digest = digestHex,
                                srcWidth = srcW,
                                srcHeight = srcH,
                                thumbWidth = thumbW,
                                thumbHeight = thumbH,
                            )
                        }
                        PackedThumbnailAtlas(
                            file = file,
                            slotSizePx = slotSizePx,
                            pixelFormat = format,
                            generation = generation,
                            mapped = mapped,
                            index = index,
                            payloadOffset = payloadOffset,
                            slotByteLength = slotByteLength,
                        )
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Writes a new compacted `MAT1` atlas file atomically (via staging temp + rename).
         * Existing entries copied from [existingAtlas] are transferred directly as raw bytes
         * with zero bitmap re-decode!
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
            val staging = File.createTempFile("atlas-stage-", ".mat1", targetFile.parentFile)
            val entries = ArrayList<AtlasEntry>(liveDigests.size)
            val rawSlots = ArrayList<ByteArray>(liveDigests.size)
            val slotByteLength = slotSizePx * slotSizePx * pixelFormat.bytesPerPixel

            for (digest in liveDigests) {
                val reused = existingAtlas?.takeIf {
                    it.slotSizePx == slotSizePx && it.pixelFormat == pixelFormat
                }?.getEntry(digest)
                if (reused != null && existingAtlas != null) {
                    val bytes = ByteArray(slotByteLength)
                    val dest = ByteBuffer.wrap(bytes)
                    existingAtlas.copyRawPixels(digest, dest)
                    entries.add(reused.copy(slot = entries.size))
                    rawSlots.add(bytes)
                    continue
                }

                val provided = newBitmapProvider(digest) ?: continue
                val (source, srcDims) = provided
                val (srcW, srcH) = srcDims
                val (thumb, thumbW, thumbH) = createAspectPreservingThumbnail(source, slotSizePx, pixelFormat)
                val bytes = ByteArray(slotByteLength)
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                thumb.copyPixelsToBuffer(buf)
                if (thumb !== source) thumb.recycle()

                entries.add(
                    AtlasEntry(
                        slot = entries.size,
                        digest = digest,
                        srcWidth = srcW,
                        srcHeight = srcH,
                        thumbWidth = thumbW,
                        thumbHeight = thumbH,
                    )
                )
                rawSlots.add(bytes)
            }

            try {
                RandomAccessFile(staging, "rw").use { raf ->
                    raf.channel.use { channel ->
                        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                        header.putInt(MAGIC)
                        header.putInt(FORMAT_VERSION)
                        header.putInt(slotSizePx)
                        header.putInt(pixelFormat.bytesPerPixel)
                        header.putInt(entries.size)
                        header.putLong(generation)
                        val crc = CRC32().apply { update(header.array(), 0, 28) }.value
                        header.putInt(crc.toInt())
                        header.flip()
                        writeFully(channel, header)

                        val dirBuf = ByteBuffer.allocate(entries.size * DIR_ENTRY_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                        for (entry in entries) {
                            dirBuf.put(entry.digest.hexToByteArray())
                            dirBuf.putInt(entry.srcWidth)
                            dirBuf.putInt(entry.srcHeight)
                            dirBuf.putInt(entry.thumbWidth)
                            dirBuf.putInt(entry.thumbHeight)
                        }
                        dirBuf.flip()
                        writeFully(channel, dirBuf)

                        for (slotBytes in rawSlots) {
                            writeFully(channel, ByteBuffer.wrap(slotBytes))
                        }
                        channel.force(true)
                    }
                }
                if (targetFile.exists() && !targetFile.delete()) {
                    throw java.io.IOException("Failed to replace old atlas ${targetFile.name}")
                }
                if (!staging.renameTo(targetFile)) {
                    throw java.io.IOException("Failed to promote staged atlas to ${targetFile.name}")
                }
            } finally {
                if (staging.exists()) staging.delete()
            }

            return checkNotNull(openOrNull(targetFile)) {
                "Newly built atlas failed integrity check: ${targetFile.name}"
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

        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
