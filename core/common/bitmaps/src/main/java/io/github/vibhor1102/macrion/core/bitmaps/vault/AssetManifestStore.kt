package io.github.vibhor1102.macrion.core.bitmaps.vault

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File

/** Lifecycle state of a content-addressed asset claim. */
enum class AssetOwnerState(val dbValue: String) {
    /** Reserved by an in-flight capture/import/draft; never garbage-collected. */
    STAGED("STAGED"),
    /** Owned by a committed condition or scenario. */
    COMMITTED("COMMITTED"),
}

/** Immutable metadata describing a stored original asset blob. */
data class AssetBlobRecord(
    val digest: String,
    val version: Int,
    val width: Int,
    val height: Int,
    val byteSize: Long,
    val crc32: Long,
    val fileName: String,
    val refCount: Int,
    val atlasSlot: Int,
    val atlasTierPx: Int,
    val atlasGeneration: Long,
    val createdAtMs: Long,
)

/** Result of registering an asset claim against the manifest. */
data class AssetRegistrationResult(
    val digest: String,
    val wasDeduplicated: Boolean,
    val blob: AssetBlobRecord,
)

/** Integrity snapshot produced by [AssetManifestStore.verifyIntegrity]. */
data class AssetManifestIntegrity(
    val schemaVersion: Int,
    val blobCount: Int,
    val ownerCount: Int,
    val driftedRefCountBlobs: List<String>,
    val negativeCountRows: Int,
    val emptyOwnerRows: Int,
    val isHealthy: Boolean,
)

/** Raised when opening a vault manifest written by a newer unsupported schema version. */
class UnsupportedAssetVaultVersionException(
    val foundVersion: Int,
    val supportedVersion: Int,
) : IllegalStateException("Asset vault schema v$foundVersion is newer than supported v$supportedVersion")

/**
 * Transaction-safe SQLite (WAL) manifest for content-addressed condition assets.
 *
 * Schema v2 tracks exact per-owner multiplicities (`committed_count`, `staged_count`)
 * keyed by `(owner_key, digest)`. This guarantees:
 * - Multiple conditions under the same owner sharing identical bytes are counted accurately.
 * - Staging/rollback never decrements or deletes committed claims (even from the same owner).
 * - `asset_blob.ref_count` always equals `SUM(asset_owner.committed_count)`.
 * - Schema v1 manifests migrate losslessly in place; newer unsupported schemas fail closed.
 */
