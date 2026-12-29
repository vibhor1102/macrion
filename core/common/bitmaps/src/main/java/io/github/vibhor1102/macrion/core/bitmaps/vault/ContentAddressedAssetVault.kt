package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import io.github.vibhor1102.macrion.core.bitmaps.calculateBitmapInSampleSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/** Snapshot of vault I/O, decode, allocation, and dedup counters for benchmarks and diagnostics. */
data class AssetVaultMetrics(
    val ingestedAssets: Long,
    val deduplicatedAssets: Long,
    val atlasHits: Long,
    val atlasMisses: Long,
    val fullResolutionDecodes: Long,
    val subsampledDecodes: Long,
    val exportRoundTrips: Long,
    val gcCollectedBlobs: Long,
    val peakActiveDecodeBytes: Long,
    val activeDecodeBytes: Long,
    val atlasGeneration: Long,
    val atlasEntryCount: Int,
)

/** Result of ingesting a condition asset into [ContentAddressedAssetVault]. */
data class IngestedAsset(
    val digest: String,
    val width: Int,
    val height: Int,
    val byteSize: Long,
    val crc32: Long,
    val wasDeduplicated: Boolean,
    val uri: String,
)

/** Summary returned by [ContentAddressedAssetVault.runGarbageCollection]. */
data class AssetGcReport(
    val candidateCount: Int,
    val deletedBlobCount: Int,
    val skippedPinnedCount: Int,
    val reclaimedBytes: Long,
    val atlasCompacted: Boolean,
    val newAtlasGeneration: Long,
)

/**
 * Integrated content-addressed, versioned condition asset vault backed by:
 * 1. Immutable original PNG blobs (`blobs/<p2>/<sha256>.png`) for bit-for-bit export & detection fidelity.
 * 2. Transactional SQLite WAL manifest ([AssetManifestStore]) for dedup, staging/commit/rollback, and GC.
 * 3. Contiguous read-only `mmap` thumbnail atlas ([PackedThumbnailAtlas]) for zero-decode preview browsing.
 * 4. In-flight pin counters so GC/compaction never deletes assets actively read or exported.
 */
