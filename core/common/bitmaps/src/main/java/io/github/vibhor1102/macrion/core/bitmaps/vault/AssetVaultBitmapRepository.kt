package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.graphics.Bitmap
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.bitmaps.MigratedConditionBitmap
import java.io.PrintWriter

/**
 * Explicit opt-in interface for UI preview callers that can safely accept a thumbnail-tier bitmap
 * served from the read-only `mmap` atlas (possibly `RGB_565` if configured).
 *
 * Detection and full-resolution callers MUST continue calling [BitmapRepository.getImageConditionBitmap],
 * which always decodes from the immutable original PNG blob.
 */
interface ConditionPreviewBitmapProvider {
    suspend fun getConditionPreviewFromAtlas(path: String, maxDimensionPx: Int): Bitmap?
}

/**
 * Opt-in [BitmapRepository] facade backed by [ContentAddressedAssetVault].
 *
 * Routing contract (fidelity-safe):
 * - [getImageConditionBitmap] for `vault:<sha256>` -> **ALWAYS** decodes from the immutable
 *   original ARGB_8888 PNG blob, even when positive scaled `(width, height)` dimensions are
 *   requested (so small button templates used in detection never receive lossy preview atlas pixels).
 * - [getConditionPreviewFromAtlas] for `vault:<sha256>` -> serves directly from the `mmap`
 *   packed atlas when `maxDimensionPx` fits inside `atlasSlotSizePx` (zero PNG decode).
 * - Legacy non-vault paths -> delegated transparently to [fallback].
 *
 * Production defaults remain unchanged unless explicitly opted in.
 */
class AssetVaultBitmapRepository(
    private val vault: ContentAddressedAssetVault,
    private val fallback: BitmapRepository,
    private val defaultOwnerKey: String = "default",
) : BitmapRepository, ConditionPreviewBitmapProvider {

    override suspend fun createImageConditionBitmap(bitmap: Bitmap): String =
        vault.ingestBitmap(defaultOwnerKey, bitmap, uniqueClaimPerOwner = true).uri

    override suspend fun conditionImageFilesExist(paths: Set<String>): Boolean {
        val legacy = HashSet<String>()
        for (path in paths) {
            val digest = ContentAddressedAssetVault.parseDigestOrNull(path)
            if (digest != null) {
                if (!vault.blobExists(digest)) return false
            } else {
                legacy.add(path)
            }
        }
        return legacy.isEmpty() || fallback.conditionImageFilesExist(legacy)
    }

    /**
     * Always decodes from the immutable original PNG blob so detection callers requesting
     * positive scaled dimensions never receive a lossy or pre-scaled preview atlas bitmap.
     */
    override suspend fun getImageConditionBitmap(path: String, width: Int, height: Int): Bitmap? {
        if (width < 0 || height < 0) return null
        val digest = ContentAddressedAssetVault.parseDigestOrNull(path)
            ?: return fallback.getImageConditionBitmap(path, width, height)

        return vault.loadForDetection(digest, targetWidth = width, targetHeight = height)
    }

    /**
     * Explicit preview-only fast path that reads from the `mmap` thumbnail atlas when
     * `maxDimensionPx` fits within the atlas tier.
     */
    override suspend fun getConditionPreviewFromAtlas(path: String, maxDimensionPx: Int): Bitmap? {
        if (maxDimensionPx <= 0) return null
        val digest = ContentAddressedAssetVault.parseDigestOrNull(path)
            ?: return fallback.getImageConditionBitmap(path, maxDimensionPx, maxDimensionPx)

        return vault.loadThumbnail(digest, requestedMaxPx = maxDimensionPx)
    }

    override fun getDisplayRecorderBitmap(width: Int, height: Int): Bitmap =
        fallback.getDisplayRecorderBitmap(width, height)

    override suspend fun deleteImageConditionBitmaps(paths: List<String>) {
        val legacy = ArrayList<String>()
        var touchedVault = false
        for (path in paths) {
            val digest = ContentAddressedAssetVault.parseDigestOrNull(path)
            if (digest != null) {
                vault.manifest.releaseOwnerAsset(defaultOwnerKey, digest)
                touchedVault = true
            } else {
                legacy.add(path)
            }
        }
        if (touchedVault) vault.runGarbageCollection()
        if (legacy.isNotEmpty()) fallback.deleteImageConditionBitmaps(legacy)
    }

    override suspend fun migrateImageConditionBitmap(
        path: String,
        width: Int,
        height: Int,
    ): MigratedConditionBitmap? =
        if (ContentAddressedAssetVault.parseDigestOrNull(path) != null) {
            // Valid vault URIs are already immutable PNG blobs; skip legacy raw-pixel migration.
            MigratedConditionBitmap(path = path, wasCreated = false)
        } else {
            fallback.migrateImageConditionBitmap(path, width, height)
        }

    override fun clearCache() = fallback.clearCache()

    override fun resizeCacheForDetection(requiredBytes: Long) = fallback.resizeCacheForDetection(requiredBytes)

    override fun resizeCacheForDetection(requiredBytes: Long, maxCacheBytes: Long) =
        fallback.resizeCacheForDetection(requiredBytes, maxCacheBytes)

    override fun resetCacheSize() = fallback.resetCacheSize()

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val m = vault.getMetrics()
        writer.println(
            "$prefix* AssetVaultBitmapRepository: atlas=${m.atlasEntryCount} slots (gen=${m.atlasGeneration}), " +
                "hits=${m.atlasHits}, misses=${m.atlasMisses}, dedup=${m.deduplicatedAssets}, " +
                "fullDecodes=${m.fullResolutionDecodes}, orphansRemoved=${m.orphanFilesRemoved}, " +
                "peakBytes=${m.peakActiveDecodeBytes}"
        )
        fallback.dump(writer, prefix)
    }
}