class AssetManifestStore(
    private val dbFile: File,
) : Closeable {

    private val lock = Any()
    private val db: SQLiteDatabase

    init {
        dbFile.parentFile?.mkdirs()
        db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.enableWriteAheadLogging()
        db.execSQL("PRAGMA foreign_keys = ON;")
        db.execSQL("PRAGMA synchronous = NORMAL;")
        checkSchemaVersionAndMigrate()
    }

    private fun checkSchemaVersionAndMigrate() {
        val currentVersion = db.version
        if (currentVersion > SCHEMA_VERSION) {
            db.close()
            throw UnsupportedAssetVaultVersionException(
                foundVersion = currentVersion,
                supportedVersion = SCHEMA_VERSION,
            )
        }
        if (currentVersion < SCHEMA_VERSION) {
            db.beginTransactionNonExclusive()
            try {
                if (currentVersion == 0) {
                    createSchemaV2Tables()
                } else if (currentVersion == 1) {
                    migrateV1ToV2()
                }
                db.version = SCHEMA_VERSION
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun createSchemaV2Tables() {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS asset_blob (
                digest TEXT PRIMARY KEY NOT NULL,
                version INTEGER NOT NULL,
                width INTEGER NOT NULL,
                height INTEGER NOT NULL,
                byte_size INTEGER NOT NULL,
                crc32 INTEGER NOT NULL,
                file_name TEXT NOT NULL,
                ref_count INTEGER NOT NULL CHECK (ref_count >= 0),
                atlas_slot INTEGER NOT NULL DEFAULT -1,
                atlas_tier_px INTEGER NOT NULL DEFAULT 0,
                atlas_gen INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS asset_owner (
                owner_key TEXT NOT NULL,
                digest TEXT NOT NULL,
                orientation_deg INTEGER NOT NULL DEFAULT 0,
                committed_count INTEGER NOT NULL DEFAULT 0 CHECK (committed_count >= 0),
                staged_count INTEGER NOT NULL DEFAULT 0 CHECK (staged_count >= 0),
                PRIMARY KEY (owner_key, digest),
                FOREIGN KEY (digest) REFERENCES asset_blob(digest) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_asset_owner_digest ON asset_owner(digest)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_asset_owner_staged ON asset_owner(owner_key) WHERE staged_count > 0"
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS atlas_meta (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                generation INTEGER NOT NULL,
                tier_px INTEGER NOT NULL,
                live_slots INTEGER NOT NULL,
                dead_slots INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "INSERT OR IGNORE INTO atlas_meta (id, generation, tier_px, live_slots, dead_slots) VALUES (1, 0, 0, 0, 0)"
        )
    }

    private fun migrateV1ToV2() {
        db.execSQL(
            """
            CREATE TABLE asset_owner_v2 (
                owner_key TEXT NOT NULL,
                digest TEXT NOT NULL,
                orientation_deg INTEGER NOT NULL DEFAULT 0,
                committed_count INTEGER NOT NULL DEFAULT 0 CHECK (committed_count >= 0),
                staged_count INTEGER NOT NULL DEFAULT 0 CHECK (staged_count >= 0),
                PRIMARY KEY (owner_key, digest),
                FOREIGN KEY (digest) REFERENCES asset_blob(digest) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO asset_owner_v2 (owner_key, digest, orientation_deg, committed_count, staged_count)
            SELECT owner_key,
                   digest,
                   orientation_deg,
                   CASE WHEN state = ? THEN 1 ELSE 0 END,
                   CASE WHEN state = ? THEN 1 ELSE 0 END
            FROM asset_owner
            """.trimIndent(),
            arrayOf(AssetOwnerState.COMMITTED.dbValue, AssetOwnerState.STAGED.dbValue),
        )
        db.execSQL("DROP TABLE asset_owner")
        db.execSQL("ALTER TABLE asset_owner_v2 RENAME TO asset_owner")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_asset_owner_digest ON asset_owner(digest)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_asset_owner_staged ON asset_owner(owner_key) WHERE staged_count > 0"
        )
        db.execSQL(
            """
            UPDATE asset_blob
            SET ref_count = COALESCE((
                SELECT SUM(o.committed_count) FROM asset_owner o WHERE o.digest = asset_blob.digest
            ), 0)
            """.trimIndent()
        )
    }

    /**
     * Registers a new claim on [digest] for [ownerKey].
     *
     * If the same owner already holds a claim on [digest], the appropriate counter
     * (`staged_count` or `committed_count`) is incremented so releasing one claim never
     * undercounts the remaining claim.
     */
    fun registerOrDeduplicateAsset(
        ownerKey: String,
        digest: String,
        width: Int,
        height: Int,
        byteSize: Long,
        crc32: Long,
        fileName: String,
        orientationDeg: Int = 0,
        state: AssetOwnerState = AssetOwnerState.COMMITTED,
        nowMs: Long = System.currentTimeMillis(),
    ): AssetRegistrationResult = synchronized(lock) {
        val normRot = normalizeRotation(orientationDeg)
        db.beginTransactionNonExclusive()
        try {
            val existing = queryBlobLocked(digest)
            val wasDeduplicated = existing != null
            if (!wasDeduplicated) {
                val values = ContentValues().apply {
                    put("digest", digest)
                    put("version", ASSET_RECORD_VERSION)
                    put("width", width)
                    put("height", height)
                    put("byte_size", byteSize)
                    put("crc32", crc32)
                    put("file_name", fileName)
                    put("ref_count", 0)
                    put("atlas_slot", NO_ATLAS_SLOT)
                    put("atlas_tier_px", 0)
                    put("atlas_gen", 0L)
                    put("created_at_ms", nowMs)
                }
                db.insertOrThrow("asset_blob", null, values)
            }

            val existingCounts = queryOwnerCountsLocked(ownerKey, digest)
            if (existingCounts == null) {
                val ownerValues = ContentValues().apply {
                    put("owner_key", ownerKey)
                    put("digest", digest)
                    put("orientation_deg", normRot)
                    put("committed_count", if (state == AssetOwnerState.COMMITTED) 1 else 0)
                    put("staged_count", if (state == AssetOwnerState.STAGED) 1 else 0)
                }
                db.insertOrThrow("asset_owner", null, ownerValues)
            } else {
                val (committed, staged) = existingCounts
                val ownerValues = ContentValues().apply {
                    put("orientation_deg", normRot)
                    put("committed_count", committed + if (state == AssetOwnerState.COMMITTED) 1 else 0)
                    put("staged_count", staged + if (state == AssetOwnerState.STAGED) 1 else 0)
                }
                db.update(
                    "asset_owner",
                    ownerValues,
                    "owner_key = ? AND digest = ?",
                    arrayOf(ownerKey, digest),
                )
            }

            if (state == AssetOwnerState.COMMITTED) {
                db.execSQL(
                    "UPDATE asset_blob SET ref_count = ref_count + 1 WHERE digest = ?",
                    arrayOf(digest),
                )
            }

            val updated = checkNotNull(queryBlobLocked(digest))
            db.setTransactionSuccessful()
            AssetRegistrationResult(
                digest = digest,
                wasDeduplicated = wasDeduplicated,
                blob = updated,
            )
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Registers a committed claim for `(ownerKey, digest)` idempotently (at most 1 committed
     * claim per `(ownerKey, digest)`). Used by adapters whose callers deduplicate paths and
     * request deletion only once when the final reference disappears.
     */
    fun registerUniqueCommittedAsset(
        ownerKey: String,
        digest: String,
        width: Int,
        height: Int,
        byteSize: Long,
        crc32: Long,
        fileName: String,
        orientationDeg: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
    ): AssetRegistrationResult = synchronized(lock) {
        val normRot = normalizeRotation(orientationDeg)
        db.beginTransactionNonExclusive()
        try {
            val existing = queryBlobLocked(digest)
            val wasDeduplicated = existing != null
            if (!wasDeduplicated) {
                val values = ContentValues().apply {
                    put("digest", digest)
                    put("version", ASSET_RECORD_VERSION)
                    put("width", width)
                    put("height", height)
                    put("byte_size", byteSize)
                    put("crc32", crc32)
                    put("file_name", fileName)
                    put("ref_count", 0)
                    put("atlas_slot", NO_ATLAS_SLOT)
                    put("atlas_tier_px", 0)
                    put("atlas_gen", 0L)
                    put("created_at_ms", nowMs)
                }
                db.insertOrThrow("asset_blob", null, values)
            }

            val existingCounts = queryOwnerCountsLocked(ownerKey, digest)
            if (existingCounts == null) {
                val ownerValues = ContentValues().apply {
                    put("owner_key", ownerKey)
                    put("digest", digest)
                    put("orientation_deg", normRot)
                    put("committed_count", 1)
                    put("staged_count", 0)
                }
                db.insertOrThrow("asset_owner", null, ownerValues)
                db.execSQL(
                    "UPDATE asset_blob SET ref_count = ref_count + 1 WHERE digest = ?",
                    arrayOf(digest),
                )
            } else if (existingCounts.first == 0) {
                val ownerValues = ContentValues().apply {
                    put("orientation_deg", normRot)
                    put("committed_count", 1)
                }
                db.update(
                    "asset_owner",
                    ownerValues,
                    "owner_key = ? AND digest = ?",
                    arrayOf(ownerKey, digest),
                )
                db.execSQL(
                    "UPDATE asset_blob SET ref_count = ref_count + 1 WHERE digest = ?",
                    arrayOf(digest),
                )
            }

            val updated = checkNotNull(queryBlobLocked(digest))
            db.setTransactionSuccessful()
            AssetRegistrationResult(
                digest = digest,
                wasDeduplicated = wasDeduplicated,
                blob = updated,
            )
        } finally {
            db.endTransaction()
        }
    }

    /** Atomically promotes all staged claims for [ownerKey] to committed and returns total promoted count. */
    fun commitOwner(ownerKey: String): Int = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val stagedRows = ArrayList<Pair<String, Int>>()
            var totalPromoted = 0
            db.rawQuery(
                "SELECT digest, staged_count FROM asset_owner WHERE owner_key = ? AND staged_count > 0",
                arrayOf(ownerKey),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val digest = cursor.getString(0)
                    val count = cursor.getInt(1)
                    stagedRows.add(digest to count)
                    totalPromoted += count
                }
            }

            if (stagedRows.isNotEmpty()) {
                db.execSQL(
                    """
                    UPDATE asset_owner
                    SET committed_count = committed_count + staged_count,
                        staged_count = 0
                    WHERE owner_key = ? AND staged_count > 0
                    """.trimIndent(),
                    arrayOf(ownerKey),
                )
                for ((digest, count) in stagedRows) {
                    db.execSQL(
                        "UPDATE asset_blob SET ref_count = ref_count + ? WHERE digest = ?",
                        arrayOf<Any>(count, digest),
                    )
                }
            }
            db.setTransactionSuccessful()
            totalPromoted
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Removes only staged claims for [ownerKey]. Committed claims (from this owner or any
     * other owner sharing the same digest) are never touched.
     */
    fun rollbackOwner(ownerKey: String): List<String> = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val stagedDigests = ArrayList<String>()
            db.rawQuery(
                "SELECT digest FROM asset_owner WHERE owner_key = ? AND staged_count > 0",
                arrayOf(ownerKey),
            ).use { cursor ->
                while (cursor.moveToNext()) stagedDigests.add(cursor.getString(0))
            }
            if (stagedDigests.isNotEmpty()) {
                db.execSQL(
                    "UPDATE asset_owner SET staged_count = 0 WHERE owner_key = ? AND staged_count > 0",
                    arrayOf(ownerKey),
                )
                db.execSQL(
                    "DELETE FROM asset_owner WHERE owner_key = ? AND committed_count = 0 AND staged_count = 0",
                    arrayOf(ownerKey),
                )
            }
            db.setTransactionSuccessful()
            stagedDigests
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Rolls back all abandoned staged claims whose `owner_key` starts with [ownerPrefix]
     * (e.g. `"import:"`) during exclusive startup recovery. Committed claims are never touched.
     */
    fun rollbackStagedByPrefix(ownerPrefix: String): List<String> = synchronized(lock) {
        if (ownerPrefix.isEmpty()) return emptyList()
        db.beginTransactionNonExclusive()
        try {
            val prefixLen = ownerPrefix.codePointCount(0, ownerPrefix.length)
            val stagedDigests = ArrayList<String>()
            // Use substr() for exact, case-sensitive, literal prefix matching (LIKE ignores ASCII case and wildcards).
            db.rawQuery(
                "SELECT DISTINCT digest FROM asset_owner WHERE substr(owner_key, 1, ?) = ? AND staged_count > 0",
                arrayOf(prefixLen.toString(), ownerPrefix),
            ).use { cursor ->
                while (cursor.moveToNext()) stagedDigests.add(cursor.getString(0))
            }
            if (stagedDigests.isNotEmpty()) {
                db.execSQL(
                    "UPDATE asset_owner SET staged_count = 0 WHERE substr(owner_key, 1, ?) = ? AND staged_count > 0",
                    arrayOf<Any>(prefixLen, ownerPrefix),
                )
                db.execSQL(
                    "DELETE FROM asset_owner WHERE substr(owner_key, 1, ?) = ? AND committed_count = 0 AND staged_count = 0",
                    arrayOf<Any>(prefixLen, ownerPrefix),
                )
            }
            db.setTransactionSuccessful()
            stagedDigests
        } finally {
            db.endTransaction()
        }
    }

    /** Releases all claims (staged and committed) for [ownerKey], decrementing ref-counts by exact committed counts. */
    fun releaseOwner(ownerKey: String): List<String> = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val affected = ArrayList<String>()
            db.rawQuery(
                "SELECT digest, committed_count FROM asset_owner WHERE owner_key = ?",
                arrayOf(ownerKey),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val digest = cursor.getString(0)
                    val committed = cursor.getInt(1)
                    affected.add(digest)
                    if (committed > 0) {
                        db.execSQL(
                            "UPDATE asset_blob SET ref_count = MAX(0, ref_count - ?) WHERE digest = ?",
                            arrayOf<Any>(committed, digest),
                        )
                    }
                }
            }
            if (affected.isNotEmpty()) {
                db.delete("asset_owner", "owner_key = ?", arrayOf(ownerKey))
            }
            db.setTransactionSuccessful()
            affected
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Releases one committed claim (or one staged claim if no committed claim exists)
     * for `(ownerKey, digest)`. Returns `true` if a claim was released.
     */
    fun releaseOwnerAsset(
        ownerKey: String,
        digest: String,
        state: AssetOwnerState = AssetOwnerState.COMMITTED,
    ): Boolean = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val counts = queryOwnerCountsLocked(ownerKey, digest) ?: return false
            val (committed, staged) = counts
            val nextCommitted: Int
            val nextStaged: Int
            val decrementedCommitted: Int

            when (state) {
                AssetOwnerState.COMMITTED -> {
                    if (committed <= 0) return false
                    nextCommitted = committed - 1
                    nextStaged = staged
                    decrementedCommitted = 1
                }
                AssetOwnerState.STAGED -> {
                    if (staged <= 0) return false
                    nextCommitted = committed
                    nextStaged = staged - 1
                    decrementedCommitted = 0
                }
            }

            if (nextCommitted == 0 && nextStaged == 0) {
                db.delete(
                    "asset_owner",
                    "owner_key = ? AND digest = ?",
                    arrayOf(ownerKey, digest),
                )
            } else {
                val values = ContentValues().apply {
                    put("committed_count", nextCommitted)
                    put("staged_count", nextStaged)
                }
                db.update(
                    "asset_owner",
                    values,
                    "owner_key = ? AND digest = ?",
                    arrayOf(ownerKey, digest),
                )
            }
            if (decrementedCommitted > 0) {
                db.execSQL(
                    "UPDATE asset_blob SET ref_count = MAX(0, ref_count - ?) WHERE digest = ?",
                    arrayOf<Any>(decrementedCommitted, digest),
                )
            }
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    /** Returns the blob record for [digest], or `null` if unknown. */
    fun getBlob(digest: String): AssetBlobRecord? = synchronized(lock) {
        queryBlobLocked(digest)
    }

    /** Returns all digests currently tracked by the manifest as a fast set. */
    fun getAllBlobDigests(): Set<String> = synchronized(lock) {
        val result = HashSet<String>()
        db.rawQuery("SELECT digest FROM asset_blob", null).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(0))
        }
        result
    }

    /** Returns all blobs currently tracked by the manifest. */
    fun listAllBlobs(): List<AssetBlobRecord> = synchronized(lock) {
        val result = ArrayList<AssetBlobRecord>()
        db.rawQuery(
            """
            SELECT digest, version, width, height, byte_size, crc32, file_name,
                   ref_count, atlas_slot, atlas_tier_px, atlas_gen, created_at_ms
            FROM asset_blob
            ORDER BY digest ASC
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursorToBlob(cursor))
        }
        result
    }

    /** Returns all blobs that have zero staged AND zero committed claims. */
    fun findGarbageCandidates(): List<AssetBlobRecord> = synchronized(lock) {
        val result = ArrayList<AssetBlobRecord>()
        db.rawQuery(
            """
            SELECT b.digest, b.version, b.width, b.height, b.byte_size, b.crc32, b.file_name,
                   b.ref_count, b.atlas_slot, b.atlas_tier_px, b.atlas_gen, b.created_at_ms
            FROM asset_blob b
            WHERE NOT EXISTS (
                SELECT 1 FROM asset_owner o
                WHERE o.digest = b.digest AND (o.committed_count > 0 OR o.staged_count > 0)
            )
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursorToBlob(cursor))
        }
        result
    }

    /**
     * Atomically deletes a single blob row ONLY if it has zero staged and zero committed claims.
     * Returns the deleted [AssetBlobRecord], or `null` if it is missing or still referenced.
     *
     * Callers must hold the vault's per-digest stripe lock across this call and the subsequent
     * file unlink to prevent manifest-to-unlink races with concurrent ingestion.
     */
    fun deleteBlobIfUnreferenced(digest: String): AssetBlobRecord? = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val hasOwners = db.rawQuery(
                "SELECT 1 FROM asset_owner WHERE digest = ? AND (committed_count > 0 OR staged_count > 0) LIMIT 1",
                arrayOf(digest),
            ).use { it.moveToFirst() }
            if (hasOwners) return null
            val blob = queryBlobLocked(digest) ?: return null
            db.delete("asset_blob", "digest = ?", arrayOf(digest))
            db.setTransactionSuccessful()
            blob
        } finally {
            db.endTransaction()
        }
    }

    /** Deletes a list of unreferenced blob rows. Guards against deleting any row with owners. */
    fun deleteUnreferencedBlobs(digests: Collection<String>): List<AssetBlobRecord> = synchronized(lock) {
        if (digests.isEmpty()) return emptyList()
        db.beginTransactionNonExclusive()
        try {
            val deleted = ArrayList<AssetBlobRecord>()
            for (digest in digests) {
                val hasOwners = db.rawQuery(
                    "SELECT 1 FROM asset_owner WHERE digest = ? AND (committed_count > 0 OR staged_count > 0) LIMIT 1",
                    arrayOf(digest),
                ).use { it.moveToFirst() }
                if (!hasOwners) {
                    val blob = queryBlobLocked(digest) ?: continue
                    db.delete("asset_blob", "digest = ?", arrayOf(digest))
                    deleted.add(blob)
                }
            }
            db.setTransactionSuccessful()
            deleted
        } finally {
            db.endTransaction()
        }
    }

    /** Records an atlas slot assignment for [digest]. */
    fun updateAtlasSlots(
        assignments: Map<String, Int>,
        tierPx: Int,
        generation: Long,
        deadSlots: Int = 0,
    ) = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            db.execSQL(
                "UPDATE asset_blob SET atlas_slot = ?, atlas_tier_px = 0, atlas_gen = ?",
                arrayOf<Any>(NO_ATLAS_SLOT, 0L),
            )
            val stmt = db.compileStatement(
                "UPDATE asset_blob SET atlas_slot = ?, atlas_tier_px = ?, atlas_gen = ? WHERE digest = ?"
            )
            for ((digest, slot) in assignments) {
                stmt.clearBindings()
                stmt.bindLong(1, slot.toLong())
                stmt.bindLong(2, tierPx.toLong())
                stmt.bindLong(3, generation)
                stmt.bindString(4, digest)
                stmt.executeUpdateDelete()
            }
            stmt.close()
            val meta = ContentValues().apply {
                put("generation", generation)
                put("tier_px", tierPx)
                put("live_slots", assignments.size)
                put("dead_slots", deadSlots)
            }
            db.update("atlas_meta", meta, "id = 1", null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Returns the recorded orientation degrees for `(ownerKey, digest)`, or `0` if absent. */
    fun getOwnerOrientation(ownerKey: String, digest: String): Int = synchronized(lock) {
        db.rawQuery(
            "SELECT orientation_deg FROM asset_owner WHERE owner_key = ? AND digest = ?",
            arrayOf(ownerKey, digest),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** Returns total claim multiplicity (committed + staged) for `(ownerKey, digest)`. */
    fun getOwnerClaimCount(ownerKey: String, digest: String): Pair<Int, Int> = synchronized(lock) {
        queryOwnerCountsLocked(ownerKey, digest) ?: (0 to 0)
    }

    /** Returns the number of distinct owners referencing [digest] with positive counts. */
    fun countOwners(digest: String): Int = synchronized(lock) {
        db.rawQuery(
            "SELECT COUNT(*) FROM asset_owner WHERE digest = ? AND (committed_count > 0 OR staged_count > 0)",
            arrayOf(digest),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** Returns the current atlas generation recorded in `atlas_meta`. */
    fun getAtlasGeneration(): Long = synchronized(lock) {
        db.rawQuery("SELECT generation FROM atlas_meta WHERE id = 1", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    /** Verifies schema integrity, ref-count parity, and absence of negative or dangling owner rows. */
    fun verifyIntegrity(): AssetManifestIntegrity = synchronized(lock) {
        val drifted = ArrayList<String>()
        db.rawQuery(
            """
            SELECT b.digest, b.ref_count,
                   COALESCE((SELECT SUM(o.committed_count) FROM asset_owner o WHERE o.digest = b.digest), 0) AS actual_refs
            FROM asset_blob b
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val digest = cursor.getString(0)
                val stored = cursor.getInt(1)
                val actual = cursor.getInt(2)
                if (stored != actual) drifted.add(digest)
            }
        }
        val negativeRows = db.rawQuery(
            "SELECT COUNT(*) FROM asset_owner WHERE committed_count < 0 OR staged_count < 0",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val emptyRows = db.rawQuery(
            "SELECT COUNT(*) FROM asset_owner WHERE committed_count = 0 AND staged_count = 0",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val blobCount = db.rawQuery("SELECT COUNT(*) FROM asset_blob", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        val ownerCount = db.rawQuery("SELECT COUNT(*) FROM asset_owner", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        AssetManifestIntegrity(
            schemaVersion = db.version,
            blobCount = blobCount,
            ownerCount = ownerCount,
            driftedRefCountBlobs = drifted,
            negativeCountRows = negativeRows,
            emptyOwnerRows = emptyRows,
            isHealthy = drifted.isEmpty() && negativeRows == 0 && emptyRows == 0,
        )
    }

    /** Recomputes `asset_blob.ref_count` from authoritative `SUM(asset_owner.committed_count)` rows. */
    fun reconcileRefCounts(): Int = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val before = verifyIntegrity().driftedRefCountBlobs.size
            db.execSQL("DELETE FROM asset_owner WHERE committed_count = 0 AND staged_count = 0")
            db.execSQL(
                """
                UPDATE asset_blob
                SET ref_count = COALESCE((
                    SELECT SUM(o.committed_count) FROM asset_owner o WHERE o.digest = asset_blob.digest
                ), 0)
                """.trimIndent(),
            )
            db.setTransactionSuccessful()
            before
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = synchronized(lock) {
        if (db.isOpen) db.close()
    }

    private fun queryBlobLocked(digest: String): AssetBlobRecord? =
        db.rawQuery(
            """
            SELECT digest, version, width, height, byte_size, crc32, file_name,
                   ref_count, atlas_slot, atlas_tier_px, atlas_gen, created_at_ms
            FROM asset_blob WHERE digest = ?
            """.trimIndent(),
            arrayOf(digest),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursorToBlob(cursor) else null
        }

    private fun queryOwnerCountsLocked(ownerKey: String, digest: String): Pair<Int, Int>? =
        db.rawQuery(
            "SELECT committed_count, staged_count FROM asset_owner WHERE owner_key = ? AND digest = ?",
            arrayOf(ownerKey, digest),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) to cursor.getInt(1) else null
        }

    private fun cursorToBlob(cursor: android.database.Cursor): AssetBlobRecord = AssetBlobRecord(
        digest = cursor.getString(0),
        version = cursor.getInt(1),
        width = cursor.getInt(2),
        height = cursor.getInt(3),
        byteSize = cursor.getLong(4),
        crc32 = cursor.getLong(5),
        fileName = cursor.getString(6),
        refCount = cursor.getInt(7),
        atlasSlot = cursor.getInt(8),
        atlasTierPx = cursor.getInt(9),
        atlasGeneration = cursor.getLong(10),
        createdAtMs = cursor.getLong(11),
    )

    companion object {
        const val SCHEMA_VERSION = 2
        const val ASSET_RECORD_VERSION = 1
        const val NO_ATLAS_SLOT = -1

        fun normalizeRotation(degrees: Int): Int {
            val mod = ((degrees % 360) + 360) % 360
            return when (mod) {
                0, 90, 180, 270 -> mod
                else -> (((mod + 45) / 90) * 90) % 360
            }
        }
    }
}
