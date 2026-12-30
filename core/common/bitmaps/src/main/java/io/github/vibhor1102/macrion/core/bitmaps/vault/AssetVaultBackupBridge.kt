package io.github.vibhor1102.macrion.core.bitmaps.vault

import java.io.IOException

/**
 * Metadata record matching the #133 `CSG-v1` `csg_asset_ref` contract without coupling modules.
 */
data class CsgAssetRefEntry(
    val digest: String,
    val refCount: Int,
    val byteSize: Long,
    val width: Int,
    val height: Int,
    val casEntryName: String,
)

/**
 * Exported entry matching the #124 CAS v2 backup archive naming scheme
 * (`assets/sha256_<64-hex>.macrion.png`).
 */
data class CasBackupAssetEntry(
    val entryName: String,
    val digest: String,
    val crc32: Long,
    val originalBytes: ByteArray,
)

/**
 * Isolated bridge connecting [ContentAddressedAssetVault] to:
 * - **#124 CAS v2 backup archives** (exact original PNG bytes, fail-closed export & strict entry parsing)
 * - **#133 `CSG-v1` scenario graph store** (authoritative committed ref-count manifest export)
 *
 * Neither #124 nor #133 branches/defaults are modified by this bridge.
 */
class AssetVaultBackupBridge(
    private val vault: ContentAddressedAssetVault,
) {

    /**
     * Exports every unique requested asset once with verified SHA-256 + CRC32 integrity.
     *
     * **Fails closed:** throws [IOException] if any digest is invalid, missing from the manifest,
     * or missing/corrupt on disk so backup archives are never silently incomplete.
     */
    suspend fun exportUniqueAssets(digests: Collection<String>): List<CasBackupAssetEntry> {
        val unique = LinkedHashSet(digests)
        val entries = ArrayList<CasBackupAssetEntry>(unique.size)
        for (digest in unique) {
            if (!ContentAddressedAssetVault.isValidSha256Hex(digest)) {
                throw IOException("Invalid SHA-256 digest for export: $digest")
            }
            val record = vault.manifest.getBlob(digest)
                ?: throw IOException("Missing manifest record for export digest $digest")
            val bytes = vault.exportOriginalBytes(digest)
                ?: throw IOException("Missing original blob for export digest $digest")
            entries.add(
                CasBackupAssetEntry(
                    entryName = casArchiveEntryName(digest),
                    digest = digest,
                    crc32 = record.crc32,
                    originalBytes = bytes,
                )
            )
        }
        return entries
    }

    /**
     * Imports a single CAS v2 archive entry into the vault in `STAGED` state under [transactionId].
     * Validates entry name format and SHA-256 digest before touching the vault.
     * Caller calls [commitImport] after database commit or [rollbackImport] on error/cancellation;
     * rollback never deletes pre-existing committed shared assets.
     */
    suspend fun stageImportedAsset(
        transactionId: String,
        expectedDigest: String,
        pngBytes: ByteArray,
        orientationDeg: Int = 0,
        archiveEntryName: String? = null,
    ): IngestedAsset {
        if (!ContentAddressedAssetVault.isValidSha256Hex(expectedDigest)) {
            throw IOException("Invalid expected CAS digest: $expectedDigest")
        }
        if (archiveEntryName != null) {
            val parsed = parseCasArchiveEntryName(archiveEntryName)
                ?: throw IOException("Invalid CAS archive entry name: $archiveEntryName")
            if (parsed != expectedDigest) {
                throw IOException("CAS archive entry digest mismatch: entry=$parsed expected=$expectedDigest")
            }
        }
        val actualDigest = ContentAddressedAssetVault.sha256Hex(pngBytes)
        if (actualDigest != expectedDigest) {
            throw IOException("CAS digest mismatch: expected=$expectedDigest actual=$actualDigest")
        }
        return vault.ingestPngBytes(
            ownerKey = importOwnerKey(transactionId),
            pngBytes = pngBytes,
            orientationDeg = orientationDeg,
            stageOnly = true,
        )
    }

    /** Atomically commits all assets staged under [transactionId]. */
    fun commitImport(transactionId: String): Int =
        vault.commitOwner(importOwnerKey(transactionId))

    /** Safely discards staged claims for [transactionId] without touching committed shared assets. */
    fun rollbackImport(transactionId: String): List<String> =
        vault.rollbackOwner(importOwnerKey(transactionId))

    /** Produces the live asset ref table matching #133 `CSG-v1` `csg_asset_ref`. */
    fun exportCsgAssetRefs(): List<CsgAssetRefEntry> =
        vault.manifest.listAllBlobs().map { blob ->
            CsgAssetRefEntry(
                digest = blob.digest,
                refCount = blob.refCount,
                byteSize = blob.byteSize,
                width = blob.width,
                height = blob.height,
                casEntryName = casArchiveEntryName(blob.digest),
            )
        }

    companion object {
        private val CAS_ARCHIVE_ENTRY_REGEX =
            Regex("""^assets/sha256_([0-9a-f]{64})\.macrion\.png$""")

        fun casArchiveEntryName(digest: String): String {
            require(ContentAddressedAssetVault.isValidSha256Hex(digest)) {
                "Expected lowercase 64-hex SHA-256 digest, got: $digest"
            }
            return "assets/sha256_$digest.macrion.png"
        }

        /** Parses a #124 CAS v2 archive entry path and returns its lowercase SHA-256 digest, or `null`. */
        fun parseCasArchiveEntryName(entryName: String): String? =
            CAS_ARCHIVE_ENTRY_REGEX.matchEntire(entryName)?.groupValues?.get(1)

        fun importOwnerKey(transactionId: String): String =
            "import:$transactionId"
    }
}
