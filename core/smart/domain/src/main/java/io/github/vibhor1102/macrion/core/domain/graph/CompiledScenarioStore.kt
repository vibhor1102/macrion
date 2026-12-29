/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Thrown when attempting to open a CSG store created by a newer, incompatible code version. */
class CsgUnsupportedVersionException(message: String) : RuntimeException(message)

data class AssetReconciliationReport(
    val scenariosScanned: Int,
    val expectedUniqueAssets: Int,
    val repairedEntries: Int,
    val removedStaleEntries: Int,
)

data class StoreHealthReport(
    val sqliteIntegrityOk: Boolean,
    val scenarioCount: Int,
    val corruptBaseScenarios: List<Long>,
    val scenariosWithCorruptDeltas: List<Long>,
    val driftedAssetRefCount: Int,
)

/** Exact statement/IO metrics for transparent benchmarking against Room/SQLite. */
data class StoreMetrics(
    val sqlStatements: Long,
    val bytesWritten: Long,
    val bytesRead: Long,
    val compactions: Long,
    val deltasAppended: Long,
)

data class DeltaCommitResult(
    val scenarioId: Long,
    val seq: Long,
    val baseVersion: Long,
    val deltaBytes: Int,
    val compacted: Boolean,
)

data class RecoveryReport(
    val scenarioId: Long,
    val totalDeltasScanned: Int,
    val validDeltasRetained: Int,
    val corruptDeltasDropped: Int,
    val baseSnapshotValid: Boolean,
)

/**
 * Opt-in sidecar SQLite store for Compiled Scenario Graphs (`CSG1`).
 *
 * Uses only 3 compact tables instead of Klick'r's 9 sparse normalized tables:
 * - `csg_scenario`: versioned immutable snapshot BLOB + tiny `summary_blob` for O(1) overviews
 * - `csg_delta`: append-only CRC32-protected binary delta log for incremental edits
 * - `csg_asset_ref`: content-addressed image path reference counts for O(1) orphan cleanup
 *
 * Zero changes are made to `ClickDatabase` (schema v35) or any production default.
 */
