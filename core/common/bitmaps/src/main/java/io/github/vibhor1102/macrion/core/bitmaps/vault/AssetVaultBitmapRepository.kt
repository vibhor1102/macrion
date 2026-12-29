package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.graphics.Bitmap
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.bitmaps.MigratedConditionBitmap
import java.io.PrintWriter
import kotlin.math.max

/**
 * Opt-in [BitmapRepository] facade backed by [ContentAddressedAssetVault].
 *
 * Routing contract:
 * - `vault:<sha256>` with positive target dimensions fitting within `atlasSlotSizePx` ->
 *   **zero-decode `mmap` atlas read** (no full-resolution bitmap allocation).
 * - `vault:<sha256>` with `(0, 0)` or target dimensions exceeding `atlasSlotSizePx` ->
 *   **exact original PNG decode** (detection & full-res fidelity guaranteed).
 * - Legacy non-vault paths -> delegated transparently to [fallback].
 *
 * Production defaults remain unchanged unless explicitly opted in.
 */
class AssetVaultBitmapRepository(
    private val vault: ContentAddressedAssetVault,
    private val fallback: BitmapRepository,
    private val defaultOwnerKey: String = "default",
) : BitmapRepository {

    override suspend fun createImageConditionBitmap(bitmap: Bitmap): String =
        vault.ingestBitmap(defaultOwnerKey, bitmap).uri

    override suspend fun conditionImageFilesExist(paths: Set<String>): Boolean {
        val legacy = HashSet<String>()
        for (path in paths) {
            val digest = ContentAddressedAssetVault.parseDigestOrNull(path)
            if (digest != null) {
                if (vault.manifest.getBlob(digest) == null) return false
            } else {
                legacy.add(path)
            }
        }
        return legacy.isEmpty() || fallback.conditionImageFilesExist(legacy)
    }

    override suspend fun getImageConditionBitmap(path: String, width: Int, height: Int): Bitmap? {
        if (width < 0 || height < 0) return null
        val digest = ContentAddressedAssetVault.parseDigestOrNull(path)
            ?: return fallback.getImageConditionBitmap(path, width, height)

        val maxRequested = max(width, height)
        return if (width > 0 && height > 0 && maxRequested <= vault.atlasSlotSizePx) {
            vault.loadThumbnail(digest, requestedMaxPx = maxRequested)
        } else {
            vault.loadForDetection(digest, targetWidth = width, targetHeight = height)
        }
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
    ): MigratedConditionBitmap? = fallback.migrateImageConditionBitmap(path, width, height)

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
                "fullDecodes=${m.fullResolutionDecodes}, peakBytes=${m.peakActiveDecodeBytes}"
        )
        fallback.dump(writer, prefix)
    }
}
