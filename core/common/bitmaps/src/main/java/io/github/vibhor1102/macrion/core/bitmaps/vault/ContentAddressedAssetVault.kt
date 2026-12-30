package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.CRC32
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write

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
    val orphanFilesRemoved: Long,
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
    val orphanFilesRemoved: Int,
    val reclaimedBytes: Long,
    val atlasCompacted: Boolean,
    val newAtlasGeneration: Long,
)

/**
 * Integrated content-addressed, versioned condition asset vault backed by:
 * 1. Immutable original PNG blobs (`blobs/<p2>/<sha256>.png`) for bit-for-bit export & detection fidelity.
 * 2. Transactional SQLite WAL manifest ([AssetManifestStore] v2) with exact per-owner multiplicity counts.
 * 3. Contiguous read-only `mmap` thumbnail atlas ([PackedThumbnailAtlas] `MAT2`) for zero-decode preview browsing.
 * 4. Striped per-digest locking + atomic `ConcurrentHashMap.compute` pin tracking so GC/recovery never
 *    deletes newly ingested, re-ingested, staged, committed, or actively read/exported assets.
 */
class ContentAddressedAssetVault(
    val rootDir: File,
    val atlasSlotSizePx: Int = DEFAULT_ATLAS_SLOT_PX,
    val atlasPixelFormat: AtlasPixelFormat = AtlasPixelFormat.ARGB_8888,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    recoverOnOpen: Boolean = true,
) : Closeable {

    private val blobsDir = File(rootDir, "blobs").apply { mkdirs() }
    private val atlasFile = File(rootDir, "thumbnails.mat2")
    private val canonicalRootKey: String = rootDir.canonicalPath
    private val lockFile = File(rootDir, VAULT_LOCK_FILE_NAME)
    private var rootLockChannel: FileChannel? = null
    private var rootFileLock: FileLock? = null
    val manifest: AssetManifestStore

    private val atlasLock = Any()
    @Volatile
    private var currentAtlas: PackedThumbnailAtlas? = null

    /** Fixed-size stripe lock array serializing publish/GC/orphan-sweep per digest without leaks. */
    private val digestLocks = Array(DIGEST_LOCK_STRIPES) { ReentrantLock() }

    /**
     * Lifecycle gate draining all active vault operations before [close] releases the exclusive
     * root lock, preventing paused workers from mutating a reopened vault instance.
     */
    private val lifecycleLock = ReentrantReadWriteLock()
    @Volatile
    private var isClosed = false

    private inline fun <T> withOpenVault(block: () -> T): T = lifecycleLock.read {
        check(!isClosed) { "Asset vault is closed: $canonicalRootKey" }
        block()
    }

    /** Active read/decode/export pins per digest; mutated exclusively via [ConcurrentHashMap.compute]. */
    private val inFlightPins = ConcurrentHashMap<String, Int>()

    /** Optional test hook invoked at critical race/crash boundaries (null in production). */
    internal var faultInjector: ((stage: String, digest: String) -> Unit)? = null

    private val ingestedAssets = AtomicLong(0)
    private val deduplicatedAssets = AtomicLong(0)
    private val atlasHits = AtomicLong(0)
    private val atlasMisses = AtomicLong(0)
    private val fullResolutionDecodes = AtomicLong(0)
    private val subsampledDecodes = AtomicLong(0)
    private val exportRoundTrips = AtomicLong(0)
    private val gcCollectedBlobs = AtomicLong(0)
    private val orphanFilesRemoved = AtomicLong(0)
    private val activeDecodeBytes = AtomicLong(0)
    private val peakActiveDecodeBytes = AtomicLong(0)

    init {
        acquireExclusiveRootLock()
        var openedManifest: AssetManifestStore? = null
        try {
            openedManifest = AssetManifestStore(File(rootDir, "manifest.db"))
            manifest = openedManifest
            currentAtlas = PackedThumbnailAtlas.openOrNull(atlasFile)
            if (recoverOnOpen) {
                openedManifest.rollbackStagedByPrefix(IMPORT_OWNER_PREFIX)
                recoverOrphanedFilesSync(includeTempFiles = true)
            }
        } catch (error: Throwable) {
            runCatching { currentAtlas?.close() }
            currentAtlas = null
            runCatching { openedManifest?.close() }
            releaseExclusiveRootLock()
            throw error
        }
    }

    private fun acquireExclusiveRootLock() {
        rootDir.mkdirs()
        if (activeVaultRoots.putIfAbsent(canonicalRootKey, true) != null) {
            throw IllegalStateException("Asset vault root is already open in this process: $canonicalRootKey")
        }
        try {
            val channel = RandomAccessFile(lockFile, "rw").channel
            val fileLock = channel.tryLock()
            if (fileLock == null) {
                channel.close()
                throw IllegalStateException("Asset vault root is locked by another process: $canonicalRootKey")
            }
            rootLockChannel = channel
            rootFileLock = fileLock
        } catch (error: Throwable) {
            activeVaultRoots.remove(canonicalRootKey)
            throw error
        }
    }

    private fun releaseExclusiveRootLock() {
        runCatching { rootFileLock?.release() }
        rootFileLock = null
        runCatching { rootLockChannel?.close() }
        rootLockChannel = null
        activeVaultRoots.remove(canonicalRootKey)
    }

    private fun digestLock(digest: String): ReentrantLock =
        digestLocks[(digest.hashCode() and 0x7FFFFFFF) % DIGEST_LOCK_STRIPES]

    /**
     * Ingests raw PNG bytes untouched so export round-trips are byte-for-byte identical.
     *
     * Holds the per-digest stripe lock across existence check, temp-file write/fsync,
     * atomic publish, and manifest registration so concurrent GC can never delete a
     * newly published or re-ingested blob, and failed/cancelled registrations roll back
     * any newly created blob file cleanly.
     */
    suspend fun ingestPngBytes(
        ownerKey: String,
        pngBytes: ByteArray,
        orientationDeg: Int = 0,
        stageOnly: Boolean = false,
        uniqueClaimPerOwner: Boolean = false,
    ): IngestedAsset {
        var stagedBlobFile: File? = null
        try {
            return withContext(ioDispatcher) {
                coroutineContext.ensureActive()
                val digest = sha256Hex(pngBytes)
                val crc32 = crc32Value(pngBytes)
                val state = if (stageOnly) AssetOwnerState.STAGED else AssetOwnerState.COMMITTED

                withOpenVault {
                    digestLock(digest).withLock {
                    coroutineContext.ensureActive()
                    val relPath = relativeBlobPath(digest)
                    val blobFile = File(blobsDir, relPath)

                    val existing = manifest.getBlob(digest)
                    if (existing != null && blobFile.isFile) {
                        val reg = if (uniqueClaimPerOwner && !stageOnly) {
                            manifest.registerUniqueCommittedAsset(
                                ownerKey = ownerKey,
                                digest = digest,
                                width = existing.width,
                                height = existing.height,
                                byteSize = existing.byteSize,
                                crc32 = existing.crc32,
                                fileName = existing.fileName,
                                orientationDeg = orientationDeg,
                            )
                        } else {
                            manifest.registerOrDeduplicateAsset(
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
                        }
                        deduplicatedAssets.incrementAndGet()
                        return@withLock IngestedAsset(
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

                    var publishedNewFile = false
                    try {
                        coroutineContext.ensureActive()
                        if (!blobFile.isFile) {
                            blobFile.parentFile?.mkdirs()
                            val temp = File.createTempFile(BLOB_STAGE_PREFIX, BLOB_STAGE_SUFFIX, blobFile.parentFile)
                            stagedBlobFile = temp
                            FileOutputStream(temp).use { out ->
                                out.write(pngBytes)
                                out.fd.sync()
                            }
                            faultInjector?.invoke("before_blob_publish", digest)
                            coroutineContext.ensureActive()
                            PackedThumbnailAtlas.atomicReplaceFile(temp, blobFile)
                            publishedNewFile = true
                            stagedBlobFile = null
                        }

                        faultInjector?.invoke("before_manifest_register", digest)
                        val reg = if (uniqueClaimPerOwner && !stageOnly) {
                            manifest.registerUniqueCommittedAsset(
                                ownerKey = ownerKey,
                                digest = digest,
                                width = bounds.outWidth,
                                height = bounds.outHeight,
                                byteSize = pngBytes.size.toLong(),
                                crc32 = crc32,
                                fileName = relPath,
                                orientationDeg = orientationDeg,
                            )
                        } else {
                            manifest.registerOrDeduplicateAsset(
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
                        }
                        if (reg.wasDeduplicated) {
                            deduplicatedAssets.incrementAndGet()
                        } else {
                            ingestedAssets.incrementAndGet()
                        }
                        IngestedAsset(
                            digest = digest,
                            width = reg.blob.width,
                            height = reg.blob.height,
                            byteSize = reg.blob.byteSize,
                            crc32 = reg.blob.crc32,
                            wasDeduplicated = reg.wasDeduplicated,
                            uri = assetUri(digest),
                        )
                    } catch (error: Throwable) {
                        // Clean up the file only if we just created it and the manifest has no row for it.
                        if (publishedNewFile && manifest.getBlob(digest) == null) {
                            blobFile.delete()
                        }
                        throw error
                    } finally {
                        stagedBlobFile?.delete()
                        stagedBlobFile = null
                    }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + ioDispatcher) {
                stagedBlobFile?.delete()
            }
            throw cancelled
        }
    }

    /** Encodes [bitmap] as lossless PNG once and ingests it with full content-addressed deduplication. */
    suspend fun ingestBitmap(
        ownerKey: String,
        bitmap: Bitmap,
        orientationDeg: Int = 0,
        stageOnly: Boolean = false,
        uniqueClaimPerOwner: Boolean = false,
    ): IngestedAsset {
        val bytes = withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw IOException("Could not encode bitmap to PNG")
            }
            out.toByteArray()
        }
        return ingestPngBytes(ownerKey, bytes, orientationDeg, stageOnly, uniqueClaimPerOwner)
    }

    /** Returns `true` only if both the manifest row and its backing PNG file exist. */
    fun blobExists(digest: String): Boolean = withOpenVault {
        digestLock(digest).withLock {
            val record = manifest.getBlob(digest) ?: return@withLock false
            File(blobsDir, record.fileName).isFile
        }
    }

    /** Commits all staged claims owned by [ownerKey] and returns the promoted claim count. */
    fun commitOwner(ownerKey: String): Int = withOpenVault { manifest.commitOwner(ownerKey) }

    /** Rolls back all staged claims for [ownerKey] without disturbing committed claims. */
    fun rollbackOwner(ownerKey: String): List<String> = withOpenVault { manifest.rollbackOwner(ownerKey) }

    /** Releases all claims owned by [ownerKey]. Call [runGarbageCollection] to reclaim unreferenced blobs. */
    fun releaseOwner(ownerKey: String): List<String> = withOpenVault { manifest.releaseOwner(ownerKey) }

    /**
     * Rebuilds/compacts the read-only `mmap` thumbnail atlas so every live blob in the manifest
     * has a contiguous packed slot. Streams in bounded O(1) pixel heap memory and swaps atomically.
     */
    suspend fun rebuildThumbnailAtlas(): PackedThumbnailAtlas = withContext(ioDispatcher) {
        coroutineContext.ensureActive()
        withOpenVault {
            rebuildThumbnailAtlasLocked()
        }
    }

    private fun rebuildThumbnailAtlasLocked(): PackedThumbnailAtlas = synchronized(atlasLock) {
        val liveBlobs = manifest.listAllBlobs()
        val liveDigests = liveBlobs.map { it.digest }
        val nextGen = manifest.getAtlasGeneration() + 1L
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

    /**
     * Loads a preview thumbnail. Serves directly from the `mmap` packed atlas when
     * [requestedMaxPx] fits inside [atlasSlotSizePx] and the slot CRC32 passes.
     * Falls back to subsampled original decode if the atlas is missing, invalidated, or corrupt.
     */
    suspend fun loadThumbnail(
        digest: String,
        requestedMaxPx: Int = atlasSlotSizePx,
        rotationDegrees: Int = 0,
    ): Bitmap? = withPin(digest) {
        withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            withOpenVault {
                val atlas = currentAtlas
                if (requestedMaxPx in 1..atlasSlotSizePx && atlas != null) {
                    val fromAtlas = atlas.readThumbnail(digest, rotationDegrees)
                    if (fromAtlas != null) {
                        atlasHits.incrementAndGet()
                        trackTransientAllocation(fromAtlas.byteCount.toLong()) {
                            return@withOpenVault fromAtlas
                        }
                    }
                }
                atlasMisses.incrementAndGet()
                decodeOriginalInternal(digest, requestedMaxPx, requestedMaxPx, rotationDegrees)
            }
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
            withOpenVault {
                decodeOriginalInternal(digest, targetWidth, targetHeight, rotationDegrees)
            }
        }
    }

    /**
     * Returns the exact original immutable PNG bytes verified against manifest CRC32 and SHA-256
     * for lossless backup/export round-trips.
     */
    suspend fun exportOriginalBytes(digest: String): ByteArray? = withPin(digest) {
        withContext(ioDispatcher) {
            coroutineContext.ensureActive()
            withOpenVault {
                val record = manifest.getBlob(digest) ?: return@withOpenVault null
                val file = File(blobsDir, record.fileName)
                if (!file.isFile) return@withOpenVault null
                val bytes = file.readBytes()
                val actualCrc = crc32Value(bytes)
                if (actualCrc != record.crc32 || sha256Hex(bytes) != digest) {
                    throw IOException("Corrupt original blob detected for $digest")
                }
                exportRoundTrips.incrementAndGet()
                bytes
            }
        }
    }

    /**
     * Race-free mark-sweep GC.
     *
     * For every candidate digest, acquires [digestLock] across pin check, atomic manifest
     * deletion (`deleteBlobIfUnreferenced`), and blob file unlink so concurrent ingestion or
     * active readers can never lose a live blob.
     */
    suspend fun runGarbageCollection(
        compactAtlasIfNeeded: Boolean = true,
        sweepOrphans: Boolean = true,
    ): AssetGcReport = withContext(ioDispatcher) {
        withOpenVault {
            val candidates = manifest.findGarbageCandidates()
            var deleted = 0
            var skipped = 0
            var reclaimed = 0L

            for (candidate in candidates) {
                val digest = candidate.digest
                digestLock(digest).withLock {
                    if (isPinned(digest)) {
                        skipped++
                        return@withLock
                    }
                    faultInjector?.invoke("gc_before_manifest_delete", digest)
                    val deletedRecord = manifest.deleteBlobIfUnreferenced(digest) ?: return@withLock
                    faultInjector?.invoke("gc_after_manifest_delete", digest)
                    val file = File(blobsDir, deletedRecord.fileName)
                    if (file.isFile) {
                        reclaimed += file.length()
                        file.delete()
                    }
                    deleted++
                }
            }
            gcCollectedBlobs.addAndGet(deleted.toLong())

            val orphans = if (sweepOrphans) {
                // Only sweep unreferenced <sha256>.png blobs during live GC; temp staging files
                // belong exclusively to private startup recovery.
                recoverOrphanedFilesSync(includeTempFiles = false)
            } else {
                0
            }

            var compacted = false
            var newGen = manifest.getAtlasGeneration()
            if (compactAtlasIfNeeded && deleted > 0) {
                val rebuilt = rebuildThumbnailAtlasLocked()
                compacted = true
                newGen = rebuilt.generation
            }

            AssetGcReport(
                candidateCount = candidates.size,
                deletedBlobCount = deleted,
                skippedPinnedCount = skipped,
                orphanFilesRemoved = orphans,
                reclaimedBytes = reclaimed,
                atlasCompacted = compacted,
                newAtlasGeneration = newGen,
            )
        }
    }

    /** Removes unreferenced orphan `<sha256>.png` blob files not tracked by the manifest. */
    suspend fun recoverOrphanedFiles(): Int = withContext(ioDispatcher) {
        withOpenVault { recoverOrphanedFilesSync(includeTempFiles = false) }
    }

    private fun recoverOrphanedFilesSync(includeTempFiles: Boolean): Int {
        var removed = 0
        if (includeTempFiles) {
            // Clean leftover atlas staging temp files in rootDir (exclusive startup only).
            rootDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith(PackedThumbnailAtlas.STAGING_PREFIX)) {
                    if (file.delete()) removed++
                }
            }
        }

        if (!blobsDir.isDirectory) return removed
        val liveDigests = manifest.getAllBlobDigests()
        blobsDir.walkTopDown().forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            if (name.startsWith(BLOB_STAGE_PREFIX) && name.endsWith(BLOB_STAGE_SUFFIX)) {
                if (includeTempFiles && file.delete()) removed++
                return@forEach
            }
            if (name.endsWith(".png") && name.length == 68) {
                val digest = name.removeSuffix(".png")
                if (isValidSha256Hex(digest) && digest !in liveDigests) {
                    digestLock(digest).withLock {
                        if (!isPinned(digest) && manifest.getBlob(digest) == null) {
                            if (file.delete()) removed++
                        }
                    }
                }
            }
        }
        if (removed > 0) {
            orphanFilesRemoved.addAndGet(removed.toLong())
        }
        return removed
    }

    /** Drops the in-memory atlas reference (simulates missing/invalidated atlas for fallback tests). */
    fun invalidateAtlasInMemory() = synchronized(atlasLock) {
        currentAtlas = null
    }

    /** Returns the current active pin count for [digest] (used for concurrency diagnostics/tests). */
    internal fun getPinCount(digest: String): Int = inFlightPins[digest] ?: 0

    internal fun isPinned(digest: String): Boolean = (inFlightPins[digest] ?: 0) > 0

    fun getMetrics(): AssetVaultMetrics = AssetVaultMetrics(
        ingestedAssets = ingestedAssets.get(),
        deduplicatedAssets = deduplicatedAssets.get(),
        atlasHits = atlasHits.get(),
        atlasMisses = atlasMisses.get(),
        fullResolutionDecodes = fullResolutionDecodes.get(),
        subsampledDecodes = subsampledDecodes.get(),
        exportRoundTrips = exportRoundTrips.get(),
        gcCollectedBlobs = gcCollectedBlobs.get(),
        orphanFilesRemoved = orphanFilesRemoved.get(),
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
        orphanFilesRemoved.set(0)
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

    /** Atomic per-digest pin acquisition/release via [ConcurrentHashMap.compute]. */
    private inline fun <T> withPin(digest: String, block: () -> T): T {
        acquirePin(digest)
        try {
            return block()
        } finally {
            releasePin(digest)
        }
    }

    internal fun acquirePin(digest: String) = withOpenVault {
        // Hold the digest stripe lock so pin acquisition cannot race GC's isPinned()+delete+unlink.
        digestLock(digest).withLock {
            inFlightPins.compute(digest) { _, current -> (current ?: 0) + 1 }
        }
    }

    internal fun releasePin(digest: String) {
        inFlightPins.compute(digest) { _, current ->
            if (current == null || current <= 1) null else current - 1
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
        lifecycleLock.write {
            if (isClosed) return
            isClosed = true
            try {
                synchronized(atlasLock) {
                    currentAtlas?.close()
                    currentAtlas = null
                }
                manifest.close()
            } finally {
                releaseExclusiveRootLock()
            }
        }
    }

    companion object {
        const val DEFAULT_ATLAS_SLOT_PX = 96
        const val URI_PREFIX = "vault:"
        private const val DIGEST_LOCK_STRIPES = 64
        private const val VAULT_LOCK_FILE_NAME = ".vault.lock"
        private const val IMPORT_OWNER_PREFIX = "import:"
        internal const val BLOB_STAGE_PREFIX = "blob-stage-"
        internal const val BLOB_STAGE_SUFFIX = ".tmp"
        private val activeVaultRoots = ConcurrentHashMap<String, Boolean>()

        fun assetUri(digest: String): String = "$URI_PREFIX$digest"

        fun isValidSha256Hex(value: String): Boolean {
            if (value.length != 64) return false
            for (c in value) {
                if (c !in '0'..'9' && c !in 'a'..'f') return false
            }
            return true
        }

        fun parseDigestOrNull(pathOrUri: String): String? =
            if (pathOrUri.startsWith(URI_PREFIX)) {
                pathOrUri.removePrefix(URI_PREFIX).takeIf(::isValidSha256Hex)
            } else {
                null
            }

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