class CompiledScenarioStore(
    context: Context,
    databaseName: String? = "macrion_csg_store.db", // null = in-memory
    private val compactionDeltaThreshold: Int = 64,
    private val compactionByteRatio: Double = 0.5,
    private val synchronousMode: String = "NORMAL", // "FULL" or "NORMAL"
) : Closeable {

    private val rwLock = ReentrantReadWriteLock()

    private val helper = object : SQLiteOpenHelper(context, databaseName, null, STORE_SCHEMA_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            if (databaseName != null) {
                db.enableWriteAheadLogging()
                val safeSync = if (synchronousMode.equals("FULL", ignoreCase = true)) "FULL" else "NORMAL"
                db.rawQuery("PRAGMA synchronous=$safeSync", null).use { it.moveToFirst() }
            }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE csg_scenario (
                    id INTEGER PRIMARY KEY,
                    version INTEGER NOT NULL,
                    name TEXT NOT NULL,
                    event_count INTEGER NOT NULL,
                    screen_event_count INTEGER NOT NULL,
                    trigger_event_count INTEGER NOT NULL,
                    condition_count INTEGER NOT NULL,
                    action_count INTEGER NOT NULL,
                    content_crc32 INTEGER NOT NULL,
                    summary_blob BLOB NOT NULL,
                    snapshot_blob BLOB NOT NULL,
                    last_start_ms INTEGER NOT NULL,
                    start_count INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE csg_delta (
                    scenario_id INTEGER NOT NULL,
                    seq INTEGER NOT NULL,
                    base_version INTEGER NOT NULL,
                    crc32 INTEGER NOT NULL,
                    payload BLOB NOT NULL,
                    PRIMARY KEY (scenario_id, seq)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE csg_asset_ref (
                    path TEXT PRIMARY KEY,
                    ref_count INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion > newVersion) {
                throw CsgUnsupportedVersionException("Cannot upgrade CSG store from v$oldVersion to v$newVersion")
            }
            // Opt-in experimental store v1
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            throw CsgUnsupportedVersionException(
                "CSG store schema v$oldVersion is newer than supported v$newVersion; refuse silent downgrade"
            )
        }
    }

    private val db: SQLiteDatabase get() = helper.writableDatabase
    private val sqlCounter = AtomicLong(0L)
    private val bytesWrittenCounter = AtomicLong(0L)
    private val bytesReadCounter = AtomicLong(0L)
    private val compactionCounter = AtomicLong(0L)
    private val deltaCounter = AtomicLong(0L)

    fun metrics(): StoreMetrics = StoreMetrics(
        sqlStatements = sqlCounter.get(),
        bytesWritten = bytesWrittenCounter.get(),
        bytesRead = bytesReadCounter.get(),
        compactions = compactionCounter.get(),
        deltasAppended = deltaCounter.get(),
    )

    fun resetMetrics() {
        sqlCounter.set(0L)
        bytesWrittenCounter.set(0L)
        bytesReadCounter.set(0L)
        compactionCounter.set(0L)
        deltaCounter.set(0L)
    }

    /** Persist a full compiled snapshot atomically in a single transaction. */
    fun putSnapshot(snapshot: CompiledScenarioSnapshot, nowMs: Long = System.currentTimeMillis()): Long {
        val blob = snapshot.encode()
        val summary = snapshot.buildSummaryHeader()
        val summaryBlob = summary.encode()
        val crc = computeCrc32(blob)
        val newAssetCounts = snapshot.imagePathRefCounts()

        val database = db
        database.beginTransaction()
        try {
            // Decrement old asset refs if replacing an existing scenario
            val oldSnapshot = loadSnapshotInternal(database, snapshot.scenarioId)
            if (oldSnapshot != null) {
                adjustAssetRefs(database, oldSnapshot.imagePathRefCounts(), deltaSign = -1)
            }

            val values = ContentValues().apply {
                put("id", snapshot.scenarioId)
                put("version", snapshot.version)
                put("name", snapshot.name)
                put("event_count", summary.eventCount)
                put("screen_event_count", summary.screenEventCount)
                put("trigger_event_count", summary.triggerEventCount)
                put("condition_count", summary.conditionCount)
                put("action_count", summary.actionCount)
                put("content_crc32", crc)
                put("summary_blob", summaryBlob)
                put("snapshot_blob", blob)
                put("last_start_ms", snapshot.lastStartTimestampMs)
                put("start_count", snapshot.startCount)
                put("updated_at_ms", nowMs)
            }
            database.insertWithOnConflict("csg_scenario", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            sqlCounter.incrementAndGet()
            bytesWrittenCounter.addAndGet((blob.size + summaryBlob.size).toLong())

            database.delete("csg_delta", "scenario_id = ?", arrayOf(snapshot.scenarioId.toString()))
            sqlCounter.incrementAndGet()

            adjustAssetRefs(database, newAssetCounts, deltaSign = +1)

            database.setTransactionSuccessful()
            return snapshot.scenarioId
        } finally {
            database.endTransaction()
        }
    }

    /**
     * O(1) app-open overview list: reads ONLY `summary_blob` rows, never decoding any event,
     * condition, action, extra, toggle, or split-item graph.
     */
    fun listOverviews(): List<ScenarioSummaryHeader> {
        val database = db
        sqlCounter.incrementAndGet()
        val out = ArrayList<ScenarioSummaryHeader>()
        database.rawQuery(
            "SELECT summary_blob FROM csg_scenario ORDER BY name ASC",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(0)
                bytesReadCounter.addAndGet(blob.size.toLong())
                out.add(ScenarioSummaryHeader.decode(blob))
            }
        }
        return out
    }

    /**
     * Lazy open: reads ONLY `summary_blob` now; defers decoding `snapshot_blob` and replaying
     * deltas until `handle.snapshot()` is actually called.
     */
    fun openLazy(scenarioId: Long): LazyScenarioHandle? {
        val database = db
        sqlCounter.incrementAndGet()
        val summaryBlob = database.rawQuery(
            "SELECT summary_blob FROM csg_scenario WHERE id = ?",
            arrayOf(scenarioId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            cursor.getBlob(0)
        }
        bytesReadCounter.addAndGet(summaryBlob.size.toLong())
        val summary = ScenarioSummaryHeader.decode(summaryBlob)
        return LazyScenarioHandle(
            summary = summary,
            blobSupplier = { readBaseBlob(database, scenarioId) ?: throw CsgCorruptException("Missing scenario $scenarioId") },
            deltaSupplier = { readDeltas(database, scenarioId) },
        )
    }

    /** Load full snapshot including replaying all committed deltas. Safe for concurrent readers. */
    fun loadSnapshot(scenarioId: Long): CompiledScenarioSnapshot? = rwLock.read {
        loadSnapshotInternal(db, scenarioId)
    }

    /**
     * Recompute content-addressed asset reference counts from all valid committed snapshots
     * (replaying deltas) and atomically repair any missing, stale, or drifted rows.
     */
    fun reconcileAssetRefs(): AssetReconciliationReport = rwLock.write {
        val database = db
        database.beginTransaction()
        try {
            val expected = HashMap<String, Int>()
            val ids = ArrayList<Long>()
            database.rawQuery("SELECT id FROM csg_scenario ORDER BY id ASC", null).use { cursor ->
                while (cursor.moveToNext()) ids.add(cursor.getLong(0))
            }
            sqlCounter.incrementAndGet()
            for (id in ids) {
                val snap = loadSnapshotInternal(database, id) ?: continue
                for ((path, count) in snap.imagePathRefCounts()) {
                    expected[path] = (expected[path] ?: 0) + count
                }
            }

            val existing = HashMap<String, Int>()
            database.rawQuery("SELECT path, ref_count FROM csg_asset_ref", null).use { cursor ->
                while (cursor.moveToNext()) existing[cursor.getString(0)] = cursor.getInt(1)
            }
            sqlCounter.incrementAndGet()

            var repaired = 0
            var removed = 0
            val upsert = database.compileStatement(
                "INSERT INTO csg_asset_ref (path, ref_count) VALUES (?, ?) ON CONFLICT(path) DO UPDATE SET ref_count = excluded.ref_count"
            )
            upsert.use { stmt ->
                for ((path, count) in expected) {
                    if (existing[path] != count) {
                        stmt.clearBindings()
                        stmt.bindString(1, path)
                        stmt.bindLong(2, count.toLong())
                        stmt.execute()
                        sqlCounter.incrementAndGet()
                        repaired++
                    }
                }
            }
            val stalePaths = existing.keys.filter { it !in expected }
            if (stalePaths.isNotEmpty()) {
                for (chunk in stalePaths.chunked(900)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    database.delete("csg_asset_ref", "path IN ($placeholders)", chunk.toTypedArray())
                    sqlCounter.incrementAndGet()
                }
                removed = stalePaths.size
            }

            database.setTransactionSuccessful()
            AssetReconciliationReport(
                scenariosScanned = ids.size,
                expectedUniqueAssets = expected.size,
                repairedEntries = repaired,
                removedStaleEntries = removed,
            )
        } finally {
            database.endTransaction()
        }
    }

    /** Run a non-destructive integrity audit across SQLite, base snapshots, delta logs, and asset refs. */
    fun healthCheck(): StoreHealthReport = rwLock.read {
        val database = db
        val integrityOk = database.rawQuery("PRAGMA quick_check", null).use { cursor ->
            cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)
        }
        val ids = ArrayList<Long>()
        database.rawQuery("SELECT id FROM csg_scenario ORDER BY id ASC", null).use { cursor ->
            while (cursor.moveToNext()) ids.add(cursor.getLong(0))
        }
        val corruptBases = ArrayList<Long>()
        val corruptDeltaScenarios = ArrayList<Long>()
        val expectedAssets = HashMap<String, Int>()
        for (id in ids) {
            val baseBlob = readBaseBlob(database, id)
            val base = try {
                if (baseBlob == null) null else CompiledScenarioSnapshot.decode(baseBlob, verifyCrc = true)
            } catch (_: CsgCorruptException) {
                corruptBases.add(id)
                continue
            }
            if (base == null) {
                corruptBases.add(id)
                continue
            }
            val deltas = readDeltas(database, id)
            val effective = try {
                if (deltas.isEmpty()) base else applyDeltas(base, deltas)
            } catch (_: CsgCorruptException) {
                corruptDeltaScenarios.add(id)
                base
            }
            for ((path, count) in effective.imagePathRefCounts()) {
                expectedAssets[path] = (expectedAssets[path] ?: 0) + count
            }
        }
        val actualAssets = HashMap<String, Int>()
        database.rawQuery("SELECT path, ref_count FROM csg_asset_ref", null).use { cursor ->
            while (cursor.moveToNext()) actualAssets[cursor.getString(0)] = cursor.getInt(1)
        }
        var drifted = 0
        for ((p, c) in expectedAssets) if (actualAssets[p] != c) drifted++
        for (p in actualAssets.keys) if (p !in expectedAssets) drifted++

        StoreHealthReport(
            sqliteIntegrityOk = integrityOk,
            scenarioCount = ids.size,
            corruptBaseScenarios = corruptBases,
            scenariosWithCorruptDeltas = corruptDeltaScenarios,
            driftedAssetRefCount = drifted,
        )
    }

    /** Corrupt an asset ref entry — exposed for adversarial reconciliation tests. */
    internal fun corruptAssetRefForTest(path: String, refCount: Int?) {
        if (refCount == null) {
            db.delete("csg_asset_ref", "path = ?", arrayOf(path))
        } else {
            val cv = ContentValues().apply {
                put("path", path)
                put("ref_count", refCount)
            }
            db.insertWithOnConflict("csg_asset_ref", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    /**
     * Append one compact CRC32-protected delta frame inside a single atomic transaction.
     * Automatically compacts when delta count or total delta bytes exceed configured thresholds.
     */
    fun appendDelta(scenarioId: Long, delta: ScenarioDelta): DeltaCommitResult =
        appendDeltasBatch(scenarioId, listOf(delta))

    /** Append multiple deltas atomically inside one transaction (all-or-nothing rollback on failure). */
    fun appendDeltasBatch(scenarioId: Long, deltas: List<ScenarioDelta>): DeltaCommitResult {
        require(deltas.isNotEmpty()) { "Delta batch must not be empty" }
        val database = db
        database.beginTransaction()
        try {
            val meta = database.rawQuery(
                "SELECT version, LENGTH(snapshot_blob) FROM csg_scenario WHERE id = ?",
                arrayOf(scenarioId.toString()),
            ).use { cursor ->
                if (!cursor.moveToFirst()) error("Scenario $scenarioId not found")
                cursor.getLong(0) to cursor.getInt(1)
            }
            sqlCounter.incrementAndGet()
            val baseVersion = meta.first
            val baseSize = meta.second

            val currentStats = database.rawQuery(
                "SELECT COALESCE(MAX(seq), 0), COUNT(*), COALESCE(SUM(LENGTH(payload)), 0) FROM csg_delta WHERE scenario_id = ?",
                arrayOf(scenarioId.toString()),
            ).use { cursor ->
                cursor.moveToFirst()
                Triple(cursor.getLong(0), cursor.getInt(1), cursor.getInt(2))
            }
            sqlCounter.incrementAndGet()

            var nextSeq = currentStats.first
            var totalCount = currentStats.second
            var totalDeltaBytes = currentStats.third
            var lastWrittenBytes = 0

            val stmt = database.compileStatement(
                "INSERT INTO csg_delta (scenario_id, seq, base_version, crc32, payload) VALUES (?, ?, ?, ?, ?)"
            )
            stmt.use { compiled ->
                for (delta in deltas) {
                    val payload = delta.encode()
                    val crc = computeCrc32(payload)
                    nextSeq++
                    compiled.clearBindings()
                    compiled.bindLong(1, scenarioId)
                    compiled.bindLong(2, nextSeq)
                    compiled.bindLong(3, baseVersion)
                    compiled.bindLong(4, crc.toLong())
                    compiled.bindBlob(5, payload)
                    compiled.executeInsert()
                    sqlCounter.incrementAndGet()
                    bytesWrittenCounter.addAndGet(payload.size.toLong())
                    deltaCounter.incrementAndGet()
                    totalCount++
                    totalDeltaBytes += payload.size
                    lastWrittenBytes = payload.size
                }
            }

            // Update summary blob synchronously ONLY if overview-visible fields changed
            if (deltas.any { it is ScenarioDelta.UpdateScenarioMeta || it is ScenarioDelta.RecordUsage || it is ScenarioDelta.RemoveEvent || it is ScenarioDelta.RemoveAction || it is ScenarioDelta.RemoveCondition }) {
                val latest = loadSnapshotInternal(database, scenarioId)!!
                val newSummary = latest.buildSummaryHeader()
                val summaryBlob = newSummary.encode()
                val cv = ContentValues().apply {
                    put("name", latest.name)
                    put("event_count", newSummary.eventCount)
                    put("screen_event_count", newSummary.screenEventCount)
                    put("trigger_event_count", newSummary.triggerEventCount)
                    put("condition_count", newSummary.conditionCount)
                    put("action_count", newSummary.actionCount)
                    put("summary_blob", summaryBlob)
                    put("last_start_ms", latest.lastStartTimestampMs)
                    put("start_count", latest.startCount)
                    put("updated_at_ms", System.currentTimeMillis())
                }
                database.update("csg_scenario", cv, "id = ?", arrayOf(scenarioId.toString()))
                sqlCounter.incrementAndGet()
                bytesWrittenCounter.addAndGet(summaryBlob.size.toLong())
            }

            val shouldCompact = totalCount >= compactionDeltaThreshold ||
                (baseSize > 0 && totalDeltaBytes > (baseSize * compactionByteRatio).toInt())
            var compacted = false
            if (shouldCompact) {
                compactInternal(database, scenarioId)
                compacted = true
            }

            database.setTransactionSuccessful()
            return DeltaCommitResult(
                scenarioId = scenarioId,
                seq = nextSeq,
                baseVersion = baseVersion,
                deltaBytes = lastWrittenBytes,
                compacted = compacted,
            )
        } finally {
            database.endTransaction()
        }
    }

    /** Atomically fold all deltas into a new versioned base snapshot and truncate the delta log. */
    fun compact(scenarioId: Long): CompiledScenarioSnapshot? {
        val database = db
        database.beginTransaction()
        try {
            val result = compactInternal(database, scenarioId)
            database.setTransactionSuccessful()
            return result
        } finally {
            database.endTransaction()
        }
    }

    /**
     * Copy a scenario in O(1) SQL statements without deserializing/re-inserting 9 normalized tables.
     * Reuses the snapshot blob directly, updating only scenario metadata and asset ref counts.
     */
    fun copyScenario(sourceScenarioId: Long, newScenarioId: Long, newName: String): Long? {
        val database = db
        database.beginTransaction()
        try {
            val sourceSnap = loadSnapshotInternal(database, sourceScenarioId) ?: return null
            val copySnap = sourceSnap.withMetadata(
                newScenarioId = newScenarioId,
                newName = newName,
                newLastStartMs = 0L,
                newStartCount = 0L,
                nextVersion = 1L,
            )
            val blob = copySnap.encode()
            val summary = copySnap.buildSummaryHeader()
            val summaryBlob = summary.encode()
            val values = ContentValues().apply {
                put("id", newScenarioId)
                put("version", copySnap.version)
                put("name", copySnap.name)
                put("event_count", summary.eventCount)
                put("screen_event_count", summary.screenEventCount)
                put("trigger_event_count", summary.triggerEventCount)
                put("condition_count", summary.conditionCount)
                put("action_count", summary.actionCount)
                put("content_crc32", computeCrc32(blob))
                put("summary_blob", summaryBlob)
                put("snapshot_blob", blob)
                put("last_start_ms", 0L)
                put("start_count", 0L)
                put("updated_at_ms", System.currentTimeMillis())
            }
            database.insertWithOnConflict("csg_scenario", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            sqlCounter.incrementAndGet()
            bytesWrittenCounter.addAndGet((blob.size + summaryBlob.size).toLong())

            adjustAssetRefs(database, copySnap.imagePathRefCounts(), deltaSign = +1)

            database.setTransactionSuccessful()
            return newScenarioId
        } finally {
            database.endTransaction()
        }
    }

    /**
     * Delete a scenario atomically, decrementing content-addressed asset ref counts and returning
     * ONLY the orphaned image paths whose ref count dropped to 0.
     */
    fun deleteScenario(scenarioId: Long): List<String> {
        val database = db
        database.beginTransaction()
        try {
            val snap = loadSnapshotInternal(database, scenarioId) ?: return emptyList()
            val orphaned = adjustAssetRefs(database, snap.imagePathRefCounts(), deltaSign = -1)
            database.delete("csg_delta", "scenario_id = ?", arrayOf(scenarioId.toString()))
            sqlCounter.incrementAndGet()
            database.delete("csg_scenario", "id = ?", arrayOf(scenarioId.toString()))
            sqlCounter.incrementAndGet()
            database.setTransactionSuccessful()
            return orphaned
        } finally {
            database.endTransaction()
        }
    }

    fun getAssetRefCount(path: String): Int {
        sqlCounter.incrementAndGet()
        return db.rawQuery(
            "SELECT ref_count FROM csg_asset_ref WHERE path = ?",
            arrayOf(path),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    fun pendingDeltaCount(scenarioId: Long): Int {
        sqlCounter.incrementAndGet()
        return db.rawQuery(
            "SELECT COUNT(*) FROM csg_delta WHERE scenario_id = ?",
            arrayOf(scenarioId.toString()),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** Inject a raw (possibly corrupt) delta frame — exposed for adversarial recovery testing. */
    internal fun injectRawDeltaForTest(scenarioId: Long, seq: Long, baseVersion: Long, crc32: Int, payload: ByteArray) {
        val cv = ContentValues().apply {
            put("scenario_id", scenarioId)
            put("seq", seq)
            put("base_version", baseVersion)
            put("crc32", crc32)
            put("payload", payload)
        }
        db.insertOrThrow("csg_delta", null, cv)
    }

    /**
     * Validate base snapshot and scan delta frames in sequence order.
     * Drops any corrupt or base-version-mismatched trailing delta frames atomically,
     * preserving the last valid committed state.
     */
    fun recoverScenario(scenarioId: Long): RecoveryReport {
        val database = db
        database.beginTransaction()
        try {
            val baseBlob = readBaseBlob(database, scenarioId)
                ?: return RecoveryReport(scenarioId, 0, 0, 0, baseSnapshotValid = false)
            val baseSnap = try {
                CompiledScenarioSnapshot.decode(baseBlob, verifyCrc = true)
            } catch (_: CsgCorruptException) {
                return RecoveryReport(scenarioId, 0, 0, 0, baseSnapshotValid = false)
            }

            val frames = readDeltas(database, scenarioId)
            var validCount = 0
            var firstBadSeq: Long? = null
            for (frame in frames) {
                if (frame.baseVersion != baseSnap.version) {
                    firstBadSeq = frame.seq
                    break
                }
                try {
                    frame.decodeValidated()
                    validCount++
                } catch (_: CsgCorruptException) {
                    firstBadSeq = frame.seq
                    break
                }
            }

            val dropped = frames.size - validCount
            if (firstBadSeq != null) {
                database.delete(
                    "csg_delta",
                    "scenario_id = ? AND seq >= ?",
                    arrayOf(scenarioId.toString(), firstBadSeq.toString()),
                )
                sqlCounter.incrementAndGet()
            }

            database.setTransactionSuccessful()
            return RecoveryReport(
                scenarioId = scenarioId,
                totalDeltasScanned = frames.size,
                validDeltasRetained = validCount,
                corruptDeltasDropped = dropped,
                baseSnapshotValid = true,
            )
        } finally {
            database.endTransaction()
        }
    }

    private fun compactInternal(database: SQLiteDatabase, scenarioId: Long): CompiledScenarioSnapshot? {
        val current = loadSnapshotInternal(database, scenarioId) ?: return null
        val blob = current.encode()
        val summary = current.buildSummaryHeader()
        val summaryBlob = summary.encode()
        val cv = ContentValues().apply {
            put("version", current.version)
            put("name", current.name)
            put("event_count", summary.eventCount)
            put("screen_event_count", summary.screenEventCount)
            put("trigger_event_count", summary.triggerEventCount)
            put("condition_count", summary.conditionCount)
            put("action_count", summary.actionCount)
            put("content_crc32", computeCrc32(blob))
            put("summary_blob", summaryBlob)
            put("snapshot_blob", blob)
            put("last_start_ms", current.lastStartTimestampMs)
            put("start_count", current.startCount)
            put("updated_at_ms", System.currentTimeMillis())
        }
        database.update("csg_scenario", cv, "id = ?", arrayOf(scenarioId.toString()))
        sqlCounter.incrementAndGet()
        database.delete("csg_delta", "scenario_id = ?", arrayOf(scenarioId.toString()))
        sqlCounter.incrementAndGet()
        bytesWrittenCounter.addAndGet((blob.size + summaryBlob.size).toLong())
        compactionCounter.incrementAndGet()
        return current
    }

    private fun readBaseBlob(database: SQLiteDatabase, scenarioId: Long): ByteArray? {
        sqlCounter.incrementAndGet()
        return database.rawQuery(
            "SELECT snapshot_blob FROM csg_scenario WHERE id = ?",
            arrayOf(scenarioId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val blob = cursor.getBlob(0)
            bytesReadCounter.addAndGet(blob.size.toLong())
            blob
        }
    }

    private fun readDeltas(database: SQLiteDatabase, scenarioId: Long): List<DeltaFrame> {
        sqlCounter.incrementAndGet()
        val frames = ArrayList<DeltaFrame>()
        database.rawQuery(
            "SELECT seq, base_version, crc32, payload FROM csg_delta WHERE scenario_id = ? ORDER BY seq ASC",
            arrayOf(scenarioId.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val payload = cursor.getBlob(3)
                bytesReadCounter.addAndGet(payload.size.toLong())
                frames.add(
                    DeltaFrame(
                        seq = cursor.getLong(0),
                        baseVersion = cursor.getLong(1),
                        crc32 = cursor.getInt(2),
                        payload = payload,
                    )
                )
            }
        }
        return frames
    }

    private fun loadSnapshotInternal(database: SQLiteDatabase, scenarioId: Long): CompiledScenarioSnapshot? {
        val baseBlob = readBaseBlob(database, scenarioId) ?: return null
        val base = CompiledScenarioSnapshot.decode(baseBlob, verifyCrc = true)
        val deltas = readDeltas(database, scenarioId)
        return if (deltas.isEmpty()) base else applyDeltas(base, deltas)
    }

    private fun adjustAssetRefs(
        database: SQLiteDatabase,
        counts: Map<String, Int>,
        deltaSign: Int,
    ): List<String> {
        if (counts.isEmpty()) return emptyList()
        val orphaned = ArrayList<String>()
        if (deltaSign > 0) {
            // Single compiled statement upsert for all unique assets
            val stmt = database.compileStatement(
                """
                INSERT INTO csg_asset_ref (path, ref_count) VALUES (?, ?)
                ON CONFLICT(path) DO UPDATE SET ref_count = ref_count + excluded.ref_count
                """.trimIndent()
            )
            stmt.use { compiled ->
                for ((path, count) in counts) {
                    compiled.clearBindings()
                    compiled.bindString(1, path)
                    compiled.bindLong(2, (deltaSign * count).toLong())
                    compiled.execute()
                    sqlCounter.incrementAndGet()
                }
            }
            return orphaned
        }

        // Decrement path: single batch query to fetch current counts, then compiled updates/deletes
        val paths = counts.keys.toList()
        val currentMap = HashMap<String, Int>(paths.size * 2)
        for (chunk in paths.chunked(900)) {
            val placeholders = chunk.joinToString(",") { "?" }
            database.rawQuery(
                "SELECT path, ref_count FROM csg_asset_ref WHERE path IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    currentMap[cursor.getString(0)] = cursor.getInt(1)
                }
            }
            sqlCounter.incrementAndGet()
        }

        val toDelete = ArrayList<String>()
        val toUpdate = ArrayList<Pair<String, Int>>()
        for ((path, count) in counts) {
            val current = currentMap[path] ?: 0
            val updated = current - count
            if (updated <= 0) {
                toDelete.add(path)
                if (current > 0) orphaned.add(path)
            } else {
                toUpdate.add(path to updated)
            }
        }
        if (toDelete.isNotEmpty()) {
            for (chunk in toDelete.chunked(900)) {
                val placeholders = chunk.joinToString(",") { "?" }
                database.delete("csg_asset_ref", "path IN ($placeholders)", chunk.toTypedArray())
                sqlCounter.incrementAndGet()
            }
        }
        if (toUpdate.isNotEmpty()) {
            val updateStmt = database.compileStatement("UPDATE csg_asset_ref SET ref_count = ? WHERE path = ?")
            updateStmt.use { compiled ->
                for ((path, updated) in toUpdate) {
                    compiled.clearBindings()
                    compiled.bindLong(1, updated.toLong())
                    compiled.bindString(2, path)
                    compiled.executeUpdateDelete()
                    sqlCounter.incrementAndGet()
                }
            }
        }
        return orphaned
    }

    override fun close() {
        helper.close()
    }

    companion object {
        private const val STORE_SCHEMA_VERSION = 1
    }
}
