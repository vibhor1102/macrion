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
 * Tracks exact per-owner claims ([AssetOwnerState.STAGED] vs [AssetOwnerState.COMMITTED])
 * so deduplicated blobs are never deleted while any draft, import, or scenario still
 * references them, and aborted transactions roll back cleanly.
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
                        ref_count INTEGER NOT NULL,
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
                        state TEXT NOT NULL,
                        PRIMARY KEY (owner_key, digest),
                        FOREIGN KEY (digest) REFERENCES asset_blob(digest) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS idx_asset_owner_digest ON asset_owner(digest)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS idx_asset_owner_state ON asset_owner(owner_key, state)"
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
                db.version = SCHEMA_VERSION
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /**
     * Registers [digest] for [ownerKey]. If the blob already exists, only the owner claim
     * is recorded and [AssetRegistrationResult.wasDeduplicated] is `true`.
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

            val existingOwnerState = queryOwnerStateLocked(ownerKey, digest)
            if (existingOwnerState == null) {
                val ownerValues = ContentValues().apply {
                    put("owner_key", ownerKey)
                    put("digest", digest)
                    put("orientation_deg", normalizeRotation(orientationDeg))
                    put("state", state.dbValue)
                }
                db.insertOrThrow("asset_owner", null, ownerValues)
                if (state == AssetOwnerState.COMMITTED) {
                    db.execSQL(
                        "UPDATE asset_blob SET ref_count = ref_count + 1 WHERE digest = ?",
                        arrayOf(digest),
                    )
                }
            } else if (existingOwnerState == AssetOwnerState.STAGED.dbValue && state == AssetOwnerState.COMMITTED) {
                val ownerValues = ContentValues().apply {
                    put("orientation_deg", normalizeRotation(orientationDeg))
                    put("state", AssetOwnerState.COMMITTED.dbValue)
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
            } else {
                val ownerValues = ContentValues().apply {
                    put("orientation_deg", normalizeRotation(orientationDeg))
                }
                db.update(
                    "asset_owner",
                    ownerValues,
                    "owner_key = ? AND digest = ?",
                    arrayOf(ownerKey, digest),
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

    /** Atomically promotes all [AssetOwnerState.STAGED] claims for [ownerKey] to [AssetOwnerState.COMMITTED]. */
    fun commitOwner(ownerKey: String): Int = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val stagedDigests = ArrayList<String>()
            db.rawQuery(
                "SELECT digest FROM asset_owner WHERE owner_key = ? AND state = ?",
                arrayOf(ownerKey, AssetOwnerState.STAGED.dbValue),
            ).use { cursor ->
                while (cursor.moveToNext()) stagedDigests.add(cursor.getString(0))
            }

            if (stagedDigests.isNotEmpty()) {
                val values = ContentValues().apply {
                    put("state", AssetOwnerState.COMMITTED.dbValue)
                }
                db.update(
                    "asset_owner",
                    values,
                    "owner_key = ? AND state = ?",
                    arrayOf(ownerKey, AssetOwnerState.STAGED.dbValue),
                )
                for (digest in stagedDigests) {
                    db.execSQL(
                        "UPDATE asset_blob SET ref_count = ref_count + 1 WHERE digest = ?",
                        arrayOf(digest),
                    )
                }
            }
            db.setTransactionSuccessful()
            stagedDigests.size
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Removes only [AssetOwnerState.STAGED] claims for [ownerKey]. Committed owners
     * (including other scenarios sharing the same digest) are never touched.
     */
    fun rollbackOwner(ownerKey: String): List<String> = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val stagedDigests = ArrayList<String>()
            db.rawQuery(
                "SELECT digest FROM asset_owner WHERE owner_key = ? AND state = ?",
                arrayOf(ownerKey, AssetOwnerState.STAGED.dbValue),
            ).use { cursor ->
                while (cursor.moveToNext()) stagedDigests.add(cursor.getString(0))
            }
            if (stagedDigests.isNotEmpty()) {
                db.delete(
                    "asset_owner",
                    "owner_key = ? AND state = ?",
                    arrayOf(ownerKey, AssetOwnerState.STAGED.dbValue),
                )
            }
            db.setTransactionSuccessful()
            stagedDigests
        } finally {
            db.endTransaction()
        }
    }

    /** Releases all claims (staged and committed) for [ownerKey], decrementing ref-counts atomically. */
    fun releaseOwner(ownerKey: String): List<String> = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val affected = ArrayList<String>()
            db.rawQuery(
                "SELECT digest, state FROM asset_owner WHERE owner_key = ?",
                arrayOf(ownerKey),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val digest = cursor.getString(0)
                    val state = cursor.getString(1)
                    affected.add(digest)
                    if (state == AssetOwnerState.COMMITTED.dbValue) {
                        db.execSQL(
                            "UPDATE asset_blob SET ref_count = MAX(0, ref_count - 1) WHERE digest = ?",
                            arrayOf(digest),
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

    /** Releases one specific `(ownerKey, digest)` claim. */
    fun releaseOwnerAsset(ownerKey: String, digest: String): Boolean = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val state = queryOwnerStateLocked(ownerKey, digest) ?: return false
            db.delete(
                "asset_owner",
                "owner_key = ? AND digest = ?",
                arrayOf(ownerKey, digest),
            )
            if (state == AssetOwnerState.COMMITTED.dbValue) {
                db.execSQL(
                    "UPDATE asset_blob SET ref_count = MAX(0, ref_count - 1) WHERE digest = ?",
                    arrayOf(digest),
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

    /** Returns all digests that have zero STAGED and zero COMMITTED owners. */
    fun findGarbageCandidates(): List<AssetBlobRecord> = synchronized(lock) {
        val result = ArrayList<AssetBlobRecord>()
        db.rawQuery(
            """
            SELECT b.digest, b.version, b.width, b.height, b.byte_size, b.crc32, b.file_name,
                   b.ref_count, b.atlas_slot, b.atlas_tier_px, b.atlas_gen, b.created_at_ms
            FROM asset_blob b
            WHERE NOT EXISTS (
                SELECT 1 FROM asset_owner o WHERE o.digest = b.digest
            )
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) result.add(cursorToBlob(cursor))
        }
        result
    }

    /** Deletes a list of unreferenced blob rows. Guards against deleting any row with owners. */
    fun deleteUnreferencedBlobs(digests: Collection<String>): List<AssetBlobRecord> = synchronized(lock) {
        if (digests.isEmpty()) return emptyList()
        db.beginTransactionNonExclusive()
        try {
            val deleted = ArrayList<AssetBlobRecord>()
            for (digest in digests) {
                val hasOwners = db.rawQuery(
                    "SELECT 1 FROM asset_owner WHERE digest = ? LIMIT 1",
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
            db.execSQL("UPDATE asset_blob SET atlas_slot = ?, atlas_tier_px = 0, atlas_gen = ?", arrayOf<Any>(NO_ATLAS_SLOT, 0L))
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

    /** Returns the number of committed + staged owners referencing [digest]. */
    fun countOwners(digest: String): Int = synchronized(lock) {
        db.rawQuery(
            "SELECT COUNT(*) FROM asset_owner WHERE digest = ?",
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

    /** Verifies schema integrity and detects any drift between `ref_count` and committed owners. */
    fun verifyIntegrity(): AssetManifestIntegrity = synchronized(lock) {
        val drifted = ArrayList<String>()
        db.rawQuery(
            """
            SELECT b.digest, b.ref_count,
                   (SELECT COUNT(*) FROM asset_owner o
                    WHERE o.digest = b.digest AND o.state = ?) AS actual_refs
            FROM asset_blob b
            """.trimIndent(),
            arrayOf(AssetOwnerState.COMMITTED.dbValue),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val digest = cursor.getString(0)
                val stored = cursor.getInt(1)
                val actual = cursor.getInt(2)
                if (stored != actual) drifted.add(digest)
            }
        }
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
            isHealthy = drifted.isEmpty(),
        )
    }

    /** Recomputes `asset_blob.ref_count` from authoritative `asset_owner` rows. */
    fun reconcileRefCounts(): Int = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val before = verifyIntegrity().driftedRefCountBlobs.size
            db.execSQL(
                """
                UPDATE asset_blob
                SET ref_count = (
                    SELECT COUNT(*) FROM asset_owner o
                    WHERE o.digest = asset_blob.digest AND o.state = ?
                )
                """.trimIndent(),
                arrayOf(AssetOwnerState.COMMITTED.dbValue),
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

    private fun queryOwnerStateLocked(ownerKey: String, digest: String): String? =
        db.rawQuery(
            "SELECT state FROM asset_owner WHERE owner_key = ? AND digest = ?",
            arrayOf(ownerKey, digest),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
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
        const val SCHEMA_VERSION = 1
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