class ContentAddressedAssetVault(
    val rootDir: File,
    val atlasSlotSizePx: Int = DEFAULT_ATLAS_SLOT_PX,
    val atlasPixelFormat: AtlasPixelFormat = AtlasPixelFormat.ARGB_8888,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {

    private val blobsDir = File(rootDir, "blobs").apply { mkdirs() }
    private val atlasFile = File(rootDir, "thumbnails.mat1")
    val manifest = AssetManifestStore(File(rootDir, "manifest.db"))

    private val atlasLock = Any()
    @Volatile
    private var currentAtlas: PackedThumbnailAtlas? = PackedThumbnailAtlas.openOrNull(atlasFile)

    /** Active read/decode/export pins per digest to protect against concurrent GC. */
    private val inFlightPins = ConcurrentHashMap<String, AtomicInteger>()

    private val ingestedAssets = AtomicLong(0)
    private val deduplicatedAssets = AtomicLong(0)
    private val atlasHits = AtomicLong(0)
    private val atlasMisses = AtomicLong(0)
    private val fullResolutionDecodes = AtomicLong(0)
    private val subsampledDecodes = AtomicLong(0)
    private val exportRoundTrips = AtomicLong(0)
    private val gcCollectedBlobs = AtomicLong(0)
    private val activeDecodeBytes = AtomicLong(0)
    private val peakActiveDecodeBytes = AtomicLong(0)

    /**
     * Ingests raw PNG bytes untouched so export round-trips are byte-for-byte identical.
     * Identical assets across conditions or scenarios are deduplicated before writing or decoding.
     */
    suspend fun ingestPngBytes(
        ownerKey: String,
        pngBytes: ByteArray,
        orientationDeg: Int = 0,
        stageOnly: Boolean = false,
    ): IngestedAsset {
        var stagedBlobFile: File? = null
        var createdNewBlob = false
        try {
            return withContext(ioDispatcher) {
                coroutineContext.ensureActive()
                val digest = sha256Hex(pngBytes)
                val crc32 = crc32Value(pngBytes)
                val state = if (stageOnly) AssetOwnerState.STAGED else AssetOwnerState.COMMITTED

                val existing = manifest.getBlob(digest)
                if (existing != null) {
                    val reg = manifest.registerOrDeduplicateAsset(
                        ownerKey = ownerKey,
                        digest = digest,
                        width = existing.width,
                        height = existing.height,
                        byteSize = existing.byteSize,
                        crc32 = existing.crc32,
                        fileName = existing.fileName,
                        orientationDeg = orientationDeg,
                        state = state,
                    )
                    deduplicatedAssets.incrementAndGet()
                    return@withContext IngestedAsset(
                        digest = digest,
                        width = reg.blob.width,
                        height = reg.blob.height,
                        byteSize = reg.blob.byteSize,
                        crc32 = reg.blob.crc32,
                        wasDeduplicated = true,
                        uri = assetUri(digest),
                    )
                }

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    throw IOException("Invalid PNG bytes for owner $ownerKey")
                }

                coroutineContext.ensureActive()
                val relPath = relativeBlobPath(digest)
                val blobFile = File(blobsDir, relPath)
                blobFile.parentFile?.mkdirs()
                val temp = File.createTempFile("blob-stage-", ".tmp", blobFile.parentFile)
                stagedBlobFile = temp
                FileOutputStream(temp).use { out ->
                    out.write(pngBytes)
                    out.fd.sync()
                }
                coroutineContext.ensureActive()
                if (!blobFile.exists()) {
                    if (!temp.renameTo(blobFile)) {
                        throw IOException("Failed to publish immutable blob $relPath")
                    }
                    createdNewBlob = true
                    stagedBlobFile = null
                } else {
                    temp.delete()
                    stagedBlobFile = null
                }

                val reg = manifest.registerOrDeduplicateAsset(
                    ownerKey = ownerKey,
                    digest = digest,
                    width = bounds.outWidth,
                    height = bounds.outHeight,
                    byteSize = pngBytes.size.toLong(),
                    crc32 = crc32,
                    fileName = relPath,
                    orientationDeg = orientationDeg,
                    state = state,
                )
                if (reg.wasDeduplicated) {
                    deduplicatedAssets.incrementAndGet()
                } else {
                    ingestedAssets.incrementAndGet()
                }
                currentCoroutineContext().ensureActive()
                createdNewBlob = false
                IngestedAsset(
                    digest = digest,
                    width = reg.blob.width,
                    height = reg.blob.height,
                    byteSize = reg.blob.byteSize,
                    crc32 = reg.blob.crc32,
                    wasDeduplicated = reg.wasDeduplicated,
                    uri = assetUri(digest),
                )
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + ioDispatcher) {
                stagedBlobFile?.delete()
                if (stageOnly) manifest.rollbackOwner(ownerKey)
            }
            throw cancelled
        } finally {
            stagedBlobFile?.delete()
        }
    }

    /** Encodes [bitmap] as lossless PNG once and ingests it with full content-addressed deduplication. */
    suspend fun ingestBitmap(
        ownerKey: String,
        bitmap: Bitmap,
        orientationDeg: Int = 0,
        stageOnly: Boolean = false,
    ): IngestedAsset {
        val bytes = withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IOException("Could not encode bitmap to PNG")
            }
            out.toByteArray()
        }
        return ingestPngBytes(ownerKey, bytes, orientationDeg, stageOnly)
    }

    /** Commits all staged claims owned by [ownerKey] and returns the committed count. */
    fun commitOwner(ownerKey: String): Int = manifest.commitOwner(ownerKey)

    /** Rolls back all staged claims for [ownerKey] without disturbing committed shared assets. */
    fun rollbackOwner(ownerKey: String): List<String> = manifest.rollbackOwner(ownerKey)

    /** Releases all claims owned by [ownerKey]. Call [runGarbageCollection] to reclaim unreferenced blobs. */
    fun releaseOwner(ownerKey: String): List<String> = manifest.releaseOwner(ownerKey)

    /**
     * Rebuilds/compacts the read-only `mmap` thumbnail atlas so every live blob in the manifest
     * has a contiguous packed slot. Reuses existing slots directly as raw bytes without re-decoding.
     */
    suspend fun rebuildThumbnailAtlas(): PackedThumbnailAtlas = withContext(ioDispatcher) {
        coroutineContext.ensureActive()
        val liveBlobs = manifest.listAllBlobs()
        val liveDigests = liveBlobs.map { it.digest }
        val nextGen = manifest.getAtlasGeneration() + 1L

        val rebuilt = synchronized(atlasLock) {
            val prev = currentAtlas
            val next = PackedThumbnailAtlas.buildAtomic(
                targetFile = atlasFile,
                slotSizePx = atlasSlotSizePx,
                pixelFormat = atlasPixelFormat,
                generation = nextGen,
                liveDigests = liveDigests,
                existingAtlas = prev,
                newBitmapProvider = { digest ->
                    val record = manifest.getBlob(digest) ?: return@buildAtomic null
                    val file = File(blobsDir, record.fileName)
                    if (!file.isFile) return@buildAtomic null
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = calculateBitmapInSampleSize(
                            record.width, record.height, atlasSlotSizePx, atlasSlotSizePx,
                        )
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@buildAtomic null
                    bmp to (record.width to record.height)
                },
            )
            currentAtlas = next
            manifest.updateAtlasSlots(
                assignments = next.slotAssignments(),
                tierPx = atlasSlotSizePx,
                generation = nextGen,
                deadSlots = 0,
            )
            next
        }
        rebuilt
    }

    /**
     * Loads a preview thumbnail. Serves directly from the `mmap` packed atlas when
     * [requestedMaxPx] fits inside [atlasSlotSizePx] (zero PNG decode, zero full-res allocation).
     * Falls back to subsampled original decode if the atlas slot is missing or invalidated.
     */
    suspend fun loadThumbnail(
        digest: String,
        requestedMaxPx: Int = atlasSlotSizePx,
        rotationDegrees: Int = 0,
    ): Bitmap? = withPin(digest) {
        withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            val atlas = currentAtlas
            if (requestedMaxPx in 1..atlasSlotSizePx && atlas != null) {
                val fromAtlas = atlas.readThumbnail(digest, rotationDegrees)
                if (fromAtlas != null) {
                    atlasHits.incrementAndGet()
                    trackTransientAllocation(fromAtlas.byteCount.toLong()) {
                        return@withContext fromAtlas
                    }
                }
            }
            atlasMisses.incrementAndGet()
            decodeOriginalInternal(digest, requestedMaxPx, requestedMaxPx, rotationDegrees)
        }
    }

    /**
     * Loads an asset for detection or full-resolution inspection.
     * **ALWAYS** bypasses the thumbnail atlas and decodes from the immutable original PNG blob
     * so detection pixel fidelity is never degraded.
     */
    suspend fun loadForDetection(
        digest: String,
        targetWidth: Int = 0,
        targetHeight: Int = 0,
        rotationDegrees: Int = 0,
    ): Bitmap? = withPin(digest) {
        withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            decodeOriginalInternal(digest, targetWidth, targetHeight, rotationDegrees)
        }
    }

    /**
     * Returns the exact original immutable PNG bytes verified against the manifest CRC32
     * for lossless backup/export round-trips.
     */
    suspend fun exportOriginalBytes(digest: String): ByteArray? = withPin(digest) {
        withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            val record = manifest.getBlob(digest) ?: return@withContext null
            val file = File(blobsDir, record.fileName)
            if (!file.isFile) return@withContext null
            val bytes = file.readBytes()
            val actualCrc = crc32Value(bytes)
            if (actualCrc != record.crc32 || sha256Hex(bytes) != digest) {
                throw IOException("Corrupt original blob detected for $digest")
            }
            exportRoundTrips.incrementAndGet()
            bytes
        }
    }

    /**
     * Mark-sweep GC that removes only blobs with zero staged/committed owners AND zero
     * active in-flight pins. Compacts the atlas when [compactAtlasIfNeeded] is true and
     * at least one blob was collected.
     */
    suspend fun runGarbageCollection(compactAtlasIfNeeded: Boolean = true): AssetGcReport {
        val candidates = manifest.findGarbageCandidates()
        val unpinned = ArrayList<String>(candidates.size)
        var skippedPinned = 0
        for (candidate in candidates) {
            val pins = inFlightPins[candidate.digest]?.get() ?: 0
            if (pins > 0) skippedPinned++ else unpinned.add(candidate.digest)
        }

        val deletedRecords = manifest.deleteUnreferencedBlobs(unpinned)
        var reclaimedBytes = 0L
        withContext(ioDispatcher) {
            for (record in deletedRecords) {
                val file = File(blobsDir, record.fileName)
                if (file.isFile) {
                    reclaimedBytes += file.length()
                    file.delete()
                }
            }
        }
        gcCollectedBlobs.addAndGet(deletedRecords.size.toLong())

        var compacted = false
        var newGen = manifest.getAtlasGeneration()
        if (compactAtlasIfNeeded && deletedRecords.isNotEmpty()) {
            val rebuilt = rebuildThumbnailAtlas()
            compacted = true
            newGen = rebuilt.generation
        }

        return AssetGcReport(
            candidateCount = candidates.size,
            deletedBlobCount = deletedRecords.size,
            skippedPinnedCount = skippedPinned,
            reclaimedBytes = reclaimedBytes,
            atlasCompacted = compacted,
            newAtlasGeneration = newGen,
        )
    }

    /** Drops the in-memory atlas reference (simulates missing/invalidated atlas for fallback tests). */
    fun invalidateAtlasInMemory() = synchronized(atlasLock) {
        currentAtlas = null
    }

    fun getMetrics(): AssetVaultMetrics = AssetVaultMetrics(
        ingestedAssets = ingestedAssets.get(),
        deduplicatedAssets = deduplicatedAssets.get(),
        atlasHits = atlasHits.get(),
        atlasMisses = atlasMisses.get(),
        fullResolutionDecodes = fullResolutionDecodes.get(),
        subsampledDecodes = subsampledDecodes.get(),
        exportRoundTrips = exportRoundTrips.get(),
        gcCollectedBlobs = gcCollectedBlobs.get(),
        peakActiveDecodeBytes = peakActiveDecodeBytes.get(),
        activeDecodeBytes = activeDecodeBytes.get(),
        atlasGeneration = currentAtlas?.generation ?: manifest.getAtlasGeneration(),
        atlasEntryCount = currentAtlas?.entryCount ?: 0,
    )

    fun resetMetrics() {
        ingestedAssets.set(0)
        deduplicatedAssets.set(0)
        atlasHits.set(0)
        atlasMisses.set(0)
        fullResolutionDecodes.set(0)
        subsampledDecodes.set(0)
        exportRoundTrips.set(0)
        gcCollectedBlobs.set(0)
        activeDecodeBytes.set(0)
        peakActiveDecodeBytes.set(0)
    }

    private fun decodeOriginalInternal(
        digest: String,
        targetWidth: Int,
        targetHeight: Int,
        rotationDegrees: Int,
    ): Bitmap? {
        val record = manifest.getBlob(digest) ?: return null
        val file = File(blobsDir, record.fileName)
        if (!file.isFile) return null

        val sampleSize = if (targetWidth <= 0 || targetHeight <= 0) {
            1
        } else {
            calculateBitmapInSampleSize(record.width, record.height, targetWidth, targetHeight)
        }
        val estBytes = ((record.width + sampleSize - 1) / sampleSize).toLong() *
            ((record.height + sampleSize - 1) / sampleSize).toLong() * 4L

        return trackTransientAllocation(estBytes) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            if (sampleSize == 1) fullResolutionDecodes.incrementAndGet()
            else subsampledDecodes.incrementAndGet()

            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@trackTransientAllocation null
            val normalizedRot = AssetManifestStore.normalizeRotation(rotationDegrees)
            if (normalizedRot == 0) return@trackTransientAllocation decoded

            val rotated = PackedThumbnailAtlas.rotateBitmapExact(decoded, normalizedRot)
            if (rotated !== decoded) decoded.recycle()
            rotated
        }
    }

    private inline fun <T> withPin(digest: String, block: () -> T): T {
        val counter = inFlightPins.computeIfAbsent(digest) { AtomicInteger(0) }
        counter.incrementAndGet()
        try {
            return block()
        } finally {
            if (counter.decrementAndGet() <= 0) {
                inFlightPins.remove(digest, counter)
            }
        }
    }

    private inline fun <T> trackTransientAllocation(bytes: Long, block: () -> T): T {
        val current = activeDecodeBytes.addAndGet(bytes)
        while (true) {
            val peak = peakActiveDecodeBytes.get()
            if (current <= peak || peakActiveDecodeBytes.compareAndSet(peak, current)) break
        }
        return try {
            block()
        } finally {
            activeDecodeBytes.addAndGet(-bytes)
        }
    }

    override fun close() {
        synchronized(atlasLock) {
            currentAtlas?.close()
            currentAtlas = null
        }
        manifest.close()
    }

    companion object {
        const val DEFAULT_ATLAS_SLOT_PX = 96
        const val URI_PREFIX = "vault:"

        fun assetUri(digest: String): String = "$URI_PREFIX$digest"

        fun parseDigestOrNull(pathOrUri: String): String? =
            if (pathOrUri.startsWith(URI_PREFIX)) pathOrUri.removePrefix(URI_PREFIX).takeIf { it.length == 64 }
            else null

        private fun relativeBlobPath(digest: String): String = "${digest.substring(0, 2)}/$digest.png"

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX[v ushr 4]
                chars[i * 2 + 1] = HEX[v and 0x0F]
            }
            return String(chars)
        }

        fun crc32Value(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value

        private val HEX = "0123456789abcdef".toCharArray()
    }
}
